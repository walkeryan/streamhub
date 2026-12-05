package com.streamhub.tv.feature.browse

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.nativeKeyCode
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.MediaState
import com.streamhub.tv.core.data.model.Tile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/*
 * A card's menu: the web app's MediaCardActions (web-app/src/components/CardActions.tsx) for the TV.
 * Hold OK on a card (550 ms, as the web's HOLD_MS) or press the remote's Menu key, and a side panel
 * opens with: Add to / Remove from My List (the watchlist), Thumbs up, Thumbs down, the row's own
 * items, and, for the household's owner, Remove from library (with a confirmation, then Undo).
 *
 * Public API for every native screen:
 *   val menu = rememberCardMenuState()
 *   PosterCard(tile, onOpen, onFocus, onMenu = menu::open)      // or Modifier.cardMenuKeys(...)
 *   CardMenu(menu, source, access, onChange = { … }, onClosed = { memory.restore() })   // last child of a full-size Box
 */

/** How long OK is held before it opens the card's menu instead of the card (the web app's HOLD_MS). */
const val CARD_HOLD_MS = 550L

/** An extra action a row adds to its cards' menu (Continue Watching's "Remove from Continue Watching"). */
@Immutable
data class CardMenuItem(val key: String, val label: String, val icon: ImageVector, val danger: Boolean = false, val onClick: (Tile) -> Unit)

/** What the menu changed, so the screen can follow (a title removed from the library leaves the grid). */
sealed interface CardChange {
    val id: String
    data class Saved(override val id: String, val saved: Boolean) : CardChange
    data class Rated(override val id: String, val vote: String?) : CardChange
    data class Removed(override val id: String) : CardChange
    data class Restored(override val id: String) : CardChange
}

/** Which card's menu is open, if any. */
@Stable
class CardMenuState {
    var tile: Tile? by mutableStateOf(null)
        private set
    val isOpen: Boolean get() = tile != null
    fun open(t: Tile) { tile = t }
    fun close() { tile = null }
}

@Composable
fun rememberCardMenuState(): CardMenuState = remember { CardMenuState() }

/** The owner may take [tile] out of the household library: not a channel, and a copy that plays here. */
fun canRemoveFromLibrary(tile: Tile, access: BrowseAccess): Boolean =
    access.owner && tile.kind != MediaKind.CHANNEL && tile.sources.any { it.playableInApp }

/**
 * A short OK is [onClick]; OK held for [CARD_HOLD_MS], or the Menu key, is [onMenu]. Goes before the
 * card's `clickable` (which then keeps its semantics click for accessibility and tests); OK's key
 * events are taken here so a hold never also opens the card.
 */
@Composable
fun Modifier.cardMenuKeys(onMenu: () -> Unit, onClick: () -> Unit): Modifier {
    val hold = remember { HoldState() }
    val menu by rememberUpdatedState(onMenu)
    val click by rememberUpdatedState(onClick)
    return onPreviewKeyEvent { e ->
        val ok = e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
        val time = e.nativeKeyEvent.eventTime
        when {
            e.key == Key.Menu || e.key.nativeKeyCode == android.view.KeyEvent.KEYCODE_MENU -> { if (e.type == KeyEventType.KeyUp) menu(); true }
            !ok -> false
            e.type == KeyEventType.KeyDown -> {
                if (hold.downAt < 0) { hold.downAt = time; hold.fired = false }
                else if (!hold.fired && time - hold.downAt >= CARD_HOLD_MS) { hold.fired = true; menu() }
                true
            }
            e.type == KeyEventType.KeyUp -> {
                val pressed = hold.downAt >= 0
                val held = pressed && time - hold.downAt >= CARD_HOLD_MS
                if (!hold.fired) { if (held) menu() else if (pressed) click() }
                hold.downAt = -1; hold.fired = false
                true
            }
            else -> false
        }
    }
}

private class HoldState { var downAt = -1L; var fired = false }

/**
 * The menu of [state]'s card, as a [SidePanel] at the right edge. Its thumbs and My List state load
 * when it opens (GET /for-you/feedback); until they have, the rows press nothing. [extra] adds the
 * row's own items before removal, which is always last and in red. [onClosed] is where the screen puts
 * focus back (the card that opened it).
 */
@Composable
fun BoxScope.CardMenu(
    state: CardMenuState,
    source: BrowseSource,
    access: BrowseAccess,
    extra: (Tile) -> List<CardMenuItem> = { emptyList() },
    onChange: (CardChange) -> Unit = {},
    onClosed: () -> Unit = {},
) {
    var shown by remember { mutableStateOf<Tile?>(null) }
    if (state.tile != null) shown = state.tile
    val close: () -> Unit = { state.close(); onClosed() }
    AnimatedVisibility(
        state.isOpen, Modifier.align(Alignment.CenterEnd),
        enter = fadeIn(tween(120)) + slideInHorizontally(tween(180)) { it / 4 },
        exit = fadeOut(tween(100)) + slideOutHorizontally(tween(140)) { it / 4 },
    ) {
        shown?.let { tile -> CardMenuPanel(tile, source, access, extra(tile), onChange, close) }
    }
}

private enum class MenuPage { Actions, ConfirmRemove, Removed }

@Composable
private fun CardMenuPanel(tile: Tile, source: BrowseSource, access: BrowseAccess, extra: List<CardMenuItem>, onChange: (CardChange) -> Unit, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var media by remember(tile.id) { mutableStateOf<MediaState?>(null) }
    var error by remember(tile.id) { mutableStateOf<String?>(null) }
    var busy by remember(tile.id) { mutableStateOf(false) }
    var page by remember(tile.id) { mutableStateOf(MenuPage.Actions) }
    var attempt by remember(tile.id) { mutableIntStateOf(0) }

    LaunchedEffect(tile.id, attempt) {
        error = null
        try { media = source.mediaState(tile.id) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = ApiErrors.describe(e).body }
    }

    fun act(run: suspend () -> Unit) {
        if (busy || media == null) return
        busy = true
        scope.launch {
            try { run(); error = null }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = ApiErrors.describe(e).body }
            finally { busy = false }
        }
    }

    val subtitle = listOfNotNull(tile.year?.toString(), tile.subtitle).joinToString(" · ").ifEmpty { null }
    SidePanel(tile.title, close, tag = "card-menu", subtitle = subtitle, focusKey = page) { first ->
        when (page) {
            MenuPage.Actions -> {
                val m = media
                if (m == null && error != null) {
                    PanelNote(error!!, color = Danger)
                    PanelRow("Retry loading actions", { attempt++ }, Modifier.requester(first), icon = Icons.Restart)
                    return@SidePanel
                }
                val ready = m != null
                val saved = m?.saved == true
                PanelRow(if (saved) "Remove from My List" else "Add to My List", {
                    act { source.setSaved(tile.id, !saved); media = m!!.copy(saved = !saved); onChange(CardChange.Saved(tile.id, !saved)) }
                }, Modifier.requester(first), icon = if (saved) Icons.Check else Icons.Bookmark, checked = saved, checkable = true)
                val up = m?.vote == "up"
                val down = m?.vote == "down"
                PanelRow(if (up) "Remove thumbs up" else "Thumbs up", {
                    act { val v = if (up) null else "up"; source.rate(tile.id, v); media = m!!.copy(vote = v); onChange(CardChange.Rated(tile.id, v)) }
                }, icon = Icons.ThumbUp, checked = up, checkable = true)
                PanelRow(if (down) "Remove thumbs down" else "Thumbs down", {
                    act { val v = if (down) null else "down"; source.rate(tile.id, v); media = m!!.copy(vote = v); onChange(CardChange.Rated(tile.id, v)) }
                }, icon = Icons.ThumbDown, checked = down, checkable = true)
                extra.forEach { item -> PanelRow(item.label, { item.onClick(tile); close() }, icon = item.icon, danger = item.danger) }
                if (ready && canRemoveFromLibrary(tile, access)) {
                    PanelRow("Remove from library", { page = MenuPage.ConfirmRemove }, icon = Icons.Trash, danger = true)
                }
                when {
                    !ready -> PanelNote("Loading…")
                    error != null -> PanelNote(error!!, color = Danger)
                    busy -> PanelNote("Saving…")
                }
            }
            MenuPage.ConfirmRemove -> {
                PanelNote("Remove from the household library? It leaves every profile's library until it is restored.", color = Look.Muted)
                PanelRow("Cancel", { page = MenuPage.Actions }, Modifier.requester(first), icon = Icons.Close)
                PanelRow("Remove", {
                    act { source.removeFromLibrary(tile.id); onChange(CardChange.Removed(tile.id)); page = MenuPage.Removed }
                }, icon = Icons.Trash, danger = true)
                error?.let { PanelNote(it, color = Danger) }
            }
            MenuPage.Removed -> {
                PanelNote("Removed from the household library.", color = Look.Muted)
                PanelRow("Done", close, Modifier.requester(first), icon = Icons.Check)
                PanelRow("Undo", {
                    act { source.restoreToLibrary(tile.id); onChange(CardChange.Restored(tile.id)); page = MenuPage.Actions }
                }, icon = Icons.Undo)
                error?.let { PanelNote(it, color = Danger) }
            }
        }
    }
}

/** A full-size layer for screens that have no Box of their own to put [CardMenu] in. */
@Composable
fun CardMenuLayer(state: CardMenuState, source: BrowseSource, access: BrowseAccess, modifier: Modifier = Modifier, onChange: (CardChange) -> Unit = {}, onClosed: () -> Unit = {}) {
    Box(modifier) { CardMenu(state, source, access, onChange = onChange, onClosed = onClosed) }
}

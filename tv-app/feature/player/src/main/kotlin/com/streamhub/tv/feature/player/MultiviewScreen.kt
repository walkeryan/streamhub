package com.streamhub.tv.feature.player

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.draw.shadow
import com.streamhub.tv.core.ui.components.GlassRow
import com.streamhub.tv.core.ui.components.LocalPillRows
import com.streamhub.tv.core.ui.theme.glass
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.streamhub.tv.core.player.VideoSurface
import com.streamhub.tv.core.ui.components.GlassIcons
import com.streamhub.tv.core.ui.components.GroupLabel
import com.streamhub.tv.core.ui.theme.LocalThemeTokens
import kotlinx.coroutines.delay

/** What the viewer can do on the split screen. */
class MultiviewActions(
    /** An arrow: Left and Right move the sound, Up and Down change the layout; in "Move and resize" they move or size the picture. */
    val onArrow: (dx: Int, dy: Int) -> Unit,
    /** OK: the options, or the next step of "Move and resize". */
    val onOk: () -> Unit,
    val onStartArrange: () -> Unit,
    val onEndArrange: () -> Unit,
    val onCloseMenu: () -> Unit,
    /** Something else for this pane: the app's own browse and search open, and what is played there takes its place. */
    val onChange: (Int) -> Unit,
    val onSwapSides: () -> Unit,
    val onLayout: (MultiviewLayout) -> Unit,
    /** A film or an episode that has the sound: play or pause, and a step back or on. */
    val onPlayPause: () -> Unit,
    val onSeek: (Long) -> Unit,
    val onRetry: () -> Unit,
    /** Leave the split screen and watch this one on its own. */
    val onWatchOnly: (PaneTitle) -> Unit,
    val onExit: () -> Unit,
)

/**
 * Two pictures at once, for two games, or a game beside a film.
 *
 *  Left / Right = the sound goes to the picture on that side, at once (it has the coloured frame and the speaker);
 *                 in picture-in-picture the two pictures change places and the sound goes with the large one
 *  Up / Down    = the layout: side by side, 70 / 30 (the one with sound larger), top and bottom, corner to
 *                 corner, picture in picture, and "My layout" once the viewer has made one
 *  OK           = options, in the player's own side panel: watch only this one, change either picture (in
 *                 the app's browse and search), layout, move and resize, swap places, close both; a film
 *                 or an episode that has the sound adds pause and a step back or on
 *  Play/Pause   = pauses or plays a film or an episode that has the sound
 *  Back         = closes what is open; with nothing open, closes both
 *
 *  Move and resize (from the options): the arrows move the picture with the white frame, OK goes on to
 *  sizing it (Up or Right larger, Down or Left smaller), OK again to the other picture, OK again and it
 *  is done. Back is done at any step. What is made is kept as "My layout".
 *
 * Opened from the player's "Split screen" button: the app's browse comes back, and whatever is played
 * there next plays beside what was on ([MultiviewPick]).
 */
@Composable
fun MultiviewScreen(onExit: () -> Unit, onWatchOnly: (PaneTitle) -> Unit, onChange: (Int) -> Unit, vm: MultiviewViewModel = hiltViewModel()) {
    val s by vm.state.collectAsStateWithLifecycle()
    val left by vm.players[0].state.collectAsStateWithLifecycle()
    val right by vm.players[1].state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(vm, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> vm.background()
                Lifecycle.Event.ON_START -> vm.foreground()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(s.gone) { if (s.gone) onExit() }
    val actions = remember(vm, onExit, onWatchOnly, onChange) {
        MultiviewActions(
            onArrow = vm::arrow,
            onOk = vm::ok,
            onStartArrange = vm::startArrange,
            onEndArrange = vm::endArrange,
            onCloseMenu = vm::closeMenu,
            onChange = onChange,
            onSwapSides = vm::swapSides,
            onLayout = vm::setLayout,
            onPlayPause = vm::playPause,
            onSeek = vm::seekBy,
            onRetry = vm::start,
            onWatchOnly = onWatchOnly,
            onExit = onExit,
        )
    }
    // Slot 1's picture lies over slot 0's in picture-in-picture, so its surface is the one on top.
    MultiviewContent(s, buffering = listOf(left.buffering, right.buffering), actions = actions, playing = listOf(left.isPlaying, right.isPlaying)) { slot, pane, modifier ->
        VideoSurface(vm.players[pane], modifier, onTop = slot == 1)
    }
}

/** The screen without its players: [picture] draws a pane's picture in one of the two slots (see [slotPanes]). */
@Composable
fun MultiviewContent(
    s: MultiviewState,
    buffering: List<Boolean>,
    actions: MultiviewActions,
    /** Whether each pane's picture is moving: what "Pause" or "Play" says for a film. */
    playing: List<Boolean> = listOf(true, true),
    picture: @Composable (slot: Int, pane: Int, modifier: Modifier) -> Unit,
) {
    val failed = s.failure != null
    val plain = !failed && !s.menu
    BackHandler {
        when {
            s.menu -> actions.onCloseMenu()
            s.arrange != null -> actions.onEndArrange()
            else -> actions.onExit()
        }
    }
    // The hint shows when the pair starts and after each press, then goes.
    var presses by remember { mutableIntStateOf(0) }
    var hint by remember { mutableStateOf(false) }
    LaunchedEffect(s.active, presses) { hint = s.active; if (s.active) { delay(HINT_MS); hint = false } }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        // Both slots stay where they are in the tree whatever the layout, so a change of layout moves
        // the pictures without starting either again.
        val panes = slotPanes(s)
        val rects = slotRects(s.layout, panes.indexOf(s.audioPane), maxWidth.value, maxHeight.value, s.custom)
        panes.forEachIndexed { slot, pane ->
            val r = rects[slot]
            Pane(
                s.selected.getOrNull(pane), heard = s.audioPane == pane, buffering = s.active && buffering.getOrElse(pane) { false },
                small = s.layout == MultiviewLayout.Pip && slot == 1,
                // Slot 1 lies over slot 0 wherever they overlap: a thin edge keeps the two apart.
                over = slot == 1 && s.layout in OVERLAPPING,
                arranging = s.arrange?.slot == slot,
                // The picture that fills the screen needs no frame to say it is the one heard.
                framed = !(s.layout == MultiviewLayout.Pip && slot == 0),
                modifier = Modifier.offset(r.x.dp, r.y.dp).size(r.width.dp, r.height.dp),
            ) { picture(slot, pane, it) }
        }
        // The names, beside their pictures (see labelSpot), drawn after both so neither picture covers one.
        panes.forEachIndexed { slot, pane ->
            val title = s.selected.getOrNull(pane)?.takeIf { it.name.isNotBlank() } ?: return@forEachIndexed
            val spot = labelSpot(rects[slot], rects[1 - slot], maxWidth.value, maxHeight.value)
            Box(Modifier.offset(spot.x.dp, spot.y.dp).size(spot.width.dp, spot.height.dp), contentAlignment = if (spot.atEnd) Alignment.CenterEnd else Alignment.CenterStart) {
                PaneLabel(title.name, heard = s.audioPane == pane)
            }
        }
        if (plain) {
            KeyCatcher(
                enabled = s.active,
                onArrow = { dx, dy -> presses++; actions.onArrow(dx, dy) },
                onOk = actions.onOk,
                onPlayPause = actions.onPlayPause,
            )
            if (s.busy) Notice("Starting both…", Modifier.align(Alignment.Center))
            // What the screen did by itself (a pane moved to another feed of its game), across the bottom, in view however the pictures lie.
            s.notice?.let { Notice(it, Modifier.align(Alignment.BottomCenter).padding(bottom = 64.dp)) }
            // Side by side leaves a band free under the pictures. Every other layout has a picture and its name
            // along the bottom, so there the hint goes to the top.
            val hintPlace = if (s.layout == MultiviewLayout.Equal || s.layout == MultiviewLayout.Large) Modifier.align(Alignment.BottomCenter).padding(bottom = 26.dp)
                else Modifier.align(Alignment.TopCenter).padding(top = 26.dp)
            s.arrange?.let { a -> Notice(arrangeHint(a, s.selected.getOrNull(panes.getOrElse(a.slot) { 0 })?.label), Modifier.align(Alignment.TopCenter).padding(top = 26.dp)) }
            AnimatedVisibility(hint && !s.busy && s.arrange == null, hintPlace, enter = fadeIn(), exit = fadeOut()) {
                Notice("◀ ▶  Switch sound      ▲ ▼  ${s.layout.label}      OK  Options")
            }
        }
        // The options leave both pictures in view (a light veil, the panel at the side); a failure has nothing to show behind it.
        if (failed || s.menu) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (failed) 0.6f else 0.3f)))
        when {
            failed -> FailedCard(s, actions, Modifier.align(Alignment.Center))
            s.menu -> OptionsPanel(s, actions, playing.getOrElse(s.audioPane) { true }, Modifier.align(Alignment.CenterEnd))
        }
    }
}

/** One picture, 16:9; the one that is heard has the frame. Its name is drawn beside it, by the screen. */
@Composable
private fun Pane(channel: PaneTitle?, heard: Boolean, buffering: Boolean, small: Boolean, over: Boolean, arranging: Boolean, framed: Boolean, modifier: Modifier, picture: @Composable (Modifier) -> Unit) {
    val t = LocalThemeTokens.current
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier.clip(shape).background(Color(0xFF0B0C0E))
            // The picture being moved has the white frame. One lying on another always has a frame, so it stands off it.
            .border(3.dp, if (arranging) Color.White else if (heard && framed) t.accent else if (small || over) Color.White.copy(alpha = 0.55f) else Color.Transparent, shape)
            .semantics { contentDescription = listOfNotNull(channel?.label, "sound on".takeIf { heard }).joinToString(", ") },
    ) {
        picture(Modifier.fillMaxSize().padding(3.dp))
        if (buffering) Text("Loading…", Modifier.align(Alignment.Center), color = Color.White.copy(alpha = 0.8f), fontSize = 14.sp)
    }
}

/** A picture's name; the one that is heard has the speaker. */
@Composable
private fun PaneLabel(name: String, heard: Boolean) {
    val t = LocalThemeTokens.current
    Row(
        Modifier.clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.62f)).padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (heard) Image(GlassIcons.Audio, null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(t.accent))
        Text(name, color = if (heard) Color.White else Color.White.copy(alpha = 0.72f), fontSize = 13.sp, fontWeight = if (heard) FontWeight.Bold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Notice(text: String, modifier: Modifier = Modifier) {
    Text(
        text, modifier.clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 16.dp, vertical = 9.dp),
        color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
    )
}

/**
 * Holds focus while nothing is open, so the remote's keys are the screen's: the arrows and OK (a held
 * arrow repeats, which is what moves a picture across the screen). OK counts only when it was pressed here: the release of a press that
 * closed a panel is not a new one.
 */
@Composable
private fun KeyCatcher(enabled: Boolean, onArrow: (Int, Int) -> Unit, onOk: () -> Unit, onPlayPause: () -> Unit) {
    val focus = remember { FocusRequester() }
    var okDown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { focus.requestFocus() } }
    Box(
        Modifier.fillMaxSize().focusRequester(focus).focusable().onKeyEvent { e ->
            val down = e.type == KeyEventType.KeyDown
            if (e.key == Key.MediaPlayPause || e.key == Key.MediaPlay || e.key == Key.MediaPause) { if (down && enabled) onPlayPause(); return@onKeyEvent true }
            when (multiviewKey(e.key)) {
                MultiviewKey.Left -> { if (down && enabled) onArrow(-1, 0); true }
                MultiviewKey.Right -> { if (down && enabled) onArrow(1, 0); true }
                MultiviewKey.Up -> { if (down && enabled) onArrow(0, -1); true }
                MultiviewKey.Down -> { if (down && enabled) onArrow(0, 1); true }
                MultiviewKey.Ok -> {
                    if (down) okDown = true else if (e.type == KeyEventType.KeyUp && okDown) { okDown = false; if (enabled) onOk() }
                    true
                }
                null -> false
            }
        },
    )
}

internal enum class MultiviewKey { Left, Right, Up, Down, Ok }

internal fun multiviewKey(key: Key): MultiviewKey? = when (key) {
    Key.DirectionLeft, Key.MediaRewind, Key.MediaPrevious -> MultiviewKey.Left
    Key.DirectionRight, Key.MediaFastForward, Key.MediaNext -> MultiviewKey.Right
    Key.DirectionUp, Key.ChannelUp -> MultiviewKey.Up
    Key.DirectionDown, Key.ChannelDown -> MultiviewKey.Down
    Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.Menu -> MultiviewKey.Ok
    else -> null
}

/** The player's side panel: near-black glass with a hairline edge, its rows white pills under focus. */
@Composable
private fun SidePanel(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    CompositionLocalProvider(LocalPillRows provides true) {
        Column(
            modifier.shadow(24.dp, shape).clip(shape).background(PanelInk).border(1.dp, Color.White.copy(alpha = 0.08f), shape)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 22.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp), content = content,
        )
    }
}

@Composable
private fun PanelTitle(title: String, facts: String?) {
    val g = glass
    Column(Modifier.padding(start = 10.dp, end = 8.dp, bottom = 10.dp)) {
        Text(title, color = g.text, fontSize = 22.sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        facts?.let { Text(it, color = g.muted, fontSize = 15.sp, lineHeight = 21.sp, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp)) }
    }
}

@Composable
private fun PanelSection(label: String) = GroupLabel(label, Modifier.padding(start = 14.dp, top = 16.dp, bottom = 6.dp))

/** OK while both play: what can be done with the picture that is heard, and with the pair. The player's settings panel, at the right. */
@Composable
internal fun OptionsPanel(s: MultiviewState, actions: MultiviewActions, heardPlaying: Boolean, modifier: Modifier = Modifier) {
    val heard = s.selected.getOrNull(s.audioPane)
    val other = s.selected.getOrNull(1 - s.audioPane)
    val first = remember { FocusRequester() }
    val row = Modifier.fillMaxWidth()
    SidePanel(modifier.fillMaxHeight().width(440.dp).padding(top = 18.dp, bottom = 18.dp, end = 18.dp)) {
        PanelTitle(heard?.label ?: "Options", "Has the sound")
        heard?.let { GlassRow("Watch only this", { actions.onWatchOnly(it) }, row.focusRequester(first), icon = GlassIcons.Picture) }
        if (heard?.live == false) {
            GlassRow(if (heardPlaying) "Pause" else "Play", actions.onPlayPause, row, icon = if (heardPlaying) GlassIcons.Pause else GlassIcons.Play)
            GlassRow("Back 10 seconds", { actions.onSeek(-10_000) }, row, icon = GlassIcons.Back)
            GlassRow("Forward 30 seconds", { actions.onSeek(30_000) }, row, icon = GlassIcons.Forward)
        }
        PanelSection("Change what is on")
        GlassRow("Change this one", { actions.onChange(s.audioPane) }, row, icon = GlassIcons.Channels, detail = heard?.name?.takeIf { it.isNotBlank() })
        GlassRow("Change the other one", { actions.onChange(1 - s.audioPane) }, row, icon = GlassIcons.Channels, detail = other?.name?.takeIf { it.isNotBlank() })
        PanelSection("Layout")
        MultiviewLayout.offered(s.custom != null).forEach { layout ->
            GlassRow(layout.label, { actions.onLayout(layout) }, row, checkable = true, checked = layout == s.layout)
        }
        GlassRow("Move and resize", actions.onStartArrange, row, icon = GlassIcons.Picture)
        if (s.layout != MultiviewLayout.Pip) GlassRow("Swap places", actions.onSwapSides, row, icon = GlassIcons.TwoChannels)
        Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 12.dp).height(1.dp).background(glass.line))
        GlassRow("Close both", actions.onExit, row, icon = GlassIcons.Close)
    }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
}

/** The pair is not playing and will not by itself. The same glass, in the middle of the screen. */
@Composable
internal fun FailedCard(s: MultiviewState, actions: MultiviewActions, modifier: Modifier = Modifier) {
    val first = remember { FocusRequester() }
    val row = Modifier.fillMaxWidth()
    SidePanel(modifier.width(520.dp)) {
        PanelTitle("These two are not playing", s.failure)
        GlassRow("Try again", actions.onRetry, row.focusRequester(first), icon = GlassIcons.Retry)
        s.selected.forEachIndexed { pane, title ->
            if (title != null) GlassRow("Watch ${title.label} only", { actions.onWatchOnly(title) }, row, icon = GlassIcons.Picture)
        }
        s.selected.forEachIndexed { pane, title ->
            if (title != null) GlassRow("Replace ${title.label}", { actions.onChange(pane) }, row, icon = GlassIcons.Channels)
        }
        GlassRow("Close", actions.onExit, row, icon = GlassIcons.Close)
    }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
}

/**
 * Shown over the app's browse while a picture is being chosen for the split screen ([MultiviewPick]):
 * what is going on, and the way out. It takes no focus: the remote is the browse screen's.
 */
@Composable
fun SplitPickBanner(pick: MultiviewPick, modifier: Modifier = Modifier) {
    val t = LocalThemeTokens.current
    val shape = RoundedCornerShape(26.dp)
    Row(
        modifier.padding(top = 18.dp).shadow(20.dp, shape).clip(shape).background(PanelInk).border(1.dp, Color.White.copy(alpha = 0.12f), shape).padding(horizontal = 20.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Image(GlassIcons.TwoChannels, null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(t.accent))
        Column {
            Text(splitPickTitle(pick), color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("Play any channel, film or episode. Back from the first screen cancels.", color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp, maxLines = 1)
        }
    }
}

internal fun splitPickTitle(pick: MultiviewPick): String =
    if (pick.keep.name.isBlank()) "Split screen: choose the other picture" else "Split screen: choose what plays beside ${pick.keep.name}"

/** What the arrows and OK do at this step of "Move and resize". */
internal fun arrangeHint(a: Arrange, name: String?): String {
    val what = name ?: "this picture"
    return when {
        !a.resize -> "Moving $what  ·  arrows move it  ·  OK to resize"
        !a.second -> "Resizing $what  ·  ▲ larger  ▼ smaller  ·  OK for the other picture"
        else -> "Resizing $what  ·  ▲ larger  ▼ smaller  ·  OK when done"
    }
}

private val PanelInk = Color(0xF20D0E12)
private val OVERLAPPING = setOf(MultiviewLayout.Diagonal, MultiviewLayout.Custom)
private const val HINT_MS = 6_000L

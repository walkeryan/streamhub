package com.streamhub.tv.feature.player

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.streamhub.tv.core.data.model.PlaybackMarker
import com.streamhub.tv.core.data.model.UpNext
import com.streamhub.tv.core.ui.components.ButtonStyle
import com.streamhub.tv.core.ui.components.GlassButton
import com.streamhub.tv.core.ui.components.GlassIcons
import com.streamhub.tv.core.ui.components.PictureGlass
import com.streamhub.tv.core.ui.components.ShButton
import com.streamhub.tv.core.ui.theme.GlassInk
import com.streamhub.tv.core.ui.theme.LocalThemeTokens
import com.streamhub.tv.core.ui.theme.Tokens

/*
 * The revamped player's look (approved mockup 3-player.png, v2.html): title block top-left, close
 * top-right, a wide timeline with intro/credits marked, elapsed and remaining, and one row of glass
 * buttons (the shared [GlassButton] of core/ui). The mockup is drawn at 1600 CSS px; the TV canvas
 * is 960 dp, and its sizes are taken at 0.75 so the 64 px margins land on the app's 48 dp safe area
 * and everything reads from the sofa.
 * Stateless: the screen hands in a [ControlsModel] and lambdas, so it renders in tests as it does here.
 */

internal object PlayerPalette {
    val Text = Color(0xFFF3F5FC)
    val Muted = Color(0xFFA7B0CF)
    val Kicker = Color(0xFFCFD5EA)
    val Times = Color(0xFFDFE3F2)
    val Ink = GlassInk
    val Card = Color(0xE012172A)
    val GlassLine = PictureGlass.Line
}

private val MarginX = Tokens.Canvas.SafeMarginX
private val MarginTop = 40.dp
private val MarginBottom = 34.dp

/**
 * Where focus lands when the controls come up: the timeline (PlayPause and Timeline both, since OK on
 * the timeline plays and pauses), or the "About this title" button when its card has just been closed.
 */
enum class ControlsFocus { PlayPause, Timeline, About }

/** One entry of the Chapters row: its name, where it starts, and the picture for its card (null: a plain card). */
data class ChapterItem(val title: String, val startMs: Long, val imageUrl: String?)

/** Everything the control overlay shows. */
data class ControlsModel(
    val kicker: String?,
    val title: String,
    val positionMs: Long,
    val bufferedMs: Long,
    val durationMs: Long,
    /** Left/Right is still moving the target: the time (and thumbnail) shows above the knob. */
    val seeking: Boolean,
    val thumbnailUrl: String?,
    val markers: List<PlaybackMarker>,
    val playing: Boolean,
    val seekable: Boolean,
    /** Previous / next episode buttons (episodes only; disabled when there is none that way). */
    val episodeButtons: Boolean,
    val hasPrevious: Boolean,
    val hasNext: Boolean,
    val audioLabel: String,
    val subtitleLabel: String,
    /** A line under the title for the cases that need saying (a room, buffered history, sleep timer). */
    val notes: List<String> = emptyList(),
    /** Under the title: "1 hour 26 minutes", or the year and length when they are known. */
    val meta: String? = null,
    /** Small outlined tags after [meta]: "HDR", "4K". */
    val badges: List<String> = emptyList(),
    /** Top right: the time now ("5:31 PM") and when the title ends at this pace ("Ends at 6:56 PM"). */
    val clock: String? = null,
    val endsAt: String? = null,
    /** The Chapters row Down opens; empty: Down does nothing and there is no chevron. */
    val chapters: List<ChapterItem> = emptyList(),
    /** A live channel: the timeline is what has been watched since tuning, and times read as "behind live". */
    val watched: Boolean = false,
)

class ControlsActions(
    val onClose: () -> Unit,
    /** Left/Right on the timeline: by this much, faster while held. */
    val onScrub: (Long) -> Unit,
    val onTogglePlay: () -> Unit,
    val onBack10: () -> Unit,
    val onForward30: () -> Unit,
    val onPrevious: () -> Unit,
    val onNext: () -> Unit,
    val onAudio: () -> Unit,
    val onSubtitles: () -> Unit,
    /**
     * "Watch together": null hides the button. Shown where the web player offers it
     * (`vm.roomStart(s) != null`); it opens the room dialog (`vm::startWatchTogether`).
     */
    val onWatchTogether: (() -> Unit)?,
    /** Picture-in-picture; null where the TV has none. */
    val onMinimise: (() -> Unit)?,
    val onSettings: () -> Unit,
    /** Back to the broadcast, for a live channel outside a room; null hides the button. */
    val onLive: (() -> Unit)? = null,
    /** The channel list, for a live channel outside a room; null hides the button. */
    val onChannels: (() -> Unit)? = null,
    /** A second channel beside this one (two games at once), for a live channel outside a room; null hides the button. */
    val onTwoChannels: (() -> Unit)? = null,
    /** "About this title": the small card over the picture; null hides the button. */
    val onAbout: (() -> Unit)? = null,
    /** A chapter card chosen: play from there. */
    val onSeekTo: (Long) -> Unit = {},
)

/** Focus targets outside the overlay that D-pad Up from the button row reaches (the skip button, the Up next card). */
class ControlsLinks(val above: FocusRequester? = null)

/** Whether the Chapters row is open in place of the timeline. Held by the screen, so Back can close it first. */
class ChaptersState { var open by mutableStateOf(false) }

/**
 * The player's controls, laid out as a quiet overlay that leaves the picture alone: title and facts
 * top left, the clock and end time top right, and at the bottom one thin timeline between elapsed
 * and remaining with a few round buttons above its right end. Focus starts on the timeline: Left and
 * Right seek, OK plays or pauses, Up reaches the buttons, Down opens the Chapters row (when the title
 * has chapters), whose cards jump there. A round button shows its name only while focused.
 *
 * [shown] changes each time the controls come up: focus is placed again then, also when they come
 * back while still fading out (the "About this title" card closed straight after it opened).
 */
@Composable
fun VodControls(
    model: ControlsModel,
    actions: ControlsActions,
    initialFocus: ControlsFocus,
    links: ControlsLinks,
    timelineFocus: FocusRequester,
    modifier: Modifier = Modifier,
    shown: Int = 0,
    chapters: ChaptersState = remember { ChaptersState() },
) {
    val buttonsFocus = remember { FocusRequester() }
    val aboutFocus = remember { FocusRequester() }
    val chapterFocus = remember { FocusRequester() }
    LaunchedEffect(shown) {
        chapters.open = false
        withFrameNanos { }
        val target = when {
            initialFocus == ControlsFocus.About && actions.onAbout != null -> aboutFocus
            else -> timelineFocus
        }
        runCatching { target.requestFocus() }
    }
    // Only an opening or closing of the row moves focus; the first showing is the effect above's.
    var chaptersWere by remember { mutableStateOf(chapters.open) }
    LaunchedEffect(chapters.open) {
        if (chapters.open == chaptersWere) return@LaunchedEffect
        chaptersWere = chapters.open
        withFrameNanos { }
        runCatching { if (chapters.open) chapterFocus.requestFocus() else timelineFocus.requestFocus() }
    }
    val hasChapters = model.chapters.isNotEmpty()
    Box(modifier.fillMaxSize().focusGroup()) {
        // Two soft scrims, top and bottom; the picture stays clear between them.
        Box(Modifier.fillMaxWidth().height(150.dp).background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.7f), Color.Transparent))))
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(if (chapters.open) 300.dp else 220.dp).background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f)))))

        Column(Modifier.padding(start = MarginX, top = MarginTop, end = 260.dp)) {
            model.kicker?.let { Text(it, color = PlayerPalette.Kicker, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            Text(model.title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (model.meta != null || model.badges.isNotEmpty()) {
                Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    model.meta?.let { Text(it, color = PlayerPalette.Times, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1) }
                    model.badges.forEach { Badge(it) }
                }
            }
            model.notes.firstOrNull()?.let { Text(it, color = PlayerPalette.Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp)) }
        }
        Column(Modifier.align(Alignment.TopEnd).padding(top = MarginTop, end = MarginX), horizontalAlignment = Alignment.End) {
            model.clock?.let { Text(it, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
            model.endsAt?.let { Text(it, color = PlayerPalette.Times, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 2.dp)) }
        }

        if (chapters.open && hasChapters) {
            ChaptersRow(
                model, chapterFocus,
                onChoose = { ms -> chapters.open = false; actions.onSeekTo(ms) },
                onUp = { chapters.open = false },
                modifier = Modifier.align(Alignment.BottomStart).padding(bottom = MarginBottom),
            )
        } else {
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(start = MarginX, end = MarginX, bottom = MarginBottom + if (hasChapters) 14.dp else 0.dp)) {
                Row(Modifier.align(Alignment.BottomStart).fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                    Image(
                        if (model.playing) GlassIcons.Pause else GlassIcons.Play, null,
                        Modifier.padding(bottom = 3.dp).size(17.dp), colorFilter = ColorFilter.tint(Color.White),
                    )
                    Text(if (model.watched) watchedTime(model) else clock(model.positionMs), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 40.dp, end = 12.dp, bottom = 3.dp))
                    Timeline(
                        model, onScrub = actions.onScrub, onToggle = actions.onTogglePlay,
                        modifier = Modifier.weight(1f).focusRequester(timelineFocus).focusProperties {
                            up = buttonsFocus
                            down = if (hasChapters) FocusRequester.Cancel else FocusRequester.Default
                        }.onPreviewKeyEvent { e ->
                            if (hasChapters && e.key == Key.DirectionDown) { if (e.type == KeyEventType.KeyDown) chapters.open = true; true } else false
                        },
                    )
                    Text(
                        if (!model.watched && model.durationMs > 0) "−" + clock(model.durationMs - model.positionMs) else "",
                        color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.End,
                        modifier = Modifier.padding(start = 24.dp, bottom = 3.dp),
                    )
                }
                // After the timeline, so it lies over it: the timeline is tall (it holds the scrub preview) and
                // takes a tap anywhere in its box, which would otherwise swallow a touch meant for a button.
                ButtonRow(
                    model, actions, buttonsFocus, aboutFocus, timelineFocus, links,
                    Modifier.align(Alignment.BottomEnd).padding(bottom = 30.dp),
                )
            }
            if (hasChapters) {
                Image(
                    GlassIcons.ChevronDown, "Down for chapters",
                    Modifier.align(Alignment.BottomCenter).padding(bottom = MarginBottom - 24.dp).size(16.dp),
                    colorFilter = ColorFilter.tint(PlayerPalette.Muted),
                )
            }
        }
    }
}

/** An outlined tag after the title's facts ("HDR", "4K"). */
@Composable
private fun Badge(text: String) {
    Text(text, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
}

/**
 * The round buttons above the timeline's right end. Up from the timeline lands on subtitles (the one
 * most reached for); Up from here reaches a skip button or the Up next card when one is showing.
 */
@Composable
private fun ButtonRow(model: ControlsModel, actions: ControlsActions, buttonsFocus: FocusRequester, aboutFocus: FocusRequester, timelineFocus: FocusRequester, links: ControlsLinks, modifier: Modifier) {
    val nav = Modifier.focusProperties {
        down = timelineFocus
        links.above?.let { up = it }
    }
    // Two round buttons, as on the reference: subtitles and settings (episodes add previous / next).
    // Split screen puts a second picture beside this one. A live channel adds Channels (the channel list) and Live, back to
    // the broadcast after scrubbing behind it.
    // Everything else (watch together, about, mini player) is a row of the settings panel.
    // While a seek is under way from the timeline the row steps aside: the scrub preview and its time
    // ride above the knob, and in the last third of the timeline that is where these buttons are.
    var held by remember { mutableStateOf(false) }
    val alpha by animateFloatAsState(if (model.seeking && !held) 0f else 1f, tween(Tokens.Focus.DURATION_MS), label = "buttons")
    Row(
        modifier.onFocusChanged { held = it.hasFocus }.graphicsLayer { this.alpha = alpha },
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        if (model.episodeButtons) {
            RoundAction(GlassIcons.Previous, "Previous episode", actions.onPrevious, nav, enabled = model.hasPrevious)
            RoundAction(GlassIcons.Next, "Next episode", actions.onNext, nav, enabled = model.hasNext)
        }
        actions.onChannels?.let { RoundAction(GlassIcons.Channels, "Channels", it, nav) }
        actions.onTwoChannels?.let { RoundAction(GlassIcons.TwoChannels, "Split screen", it, nav) }
        actions.onLive?.let { RoundAction(GlassIcons.Live, "Live", it, nav) }
        actions.onAbout?.let { RoundAction(GlassIcons.Info, "About this title", it, nav.focusRequester(aboutFocus)) }
        RoundAction(GlassIcons.Subtitles, "Subtitles · ${model.subtitleLabel}", actions.onSubtitles, nav.focusRequester(buttonsFocus))
        RoundAction(GlassIcons.Settings, "Settings", actions.onSettings, nav)
    }
}

/**
 * A round icon button that widens into a pill with its name while focused, white with dark ink.
 * Disabled ones are dimmed and skipped by the D-pad.
 */
@Composable
internal fun RoundAction(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Row(
        modifier
            .animateContentSize(tween(Tokens.Focus.DURATION_MS))
            .height(RoundSize)
            .widthIn(min = RoundSize)
            .clip(CircleShape)
            .background(if (focused) Color.White else Color(0x66505257))
            .border(1.dp, if (focused) Color.Transparent else Color.White.copy(alpha = 0.12f), CircleShape)
            .clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label }
            .padding(horizontal = if (focused) 13.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Image(icon, null, Modifier.size(17.dp), colorFilter = ColorFilter.tint(if (focused) PlayerPalette.Ink else Color.White.copy(alpha = if (enabled) 1f else 0.38f)))
        if (focused) Text(label, color = PlayerPalette.Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, modifier = Modifier.padding(start = 8.dp))
    }
}

private val RoundSize = 34.dp

/**
 * Chapters, in place of the timeline: a row of cards with the chapter's picture, name and start.
 * Focus starts on the chapter playing now; OK plays from the one focused, Up goes back to the timeline.
 */
@Composable
private fun ChaptersRow(model: ControlsModel, first: FocusRequester, onChoose: (Long) -> Unit, onUp: () -> Unit, modifier: Modifier) {
    val current = model.chapters.indexOfLast { it.startMs <= model.positionMs }.coerceAtLeast(0)
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (current - 1).coerceAtLeast(0))
    Column(modifier.fillMaxWidth()) {
        Text("Chapters", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = MarginX, bottom = 10.dp))
        LazyRow(
            state = list,
            contentPadding = PaddingValues(horizontal = MarginX),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.fillMaxWidth().focusGroup().onPreviewKeyEvent { e ->
                if (e.key == Key.DirectionUp) { if (e.type == KeyEventType.KeyDown) onUp(); true } else false
            },
        ) {
            itemsIndexed(model.chapters) { i, ch ->
                ChapterCard(ch, i == current, onClick = { onChoose(ch.startMs) }, modifier = if (i == current) Modifier.focusRequester(first) else Modifier)
            }
        }
    }
}

@Composable
private fun ChapterCard(chapter: ChapterItem, playing: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (focused) 1.04f else 1f, tween(Tokens.Focus.DURATION_MS), label = "chapter")
    Column(modifier.width(196.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .scale(scale)
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF1C2230))
                .border(if (focused) 3.dp else 0.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(8.dp))
                .clickable(interactionSource = source, indication = null, onClick = onClick)
                .semantics { contentDescription = "${chapter.title}, ${clock(chapter.startMs)}" },
        ) {
            chapter.imageUrl?.let { AsyncImage(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            if (playing && !focused) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(LocalThemeTokens.current.accent))
        }
        Text(chapter.title, color = if (focused) Color.White else PlayerPalette.Times, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        Text(clock(chapter.startMs), color = PlayerPalette.Muted, fontSize = 12.sp)
    }
}

/**
 * The thin timeline: watched in white, buffered lighter, intro and credits marked, the knob at the
 * position (larger while focused). Left/Right seek (faster while held), OK plays or pauses; while a
 * seek is under way the time, and the scrub thumbnail when the title has them, ride above the knob.
 */
@Composable
private fun Timeline(model: ControlsModel, onScrub: (Long) -> Unit, onToggle: () -> Unit, modifier: Modifier) {
    val t = LocalThemeTokens.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val duration = model.durationMs.coerceAtLeast(0)
    val fraction = if (duration > 0) (model.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val buffered = if (duration > 0) (model.bufferedMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val knob by animateDpAsState(if (focused) 13.dp else 10.dp, tween(Tokens.Focus.DURATION_MS), label = "knob")
    BoxWithConstraints(
        modifier
            .height(150.dp)
            .onPreviewKeyEvent { e ->
                val direction = when (e.key) { Key.DirectionLeft -> -1; Key.DirectionRight -> 1; else -> 0 }
                if (direction == 0) false else {
                    if (e.type == KeyEventType.KeyDown && model.seekable) onScrub(direction * PlayerKeyMap.seekStepMs(e.nativeKeyEvent.repeatCount))
                    // Consumed at either end too: nothing beside the timeline to move to.
                    true
                }
            }
            .semantics { contentDescription = if (model.watched) "Timeline, ${watchedTime(model)}" else "Timeline, ${clock(model.positionMs)} of ${clock(duration)}" }
            .clickable(interactionSource = source, indication = null, onClick = onToggle),
    ) {
        val width = maxWidth
        val trackHeight = 3.dp
        Canvas(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(24.dp)) {
            val h = trackHeight.toPx()
            val y = size.height / 2 - h / 2
            val r = CornerRadius(h / 2, h / 2)
            drawRoundRect(Color.White.copy(alpha = 0.55f), Offset(0f, y), Size(size.width, h), r)
            if (buffered > 0f) drawRoundRect(Color.White.copy(alpha = 0.7f), Offset(0f, y), Size(size.width * buffered, h), r)
            if (duration > 0) model.markers.forEach { m ->
                val from = (m.startMs.toFloat() / duration).coerceIn(0f, 1f) * size.width
                val to = (m.endMs.toFloat() / duration).coerceIn(0f, 1f) * size.width
                if (to > from) drawRoundRect(t.accent.copy(alpha = 0.7f), Offset(from, y), Size(to - from, h), r)
            }
            if (duration > 0 && model.chapters.size > 1) model.chapters.drop(1).forEach { c ->
                val x = (c.startMs.toFloat() / duration).coerceIn(0f, 1f) * size.width
                drawRect(Color.Black.copy(alpha = 0.55f), Offset(x - 1.dp.toPx(), y), Size(2.dp.toPx(), h))
            }
            drawRoundRect(t.accent, Offset(0f, y), Size(size.width * fraction, h), r)
            val k = knob.toPx()
            if (k > 0f) drawCircle(Color.White, radius = k / 2, center = Offset(size.width * fraction, size.height / 2))
        }
        if (model.seeking && duration > 0) {
            // Wide enough for its one line: "1:02:25 behind live" on a channel, a clock on a title.
            val bubble = when { model.thumbnailUrl != null -> 176.dp; model.watched -> 150.dp; else -> 72.dp }
            val x = (width * fraction - bubble / 2).coerceIn(0.dp, (width - bubble).coerceAtLeast(0.dp))
            Column(Modifier.align(Alignment.BottomStart).offset(x = x, y = (-26).dp).width(bubble), horizontalAlignment = Alignment.CenterHorizontally) {
                model.thumbnailUrl?.let { url ->
                    AsyncImage(
                        url, null, contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxWidth().aspectRatio(16f / 9f).shadow(12.dp, RoundedCornerShape(8.dp)).clip(RoundedCornerShape(8.dp))
                            .background(Color.Black).border(2.dp, Color.White, RoundedCornerShape(8.dp)),
                    )
                }
                Text(if (model.watched) watchedTime(model) else clock(model.positionMs), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

/**
 * The skip indicator: a circular arrow in the middle of the picture that turns once per press
 * (forward clockwise, back the other way) with the run's total under it, "+30s" or "−1:30".
 * It stays while a run of presses lasts and fades shortly after the seek lands.
 */
@Composable
fun SkipIndicator(totalMs: Long, presses: Int, modifier: Modifier = Modifier) {
    val forward = totalMs >= 0
    val turn by animateFloatAsState(presses * 360f * (if (forward) 1 else -1), tween(380), label = "skipTurn")
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(92.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.42f)), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(54.dp).graphicsLayer { rotationZ = turn; scaleX = if (forward) 1f else -1f }) {
                val w = 4.5.dp.toPx()
                val inset = w / 2 + 6.dp.toPx()
                val r = size.minDimension / 2 - inset
                val c = Offset(size.width / 2, size.height / 2)
                // A clockwise arc from the top round to just short of it, then its arrowhead.
                drawArc(Color.White, -60f, 300f, false, topLeft = Offset(c.x - r, c.y - r), size = Size(2 * r, 2 * r), style = Stroke(w, cap = StrokeCap.Round))
                val end = Math.toRadians(-60.0)
                val tip = Offset(c.x + r * kotlin.math.cos(end).toFloat(), c.y + r * kotlin.math.sin(end).toFloat())
                val head = 9.dp.toPx()
                val path = androidx.compose.ui.graphics.Path().apply {
                    moveTo(tip.x + head * 0.9f, tip.y - head * 0.2f)
                    lineTo(tip.x - head * 0.5f, tip.y - head * 0.75f)
                    lineTo(tip.x - head * 0.1f, tip.y + head * 0.85f)
                    close()
                }
                drawPath(path, Color.White)
            }
        }
        Text(
            skipAmount(totalMs), color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 8.dp).shadow(0.dp),
        )
    }
}

/** "+10s", "−45s", "+1:30", "+1:02:00": seconds under a minute, else a clock. */
internal fun skipAmount(totalMs: Long): String {
    val sign = if (totalMs < 0) "−" else "+"
    val s = kotlin.math.abs(totalMs) / 1000
    return sign + if (s < 60) "${s}s" else clock(s * 1000)
}

/** "Skip intro" / "Skip credits": white, accent-ringed, bottom-right. OK activates it while the controls are hidden. */
@Composable
fun SkipButton(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val t = LocalThemeTokens.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val scale by animateFloatAsState(if (focused) 1.06f else 1f, tween(Tokens.Focus.DURATION_MS), label = "skipScale")
    // A pill: translucent dark at rest, white with dark ink once focused (as the round buttons).
    Row(
        modifier
            .scale(scale)
            .height(40.dp)
            .clip(CircleShape)
            .background(if (focused) Color.White else Color(0xCC1E1F23))
            .border(1.dp, if (focused) Color.Transparent else Color.White.copy(alpha = 0.18f), CircleShape)
            .clickable(interactionSource = source, indication = null, onClick = onClick)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val ink = if (focused) PlayerPalette.Ink else Color.White
        Text(label, color = ink, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Image(GlassIcons.SkipForward, null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(ink))
    }
}

/** What the Up next card shows. */
data class UpNextCardModel(
    val next: UpNext,
    /** Whole seconds left, and the share of the countdown run (the ring); null without a countdown (autoplay off). */
    val secondsLeft: Int?,
    val progress: Float,
)

/**
 * The Up next card: the next episode's still with the countdown ring, "Up next · S2 · E2", its
 * title and what happens next. With autoplay off there is no ring; a "Play next" pill says OK plays it.
 */
@Composable
fun UpNextCard(model: UpNextCardModel, onPlay: () -> Unit, modifier: Modifier = Modifier) {
    val t = LocalThemeTokens.current
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val ring by animateFloatAsState(model.progress, tween(260, easing = LinearEasing), label = "ring")
    Row(
        modifier
            .width(330.dp)
            .shadow(18.dp, RoundedCornerShape(12.dp))
            .clip(RoundedCornerShape(12.dp))
            .background(PlayerPalette.Card)
            .border(if (focused) 3.dp else 1.dp, if (focused) t.accent else PlayerPalette.GlassLine, RoundedCornerShape(12.dp))
            .clickable(interactionSource = source, indication = null, onClick = onPlay)
            .padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(132.dp).aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Color(0xFF1C2433)), contentAlignment = Alignment.Center) {
            model.next.image?.let { AsyncImage(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            if (model.secondsLeft != null) {
                Box(Modifier.size(42.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.fillMaxSize().padding(1.5.dp)) {
                        val w = 2.5.dp.toPx()
                        drawArc(Color.White.copy(alpha = 0.25f), 0f, 360f, false, style = Stroke(w))
                        drawArc(t.accent, -90f, 360f * (1f - ring), false, style = Stroke(w, cap = StrokeCap.Round))
                    }
                    Text(model.secondsLeft.toString(), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold)
                }
            }
        }
        Column(Modifier.weight(1f)) {
            Text(listOf("Up next", model.next.subtitle).filter { it.isNotBlank() }.joinToString(" · "), color = PlayerPalette.Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(model.next.title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 1.dp, bottom = 4.dp))
            if (model.secondsLeft != null) {
                Text("Plays in ${model.secondsLeft} s · press Back to keep watching", color = PlayerPalette.Muted, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 2)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        Modifier.clip(RoundedCornerShape(7.dp)).background(Color.White).padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Image(GlassIcons.Play, null, Modifier.size(11.dp), colorFilter = ColorFilter.tint(PlayerPalette.Ink))
                        Text("Play next", color = PlayerPalette.Ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    Text("Press OK", color = PlayerPalette.Muted, fontSize = 12.sp, modifier = Modifier.padding(start = 8.dp))
                }
            }
        }
    }
}

/**
 * Still watching? after three episodes started by autoplay with nobody touching the remote. The
 * picture is paused behind it; focus starts on carrying on.
 */
@Composable
fun StillWatchingPanel(next: UpNext?, onContinue: () -> Unit, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    Box(modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.72f)).focusGroup(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(470.dp).clip(RoundedCornerShape(16.dp)).background(PlayerPalette.Card).border(1.dp, PlayerPalette.GlassLine, RoundedCornerShape(16.dp)).padding(28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Still watching?", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold)
            Text(
                next?.let { "Up next: " + listOf(it.subtitle, it.title).filter { s -> s.isNotBlank() }.joinToString(" · ") } ?: "Playback is paused.",
                color = PlayerPalette.Muted, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Row(Modifier.padding(top = 14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ShButton("Continue watching", onContinue, Modifier.focusRequester(first), style = ButtonStyle.Primary)
                ShButton("Back to the show", onBack)
            }
        }
    }
}

private fun watchedTime(model: ControlsModel): String {
    val behind = model.durationMs - model.positionMs
    return if (behind < 1000) "Live" else "${clock(behind)} behind live"
}

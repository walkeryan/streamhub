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
import androidx.compose.foundation.layout.PaddingValues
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
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.player.VideoSurface
import com.streamhub.tv.core.ui.components.ButtonStyle
import com.streamhub.tv.core.ui.components.DialogText
import com.streamhub.tv.core.ui.components.DialogTitle
import com.streamhub.tv.core.ui.components.GlassIcons
import com.streamhub.tv.core.ui.components.GlassPanel
import com.streamhub.tv.core.ui.components.GroupLabel
import com.streamhub.tv.core.ui.components.ShButton
import com.streamhub.tv.core.ui.theme.LocalThemeTokens
import kotlinx.coroutines.delay

/** What the viewer can do on the two-channel screen. */
class MultiviewActions(
    /** An arrow: Left and Right move the sound, Up and Down change the layout; in "Move and resize" they move or size the picture. */
    val onArrow: (dx: Int, dy: Int) -> Unit,
    /** OK: the options, or the next step of "Move and resize". */
    val onOk: () -> Unit,
    val onStartArrange: () -> Unit,
    val onEndArrange: () -> Unit,
    val onCloseMenu: () -> Unit,
    val onPick: (Channel) -> Unit,
    val onClosePicker: () -> Unit,
    val onChangeChannel: (Int) -> Unit,
    val onSwapSides: () -> Unit,
    val onLayout: (MultiviewLayout) -> Unit,
    val onRetry: () -> Unit,
    /** Leave the two-channel screen and watch this channel on its own. */
    val onWatchOnly: (Channel) -> Unit,
    val onExit: () -> Unit,
)

/**
 * Two live channels side by side, for two games at once.
 *
 *  Left / Right = the sound goes to the picture on that side, at once (it has the coloured frame and the speaker);
 *                 in picture-in-picture the two pictures change places and the sound goes with the large one
 *  Up / Down    = the layout: side by side, 70 / 30 (the one with sound larger), top and bottom, corner to
 *                 corner, picture in picture, and "My layout" once the viewer has made one
 *  OK           = options: watch only this channel, change either channel, swap places, layout, move and resize, close both
 *  Back         = closes what is open; with nothing open, closes both channels
 *
 *  Move and resize (from the options): the arrows move the picture with the white frame, OK goes on to
 *  sizing it (Up or Right larger, Down or Left smaller), OK again to the other picture, OK again and it
 *  is done. Back is done at any step. What is made is kept as "My layout".
 *
 * Opened from a live channel's control row with that channel on the left; the list opens for the second.
 */
@Composable
fun MultiviewScreen(onExit: () -> Unit, onWatchOnly: (Channel) -> Unit, vm: MultiviewViewModel = hiltViewModel()) {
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
    val actions = remember(vm, onExit, onWatchOnly) {
        MultiviewActions(
            onArrow = vm::arrow,
            onOk = vm::ok,
            onStartArrange = vm::startArrange,
            onEndArrange = vm::endArrange,
            onCloseMenu = vm::closeMenu,
            onPick = vm::select,
            // No second channel was chosen: back to the first one, on its own.
            onClosePicker = { if (!vm.closePicker()) vm.state.value.selected.firstNotNullOfOrNull { it }?.let(onWatchOnly) ?: onExit() },
            onChangeChannel = vm::changeChannel,
            onSwapSides = vm::swapSides,
            onLayout = vm::setLayout,
            onRetry = vm::start,
            onWatchOnly = onWatchOnly,
            onExit = onExit,
        )
    }
    // Slot 1's picture lies over slot 0's in picture-in-picture, so its surface is the one on top.
    MultiviewContent(s, buffering = listOf(left.buffering, right.buffering), actions = actions) { slot, pane, modifier -> VideoSurface(vm.players[pane], modifier, onTop = slot == 1) }
}

/** The screen without its players: [picture] draws a pane's picture in one of the two slots (see [slotPanes]). */
@Composable
fun MultiviewContent(
    s: MultiviewState,
    buffering: List<Boolean>,
    actions: MultiviewActions,
    picture: @Composable (slot: Int, pane: Int, modifier: Modifier) -> Unit,
) {
    val picking = s.picker != null
    val failed = s.failure != null && !picking
    val plain = !picking && !failed && !s.menu
    BackHandler {
        when {
            picking -> actions.onClosePicker()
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
        if (plain) {
            KeyCatcher(
                enabled = s.active,
                onArrow = { dx, dy -> presses++; actions.onArrow(dx, dy) },
                onOk = actions.onOk,
            )
            if (s.busy) Notice("Starting both channels…", Modifier.align(Alignment.Center))
            // What the screen did by itself (a pane moved to another feed of its game), across the bottom, in view however the pictures lie.
            s.notice?.let { Notice(it, Modifier.align(Alignment.BottomCenter).padding(bottom = 64.dp)) }
            // Side by side leaves a band free under the pictures. Every other layout has a picture and its name
            // along the bottom, so there the hint goes to the top.
            val hintPlace = if (s.layout == MultiviewLayout.Equal || s.layout == MultiviewLayout.Large) Modifier.align(Alignment.BottomCenter).padding(bottom = 26.dp)
                else Modifier.align(Alignment.TopCenter).padding(top = 26.dp)
            s.arrange?.let { a -> Notice(arrangeHint(a, s.selected.getOrNull(panes.getOrElse(a.slot) { 0 })?.name), Modifier.align(Alignment.TopCenter).padding(top = 26.dp)) }
            AnimatedVisibility(hint && !s.busy && s.arrange == null, hintPlace, enter = fadeIn(), exit = fadeOut()) {
                Notice("◀ ▶  Switch sound      ▲ ▼  ${s.layout.label}      OK  Options")
            }
        }
        if (picking || failed || s.menu) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)))
        when {
            picking -> PickPanel(s, s.picker ?: 0, actions)
            failed -> FailedCard(s, actions, Modifier.align(Alignment.Center))
            s.menu -> MenuCard(s, actions, Modifier.align(Alignment.Center))
        }
    }
}

/** One picture, 16:9, with its channel's name under a corner; the one that is heard has the frame and the speaker. */
@Composable
private fun Pane(channel: Channel?, heard: Boolean, buffering: Boolean, small: Boolean, over: Boolean, arranging: Boolean, framed: Boolean, modifier: Modifier, picture: @Composable (Modifier) -> Unit) {
    val t = LocalThemeTokens.current
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier.clip(shape).background(Color(0xFF0B0C0E))
            // The picture being moved has the white frame. One lying on another always has a frame, so it stands off it.
            .border(3.dp, if (arranging) Color.White else if (heard && framed) t.accent else if (small || over) Color.White.copy(alpha = 0.55f) else Color.Transparent, shape)
            .semantics { contentDescription = listOfNotNull(channel?.name, "sound on".takeIf { heard }).joinToString(", ") },
    ) {
        picture(Modifier.fillMaxSize().padding(3.dp))
        if (buffering) Text("Loading…", Modifier.align(Alignment.Center), color = Color.White.copy(alpha = 0.8f), fontSize = 14.sp)
        if (channel != null) {
            Row(
                Modifier.align(Alignment.BottomStart).padding(if (small) 7.dp else 10.dp).clip(RoundedCornerShape(8.dp)).background(Color.Black.copy(alpha = 0.62f)).padding(horizontal = 9.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                if (heard) Image(GlassIcons.Audio, null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(t.accent))
                Text(channel.name, color = if (heard) Color.White else Color.White.copy(alpha = 0.72f), fontSize = 13.sp, fontWeight = if (heard) FontWeight.Bold else FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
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
private fun KeyCatcher(enabled: Boolean, onArrow: (Int, Int) -> Unit, onOk: () -> Unit) {
    val focus = remember { FocusRequester() }
    var okDown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { focus.requestFocus() } }
    Box(
        Modifier.fillMaxSize().focusRequester(focus).focusable().onKeyEvent { e ->
            val down = e.type == KeyEventType.KeyDown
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

/** The channel list for one pane, down the left as in the player, with what it is for beside it. */
@Composable
private fun PickPanel(s: MultiviewState, pane: Int, actions: MultiviewActions) {
    val other = s.selected.getOrNull(1 - pane)
    Row(Modifier.fillMaxSize()) {
        MiniList(pickable(s.channels, s.selected, pane), s.selected.getOrNull(pane)?.id, actions.onPick)
        Column(Modifier.padding(start = 34.dp, top = 54.dp, end = 48.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            DialogTitle(if (s.selected.getOrNull(pane) == null) "Choose the second channel" else "Choose another channel")
            other?.let { DialogText("It plays beside ${it.name}. Left and Right move the sound from one to the other.", color = Color.White.copy(alpha = 0.78f)) }
        }
    }
}

/** OK while both play: what can be done with the channel that is heard, and with the pair. */
@Composable
internal fun MenuCard(s: MultiviewState, actions: MultiviewActions, modifier: Modifier = Modifier) {
    val heard = s.selected.getOrNull(s.audioPane)
    val other = s.selected.getOrNull(1 - s.audioPane)
    val first = remember { FocusRequester() }
    GlassPanel(modifier.width(640.dp), padding = PaddingValues(26.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
        DialogTitle(heard?.name ?: "Options", maxLines = 1)
        val row = Modifier.fillMaxWidth()
        val gap = Arrangement.spacedBy(8.dp)
        heard?.let { ShButton("Watch only this channel", { actions.onWatchOnly(it) }, row.focusRequester(first), style = ButtonStyle.Primary) }
        Row(row, horizontalArrangement = gap) {
            ShButton("Change this channel", { actions.onChangeChannel(s.audioPane) }, Modifier.weight(1f))
            ShButton("Change ${other?.name ?: "the other"}", { actions.onChangeChannel(1 - s.audioPane) }, Modifier.weight(1f))
        }
        GroupLabel("Layout", Modifier.padding(top = 6.dp))
        MultiviewLayout.offered(s.custom != null).chunked(3).forEach { line ->
            Row(row, horizontalArrangement = gap) {
                line.forEach { layout -> ShButton((if (layout == s.layout) "✓ " else "") + layout.label, { actions.onLayout(layout) }, Modifier.weight(1f)) }
            }
        }
        Row(row, horizontalArrangement = gap) {
            ShButton("Move and resize", actions.onStartArrange, Modifier.weight(1f))
            if (s.layout != MultiviewLayout.Pip) ShButton("Swap places", actions.onSwapSides, Modifier.weight(1f))
        }
        ShButton("Close both", actions.onExit, row)
    }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
}

/** The pair is not playing and will not by itself. */
@Composable
internal fun FailedCard(s: MultiviewState, actions: MultiviewActions, modifier: Modifier = Modifier) {
    val first = remember { FocusRequester() }
    GlassPanel(modifier.width(520.dp), padding = PaddingValues(28.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DialogTitle("Two channels are not playing")
        DialogText(s.failure.orEmpty())
        val row = Modifier.fillMaxWidth()
        ShButton("Try again", actions.onRetry, row.focusRequester(first), style = ButtonStyle.Primary)
        s.selected.filterNotNull().forEach { channel -> ShButton("Watch ${channel.name} only", { actions.onWatchOnly(channel) }, row) }
        ShButton("Close", actions.onExit, row)
    }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
}

/** What the arrows and OK do at this step of "Move and resize". */
internal fun arrangeHint(a: Arrange, name: String?): String {
    val what = name ?: "this picture"
    return when {
        !a.resize -> "Moving $what  ·  arrows move it  ·  OK to resize"
        !a.second -> "Resizing $what  ·  ▲ larger  ▼ smaller  ·  OK for the other picture"
        else -> "Resizing $what  ·  ▲ larger  ▼ smaller  ·  OK when done"
    }
}

private val OVERLAPPING = setOf(MultiviewLayout.Diagonal, MultiviewLayout.Custom)
private const val HINT_MS = 6_000L

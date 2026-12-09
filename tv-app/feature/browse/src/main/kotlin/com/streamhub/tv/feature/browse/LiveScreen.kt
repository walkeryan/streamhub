package com.streamhub.tv.feature.browse

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.streamhub.tv.core.ui.focus.PivotScroll
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.Programme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt

/** Sizes of the guide, measured off the reference at 1920×1080 (960×540 dp). */
internal object GuideLook {
    val GroupsStart = 66.dp
    val GroupsWidth = 158.dp
    val GridStart = 237.dp
    val LogoWidth = 58.dp
    val HeaderTop = 252.dp
    val HeaderHeight = 22.dp
    val RowHeight = 43.dp
    val RowGap = 4.dp
    /** A half hour is this wide: about an hour and forty minutes across the screen. */
    val SlotWidth = 200.dp
    val Cell = Color(0x1AFFFFFF)
    val CellFocused = Color(0x40FFFFFF)
    val Chip = Color(0x59000000)
    val NowLine = Color(0xFFFFB020)
}

/**
 * Live TV: the Guide / What's On / Channels pills, the hero for what is focused, and the view. The
 * guide is a time grid (channels down, half hours across) with the groups beside it; it is one focus
 * stop that moves its own selection with the D-pad, so a run of presses never waits on composition,
 * and every row shares one horizontal offset. Once focus rests on what a channel has on now, a muted
 * preview of it plays in the hero ([LivePreviewController]).
 */
@Composable
fun LiveScreen(
    vm: LiveViewModel,
    memory: FocusMemory,
    actions: BrowseActions,
    previewAllowed: () -> Boolean,
    refreshKey: Int = 0,
    active: Boolean = true,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    var resumed by remember { mutableStateOf(true) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val o = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_STOP) { resumed = false; vm.preview.stop() }
            if (e == Lifecycle.Event.ON_START) resumed = true
        }
        owner.lifecycle.addObserver(o)
        onDispose { owner.lifecycle.removeObserver(o); vm.preview.stop() }
    }
    vm.previewAllowed = { active && resumed && previewAllowed() }
    if (!active) LaunchedEffect(Unit) { vm.preview.stop() }
    var lastRefresh by remember { mutableIntStateOf(refreshKey) }
    LaunchedEffect(refreshKey) { if (refreshKey != lastRefresh) { lastRefresh = refreshKey; vm.refresh() } }
    val previewState by vm.preview.state.collectAsStateWithLifecycle()
    LiveContent(
        state, memory, active,
        previewState = previewState,
        previewSurface = { m -> vm.backend.Surface(m) },
        onView = vm::show,
        onFilter = vm::choose,
        onNear = vm::near,
        onFocusCell = { ch, cell, focused ->
            val now = System.currentTimeMillis()
            vm.preview.focus(if (focused && ch != null && cell != null && cell.onAt(now)) ch.id else null)
        },
        onPlay = { ch -> vm.preview.handOff(); actions.play(ch.id, null) },
        onRecord = vm::record,
        onWeb = actions.openWeb,
    )
}

@Composable
internal fun LiveContent(
    state: LiveState,
    memory: FocusMemory,
    active: Boolean = true,
    previewState: PreviewState = PreviewState.Idle,
    previewSurface: @Composable (Modifier) -> Unit = {},
    onView: (LiveView) -> Unit = {},
    onFilter: (LiveFilter) -> Unit = {},
    onNear: (Int) -> Unit = {},
    onFocusCell: (Channel?, GuideCell?, Boolean) -> Unit = { _, _, _ -> },
    onPlay: (Channel) -> Unit = {},
    onRecord: (GuideCell) -> Unit = {},
    onWeb: (String) -> Unit = {},
    nowOverride: Long? = null,
) {
    val now by produceState(nowOverride ?: System.currentTimeMillis(), nowOverride) {
        if (nowOverride != null) return@produceState
        while (true) { delay(30_000); value = System.currentTimeMillis() }
    }
    // What the hero describes: the guide's selection, or the card or row focused in the other views.
    var heroChannel by remember { mutableStateOf<Channel?>(null) }
    var heroCell by remember { mutableStateOf<GuideCell?>(null) }
    var details by remember { mutableStateOf<Pair<Channel, GuideCell>?>(null) }
    val pills = remember { FocusRequester() }
    val gridFocus = remember { FocusRequester() }
    val groupsFocus = remember { FocusRequester() }

    Box(Modifier.fillMaxSize().testTag("live")) {
        val art = heroCell?.programme?.icon ?: heroChannel?.now?.icon
        // The preview plays where the artwork is, fading into the page the same way.
        PageArt(
            art, artWidth = 0.56f, artHeight = 0.56f,
            picture = if (previewState is PreviewState.Playing) { { Box(Modifier.fillMaxSize().testTag("preview")) { previewSurface(Modifier.fillMaxSize()) } } } else null,
        )
        Clock()
        LiveTabs(state.view, onView, Modifier.padding(start = Look.ContentStart + 6.dp, top = 15.dp).focusRequester(pills))
        LiveHero(heroChannel, heroCell, now, state.recorded[heroCell?.id], Modifier.padding(start = Look.ContentStart + 6.dp, top = 66.dp))

        when (state.view) {
            LiveView.Guide -> {
                Groups(state, memory, Modifier.padding(start = GuideLook.GroupsStart, top = GuideLook.HeaderTop + 18.dp).focusRequester(groupsFocus),
                    onPick = { onFilter(it); gridFocus.requestFocusSafely() }, onRight = { gridFocus.requestFocusSafely() })
                Guide(
                    state, now, active, Modifier.padding(start = GuideLook.GridStart, top = GuideLook.HeaderTop),
                    gridFocus,
                    onUp = { pills.requestFocusSafely() },
                    onLeft = { groupsFocus.requestFocusSafely() },
                    onSelect = { ch, cell, focused -> heroChannel = ch; heroCell = cell; onFocusCell(ch, cell, focused); },
                    onNear = onNear,
                    onOpen = { ch, cell ->
                        if (cell == null || cell.onAt(System.currentTimeMillis()) || cell.stop <= System.currentTimeMillis()) onPlay(ch)
                        else { onFocusCell(ch, cell, false); details = ch to cell }
                    },
                )
            }
            LiveView.WhatsOn -> WhatsOn(state, now, memory, active, Modifier.padding(top = 252.dp), onFocus = { heroChannel = it; heroCell = it.now?.let { p -> GuideCell(p, epochOf(p.start), epochOf(p.stop)) } }, onPlay = onPlay)
            LiveView.Channels -> ChannelList(state, now, memory, active, Modifier.padding(top = GuideLook.HeaderTop),
                onFilter = onFilter, onNear = onNear,
                onFocus = { heroChannel = it; heroCell = it.now?.let { p -> GuideCell(p, epochOf(p.start), epochOf(p.stop)) } }, onPlay = onPlay)
        }
        details?.let { (ch, cell) ->
            ProgrammeDetails(ch, cell, state.canRecord, state.recorded[cell.id] ?: cell.programme.recordingState,
                onRecord = { onRecord(cell) }, onMore = { details = null; onWeb("/live?view=guide") }, onClose = { details = null; gridFocus.requestFocusSafely() })
        }
    }
    BackHandler(enabled = active && details != null) { details = null; gridFocus.requestFocusSafely() }
    if (state.view != LiveView.Guide) LaunchedEffect(Unit) { onFocusCell(null, null, false) }
}

internal fun FocusRequester.requestFocusSafely() { runCatching { requestFocus() } }

@Composable
private fun LiveTabs(current: LiveView, onView: (LiveView) -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.22f)).padding(3.dp).testTag("livetabs").focusRestorer(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        LiveView.entries.forEach { v ->
            val source = remember { MutableInteractionSource() }
            val focused by source.collectIsFocusedAsState()
            Text(
                v.label,
                style = Look.Tab.copy(color = if (focused) Look.Ink else Color.White),
                modifier = Modifier.clip(CircleShape)
                    .background(if (focused) Color.White else Color.Transparent)
                    .border(1.2.dp, if (v == current && !focused) Color.White.copy(alpha = 0.85f) else Color.Transparent, CircleShape)
                    .clickable(source, null) { onView(v) }
                    .semantics { contentDescription = "View ${v.label}" }
                    .testTag("livetab:${v.name}")
                    .padding(horizontal = 11.dp, vertical = 4.dp),
            )
        }
    }
}

/** The hero: the programme's title, LIVE, its times and time left, the channel, two lines of synopsis. */
@Composable
private fun LiveHero(channel: Channel?, cell: GuideCell?, now: Long, recorded: String?, modifier: Modifier) {
    Column(modifier.widthIn(max = 430.dp).height(170.dp).testTag("live:hero")) {
        if (channel == null) return@Column
        val p = cell?.programme
        Text(p?.title ?: channel.name, style = Look.Hero.copy(fontSize = 26.sp, lineHeight = 30.sp), maxLines = 2, overflow = Look.Ellipsis, modifier = Modifier.testTag("hero:title"))
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            val live = cell?.onAt(now) == true
            if (live) LiveBadge(Modifier.testTag("hero:live"))
            if (cell != null) Text("${clockTime(cell.start)} – ${clockTime(cell.stop)}", style = Look.Info)
            if (live) Text(leftOf(cell!!.stop, now), style = Look.Info)
            p?.category?.let { Text(it, style = Look.Info, maxLines = 1) }
            Text("${channel.number} ${channel.name}", style = Look.Info, maxLines = 1, overflow = Look.Ellipsis)
        }
        val text = listOfNotNull(recorded?.let(::recordingLabel), p?.description ?: if (p == null) "No programme data supplied for this channel." else null).joinToString(" · ")
        Text(text, style = Look.Synopsis, maxLines = 2, overflow = Look.Ellipsis, modifier = Modifier.padding(top = 8.dp))
    }
}

internal fun leftOf(stop: Long, now: Long): String {
    val m = max(1L, (stop - now + 59_999) / 60_000)
    return if (m >= 60) "${m / 60}h ${m % 60}m left".replace(" 0m", "") else "${m}m left"
}

internal fun recordingLabel(state: String): String = when {
    state.startsWith("failed:") -> "Could not record: ${state.removePrefix("failed:")}"
    state == "recording" -> "Recording"
    state == "done" -> "Recorded"
    state == "failed" -> "Recording failed"
    state == "missed" -> "Recording missed"
    else -> "Will record"
}

/** The groups beside the guide: All, Favorites, then the provider's groups. */
@Composable
private fun Groups(state: LiveState, memory: FocusMemory, modifier: Modifier, onPick: (LiveFilter) -> Unit, onRight: () -> Unit) {
    val entries = remember(state.groups) {
        listOf("All" to LiveFilter(), "Favorites" to LiveFilter(favorites = true)) + state.groups.map { it.name to LiveFilter(group = it.groupPath) }
    }
    LazyColumn(
        modifier.width(GuideLook.GroupsWidth).fillMaxHeight().testTag("groups").focusRestorer()
            .onPreviewKeyEvent { e -> if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionRight) { onRight(); true } else false },
        contentPadding = PaddingValues(bottom = 60.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(entries, key = { it.second.key }) { (label, f) ->
            val source = remember { MutableInteractionSource() }
            val focused by source.collectIsFocusedAsState()
            val chosen = f == state.filter
            Text(
                label,
                style = Look.Menu.copy(fontSize = 13.sp, color = if (focused) Color(0xFF55585F) else Color.White, fontWeight = if (chosen) androidx.compose.ui.text.font.FontWeight.Bold else androidx.compose.ui.text.font.FontWeight.SemiBold),
                maxLines = 1, overflow = Look.Ellipsis,
                modifier = Modifier.fillMaxWidth().remembered(memory, "group:${f.key}").clip(RoundedCornerShape(4.dp))
                    .background(if (focused) Color.White else if (chosen) Color(0x1FFFFFFF) else Color.Transparent)
                    .clickable(source, null) { onPick(f) }
                    .semantics { contentDescription = label; selected = chosen }
                    .testTag("group:${f.key}")
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            )
        }
    }
}

/** The grid's selection: a row and a programme on it (null on a channel with no guide). */
private data class Sel(val row: Int, val id: String?)

@Composable
private fun Guide(
    state: LiveState,
    now: Long,
    active: Boolean,
    modifier: Modifier,
    focus: FocusRequester,
    onUp: () -> Unit,
    onLeft: () -> Unit,
    onSelect: (Channel?, GuideCell?, Boolean) -> Unit,
    onNear: (Int) -> Unit,
    onOpen: (Channel, GuideCell?) -> Unit,
) {
    val d = LocalDensity.current
    val pxPerMin = with(d) { GuideLook.SlotWidth.toPx() } / 30f
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val scroll = remember { Animatable(0f) }
    var sel by remember { mutableStateOf(Sel(0, null)) }
    var anchor by remember { mutableLongStateOf(now) }
    var focused by remember { mutableStateOf(false) }
    val channels = state.channels
    fun cellsOf(row: Int) = channels.getOrNull(row)?.let { state.cells[it.id] }.orEmpty()
    fun current(): GuideCell? = cellsOf(sel.row).firstOrNull { it.id == sel.id }
    fun xOf(t: Long) = (t - state.fromMs) / 60_000f * pxPerMin

    // A new list (another group) starts at its first channel, on what is on now.
    LaunchedEffect(state.filter, channels.firstOrNull()?.id) {
        if (sel.row >= channels.size || state.channels.isEmpty() || sel.id == null) {
            val row = sel.row.coerceIn(0, max(0, channels.size - 1))
            sel = Sel(row, cellAt(cellsOf(row), now)?.id)
        }
    }
    LaunchedEffect(sel, focused, channels.size, state.cells.size) {
        onSelect(channels.getOrNull(sel.row), current(), focused)
        onNear(sel.row)
    }

    BoxWithConstraints(modifier.fillMaxSize().testTag("guide")) {
        val viewPx = with(d) { (maxWidth - GuideLook.LogoWidth).toPx() }
        val rowPx = with(d) { (GuideLook.RowHeight + GuideLook.RowGap).toPx() }
        val visibleRows = max(1, with(d) { (maxHeight - GuideLook.HeaderHeight - 8.dp).toPx() / rowPx }.toInt())

        fun reveal(cell: GuideCell?, across: Boolean) {
            if (cell == null) return
            val left = max(0f, xOf(cell.start))
            val right = xOf(cell.stop)
            val s = scroll.targetValue
            val target = when {
                right <= s + 1 || left >= s + viewPx - 1 -> left
                across && left < s -> left
                across && left + minOf(right - left, viewPx / 3) > s + viewPx -> left
                else -> s
            }
            if (target != s) scope.launch { scroll.animateTo(target, tween(180)) }
        }
        fun revealRow(row: Int) {
            val first = listState.firstVisibleItemIndex
            val target = when {
                row < first + 1 -> max(0, row - 1)
                row > first + visibleRows - 2 -> row - visibleRows + 2
                else -> return
            }
            scope.launch { listState.animateScrollToItem(max(0, target)) }
        }
        fun move(key: Key): Boolean {
            val cells = cellsOf(sel.row)
            val i = cells.indexOfFirst { it.id == sel.id }
            when (key) {
                Key.DirectionRight -> {
                    val next = if (i < 0) cellAt(cells, state.fromMs + (scroll.value / pxPerMin * 60_000).toLong()) else cells.getOrNull(i + 1)
                    if (next != null) { sel = sel.copy(id = next.id); anchor = max(next.start, now); reveal(next, true) }
                }
                Key.DirectionLeft -> {
                    val prev = if (i > 0) cells[i - 1] else null
                    if (prev != null) { sel = sel.copy(id = prev.id); anchor = if (prev.onAt(now)) now else max(prev.start, state.fromMs); reveal(prev, true) }
                    else onLeft()
                }
                Key.DirectionDown, Key.DirectionUp -> {
                    val row = sel.row + if (key == Key.DirectionDown) 1 else -1
                    if (row < 0) { onUp(); return true }
                    if (row >= channels.size) return true
                    val cell = cellAt(cellsOf(row), max(anchor, state.fromMs))
                    sel = Sel(row, cell?.id)
                    revealRow(row)
                    reveal(cell, false)
                }
                Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> channels.getOrNull(sel.row)?.let { onOpen(it, current()) }
                else -> return false
            }
            return true
        }

        Column(
            Modifier.fillMaxSize()
                .focusRequester(focus)
                .onFocusChanged { focused = it.isFocused }
                .onPreviewKeyEvent { e -> if (e.type == KeyEventType.KeyDown) move(e.key) else e.key in GRID_KEYS }
                .focusable()
                .semantics { contentDescription = "Programme guide" }
                .testTag("guide:grid"),
        ) {
            TimeHeader(state.fromMs, state.toMs, scroll.value, pxPerMin)
            Spacer(Modifier.height(8.dp))
            LazyColumn(state = listState, userScrollEnabled = false, verticalArrangement = Arrangement.spacedBy(GuideLook.RowGap), contentPadding = PaddingValues(bottom = 40.dp), modifier = Modifier.fillMaxSize().testTag("guide:rows")) {
                itemsIndexed(channels, key = { _, c -> c.id }) { row, c ->
                    GuideRow(c, state.cells[c.id].orEmpty(), state.fromMs, now, scroll, pxPerMin, viewPx, if (row == sel.row && focused) sel.id ?: "" else null, state.recorded)
                }
            }
        }
        // The present, across the whole grid.
        val nowX = xOf(now) - scroll.value
        if (nowX in 0f..viewPx) {
            val x = with(d) { GuideLook.LogoWidth + nowX.toDp() }
            Canvas(Modifier.offset(x = x - 4.dp).size(8.dp, 7.dp)) {
                drawPath(Path().apply { moveTo(0f, 0f); lineTo(size.width, 0f); lineTo(size.width / 2, size.height); close() }, GuideLook.NowLine)
            }
            Box(Modifier.offset(x = x - 1.dp).width(2.dp).fillMaxHeight().background(GuideLook.NowLine).testTag("now-line"))
        }
        if (channels.isEmpty()) Text(
            if (state.loading) "Loading the guide…" else state.error ?: "No channels match.",
            style = Look.Body, modifier = Modifier.padding(start = GuideLook.LogoWidth, top = 40.dp).testTag("guide:empty"),
        )
    }
    // First focus: the grid, on what the first channel has on now.
    LaunchedEffect(active, channels.isNotEmpty()) {
        if (!active || channels.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        focus.requestFocusSafely()
    }
}

private val GRID_KEYS = setOf(Key.DirectionRight, Key.DirectionLeft, Key.DirectionUp, Key.DirectionDown, Key.DirectionCenter, Key.Enter, Key.NumPadEnter)

@Composable
private fun TimeHeader(from: Long, to: Long, scroll: Float, pxPerMin: Float) {
    val d = LocalDensity.current
    Row(Modifier.fillMaxWidth().height(GuideLook.HeaderHeight), verticalAlignment = Alignment.CenterVertically) {
        Text("TODAY", style = Look.Clock.copy(fontSize = 10.sp), modifier = Modifier.width(GuideLook.LogoWidth - 4.dp).clip(RoundedCornerShape(4.dp)).background(GuideLook.Chip).padding(horizontal = 8.dp, vertical = 3.dp))
        Spacer(Modifier.width(4.dp))
        Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
            var t = from
            while (t < to) {
                val x = (t - from) / 60_000f * pxPerMin
                val slot = t
                Text(
                    clockTime(slot), style = Look.Clock.copy(fontSize = 10.sp), maxLines = 1,
                    modifier = Modifier.offset { IntOffset((x - scroll).roundToInt(), 0) }
                        .width(with(d) { (30 * pxPerMin).toDp() } - 4.dp).clip(RoundedCornerShape(4.dp)).background(GuideLook.Chip)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
                t += SLOT_MS
            }
        }
    }
}

/** One channel's row: its logo, and the programmes that fall in view at the shared offset. */
@Composable
private fun GuideRow(
    channel: Channel,
    cells: List<GuideCell>,
    from: Long,
    now: Long,
    scroll: Animatable<Float, *>,
    pxPerMin: Float,
    viewPx: Float,
    selectedId: String?,
    recorded: Map<String, String>,
) {
    val d = LocalDensity.current
    Row(Modifier.fillMaxWidth().height(GuideLook.RowHeight).testTag("row:${channel.id}")) {
        Box(Modifier.width(GuideLook.LogoWidth).fillMaxHeight().padding(end = 6.dp), contentAlignment = Alignment.Center) {
            ChannelLogo(channel.name, channel.logo, Modifier.size(44.dp, 30.dp))
        }
        Box(Modifier.weight(1f).fillMaxHeight().clipToBounds()) {
            if (cells.isEmpty()) {
                val chosen = selectedId != null
                Box(Modifier.fillMaxSize().padding(end = 4.dp).clip(RoundedCornerShape(4.dp)).background(if (chosen) GuideLook.CellFocused else GuideLook.Cell)
                    .then(if (chosen) Modifier.border(2.dp, Color.White, RoundedCornerShape(4.dp)) else Modifier)
                    .semantics { selected = chosen }.testTag("cell:${channel.id}:none"), contentAlignment = Alignment.CenterStart) {
                    Text("${channel.number} ${channel.name}", style = Look.Caption.copy(fontSize = 12.sp), maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.padding(horizontal = 10.dp))
                }
                return@Box
            }
            // Only what is near the view is composed; the window moves a screen at a time.
            val page = (scroll.value / viewPx).toInt()
            val lo = (page - 1) * viewPx
            val hi = (page + 2) * viewPx
            cells.forEach { c ->
                val left = max(0f, (c.start - from) / 60_000f * pxPerMin)
                val right = (c.stop - from) / 60_000f * pxPerMin
                if (right < lo || left > hi) return@forEach
                val chosen = c.id == selectedId
                val widthPx = right - left
                Box(
                    Modifier
                        .offset { IntOffset((left - scroll.value).roundToInt(), 0) }
                        .width(with(d) { widthPx.toDp() } - 4.dp).fillMaxHeight()
                        .clip(RoundedCornerShape(4.dp))
                        .background(if (chosen) GuideLook.CellFocused else GuideLook.Cell)
                        .then(if (chosen) Modifier.border(2.dp, Color.White, RoundedCornerShape(4.dp)) else Modifier)
                        .semantics { selected = chosen; contentDescription = c.programme.title }
                        .testTag("cell:${channel.id}:${c.id}"),
                ) {
                    if (widthPx > with(d) { 40.dp.toPx() }) Column(
                        Modifier.offset { IntOffset(max(0f, minOf(scroll.value - left, widthPx - with(d) { 90.dp.toPx() })).roundToInt(), 0) }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    ) {
                        Text(c.programme.title, style = Look.Caption.copy(fontSize = 12.sp), maxLines = 1, overflow = Look.Ellipsis)
                        val rec = recorded[c.id] ?: c.programme.recordingState
                        val line = if (c.onAt(now)) leftOf(c.stop, now) else "${clockTime(c.start)} - ${clockTime(c.stop)}"
                        Text(if (rec != null) "● $line" else line, style = Look.Small.copy(color = if (rec != null) Color(0xFFFF6B6B) else Look.Muted, fontSize = 10.sp), maxLines = 1)
                    }
                }
            }
        }
    }
}

/** What's On: rows of wide cards of what is on now, how far along, how long is left. OK plays the channel. */
@Composable
private fun WhatsOn(state: LiveState, now: Long, memory: FocusMemory, active: Boolean, modifier: Modifier, onFocus: (Channel) -> Unit, onPlay: (Channel) -> Unit) {
    // The focused row comes up to where the first one starts, as the reference's rows do.
    PivotScroll(0.dp) { LazyColumn(modifier.fillMaxSize().testTag("whatson"), contentPadding = PaddingValues(bottom = 200.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (state.onNow.isEmpty()) item("empty") {
            Text(if (state.onNowLoading) "Loading what is on…" else "Nothing on right now.", style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart))
        }
        items(state.onNow, key = { it.id }) { row ->
            Column(Modifier.fillMaxWidth().testTag("onnow:${row.id}")) {
                Text(row.title, style = Look.RowTitle, modifier = Modifier.padding(start = Look.ContentStart, bottom = 8.dp))
                PivotScroll(Look.ContentStart) {
                    LazyRow(contentPadding = PaddingValues(start = Look.ContentStart, end = 48.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.focusRestorer()) {
                        items(row.channels, key = { it.id }) { c -> OnNowCard(c, now, Modifier.remembered(memory, "onnow/${row.id}/${c.id}"), onFocus, onPlay) }
                    }
                }
            }
        }
    } }
    LaunchedEffect(active, state.onNow.isNotEmpty()) {
        if (!active || state.onNow.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        if (!memory.restore()) state.onNow.first().let { r -> memory.request("onnow/${r.id}/${r.channels.first().id}") }
    }
}

@Composable
private fun OnNowCard(c: Channel, now: Long, modifier: Modifier, onFocus: (Channel) -> Unit, onPlay: (Channel) -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val p = c.now
    Column(modifier.width(OnNowW).onFocusChanged { if (it.isFocused) onFocus(c) }.clickable(source, null) { onPlay(c) }
        .semantics { contentDescription = "${c.number} ${c.name}: ${p?.title.orEmpty()}" }.testTag("card:${c.id}")) {
        Box(Modifier.size(OnNowW, OnNowH)
            .border(if (focused) 2.5.dp else 0.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(Look.CardRadius + 2.dp)).padding(if (focused) 3.dp else 0.dp)
            .clip(RoundedCornerShape(Look.CardRadius)).background(Color(0xFF22252C))) {
            if (p?.icon != null) AsyncImage(sized(p.icon, OnNowW, OnNowH), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else ChannelLogo(c.name, c.logo, Modifier.align(Alignment.Center).size(110.dp, 60.dp))
            if (p?.icon != null) ChannelLogo(c.name, c.logo, Modifier.align(Alignment.BottomStart).padding(8.dp).size(44.dp, 24.dp))
            LiveBadge(Modifier.align(Alignment.TopEnd).padding(6.dp))
            p?.let { Progress(((now - epochOf(it.start)).toDouble() / max(1L, epochOf(it.stop) - epochOf(it.start))).coerceIn(0.0, 1.0), Modifier.align(Alignment.BottomCenter)) }
        }
        // The title is the hero's; under the card, how long is left.
        Text(p?.let { "On Now · ${leftOf(epochOf(it.stop), now)}" } ?: "${c.number} ${c.name}", style = Look.Caption.copy(color = Look.Muted),
            maxLines = 1, modifier = Modifier.fillMaxWidth().padding(top = 6.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

/** What's On's wide cards, as the reference sizes them. */
private val OnNowW = 272.dp
private val OnNowH = 153.dp

/** Channels: the groups and every channel in a list, what it has on and how far along. */
@Composable
private fun ChannelList(state: LiveState, now: Long, memory: FocusMemory, active: Boolean, modifier: Modifier, onFilter: (LiveFilter) -> Unit, onNear: (Int) -> Unit, onFocus: (Channel) -> Unit, onPlay: (Channel) -> Unit) {
    Row(modifier.fillMaxSize()) {
        Groups(state, memory, Modifier.padding(start = GuideLook.GroupsStart, top = 18.dp), onPick = onFilter, onRight = {})
        LazyColumn(Modifier.padding(start = 13.dp).fillMaxSize().testTag("channels"), contentPadding = PaddingValues(top = 18.dp, bottom = 60.dp, end = 40.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            itemsIndexed(state.channels, key = { _, c -> c.id }) { i, c ->
                val source = remember { MutableInteractionSource() }
                val focused by source.collectIsFocusedAsState()
                val ink = if (focused) Look.Ink else Color.White
                Row(
                    Modifier.fillMaxWidth().height(GuideLook.RowHeight).remembered(memory, "channel/${c.id}").clip(RoundedCornerShape(4.dp))
                        .background(if (focused) Color.White else GuideLook.Cell)
                        .onFocusChanged { if (it.isFocused) { onFocus(c); onNear(i) } }
                        .clickable(source, null) { onPlay(c) }
                        .semantics { contentDescription = "${c.number} ${c.name}" }.testTag("channel:${c.id}").padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(c.number.toString(), style = Look.Caption.copy(color = ink), modifier = Modifier.width(40.dp))
                    ChannelLogo(c.name, c.logo, Modifier.size(44.dp, 28.dp), ink = ink)
                    Text(c.name, style = Look.Caption.copy(color = ink, fontSize = 12.sp), maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.padding(start = 12.dp).width(170.dp))
                    Text(c.now?.title.orEmpty(), style = Look.Small.copy(color = if (focused) Look.Ink.copy(alpha = 0.75f) else Look.Muted, fontSize = 11.sp), maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.weight(1f))
                    c.now?.let { Text(leftOf(epochOf(it.stop), now), style = Look.Small.copy(color = if (focused) Look.Ink.copy(alpha = 0.75f) else Look.Dim)) }
                }
            }
        }
    }
    LaunchedEffect(active, state.channels.isNotEmpty()) {
        if (!active || state.channels.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        if (!memory.restore()) memory.request("channel/${state.channels.first().id}")
    }
}

/** A programme still to come: what it is, and Record where the server records and this person may schedule. */
@Composable
private fun ProgrammeDetails(channel: Channel, cell: GuideCell, canRecord: Boolean, recording: String?, onRecord: () -> Unit, onMore: () -> Unit, onClose: () -> Unit) {
    val first = remember { FocusRequester() }
    Box(Modifier.fillMaxSize().background(Color(0x99000000)).testTag("programme-details"), contentAlignment = Alignment.Center) {
        Column(Modifier.width(440.dp).clip(RoundedCornerShape(14.dp)).background(Look.Panel).padding(22.dp)) {
            Text(cell.programme.title, style = Look.Heading, maxLines = 2, overflow = Look.Ellipsis)
            Text("${dayAndTime(cell.programme.start, System.currentTimeMillis())} – ${clockTime(cell.stop)} · ${channel.number} ${channel.name}", style = Look.Info, modifier = Modifier.padding(top = 6.dp))
            recording?.let { Text(recordingLabel(it), style = Look.Info.copy(color = Color(0xFFFF6B6B)), modifier = Modifier.padding(top = 6.dp).testTag("details:recording")) }
            cell.programme.description?.let { Text(it, style = Look.Body, maxLines = 5, overflow = Look.Ellipsis, modifier = Modifier.padding(top = 10.dp)) }
            Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (canRecord && recording == null) RoundButton(Icons.Record, "Record", onRecord, Modifier.focusRequester(first), alwaysLabel = true)
                if (canRecord) RoundButton(Icons.More, "Recording options", onMore, if (recording != null) Modifier.focusRequester(first) else Modifier, alwaysLabel = true)
                RoundButton(Icons.Close, "Close", onClose, if (!canRecord) Modifier.focusRequester(first) else Modifier, alwaysLabel = true)
            }
        }
    }
    LaunchedEffect(recording) { withFrameNanos { }; first.requestFocusSafely() }
}

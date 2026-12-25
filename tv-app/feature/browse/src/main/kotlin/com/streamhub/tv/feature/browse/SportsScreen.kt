package com.streamhub.tv.feature.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.streamhub.tv.core.data.model.LanguageNames
import com.streamhub.tv.core.data.model.PlaybackRequest
import com.streamhub.tv.core.data.model.SportsChannel
import com.streamhub.tv.core.data.model.SportsEvent
import com.streamhub.tv.core.data.model.SportsKinds
import com.streamhub.tv.core.data.model.SportsRecording
import com.streamhub.tv.core.data.repo.recordingStateLabel
import com.streamhub.tv.core.ui.components.ShTextField
import kotlinx.coroutines.delay

private object SportsLook {
    val TileW = 236.dp
    val TileH = 133.dp
    val ChanW = 220.dp
    val ChanH = 64.dp
}

@Composable
fun SportsScreen(
    vm: SportsViewModel,
    memory: FocusMemory,
    actions: BrowseActions,
    onTitle: (String) -> Unit,
    onGuide: () -> Unit,
    refreshKey: Int = 0,
    active: Boolean = true,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val record by vm.recorder.state.collectAsStateWithLifecycle()
    var lastRefresh by remember { mutableIntStateOf(refreshKey) }
    LaunchedEffect(refreshKey) { if (refreshKey != lastRefresh) { lastRefresh = refreshKey; vm.refresh() } }
    // As the web app's: the day's games come again every half minute while the screen is in front.
    LaunchedEffect(active) { while (active) { delay(30_000); vm.refresh() } }
    SportsContent(
        state, record, memory, active,
        onSport = vm::setSport, onLanguage = vm::setLanguage, onDate = vm::setDate, onSearch = vm::search,
        onPage = vm::page, onLibraryPage = vm::libraryPage, onPick = vm::pick, onToast = vm::say,
        onWatch = { id -> actions.play(id, null) },
        onPlayRequest = actions.playRequest,
        onSheet = { e -> e.asRecordTarget()?.let { vm.recorder.open(it, withEntries = isLive(e, System.currentTimeMillis()) && e.feeds.size == 1 && e.kind != SportsKinds.CHANNEL) } },
        recordActions = RecordActions(
            onOnce = vm.recorder::recordOnce, onCancel = vm.recorder::cancel, onSeries = vm.recorder::recordSeries,
            onTeam = vm.recorder::recordTeam, onKeyword = vm.recorder::recordKeyword, onPriority = vm.recorder::setPriority,
            onPadBefore = vm.recorder::cyclePadBefore, onPadAfter = vm.recorder::cyclePadAfter, onClose = vm.recorder::close,
        ),
        onTitle = onTitle, onGuide = onGuide,
    )
}

/** The panels Sports opens over its rows. */
enum class SportsPanel { Filters, Sport }

/**
 * Sports, as the web app's screen: the hero for the focused game, the sport (one button that opens
 * the list of sports with their counts) and the day, Live now, Also on now, a row per sport (with See
 * all), or with a sport or a search what is coming by day, then Replays (live sport lists none; they
 * have this row), Sports channels and From your library. OK plays a live game (asking which
 * channel when there are several) and opens a game to come; OK held or Menu opens any game's panel:
 * Join live, Start over, Resume, record this game or every game of a side.
 */
@Composable
internal fun SportsContent(
    state: SportsState,
    record: RecordUi,
    memory: FocusMemory,
    active: Boolean = true,
    nowOverride: Long? = null,
    onSport: (String) -> Unit = {},
    onLanguage: (String) -> Unit = {},
    onDate: (String) -> Unit = {},
    onSearch: (String) -> Unit = {},
    onPage: (Int) -> Unit = {},
    onLibraryPage: (Int) -> Unit = {},
    onPick: (SportsEvent?) -> Unit = {},
    onToast: (String) -> Unit = {},
    onWatch: (String) -> Unit = {},
    onPlayRequest: (PlaybackRequest, Long?) -> Unit = { _, _ -> },
    onSheet: (SportsEvent) -> Unit = {},
    recordActions: RecordActions = RecordActions(),
    onTitle: (String) -> Unit = {},
    onGuide: () -> Unit = {},
    startPanel: SportsPanel? = null,
    /** Tests and screenshots: the game whose panel is open (with [record]). */
    startSheet: SportsEvent? = null,
) {
    val now by produceState(nowOverride ?: System.currentTimeMillis(), nowOverride) {
        if (nowOverride != null) return@produceState
        while (true) { delay(15_000); value = System.currentTimeMillis() }
    }
    val layout = remember(state, now) { sportsLayout(state, now) }
    var focused by remember { mutableStateOf<SportsEvent?>(null) }
    var panel by remember { mutableStateOf(startPanel) }
    var sheet by remember { mutableStateOf(startSheet) }
    val filtersButton = remember { FocusRequester() }
    val restore = rememberRestore(memory)
    val drawerOpen = panel != null || state.picker != null || record.target != null
    val hero = focused ?: layout.first

    fun open(e: SportsEvent) {
        val t = System.currentTimeMillis()
        when {
            isAhead(e, t) -> { sheet = e; onSheet(e) }
            e.feeds.size == 1 -> onWatch(e.feeds[0].channelId)
            e.feeds.size > 1 -> onPick(e)
            else -> onToast("No channel carries this game.")
        }
    }
    fun menu(e: SportsEvent) { if (e.feeds.isEmpty()) onToast("No channel carries this game.") else { sheet = e; onSheet(e) } }

    Box(Modifier.fillMaxSize().testTag("sports")) {
        PageArt(hero?.matchup?.artUrl, artWidth = 0.56f, artHeight = 0.56f)
        Row(Modifier.padding(start = Look.ContentStart + 6.dp, top = 15.dp, end = 96.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Sports", style = Look.Heading.copy(fontSize = 20.sp))
            val language = when (state.saved.language) { "mine" -> null; "all" -> "All languages"; else -> LanguageNames.of(state.saved.language) }
            GlassChip("Search and language", { panel = SportsPanel.Filters }, Modifier.focusRequester(filtersButton).testTag("sports:filters"), icon = Icons.Search,
                selected = state.query.isNotBlank() || language != null)
            val summary = listOfNotNull(state.query.takeIf { it.isNotBlank() }?.let { "“$it”" }, language).joinToString(" · ")
            if (summary.isNotEmpty()) Text(summary, style = Look.Small, maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.testTag("sports:summary"))
        }
        SportsHero(hero, now, state.today, Modifier.padding(start = Look.ContentStart + 6.dp, top = 52.dp))
        LazyColumn(
            Modifier.fillMaxSize().padding(top = 172.dp).testTag("sports:list"),
            contentPadding = PaddingValues(bottom = 80.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item("controls") { Controls(state, memory, { panel = SportsPanel.Sport }, onDate) }
            when {
                state.error != null -> item("error") {
                    Column(Modifier.padding(start = Look.ContentStart), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(state.error, style = Look.Body, modifier = Modifier.testTag("sports:error"))
                        GlassChip("Retry", { onDate(state.date); onSport(state.saved.sport) }, Modifier.remembered(memory, "sports:retry"))
                    }
                }
                state.loading && state.events.isEmpty() -> item("loading") { Quiet("Loading games…") }
                else -> gameSections(state, layout, now, memory, ::open, ::menu, { focused = it }, onSport, onPage)
            }
            if (layout.replays.isNotEmpty()) item("replays") { Section("Replays", "sports:replays") { TileRow("replays", layout.replays, now, state, memory, ::open, ::menu, { focused = it }) } }
            channelSection(state, layout, now, memory, ::open, ::menu, { focused = it }, onWatch)
            librarySection(state, memory, onTitle, onLibraryPage)
        }

        when (panel) {
            SportsPanel.Filters -> SportsFilters(state, onSearch, onLanguage, onClose = { panel = null; filtersButton.requestFocusSafely() })
            SportsPanel.Sport -> SportList(state, onSport = { panel = null; onSport(it); restore() }, onClose = { panel = null; restore() })
            null -> {}
        }
        state.picker?.let { e -> FeedPicker(e, now, onWatch = { id -> onPick(null); onWatch(id) }, onClose = { onPick(null); restore() }) }
        val sheetEvent = sheet
        if (record.target != null && sheetEvent != null) RecordDrawer(
            record, recordActions.copyWith(onClose = { recordActions.onClose(); sheet = null; restore() }), state.canRecord, now,
            // The game's own start, not its feed's: a league feed's guide block begins hours before the kickoff.
            onNow = isLive(sheetEvent, now) || sheetEvent.kind == SportsKinds.CHANNEL,
            watch = { first -> SheetWatch(sheetEvent, now, state.today, record.entries, first, onWatch = {
                recordActions.onClose(); sheet = null
                if (sheetEvent.feeds.size == 1) onWatch(sheetEvent.feeds[0].channelId) else onPick(sheetEvent)
            }, onEntry = { e -> recordActions.onClose(); sheet = null; onPlayRequest(e.request, e.positionMs) }) },
        )
        Toast(state.toast)
    }
    // The game's panel closes itself once it has recorded: the tile takes focus back.
    var recordOpen by remember { mutableStateOf(false) }
    LaunchedEffect(record.target != null) {
        if (recordOpen && record.target == null) { sheet = null; restore() }
        recordOpen = record.target != null
    }
    LaunchedEffect(active, layout.first?.id, drawerOpen) {
        if (!active || drawerOpen) return@LaunchedEffect
        withFrameNanos { }
        if (!memory.restore()) {
            val first = layout.first
            val key = when {
                first == null -> "sports:sport"
                first in layout.live -> "sports/live/${first.id}"
                first in layout.alsoOn -> "sports/airing/${first.id}"
                else -> layout.rows.firstOrNull()?.let { "sports/${it.name}/${first.id}" } ?: layout.days.firstOrNull()?.let { "sports/${it.first}/${first.id}" } ?: "sports:sport"
            }
            if (!memory.request(key)) memory.request("sports:sport")
        }
    }
}

@Composable
private fun SportsHero(e: SportsEvent?, now: Long, today: String, modifier: Modifier) {
    Column(modifier.widthIn(max = 470.dp).height(112.dp).testTag("sports:hero")) {
        if (e == null) return@Column
        val on = isLive(e, now)
        Text(eventTitle(e), style = Look.Hero.copy(fontSize = 24.sp, lineHeight = 28.sp), maxLines = 2, overflow = Look.Ellipsis, modifier = Modifier.testTag("sports:hero:title"))
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            if (on && e.liveEvidence && !e.replay) LiveBadge()
            val facts = listOfNotNull(
                if (on) (if (e.replay) "Replay" else if (e.liveEvidence) "Started ${clockTime(epochOf(e.start))}" else "On now")
                else if (e.kind == SportsKinds.CHANNEL) "Game channel" else "${dayLabel(dayOf(epochOf(e.start)), today)} ${clockTime(epochOf(e.start))}",
                if (on) leftOf(epochOf(e.stop), now) else null,
                sportLabel(e.sport),
                channelLine(e.feeds),
            )
            facts.forEach { Text(it, style = Look.Info, maxLines = 1) }
        }
        Text(
            if (on || e.kind == SportsKinds.CHANNEL) (if (e.feeds.size > 1) "On ${e.feeds.size} channels: OK asks which one to watch." else "OK watches it now. Hold OK for Start over and recording.")
            else "OK shows when it starts and, where recording is on, records it.",
            style = Look.Synopsis, maxLines = 2, modifier = Modifier.padding(top = 6.dp),
        )
    }
}

/** The sport and the day, side by side: one button that reads the picked sport and opens the list of sports, then the days. */
@Composable
private fun Controls(state: SportsState, memory: FocusMemory, onSports: () -> Unit, onDate: (String) -> Unit) {
    // Up from a row of games lands on the sport, not on the last of the days.
    val sport = remember { FocusRequester() }
    Row(Modifier.padding(start = Look.ContentStart).focusRestorer(sport).focusGroup().testTag("sports:controls"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        GlassChip(state.sportSummary, onSports, Modifier.focusRequester(sport).remembered(memory, "sports:sport").testTag("sports:sport"), trailing = Icons.ChevronDown, selected = state.saved.sport.isNotBlank(),
            description = "Sport: ${state.sportSummary}")
        DayChips(state, memory, onDate)
    }
}

@Composable
private fun DayChips(state: SportsState, memory: FocusMemory, onDate: (String) -> Unit) {
    if (state.today.isEmpty()) return
    val tomorrow = moveDay(state.today, 1)
    Row(Modifier.testTag("sports:days"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        GlassChip("Today", { onDate(state.today) }, Modifier.remembered(memory, "sports:day:today"), selected = state.date == state.today)
        GlassChip("Tomorrow", { onDate(tomorrow) }, Modifier.remembered(memory, "sports:day:tomorrow"), selected = state.date == tomorrow)
        if (state.date > state.today) GlassChip("Previous day", { onDate(moveDay(state.date, -1)) }, Modifier.remembered(memory, "sports:day:prev"))
        GlassChip("Next day", { onDate(moveDay(state.date, 1)) }, Modifier.remembered(memory, "sports:day:next"), trailing = Icons.ChevronRight)
        if (state.date > tomorrow) Text(dayLabel(state.date, state.today), style = Look.Caption, modifier = Modifier.testTag("sports:date"))
    }
}

@Composable
private fun Quiet(text: String, modifier: Modifier = Modifier) =
    Text(text, style = Look.Body, modifier = modifier.padding(start = Look.ContentStart, end = 60.dp))

@Composable
private fun Section(title: String, tag: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().testTag(tag), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = Look.RowTitle, modifier = Modifier.padding(start = Look.ContentStart))
        content()
    }
}

@Composable
private fun TileRow(rowKey: String, events: List<SportsEvent>, now: Long, state: SportsState, memory: FocusMemory, onOpen: (SportsEvent) -> Unit, onMenu: (SportsEvent) -> Unit, onFocus: (SportsEvent) -> Unit, more: (@Composable () -> Unit)? = null) {
    LazyRow(Modifier.fillMaxWidth().focusRestorer(), contentPadding = PaddingValues(start = Look.ContentStart, end = 48.dp), horizontalArrangement = Arrangement.spacedBy(Look.CardGap)) {
        items(events, key = { it.id }) { e ->
            GameTile(e, now, state.today, recordingFor(state.recordings, e)?.state, { onOpen(e) }, { onMenu(e) }, { onFocus(e) }, Modifier.remembered(memory, "sports/$rowKey/${e.id}"))
        }
        if (more != null) item("more") { more() }
    }
}

private fun LazyListScope.gameSections(
    state: SportsState, layout: SportsLayout, now: Long, memory: FocusMemory,
    open: (SportsEvent) -> Unit, menu: (SportsEvent) -> Unit, focus: (SportsEvent) -> Unit,
    onSport: (String) -> Unit, onPage: (Int) -> Unit,
) {
    val today = state.date == state.today
    if (today) item("live") {
        Section("Live now", "sports:live") {
            if (layout.live.isNotEmpty()) TileRow("live", layout.live, now, state, memory, open, menu, focus)
            else Quiet("No confirmed live games right now." + (layout.next?.let { n ->
                val d = dayOf(epochOf(n.start))
                " Next: ${eventTitle(n)} ${if (d == state.today) "" else "${dayLabel(d, state.today).lowercase()} "}at ${clockTime(epochOf(n.start))}."
            } ?: ""), Modifier.testTag("sports:live:quiet"))
        }
    }
    if (layout.alsoOn.isNotEmpty()) item("airing") { Section("Also on now", "sports:also-on") { TileRow("airing", layout.alsoOn, now, state, memory, open, menu, focus) } }
    if (state.rowsView) {
        layout.rows.forEach { r ->
            item("row:${r.name}") {
                val label = sportLabel(r.name)
                Section(label, "sports:row:${r.name}") {
                    TileRow(r.name, r.games, now, state, memory, open, menu, focus, more = if (r.total > r.games.size) { {
                        SeeAllTile(label, r.total, { onSport(r.name) }, Modifier.remembered(memory, "sports/${r.name}/see-all"))
                    } } else null)
                }
            }
        }
        if (layout.rows.isEmpty() && layout.next == null) item("quiet") {
            Quiet(if (today) "Nothing more is listed for today or tomorrow." else "No games are listed for ${dayLabel(state.date, state.today)}.", Modifier.testTag("sports:upcoming:quiet"))
        }
    } else {
        if (layout.days.isEmpty()) item("quiet") {
            Quiet((if (today) "Nothing more is listed for today or tomorrow." else "No games are listed for ${dayLabel(state.date, state.today)}.") + if (state.saved.sport.isNotBlank()) " Try All sports." else "",
                Modifier.testTag("sports:upcoming:quiet"))
        }
        layout.days.forEach { (day, events) ->
            item("day:$day") { Section("Coming up · ${dayLabel(day, state.today)}", "sports:day:$day") { TileRow(day, events, now, state, memory, open, menu, focus) } }
        }
        if (state.total > SportsViewModel.PAGE) item("pages") {
            val pages = (state.total + SportsViewModel.PAGE - 1) / SportsViewModel.PAGE
            Row(Modifier.padding(start = Look.ContentStart), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.page > 0) GlassChip("Previous", { onPage(-1) }, Modifier.remembered(memory, "sports:prev"))
                Text("Page ${state.page + 1} of $pages", style = Look.Small)
                if (state.page < pages - 1) GlassChip("Next", { onPage(1) }, Modifier.remembered(memory, "sports:next"), trailing = Icons.ChevronRight)
            }
        }
    }
}

private fun LazyListScope.channelSection(
    state: SportsState, layout: SportsLayout, now: Long, memory: FocusMemory,
    open: (SportsEvent) -> Unit, menu: (SportsEvent) -> Unit, focus: (SportsEvent) -> Unit, onWatch: (String) -> Unit,
) {
    if (layout.gameChannels.isEmpty() && state.networks.isEmpty()) return
    item("channels") {
        Section("Sports channels", "sports:channels") {
            LazyRow(Modifier.fillMaxWidth().focusRestorer(), contentPadding = PaddingValues(start = Look.ContentStart, end = 48.dp), horizontalArrangement = Arrangement.spacedBy(Look.CardGap)) {
                items(layout.gameChannels, key = { "g:${it.id}" }) { e ->
                    GameTile(e, now, state.today, null, { open(e) }, { menu(e) }, { focus(e) }, Modifier.remembered(memory, "sports/channels/${e.id}"))
                }
                items(state.networks, key = { "n:${it.channelId}" }) { c -> NetworkCard(c, { onWatch(c.channelId) }, Modifier.remembered(memory, "sports/networks/${c.channelId}")) }
            }
        }
    }
}

private fun LazyListScope.librarySection(state: SportsState, memory: FocusMemory, onTitle: (String) -> Unit, onPage: (Int) -> Unit) {
    if (state.library.isEmpty()) return
    item("library") {
        Section("From your library", "sports:library") {
            LazyRow(Modifier.fillMaxWidth().focusRestorer(), contentPadding = PaddingValues(start = Look.ContentStart, end = 48.dp), horizontalArrangement = Arrangement.spacedBy(Look.CardGap)) {
                items(state.library, key = { it.titleId }) { r -> LibraryCard(r, { onTitle(r.titleId) }, Modifier.remembered(memory, "sports/library/${r.titleId}")) }
            }
            if (state.libraryTotal > SportsViewModel.LIBRARY) {
                val pages = (state.libraryTotal + SportsViewModel.LIBRARY - 1) / SportsViewModel.LIBRARY
                Row(Modifier.padding(start = Look.ContentStart), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.libraryPage > 0) GlassChip("Previous", { onPage(-1) }, Modifier.remembered(memory, "sports:library:prev"))
                    Text("Page ${state.libraryPage + 1} of $pages", style = Look.Small)
                    if (state.libraryPage < pages - 1) GlassChip("Next", { onPage(1) }, Modifier.remembered(memory, "sports:library:next"), trailing = Icons.ChevronRight)
                }
            }
        }
    }
}

/** Focus look of a sports card: a white ring, drawn outside the art. */
private fun Modifier.ring(focused: Boolean): Modifier =
    border(if (focused) 2.5.dp else 0.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(Look.CardRadius + 2.dp)).padding(if (focused) 3.dp else 0.dp)

/** A small badge on a card: LIVE in red, the rest as glass. */
@Composable
private fun Badge(text: String, live: Boolean = false) {
    Text(text, style = Look.Small.copy(color = Color.White, fontSize = 8.sp), maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(3.dp)).background(if (live) Color(0xFFE5322D) else Color(0x80000000)).padding(horizontal = 4.dp, vertical = 1.dp))
}

/** A game as a 16:9 tile: the matchup card when both sides are known, else its title over the sport's tint. */
@Composable
internal fun GameTile(e: SportsEvent, now: Long, today: String, recording: String?, onOpen: () -> Unit, onMenu: () -> Unit, onFocus: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val on = isLive(e, now)
    val quality = e.feeds.firstNotNullOfOrNull { it.quality }
    val day = if (e.kind == SportsKinds.CHANNEL) null else dayLabel(dayOf(epochOf(e.start)), today)
    val top: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit = {
        if (on) Badge(if (e.replay) "Replay" else if (e.liveEvidence) "LIVE" else "On now", live = e.liveEvidence && !e.replay) else day?.let { Badge(it) }
        quality?.let { Badge(it) }
        recordingStateLabel(recording)?.let { Badge(it) }
        Text(channelLine(e.feeds), style = Look.Small.copy(color = Color.White, fontSize = 9.sp), maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
    Box(
        modifier.size(SportsLook.TileW, SportsLook.TileH).ring(focused)
            .onFocusChanged { if (it.isFocused) onFocus() }
            .cardMenuKeys(onMenu, onOpen)
            .clickable(source, null, onClick = onOpen)
            .semantics { contentDescription = "${eventTitle(e)}, ${e.sport}, ${if (on) "on now" else "$day at ${clockTime(epochOf(e.start))}"}" }
            .testTag("sports:tile:${e.id}")
            .clip(RoundedCornerShape(Look.CardRadius)),
    ) {
        val m = e.matchup
        if (m != null) MatchupCard(e, m, Modifier.fillMaxSize(), top)
        else {
            val tint = sportTint(e.sport)
            Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(tint, tint.copy(alpha = 0.55f), Color(0xFF15171C)))))
            Column(Modifier.fillMaxSize().padding(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp), content = top)
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    Text(e.title, style = Look.Caption.copy(fontSize = 14.sp, lineHeight = 17.sp), maxLines = 3, overflow = Look.Ellipsis)
                }
                Text("${if (on) "Started ${clockTime(epochOf(e.start))}" else if (e.kind == SportsKinds.CHANNEL) "Game channel" else clockTime(epochOf(e.start))} · ${e.sport}", style = Look.Small.copy(color = Color.White.copy(alpha = 0.85f)), maxLines = 1, overflow = Look.Ellipsis)
            }
        }
    }
}

@Composable
private fun SeeAllTile(label: String, total: Int, onClick: () -> Unit, modifier: Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Box(
        modifier.size(SportsLook.TileW * 0.6f, SportsLook.TileH).ring(focused).clip(RoundedCornerShape(Look.CardRadius)).background(Color(0x2EFFFFFF))
            .clickable(source, null, onClick = onClick).semantics { contentDescription = "See all $label" }.testTag("sports:see-all"),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("See all", style = Look.Caption)
            Text("$total ${label.lowercase()} listings", style = Look.Small, maxLines = 2)
        }
    }
}

/** An always-on sports network: its logo, name and what it shows now. */
@Composable
private fun NetworkCard(c: SportsChannel, onClick: () -> Unit, modifier: Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Row(
        modifier.size(SportsLook.ChanW, SportsLook.ChanH).ring(focused).clip(RoundedCornerShape(Look.CardRadius)).background(if (focused) Color.White else Color(0x24FFFFFF))
            .clickable(source, null, onClick = onClick).semantics { contentDescription = "Watch ${c.channelName}${c.now?.let { ", now ${it.title}" } ?: ""}" }
            .testTag("sports:network:${c.channelId}").padding(8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(4.dp)).background(Color(0x33000000)), contentAlignment = Alignment.Center) {
            if (c.logo != null) AsyncImage(sized(c.logo, 40.dp, 40.dp), null, Modifier.fillMaxSize())
            else Text(c.channelNumber.takeIf { it > 0 }?.toString() ?: "", style = Look.Small)
        }
        val ink = if (focused) Look.Ink else Color.White
        Column(Modifier.weight(1f)) {
            Text(c.channelName, style = Look.Caption.copy(color = ink), maxLines = 1, overflow = Look.Ellipsis)
            Text(c.now?.title ?: listOfNotNull(c.quality, c.group.ifBlank { null }).joinToString(" · ").ifBlank { "Sports channel" },
                style = Look.Small.copy(color = if (focused) Look.Ink.copy(alpha = 0.7f) else Look.Dim), maxLines = 1, overflow = Look.Ellipsis)
        }
    }
}

/** A sports video of the library: it opens on its title page. Only one that names its own source can be opened. */
@Composable
private fun LibraryCard(r: SportsRecording, onClick: () -> Unit, modifier: Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val exact = r.sourceId.isNotBlank() && r.titleId.startsWith("lib:${r.sourceId}:") && r.titleId.length > r.sourceId.length + 5
    Column(
        modifier.size(SportsLook.ChanW, SportsLook.ChanH).ring(focused).clip(RoundedCornerShape(Look.CardRadius)).background(if (focused) Color.White else Color(0x24FFFFFF))
            .clickable(source, null, enabled = exact, onClick = onClick).semantics { contentDescription = if (exact) "Open ${r.title}" else "${r.title}, not playable" }
            .testTag("sports:recording:${r.titleId}").padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        val ink = if (focused) Look.Ink else Color.White
        Text(r.title, style = Look.Caption.copy(color = ink), maxLines = 1, overflow = Look.Ellipsis)
        Text(listOfNotNull(r.sport, r.sourceName, r.originallyAvailableAt?.let { "Released $it" }).joinToString(" · "), style = Look.Small.copy(color = if (focused) Look.Ink.copy(alpha = 0.7f) else Look.Dim), maxLines = 1, overflow = Look.Ellipsis)
        Text(if (exact) "Library" else "Not playable", style = Look.Small.copy(color = if (exact) Look.Accent else Danger, fontSize = 9.sp))
    }
}

/** Search and language, as the web app's sheet: saved to the profile (the language) or kept for the visit (the search). */
@Composable
private fun SportsFilters(state: SportsState, onSearch: (String) -> Unit, onLanguage: (String) -> Unit, onClose: () -> Unit) {
    val first = remember { FocusRequester() }
    var text by remember { mutableStateOf(state.query) }
    SideDrawer("Search and language", onClose, first, tag = "sports:filter-panel", leftCloses = false) {
        ShTextField(text, { text = it.take(200); onSearch(text) }, "Search games, teams or channels", Modifier.fillMaxWidth().padding(horizontal = 6.dp).focusRequester(first).testTag("sports:search"),
            placeholder = "Team, game or channel", imeAction = ImeAction.Search, onImeAction = onClose)
        if (text.isNotEmpty()) DrawerAction("Clear search", { text = ""; onSearch("") }, Modifier.testTag("sports:search:clear"))
        DrawerSection("Language")
        if (state.mine.isNotEmpty()) DrawerChoice("My languages", state.saved.language == "mine", { onLanguage("mine") }, Modifier.testTag("sports:lang:mine"),
            detail = state.mine.joinToString(", ") { LanguageNames.of(it) }.take(28))
        DrawerChoice("All languages", state.saved.language == "all", { onLanguage("all") }, Modifier.testTag("sports:lang:all"))
        val codes = (listOf("eng") + state.languages.map { it.code }).distinct()
        codes.forEach { code -> DrawerChoice(LanguageNames.of(code), state.saved.language == code, { onLanguage(code) }, Modifier.testTag("sports:lang:$code")) }
        DrawerDivider()
        DrawerAction("Done", onClose, Modifier.testTag("sports:filters:done"))
    }
}

/** The list the sport button opens: every sport with its count, All sports first, a tick on the picked one (which takes focus). */
@Composable
private fun SportList(state: SportsState, onSport: (String) -> Unit, onClose: () -> Unit) {
    val first = remember { FocusRequester() }
    val picked = state.saved.sport
    val choices = state.sportChoices
    // A saved sport the list does not have yet (it is still loading): focus starts on All sports.
    val focusOn = picked.takeIf { p -> choices.any { it.name == p } }.orEmpty()
    SideDrawer("Sport", onClose, first, tag = "sports:sport-list") {
        DrawerChoice("All sports", picked.isBlank(), { onSport("") }, (if (focusOn.isEmpty()) Modifier.focusRequester(first) else Modifier).testTag("sports:sport:all"),
            detail = state.sportTotal.takeUnless { state.loading && state.sports.isEmpty() }?.toString())
        choices.forEach { f ->
            DrawerChoice(sportLabel(f.name), picked == f.name, { onSport(f.name) }, (if (focusOn == f.name) Modifier.focusRequester(first) else Modifier).testTag("sports:sport:${f.name}"), detail = f.count.toString())
        }
    }
}

/** A live game on several channels: which one to watch (the feed picker). */
@Composable
private fun FeedPicker(e: SportsEvent, now: Long, onWatch: (String) -> Unit, onClose: () -> Unit) {
    val first = remember { FocusRequester() }
    val sub = (if (e.kind == SportsKinds.CHANNEL) e.sport else "${e.sport} · Started ${clockTime(epochOf(e.start))}") + " · Choose a channel"
    SideDrawer(eventTitle(e), onClose, first, tag = "sports:picker", subtitle = sub) {
        e.feeds.forEachIndexed { i, f ->
            DrawerAction(f.channelName, { onWatch(f.channelId) }, (if (i == 0) Modifier.focusRequester(first) else Modifier).testTag("sports:feed:${f.channelId}"),
                detail = listOfNotNull(f.channelNumber?.let { "Ch $it" }, f.language?.let { LanguageNames.of(it) }, f.quality).joinToString(" · ").ifBlank { null })
        }
        DrawerDivider()
        DrawerAction("Close", onClose, Modifier.testTag("sports:feeds:close"))
    }
    // A game that ends while its channels are being chosen is no longer offered.
    if (e.kind != SportsKinds.CHANNEL && !isLive(e, now)) LaunchedEffect(Unit) { onClose() }
}

/** The top of a game's panel: its matchup card, when it is on, and (for a game on now) Join live, Start over, Resume. */
@Composable
private fun ColumnScope.SheetWatch(e: SportsEvent, now: Long, today: String, entries: List<EntryChoice>, first: FocusRequester?, onWatch: () -> Unit, onEntry: (EntryChoice) -> Unit) {
    val started = isLive(e, now) || e.kind == SportsKinds.CHANNEL
    e.matchup?.let { m ->
        Box(Modifier.padding(horizontal = 6.dp, vertical = 4.dp).fillMaxWidth().height(150.dp).clip(RoundedCornerShape(Look.CardRadius)).testTag("sports:sheet:card")) {
            MatchupCard(e, m, Modifier.fillMaxSize()) {
                Badge(if (started) (if (e.replay) "Replay" else if (e.liveEvidence) "LIVE" else "On now") else dayLabel(dayOf(epochOf(e.start)), today), live = started && e.liveEvidence && !e.replay)
                Text(channelLine(e.feeds), style = Look.Small.copy(color = Color.White, fontSize = 9.sp), maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
            }
        }
    }
    if (started) {
        DrawerAction(if (e.liveEvidence && !e.replay) "Join live" else if (e.replay) "Watch replay" else "Watch channel", onWatch,
            (if (first != null) Modifier.focusRequester(first) else Modifier).testTag("sports:sheet:watch"))
        entries.forEach { c -> DrawerAction(c.label, { onEntry(c) }, Modifier.testTag(if (c.start) "sports:sheet:start-over" else "sports:sheet:resume")) }
    }
}

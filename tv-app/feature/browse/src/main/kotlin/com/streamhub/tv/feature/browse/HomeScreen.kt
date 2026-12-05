package com.streamhub.tv.feature.browse

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.ui.components.GlassIcons
import com.streamhub.tv.core.ui.components.ShTextField
import com.streamhub.tv.core.ui.focus.PivotScroll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What Home asks of the shell and the navigator. */
class HomeCallbacks(
    val onTab: (HomeTab) -> Unit,
    /** A card's OK: a title page, or a channel plays. */
    val onOpen: (Tile) -> Unit,
    /** The hero's Play. */
    val onPlay: (Tile) -> Unit,
    /** A web route the hub handed out ("See all", Add a source): a native screen when there is one. */
    val onRoute: (String) -> Unit,
    val onJoinRoom: (String) -> Unit,
    val canRequest: Boolean = false,
)

/** Which side panel Home shows. */
private sealed interface HomeSheet {
    data class Continue(val tile: Tile) : HomeSheet
    data class Actions(val tile: Tile) : HomeSheet
    data object Group : HomeSheet
}

/**
 * Home: the section pills, the hero for the focused title over its artwork and colour with its
 * Play / Details buttons, the banners (public rooms, notices, Undo), and the hub's rows below
 * (Continue Watching first, as arranged on the web). With focus on the hero's buttons the hero shows
 * the featured titles, turning every 8 s unless paused. Rows scroll a row at a time; the focused card
 * keeps the row's start.
 */
@Composable
fun HomeScreen(
    vm: HomeViewModel,
    extras: HomeExtrasViewModel,
    memory: FocusMemory,
    tab: HomeTab,
    callbacks: HomeCallbacks,
    refreshKey: Int = 0,
    active: Boolean = true,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val more by extras.state.collectAsStateWithLifecycle()
    LaunchedEffect(tab) { if (state.tab != tab) vm.select(tab) }
    var lastRefresh by remember { mutableIntStateOf(refreshKey) }
    LaunchedEffect(refreshKey) { if (refreshKey != lastRefresh) { lastRefresh = refreshKey; vm.refresh(); extras.forgetRemoved(); extras.load() } }
    // Rooms and notices as the web asks for them (every 20 s and every minute).
    LaunchedEffect(active) { while (active) { delay(20_000); extras.poll() } }
    // A group's picks and who joined, every 5 s while For You shows it.
    LaunchedEffect(tab, more.together?.code) { while (tab == HomeTab.ForYou && more.together != null) { delay(5_000); extras.pollTogether() } }
    HomeContent(
        state, more, vm, extras, memory,
        HomeCallbacks({ callbacks.onTab(it); vm.select(it) }, callbacks.onOpen, callbacks.onPlay, callbacks.onRoute, callbacks.onJoinRoom, callbacks.canRequest),
        active = active,
    )
}

@Composable
internal fun HomeContent(
    state: HomeState,
    more: HomeExtrasState,
    vm: HomeViewModel?,
    extras: HomeExtrasViewModel?,
    memory: FocusMemory,
    callbacks: HomeCallbacks,
    active: Boolean = true,
    heroOverride: HeroState? = null,
) {
    val heroState = heroOverride ?: vm?.hero?.collectAsStateWithLifecycle()?.value ?: HeroState()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var focusedRow by remember { mutableIntStateOf(0) }
    var focusedTile by remember { mutableStateOf<Pair<String, Tile>?>(null) }
    var sheet by remember { mutableStateOf<HomeSheet?>(null) }
    // The hero shows the featured titles while its buttons have focus (and after, until a card takes it).
    var carousel by remember { mutableStateOf(false) }
    var heroFocused by remember { mutableStateOf(false) }
    var featuredIndex by remember { mutableIntStateOf(0) }
    val featured = if (state.tab == HomeTab.Home) state.featured else emptyList()
    fun showFeatured(i: Int) {
        if (featured.isEmpty()) return
        featuredIndex = Math.floorMod(i, featured.size)
        vm?.focus(featured[featuredIndex], settleMs = 0)
    }
    val together = more.together.takeIf { state.tab == HomeTab.ForYou }
    val removedId = more.removed?.id
    val rows = when {
        together != null -> together.picks?.tiles?.takeIf { it.isNotEmpty() }?.let { listOf(RowModel("together", "Group picks", CardLayout.Poster, it)) }.orEmpty()
        removedId != null -> state.rows.map { r -> if (r.id == CONTINUE) r.copy(tiles = r.tiles.filter { it.id != removedId }) else r }.filter { it.tiles.isNotEmpty() }
        else -> state.rows
    }
    val firstCard = rows.firstOrNull()?.let { r -> r.tiles.firstOrNull()?.let { "${r.id}/${it.id}" } }
    val heroTile = heroState.tile?.takeIf { rows.isNotEmpty() || carousel }
    val onHome = state.tab == HomeTab.Home
    val notices = if (onHome) more.notices else emptyList()
    val rooms = if (onHome) more.rooms else emptyList()
    val refreshRows: () -> Unit = { vm?.refresh() }

    Box(Modifier.fillMaxSize().testTag("home")) {
        PageArt(heroTile?.let { it.backdrop ?: it.poster })
        Clock()
        Column(Modifier.fillMaxSize()) {
            Tabs(state.tab, callbacks.onTab, Modifier.padding(start = Look.ContentStart, top = 16.dp))
            HeroText(heroTile, heroState.detail, Modifier.padding(top = 12.dp).height(172.dp))
            HeroActions(
                tile = heroTile,
                tab = state.tab,
                featured = featured.size,
                index = featuredIndex.takeIf { carousel },
                paused = more.paused,
                pausedReady = more.pausedReady,
                inGroup = together != null,
                memory = memory,
                busy = more.busy,
                onPlay = { t -> if (playable(t)) callbacks.onPlay(t) else callbacks.onOpen(t) },
                onDetails = callbacks.onOpen,
                onTogglePause = { extras?.togglePaused() },
                onGroup = { if (together != null) extras?.leaveGroup() else sheet = HomeSheet.Group },
                modifier = Modifier.padding(start = Look.ContentStart + 6.dp, top = 6.dp).onFocusChanged {
                    heroFocused = it.hasFocus
                    if (it.hasFocus && featured.isNotEmpty() && !carousel) { carousel = true; showFeatured(featuredIndex) }
                },
            )
            val showEmpty = rows.isEmpty() && !state.loading && state.error == null && together == null
            when {
                rows.isEmpty() && state.error != null && together == null -> Text(state.error, style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart, top = 12.dp))
                else -> PivotScroll(28.dp) {
                    LazyColumn(state = listState, contentPadding = PaddingValues(top = 10.dp, bottom = 120.dp), verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth().weight(1f).testTag("rows")) {
                        rooms.forEach { room ->
                            item("room:${room.code}") {
                                val who = room.members.size
                                Banner(
                                    "${room.hostName} is watching ${roomTitle(room)}", if (who > 0) "$who in the room" else null, Icons.People, "Join", Icons.Play,
                                    onOpen = { callbacks.onJoinRoom(room.code) }, onAction = { callbacks.onJoinRoom(room.code) },
                                    modifier = Modifier.testTag("room:${room.code}"),
                                    openModifier = Modifier.remembered(memory, "room:${room.code}"),
                                    actionModifier = Modifier.remembered(memory, "room:${room.code}:join"),
                                )
                            }
                        }
                        notices.forEach { n ->
                            item("notice:${n.id}") {
                                Banner(
                                    n.title, n.body, Icons.Info, "Dismiss", GlassIcons.Close,
                                    onOpen = { extras?.readNotice(n); n.refId?.let { callbacks.onOpen(Tile(it, MediaKind.MOVIE, n.title)) } },
                                    onAction = {
                                        val next = notices.firstOrNull { it.id != n.id }
                                        extras?.readNotice(n)
                                        scope.launch { withFrameNanos { }; withFrameNanos { }; if (!(next != null && memory.request("notice:${next.id}"))) firstCard?.let(memory::request) }
                                    },
                                    modifier = Modifier.testTag("notice:${n.id}"),
                                    openModifier = Modifier.remembered(memory, "notice:${n.id}"),
                                    actionModifier = Modifier.remembered(memory, "notice:${n.id}:dismiss"),
                                )
                            }
                        }
                        more.removed?.takeIf { onHome }?.let { gone ->
                            item("undo") {
                                Row(Modifier.padding(start = Look.ContentStart).testTag("undo-bar"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("Removed ${gone.title} from Continue Watching.", style = Look.Body.copy(color = Look.Text))
                                    PillButton("Undo", { extras?.undoRemove(refreshRows) }, Modifier.remembered(memory, "undo"), icon = Icons.Restart)
                                }
                            }
                        }
                        if (state.tab == HomeTab.ForYou && together == null && state.note != null && state.rows.isNotEmpty()) {
                            item("note") { Text(state.note, style = Look.Body, maxLines = 2, overflow = Look.Ellipsis, modifier = Modifier.padding(start = Look.ContentStart, end = 80.dp).testTag("for-you-note")) }
                        }
                        if (together != null) item("group") { GroupCard(together) }
                        if (showEmpty) item("empty") {
                            if (state.tab == HomeTab.ForYou) EmptyState(
                                "Start finding your favorites", "Browse the library and watch a title to build your recommendations.", "Browse movies",
                                onAction = { callbacks.onRoute("/browse/movies") }, actionModifier = Modifier.remembered(memory, "empty"),
                            ) else if (state.tab == HomeTab.Home) EmptyState(
                                "Nothing to watch yet", "Connect Plex, Jellyfin, an IPTV provider or your streaming services and your library shows up here.", "Add a source",
                                onAction = { callbacks.onRoute("/sources") }, actionModifier = Modifier.remembered(memory, "empty"),
                            ) else Text("Nothing here yet.", style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart))
                        }
                        itemsIndexed(rows, key = { _, r -> r.id }, contentType = { _, r -> r.layout }) { i, row ->
                            CardRow(
                                row.title, row.id, row.tiles, row.layout, memory,
                                onFocus = { focusedRow = i; focusedTile = row.id to it; carousel = false; vm?.focus(it) },
                                onOpen = callbacks.onOpen,
                                modifier = Modifier.cardMenuKeys {
                                    val (rowId, t) = focusedTile?.takeIf { it.first == row.id } ?: return@cardMenuKeys false
                                    when {
                                        rowId == CONTINUE -> { sheet = HomeSheet.Continue(t); true }
                                        state.tab == HomeTab.ForYou && t.kind != MediaKind.CHANNEL -> { sheet = HomeSheet.Actions(t); true }
                                        else -> false
                                    }
                                },
                                trailing = row.browsePath?.let { path ->
                                    {
                                        SeeAllCard(row.layout, { callbacks.onRoute(path) }, Modifier.remembered(memory, "${row.id}/see-all").onFocusChanged { if (it.isFocused) { focusedRow = i; focusedTile = null } })
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
        ToastHost(more.toast)
        when (val s = sheet) {
            is HomeSheet.Continue -> SidePanel(s.tile.title, onClose = { sheet = null; memory.restore() }, subtitle = "Continue Watching") { first ->
                PanelItem("Remove from Continue Watching", { sheet = null; extras?.removeContinue(s.tile, refreshRows) }, Modifier.focusRequester(first), icon = GlassIcons.Close)
                PanelItem("Details", { sheet = null; callbacks.onOpen(s.tile) }, icon = Icons.Info)
            }
            is HomeSheet.Actions -> SidePanel(s.tile.title, onClose = { sheet = null; memory.restore() }, subtitle = listOfNotNull(s.tile.year?.toString(), s.tile.subtitle).joinToString(" · ").ifBlank { null }) { first ->
                forYouActions(s.tile, callbacks.canRequest, more.requested[s.tile.id]).forEachIndexed { i, a ->
                    PanelItem(a.label, {
                        sheet = null
                        when (a.id) {
                            "play" -> callbacks.onPlay(s.tile)
                            "request" -> { extras?.request(s.tile, callbacks.onOpen); memory.restore() }
                            else -> callbacks.onOpen(s.tile)
                        }
                    }, if (i == 0) Modifier.focusRequester(first) else Modifier, enabled = a.enabled, icon = when (a.id) { "play" -> Icons.Play; "request" -> Icons.Plus; "requested" -> Icons.Check; else -> Icons.Info })
                }
            }
            HomeSheet.Group -> GroupSheet(more, extras, onClose = { sheet = null; memory.request("hero:group") })
            null -> {}
        }
    }

    // Back from a lower row goes to the first row (as the reference does) before it leaves Home.
    BackHandler(enabled = active && sheet == null && focusedRow > 0) {
        scope.launch {
            listState.scrollToItem(0)
            withFrameNanos { }
            firstCard?.let(memory::request)
            focusedRow = 0
        }
    }
    // First focus: the last card focused, else the first card of the first row (or the empty state's button).
    LaunchedEffect(rows.isNotEmpty(), active, state.loading) {
        if (!active) return@LaunchedEffect
        withFrameNanos { }
        if (memory.restore()) return@LaunchedEffect
        if (firstCard != null) memory.request(firstCard) else if (!state.loading) memory.request("empty")
    }
    // The Undo takes focus when the card goes; after Undo focus goes back to the row.
    LaunchedEffect(removedId) {
        withFrameNanos { }; withFrameNanos { }
        if (removedId != null) memory.request("undo")
    }
    // A carousel that is not paused turns every 8 s while focus is not on its buttons.
    LaunchedEffect(carousel, heroFocused, more.paused, featured.size) {
        if (!carousel || heroFocused || more.paused || featured.size < 2) return@LaunchedEffect
        while (true) { delay(8_000); showFeatured(featuredIndex + 1) }
    }
}

/** Continue Watching's row id from the hub. */
internal const val CONTINUE = "continue_watching"

/** The hero's buttons: Play (or Open), Details, the rotation's pause, For You's group; the carousel's dots. */
@Composable
private fun HeroActions(
    tile: Tile?,
    tab: HomeTab,
    featured: Int,
    index: Int?,
    paused: Boolean,
    pausedReady: Boolean,
    inGroup: Boolean,
    memory: FocusMemory,
    busy: Boolean,
    onPlay: (Tile) -> Unit,
    onDetails: (Tile) -> Unit,
    onTogglePause: () -> Unit,
    onGroup: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier.height(36.dp).testTag("hero-actions"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (tile != null) {
            RoundButton(Icons.Play, if (playable(tile)) "Play" else "Open", { onPlay(tile) }, Modifier.remembered(memory, "hero:play"), alwaysLabel = true)
            if (tile.kind != MediaKind.CHANNEL) RoundButton(Icons.Info, "Details", { onDetails(tile) }, Modifier.remembered(memory, "hero:details"))
            if (tab == HomeTab.Home && featured > 1 && pausedReady) {
                RoundButton(if (paused) Icons.Restart else GlassIcons.Pause, if (paused) "Resume featured rotation" else "Pause featured rotation", onTogglePause, Modifier.remembered(memory, "hero:rotate"))
            }
        }
        if (tab == HomeTab.ForYou) {
            RoundButton(Icons.People, if (inGroup) "Leave group" else "Find something together", { if (!busy) onGroup() }, Modifier.remembered(memory, "hero:group"), alwaysLabel = tile == null)
        }
        if (index != null && featured > 1) Dots(featured, index, Modifier.padding(start = 6.dp))
    }
}

/** The group's invitation, who joined, and why there are no picks yet. */
@Composable
private fun GroupCard(t: TogetherState) {
    Column(Modifier.padding(start = Look.ContentStart, end = 80.dp).testTag("group"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.clip(RoundedCornerShape(10.dp)).background(Color.Black.copy(alpha = 0.34f)).padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Invitation code", style = Look.Small.copy(color = Look.Muted))
            Text(t.code, style = Look.Heading.copy(letterSpacing = Look.Heading.fontSize * 0.12f), modifier = Modifier.testTag("group-code"))
            t.picks?.let { p -> Text("${p.memberCount} ${if (p.memberCount == 1) "viewer" else "viewers"} joined", style = Look.Info) }
        }
        val picks = t.picks
        when {
            t.error != null -> Text(t.error, style = Look.Body)
            picks == null -> Text("Loading the group's picks…", style = Look.Body)
            picks.tiles.isEmpty() && picks.memberCount < 2 -> Text("Waiting for another viewer. Share this code with someone who wants to join.", style = Look.Body)
            picks.tiles.isEmpty() -> Text("No shared picks available. There are no playable titles that meet the group's viewing preferences.", style = Look.Body)
        }
    }
}

/** "Find something together": enter a code to join a group, or create an invitation. */
@Composable
private fun GroupSheet(more: HomeExtrasState, extras: HomeExtrasViewModel?, onClose: () -> Unit) {
    var code by remember { mutableStateOf("") }
    SidePanel(
        "Find something together", onClose,
        subtitle = "Create an invitation or enter a code from someone you want to watch with. Everyone who joins sees the group's shared picks.",
    ) { first ->
        PanelItem(if (more.busy) "Creating…" else "Create invitation", { extras?.createGroup(onClose) }, Modifier.focusRequester(first), enabled = !more.busy, icon = Icons.Plus)
        ShTextField(
            code, { code = it.uppercase().filter { c -> c.isLetterOrDigit() }.take(6) }, "Invitation code",
            Modifier.fillMaxWidth().testTag("group-code-field"), placeholder = "6-character code", imeAction = ImeAction.Go,
            onImeAction = { if (code.length == 6) extras?.joinGroup(code, onClose) },
        )
        PanelItem("Join group", { extras?.joinGroup(code, onClose) }, enabled = !more.busy && code.length == 6, icon = Icons.People)
        more.groupError?.let { Text(it, style = Look.Body.copy(color = Color(0xFFFF8A80)), modifier = Modifier.testTag("group-error")) }
        PanelItem("Close", onClose, icon = GlassIcons.Close)
    }
}

@Composable
private fun Tabs(current: HomeTab, onTab: (HomeTab) -> Unit, modifier: Modifier = Modifier) {
    // The tabs sit together in a faint dark pill, as the reference's do.
    Row(modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.22f)).padding(3.dp).testTag("tabs"), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        HomeTab.entries.forEach { t ->
            val source = remember { MutableInteractionSource() }
            val focused by source.collectIsFocusedAsState()
            Text(
                t.label,
                style = Look.Tab.copy(color = if (focused) Look.Ink else Color.White),
                modifier = Modifier.clip(CircleShape)
                    .background(if (focused) Color.White else Color.Transparent)
                    .border(1.2.dp, if (t == current && !focused) Color.White.copy(alpha = 0.85f) else Color.Transparent, CircleShape)
                    .clickable(source, null) { onTab(t) }
                    .semantics { contentDescription = "Tab ${t.label}" }
                    .testTag("tab:${t.name}")
                    .padding(horizontal = 11.dp, vertical = 4.dp),
            )
        }
    }
}

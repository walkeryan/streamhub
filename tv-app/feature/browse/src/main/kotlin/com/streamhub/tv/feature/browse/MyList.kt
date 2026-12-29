package com.streamhub.tv.feature.browse

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.MediaState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** My List's tabs, as the web's (route `/favorites?tab=`). */
enum class MyListTab(val id: String, val label: String, val empty: String, val hint: String) {
    Favorites("favorites", "Favorites", "No favorites yet", "Open any title or channel and choose Favorite. It will show up here and on Home."),
    Watchlist("watchlist", "Watchlist", "Nothing on your watchlist yet", "Open a title and choose Watchlist to keep it for later."),
    History("history", "History", "Nothing watched yet", "Titles and channels you play are listed here, most recent first."),
}

/** The chips under the tabs: everything, or one kind of thing. */
enum class KindFilter(val label: String) { All("All"), Movies("Movies"), Shows("Shows"), Channels("Channels") }

fun kindOf(t: Tile): KindFilter = when (t.kind) {
    MediaKind.MOVIE, MediaKind.VOD -> KindFilter.Movies
    MediaKind.CHANNEL -> KindFilter.Channels
    else -> KindFilter.Shows
}

/** A page of My List: the web shows 80 at a time. */
const val MY_LIST_PAGE = 80

data class MyListState(
    val tab: MyListTab = MyListTab.Favorites,
    val items: List<Tile> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    val kind: KindFilter = KindFilter.All,
    val query: String = "",
    val page: Int = 0,
    /** History: the card last focused and its thumb and My List state, once read. */
    val current: Tile? = null,
    val feedback: MediaState? = null,
    val toast: Toast? = null,
) {
    /** The kinds this list holds; chips only when there are two or more. */
    val kinds: List<KindFilter> get() = listOf(KindFilter.Movies, KindFilter.Shows, KindFilter.Channels).filter { k -> items.any { kindOf(it) == k } }
    val shownKind: KindFilter get() = if (kind in kinds) kind else KindFilter.All
    val filtered: List<Tile> get() = items.filter { (shownKind == KindFilter.All || kindOf(it) == shownKind) && it.title.contains(query.trim(), ignoreCase = true) }
    val pages: Int get() = maxOf(1, (filtered.size + MY_LIST_PAGE - 1) / MY_LIST_PAGE)
    val pageIndex: Int get() = page.coerceIn(0, pages - 1)
    val visible: List<Tile> get() = filtered.drop(pageIndex * MY_LIST_PAGE).take(MY_LIST_PAGE)
    /** A name search once the list is longer than twelve. */
    val searchable: Boolean get() = items.size > 12
}

/** What a history entry says happened: watched to the end, started, or tuned in to (a channel). */
data class Happened(val verb: String, val foot: String, val done: Boolean)

fun happened(t: Tile): Happened {
    if (t.kind == MediaKind.CHANNEL) return Happened("You tuned in to", "Live channel", false)
    val pct = t.progressPct ?: 0.0
    if (pct > 0 && pct < 92) return Happened("You started", "${Math.round(pct)}% watched", false)
    return Happened("You watched", "Watched", true)
}

@HiltViewModel
class MyListViewModel @Inject constructor(private val source: BrowseSource, private val lists: ListsSource) : ViewModel() {
    private val _state = MutableStateFlow(MyListState())
    val state: StateFlow<MyListState> = _state.asStateFlow()
    private var loaded: MyListTab? = null
    private var loadJob: Job? = null
    private var feedbackJob: Job? = null
    private var toastSeq = 0

    fun open(tab: MyListTab) { if (loaded != tab) select(tab) }

    /** The app's refresh count as this model last saw it (see [HomeViewModel.follow]). */
    private var seenRefresh: Int? = null

    /**
     * The app's refresh count is [key]. My List can be away when it goes up (someone else picked on
     * "Who's watching?") and comes back new while this model stays, so the count is kept here and a
     * change since this model last saw it reads the list again.
     */
    fun follow(key: Int) {
        val last = seenRefresh
        seenRefresh = key
        if (last != null && last != key) reload()
    }

    fun select(tab: MyListTab) {
        loaded = tab
        _state.value = MyListState(tab = tab)
        reload()
    }

    fun reload() {
        val tab = _state.value.tab
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            try {
                val items = when (tab) {
                    MyListTab.Favorites -> lists.favorites()
                    MyListTab.Watchlist -> lists.watchlist()
                    MyListTab.History -> lists.history()
                }
                _state.update { if (it.tab == tab) it.copy(items = items, loading = false, error = null) else it }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { if (it.tab == tab) it.copy(loading = false, error = ApiErrors.describe(e).body) else it } }
        }
    }

    /** The card menu changed a title: off the Watchlist when it leaves My List, off any list it leaves the library from. */
    fun changed(c: CardChange) {
        val tab = _state.value.tab
        if (c is CardChange.Removed || c is CardChange.Saved && !c.saved && tab == MyListTab.Watchlist) _state.update { s -> s.copy(items = s.items.filter { it.id != c.id }) }
        if (c is CardChange.Restored || c is CardChange.Saved && c.saved && tab == MyListTab.Watchlist) reload()
    }

    fun pickKind(k: KindFilter) = _state.update { it.copy(kind = k, page = 0) }
    fun search(q: String) = _state.update { it.copy(query = q, page = 0) }
    fun page(delta: Int) = _state.update { it.copy(page = (it.pageIndex + delta).coerceIn(0, it.pages - 1)) }

    /** History: the card in focus; its thumb and My List state are read a moment later. */
    fun current(t: Tile) {
        if (_state.value.current?.id == t.id) return
        _state.update { it.copy(current = t, feedback = null) }
        feedbackJob?.cancel()
        feedbackJob = viewModelScope.launch {
            kotlinx.coroutines.delay(150)
            val f = runCatching { source.mediaState(t.id) }.getOrNull()
            _state.update { if (it.current?.id == t.id) it.copy(feedback = f ?: MediaState(t.id)) else it }
        }
    }

    /** Thumbs up or down; the same thumb again takes it back. */
    fun rate(vote: String) {
        val s = _state.value
        val t = s.current ?: return
        val f = s.feedback ?: return
        val next = if (f.vote == vote) null else vote
        _state.update { it.copy(feedback = f.copy(vote = next)) }
        viewModelScope.launch {
            try { source.rate(t.id, next) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(feedback = f, toast = Toast(ApiErrors.describe(e).body, ++toastSeq)) } }
        }
    }

    /** Add to or remove from My List (the watchlist), as the web's activity buttons do. */
    fun toggleSaved() {
        val s = _state.value
        val t = s.current ?: return
        val f = s.feedback ?: return
        _state.update { it.copy(feedback = f.copy(saved = !f.saved)) }
        viewModelScope.launch {
            try {
                source.setSaved(t.id, !f.saved)
                _state.update { it.copy(toast = Toast(if (f.saved) "Removed ${t.title} from My List" else "Added ${t.title} to My List", ++toastSeq)) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(feedback = f, toast = Toast(ApiErrors.describe(e).body, ++toastSeq)) } }
        }
    }
}

/**
 * My List: Favorites, Watchlist and History as tabs, kind chips with a count, a name search for a long
 * list, channels apart from titles, 80 at a time. History is a row of activity cards with thumbs and
 * My List for the card in focus.
 */
@Composable
fun MyListScreen(vm: MyListViewModel, tab: MyListTab, source: BrowseSource, access: BrowseAccess, memory: FocusMemory, onOpen: (Tile) -> Unit, onTab: (MyListTab) -> Unit, onBrowse: () -> Unit, refreshKey: Int = 0, active: Boolean = true) {
    LaunchedEffect(tab) { vm.open(tab) }
    LaunchedEffect(refreshKey) { vm.follow(refreshKey) }
    val state by vm.state.collectAsStateWithLifecycle()
    MyListContent(state, source, access, memory, onOpen, onChanged = vm::changed, onTab = { onTab(it); vm.select(it) }, onKind = vm::pickKind, onSearch = vm::search, onPage = vm::page, onCurrent = vm::current, onRate = vm::rate, onSave = vm::toggleSaved, onBrowse = onBrowse, active = active)
}

@Composable
internal fun MyListContent(
    state: MyListState,
    source: BrowseSource?,
    access: BrowseAccess,
    memory: FocusMemory,
    onOpen: (Tile) -> Unit,
    onChanged: (CardChange) -> Unit,
    onTab: (MyListTab) -> Unit,
    onKind: (KindFilter) -> Unit,
    onSearch: (String) -> Unit,
    onPage: (Int) -> Unit,
    onCurrent: (Tile) -> Unit,
    onRate: (String) -> Unit,
    onSave: () -> Unit,
    onBrowse: () -> Unit,
    active: Boolean = true,
) {
    val noun = state.tab.label.lowercase()
    val history = state.tab == MyListTab.History
    val menu = rememberCardMenuState()
    Box(Modifier.fillMaxSize().background(Brush2.page).testTag("my-list")) {
        Clock()
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.padding(start = Look.ContentStart, top = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                Text("My List", style = Look.Heading)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MyListTab.entries.forEach { t ->
                        PillButton(t.label, { onTab(t) }, Modifier.remembered(memory, "tab:${t.id}").testTag("mylist-${t.id}"), selected = t == state.tab, description = "Tab ${t.label}")
                    }
                }
            }
            if (state.items.isNotEmpty()) {
                Row(Modifier.padding(start = Look.ContentStart, top = 12.dp, end = 40.dp).height(34.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PillButton(if (history) "All Activity" else "All", { onKind(KindFilter.All) }, Modifier.remembered(memory, "kind:all").testTag("mylist-kind-all"), selected = state.shownKind == KindFilter.All)
                    if (state.kinds.size > 1) state.kinds.forEach { k ->
                        PillButton(k.label, { onKind(k) }, Modifier.remembered(memory, "kind:${k.name}").testTag("mylist-kind-${k.name.lowercase()}"), selected = state.shownKind == k)
                    }
                    Count("${state.filtered.size} ${if (state.filtered.size == 1) "item" else "items"}", Modifier.padding(start = 8.dp).testTag("mylist-count"))
                    if (state.searchable) SearchField(state.query, "Search your $noun", onSearch, Modifier.padding(start = 12.dp).width(240.dp).remembered(memory, "search"))
                }
            }
            when {
                state.error != null -> Text(state.error, style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart, top = 16.dp))
                state.loading -> Text("Loading…", style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart, top = 16.dp))
                state.items.isEmpty() -> EmptyState(state.tab.empty, state.tab.hint, "Browse movies", onBrowse, Modifier.padding(top = 16.dp), Modifier.remembered(memory, "empty"))
                state.filtered.isEmpty() -> EmptyState("No matching $noun", "Try a shorter name, or All. Everything on this list is still saved.", null, {}, Modifier.padding(top = 16.dp))
                history -> Activity(state, memory, onOpen, onCurrent, onRate, onSave, menu::open)
                else -> Grid(state, noun, memory, onOpen, onPage, menu::open)
            }
        }
        ToastHost(state.toast)
        if (source != null) CardMenu(menu, source, access, onChange = onChanged, onClosed = { memory.restore() })
    }
    // First focus: where it was, else the current tab (as the web's).
    LaunchedEffect(active, state.loading, state.tab) {
        if (!active) return@LaunchedEffect
        withFrameNanos { }
        // Focus left on another tab's button (the screen opened on one tab, then showed another) follows the tab shown.
        val stale = memory.last?.let { it.startsWith("tab:") && it != "tab:${state.tab.id}" } ?: false
        if (stale || !memory.restore()) memory.request("tab:${state.tab.id}")
    }
}

@Composable
private fun Grid(state: MyListState, noun: String, memory: FocusMemory, onOpen: (Tile) -> Unit, onPage: (Int) -> Unit, onMenu: (Tile) -> Unit) {
    val visible = remember(state.visible) { state.visible.uniqueBy { it.id } }
    val channels = visible.filter { it.kind == MediaKind.CHANNEL }
    val rest = visible.filter { it.kind != MediaKind.CHANNEL }
    LazyVerticalGrid(
        GridCells.Adaptive(Look.PosterW + 4.dp),
        contentPadding = PaddingValues(start = Look.ContentStart, end = 40.dp, bottom = 60.dp, top = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
        modifier = Modifier.testTag("grid"),
    ) {
        if (channels.isNotEmpty()) {
            item("ch-head", span = { GridItemSpan(maxLineSpan) }) { SectionHead("Channels", channels.size) }
            item("channels", span = { GridItemSpan(maxLineSpan) }) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(Look.CardGap)) {
                    items(channels, key = { it.id }) { t -> LandscapeCard(t, onOpen, {}, Modifier.remembered(memory, "fav/${t.id}"), onMenu = onMenu) }
                }
            }
            if (rest.isNotEmpty()) item("titles-head", span = { GridItemSpan(maxLineSpan) }) { SectionHead("Movies and shows", rest.size) }
        }
        items(rest, key = { it.id }) { t -> PosterCard(t, onOpen, {}, Modifier.remembered(memory, "fav/${t.id}"), captioned = true, onMenu = onMenu) }
        if (state.filtered.size > MY_LIST_PAGE) item("pager", span = { GridItemSpan(maxLineSpan) }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.testTag("pager")) {
                PillButton("Previous page", { onPage(-1) }, Modifier.remembered(memory, "prev"), enabled = state.pageIndex > 0)
                Count("${state.filtered.size} $noun · Page ${state.pageIndex + 1} of ${state.pages}")
                PillButton("Next page", { onPage(1) }, Modifier.remembered(memory, "next"), enabled = state.pageIndex + 1 < state.pages)
            }
        }
    }
}

@Composable
private fun SectionHead(title: String, count: Int) {
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = Look.RowTitle)
        Text(count.toString(), style = Look.Small)
    }
}

/** History as activity: large cards, "You watched · title" over the art, and the focused card's actions below. */
@Composable
private fun Activity(state: MyListState, memory: FocusMemory, onOpen: (Tile) -> Unit, onCurrent: (Tile) -> Unit, onRate: (String) -> Unit, onSave: () -> Unit, onMenu: (Tile) -> Unit) {
    val shown = state.current?.takeIf { c -> state.visible.any { it.id == c.id } } ?: state.visible.first()
    LaunchedEffect(shown.id) { onCurrent(shown) }
    val visible = remember(state.visible) { state.visible.uniqueBy { it.id } }
    Column(Modifier.padding(top = 18.dp)) {
        LazyRow(contentPadding = PaddingValues(start = Look.ContentStart, end = 48.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.testTag("activity")) {
            items(visible, key = { it.id }) { t -> ActivityCard(t, { onOpen(t) }, Modifier.remembered(memory, "act/${t.id}").onFocusChanged { if (it.isFocused) onCurrent(t) }.cardMenuKeys(onMenu = { onMenu(t) }, onClick = { onOpen(t) })) }
        }
        val f = state.feedback?.takeIf { it.id == shown.id || it.id.isEmpty() }
        Row(Modifier.padding(start = Look.ContentStart, top = 16.dp).testTag("activity-actions"), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(ListIcons.ThumbUp, if (f?.vote == "up") "Remove thumbs up" else "Thumbs up", { onRate("up") }, Modifier.remembered(memory, "act:up"))
            RoundButton(ListIcons.ThumbDown, if (f?.vote == "down") "Remove thumbs down" else "Thumbs down", { onRate("down") }, Modifier.remembered(memory, "act:down"))
            if (shown.kind != MediaKind.CHANNEL) RoundButton(if (f?.saved == true) Icons.Check else Icons.Bookmark, if (f?.saved == true) "Remove from My List" else "Add to My List", onSave, Modifier.remembered(memory, "act:list"))
            RoundButton(Icons.More, if (shown.kind == MediaKind.CHANNEL) "Play ${shown.title}" else "Open ${shown.title}", { onOpen(shown) }, Modifier.remembered(memory, "act:open"))
            Text(
                listOfNotNull(f?.vote?.let { if (it == "up") "You rated this thumbs up" else "You rated this thumbs down" }, if (f?.saved == true) "On My List" else null).joinToString(" · "),
                style = Look.Small.copy(color = Look.Muted), modifier = Modifier.padding(start = 6.dp),
            )
        }
    }
}

@Composable
private fun ActivityCard(t: Tile, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val what = happened(t)
    val hue = ((t.title.hashCode() and 0x7fffffff) % 360).toFloat()
    val back = Color.hsl(hue, 0.5f, 0.3f)
    Column(
        modifier.width(260.dp).clip(RoundedCornerShape(10.dp)).background(back)
            .border(if (focused) 2.5.dp else 0.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(10.dp))
            .clickable(source, null, onClick = onClick).semantics { contentDescription = "${what.verb} ${t.title}. ${what.foot}" }.testTag("activity:${t.id}"),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(what.verb, style = Look.Small.copy(color = Look.Muted))
                if (what.done) Image(Icons.Check, null, Modifier.size(10.dp), colorFilter = ColorFilter.tint(Look.Muted))
            }
            Text(t.title, style = Look.Caption, maxLines = 1, overflow = Look.Ellipsis)
            (t.subtitle ?: t.year?.toString())?.let { Text(it, style = Look.Small, maxLines = 1, overflow = Look.Ellipsis) }
        }
        Box(Modifier.fillMaxWidth().height(146.dp).background(Color.Black.copy(alpha = 0.25f))) {
            val art = t.backdrop ?: t.poster ?: t.logo
            if (art != null) AsyncImage(sized(art, 260.dp, 146.dp), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(t.title, style = Look.Heading, modifier = Modifier.align(Alignment.Center).padding(12.dp))
            if ((t.progressPct ?: 0.0) in 0.01..91.99) Progress(t.progressPct, Modifier.align(Alignment.BottomCenter))
        }
        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Image(if (what.done) Icons.Check else if (t.kind == MediaKind.CHANNEL) Icons.Tv else Icons.Play, null, Modifier.size(12.dp), colorFilter = ColorFilter.tint(Color.White))
            Text(what.foot, style = Look.Small.copy(color = Look.Text))
        }
    }
}

/** A one-line text field in the browsing look: OK opens the TV's keyboard. */
@Composable
internal fun SearchField(value: String, placeholder: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val focusedSource by source.collectIsFocusedAsState()
    var focused by remember { mutableStateOf(false) }
    val on = focused || focusedSource
    Box(
        modifier.height(30.dp).clip(CircleShape).background(if (on) Color.White else Color.Black.copy(alpha = 0.3f))
            .border(1.dp, if (on) Color.Transparent else Color.White.copy(alpha = 0.18f), CircleShape).padding(horizontal = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) Text(placeholder, style = Look.Small.copy(color = if (on) Look.Ink.copy(alpha = 0.55f) else Look.Dim), maxLines = 1)
        BasicTextField(
            value, onChange, singleLine = true, interactionSource = source,
            textStyle = Look.Caption.copy(color = if (on) Look.Ink else Color.White),
            cursorBrush = SolidColor(Look.Ink),
            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.semantics { contentDescription = placeholder }.testTag("search-field"),
        )
    }
}

/** Icons only these screens use. */
internal object ListIcons {
    private fun icon(name: String, strokes: List<String>): ImageVector =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            strokes.forEach { addPath(addPathNodes(it), stroke = SolidColor(Color.White), strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round) }
        }.build()

    val ThumbUp = icon("thumb-up", listOf("M7 11v9H4v-9z", "M7 11l4-7a2 2 0 0 1 2.5 2.4L12.6 10H18a2 2 0 0 1 2 2.3l-1.2 6A2 2 0 0 1 16.8 20H7"))
    val ThumbDown = icon("thumb-down", listOf("M7 13V4H4v9z", "M7 13l4 7a2 2 0 0 0 2.5-2.4L12.6 14H18a2 2 0 0 0 2-2.3l-1.2-6A2 2 0 0 0 16.8 4H7"))
    val Refresh = icon("refresh", listOf("M20 12a8 8 0 1 1-2.4-5.7", "M20 4v4h-4"))
}

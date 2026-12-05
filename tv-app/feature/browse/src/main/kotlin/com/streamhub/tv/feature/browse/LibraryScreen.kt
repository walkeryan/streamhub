package com.streamhub.tv.feature.browse

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.ui.components.PinPadDialog
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * A library (Movies, TV Shows), as the web app's Browse screen for the TV: a top bar with the
 * library's name and its tabs (Recommended: the shelves; Browse: everything as a grid; Categories:
 * genres and collections as tiles; Discover: the wider catalogue). On Browse, a bar under it: Sort
 * (a side drawer with the sorts and a direction), the direction itself, Filter (a side drawer with
 * the filter groups and the filters in force as chips), the chips, and the count. A letter (or year,
 * rating, month) rail at the right jumps through the grid. Hold OK on a card for its menu.
 *
 * Sort and filters are saved per section and person in the hub's profile prefs, where the web app
 * keeps them, so both show the same choice.
 */
@Composable
fun LibraryScreen(
    vm: LibraryViewModel,
    discover: DiscoverViewModel,
    source: BrowseSource,
    access: BrowseAccess,
    section: String,
    label: String,
    memory: FocusMemory,
    onOpen: (Tile) -> Unit,
    active: Boolean = true,
    refreshKey: Int = 0,
) {
    LaunchedEffect(section, refreshKey) { vm.load(section) }
    LaunchedEffect(access) { vm.offerAdult(access.can("watch.adult")) }
    val state by vm.state.collectAsStateWithLifecycle()
    var discovering by rememberSaveable(section) { mutableStateOf(false) }
    LibraryContent(
        state, label, memory, onOpen, active,
        actions = LibraryActions.of(vm),
        discovering = discovering,
        onDiscover = { discovering = it },
        discoverContent = { onMenu, mayFocus -> DiscoverPane(discover, section, memory, onOpen, onMenu = onMenu, active = active, mayFocus = mayFocus) },
        cardMenu = { menu, restore -> CardMenu(menu, source, access, onChange = vm::cardChanged, onClosed = restore) },
    )
}

/** What the library's controls do: the view model's, or a test's. */
class LibraryActions(
    val tab: (LibraryTab) -> Unit = {},
    val sort: (LibrarySort) -> Unit = {},
    val order: (SortOrder) -> Unit = {},
    val reverse: () -> Unit = {},
    val genre: (String) -> Unit = {},
    val category: (String) -> Unit = {},
    val source: (String) -> Unit = {},
    val language: (String) -> Unit = {},
    val remove: (String) -> Unit = {},
    val clear: () -> Unit = {},
    val pickGenre: (String) -> Unit = {},
    val pickCategory: (String) -> Unit = {},
    val seeAll: (String) -> Unit = {},
    val ensure: (Int) -> Unit = {},
    val retry: () -> Unit = {},
    val unlockAdult: (String, (String?) -> Unit) -> Unit = { _, _ -> },
    val lockAdult: () -> Unit = {},
) {
    companion object {
        fun of(vm: LibraryViewModel) = LibraryActions(
            vm::selectTab, vm::setSort, vm::setOrder, vm::reverseOrder, vm::setGenre, vm::setCategory, vm::setSource, vm::setLanguage,
            vm::removeFilter, vm::clearAll, vm::pickGenre, vm::pickCategory, vm::seeAll, vm::ensure, vm::retry, vm::unlockAdult, vm::lockAdult,
        )
    }
}

/** Which side drawer is open. */
enum class LibraryDrawer { Sort, Filter }

@Composable
internal fun LibraryContent(
    state: LibraryUi,
    label: String,
    memory: FocusMemory,
    onOpen: (Tile) -> Unit,
    active: Boolean = true,
    actions: LibraryActions = LibraryActions(),
    discovering: Boolean = false,
    onDiscover: (Boolean) -> Unit = {},
    /** Discover's pane: gets the card menu's opener and whether it may take focus (nothing of the screen has it). */
    discoverContent: @Composable ((Tile) -> Unit, () -> Boolean) -> Unit = { _, _ -> },
    cardMenu: @Composable androidx.compose.foundation.layout.BoxScope.(CardMenuState, () -> Unit) -> Unit = { _, _ -> },
    initialDrawer: LibraryDrawer? = null,
    initialFilterPage: FilterPage = FilterPage.Main,
) {
    var drawer by remember { mutableStateOf(initialDrawer) }
    var askPin by remember { mutableStateOf(false) }
    val menu = rememberCardMenuState()
    val sortButton = remember { FocusRequester() }
    val filterButton = remember { FocusRequester() }
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val view = if (discovering) null else state.view
    val closeDrawer: () -> Unit = {
        val was = drawer
        drawer = null
        scope.launch { focusSoon(if (was == LibraryDrawer.Sort) sortButton else filterButton) }
    }
    val restore: () -> Unit = { scope.launch { withFrameNanos { }; memory.restore() } }
    /** Something of this screen has focus (a chip after reversing the order): a new listing leaves it there. */
    var focusInside by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize().background(Brush2.page).onFocusChanged { focusInside = it.hasFocus }.testTag("library")) {
        Clock()
        Column(Modifier.fillMaxSize()) {
            // Name and tabs.
            Row(Modifier.padding(start = Look.ContentStart, top = 16.dp, end = 120.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(label, style = Look.Heading.copy(fontSize = 22.sp), modifier = Modifier.padding(end = 16.dp))
                LibraryTabs(view, onTab = { onDiscover(false); actions.tab(it) }, onDiscover = { onDiscover(true) }, discovering = discovering)
            }
            if (!discovering) {
                // Sort, direction, Filter; the filters in force; the count.
                Row(
                    Modifier.fillMaxWidth().padding(start = Look.ContentStart, end = 40.dp, top = 10.dp, bottom = 8.dp)
                        .focusGroup().testTag("library:bar"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val f = state.filters
                    if (view == LibraryTab.Browse) {
                        GlassChip(f.sort.label, { drawer = LibraryDrawer.Sort }, Modifier.focusRequester(sortButton), icon = Icons.Sort, trailing = Icons.ChevronDown,
                            description = "Sorted by ${f.sort.label}. Change the sort")
                        GlassChip(f.sort.direction(f.effectiveOrder), actions.reverse, icon = if (f.effectiveOrder == SortOrder.Asc) Icons.ArrowUp else Icons.ArrowDown,
                            description = "Sorted ${f.sort.direction(f.effectiveOrder)}. Reverse the order")
                    }
                    GlassChip(if (state.active.isEmpty()) "Filter" else "Filter · ${state.active.size}", { drawer = LibraryDrawer.Filter }, Modifier.focusRequester(filterButton),
                        icon = Icons.Filter, selected = state.active.isNotEmpty())
                    if (view == LibraryTab.Browse) {
                        state.active.take(4).forEach { a -> GlassChip(a.text, { actions.remove(a.id) }, trailing = Icons.Close, description = "Remove filter ${a.text}") }
                        if (state.active.size > 4) Text("+${state.active.size - 4}", style = Look.Small)
                        if (state.filtered) GlassChip("Clear all", actions.clear)
                    }
                    Spacer(Modifier.weight(1f))
                    if (view == LibraryTab.Browse) Text(countText(state.total), style = Look.Info, modifier = Modifier.testTag("library:count"))
                }
                if (state.adultUnlocked) Text("Adult titles are shown on this device.", style = Look.Small, modifier = Modifier.padding(start = Look.ContentStart, bottom = 4.dp))
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when {
                    discovering -> discoverContent({ menu.open(it) }, { !focusInside })
                    !state.ready -> Text(state.prefsError ?: "Loading…", style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart, top = 12.dp))
                    view == LibraryTab.Recommended -> Shelves(state, memory, onOpen, menu::open, actions.seeAll)
                    view == LibraryTab.Categories -> Categories(state, memory, actions.pickGenre, actions.pickCategory)
                    else -> Grid(state, gridState, memory, onOpen, menu::open, actions, up = sortButton)
                }
            }
        }

        // Drawers at the right edge, over the page.
        AnimatedVisibility(drawer != null, Modifier.align(Alignment.CenterEnd),
            enter = fadeIn(tween(120)) + slideInHorizontally(tween(180)) { it / 4 }, exit = fadeOut(tween(100)) + slideOutHorizontally(tween(140)) { it / 4 }) {
            when (drawer) {
                LibraryDrawer.Sort -> SortDrawer(state.filters, actions, closeDrawer)
                LibraryDrawer.Filter -> FilterDrawer(state, actions, closeDrawer, initialFilterPage, onUnlockAdult = { drawer = null; askPin = true })
                null -> {}
            }
        }
        cardMenu(menu, restore)
    }

    if (askPin) {
        var error by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        var attempt by remember { mutableIntStateOf(0) }
        PinPadDialog("Unlock adult titles", "Your PIN shows them on this device for four hours.", error, 0, busy,
            onSubmit = { pin -> busy = true; actions.unlockAdult(pin) { e -> busy = false; error = e; attempt++; if (e == null) { askPin = false; scope.launch { focusSoon(filterButton) } } } },
            onDismiss = { askPin = false; scope.launch { focusSoon(filterButton) } }, attempt = attempt)
    }

    // First focus: the last item focused, else something to watch.
    val hasContent = when (view) {
        LibraryTab.Recommended -> state.shelves?.isNotEmpty() == true
        LibraryTab.Categories -> state.genres.isNotEmpty() || state.categories.isNotEmpty()
        else -> state.pages.isNotEmpty() || state.total == 0
    }
    LaunchedEffect(hasContent, active, view, state.generation) {
        if (!active || discovering || !hasContent || drawer != null || menu.isOpen) return@LaunchedEffect
        withFrameNanos { }
        if (focusInside) return@LaunchedEffect
        if (memory.restore()) return@LaunchedEffect
        val target = when (view) {
            LibraryTab.Recommended -> state.shelves?.firstOrNull()?.let { s -> s.items.firstOrNull()?.let { "shelf:${s.name}/${it.id}" } }
            LibraryTab.Categories -> "cat:g:${state.genres.firstOrNull()?.name}"
            else -> "grid/0"
        }
        if (target == null || !memory.request(target)) runCatching { filterButton.requestFocus() }
    }
}

private fun countText(total: Int?) = when (total) {
    null -> "Updating…"
    1 -> "1 item"
    else -> String.format(Locale.getDefault(), "%,d items", total)
}

@Composable
private fun LibraryTabs(current: LibraryTab?, onTab: (LibraryTab) -> Unit, onDiscover: () -> Unit, discovering: Boolean) {
    Row(Modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.22f)).padding(3.dp).testTag("library:tabs"), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        LibraryTab.entries.forEach { t -> TabPill(t.label, t == current && !discovering) { onTab(t) } }
        TabPill("Discover", discovering, onDiscover)
    }
}

@Composable
private fun TabPill(label: String, selected: Boolean, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Text(
        label,
        style = Look.Tab.copy(color = if (focused) Look.Ink else Color.White),
        modifier = Modifier.clip(CircleShape)
            .background(if (focused) Color.White else Color.Transparent)
            .border(1.2.dp, if (selected && !focused) Color.White.copy(alpha = 0.85f) else Color.Transparent, CircleShape)
            .clickable(source, null, onClick = onClick)
            .semantics { contentDescription = "Tab $label"; this.selected = selected }
            .testTag("tab:$label")
            .padding(horizontal = 11.dp, vertical = 4.dp),
    )
}

// ---- Browse: the grid and its rail ----

@Composable
private fun Grid(state: LibraryUi, gridState: LazyGridState, memory: FocusMemory, onOpen: (Tile) -> Unit, onMenu: (Tile) -> Unit, actions: LibraryActions, up: FocusRequester) {
    val total = state.total
    val scope = rememberCoroutineScope()
    // A new listing starts at its top.
    var gen by rememberSaveable { mutableIntStateOf(state.generation) }
    LaunchedEffect(state.generation) { if (gen != state.generation) { gen = state.generation; gridState.scrollToItem(0) } }
    when {
        total == null && state.gridError == null -> { PosterSkeleton(); return }
        state.gridError != null && state.pages.isEmpty() -> {
            Column(Modifier.padding(start = Look.ContentStart, top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.gridError, style = Look.Body)
                GlassChip("Try again", actions.retry)
            }
            return
        }
        total == 0 -> {
            Column(Modifier.padding(start = Look.ContentStart, top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("No matching titles", style = Look.RowTitle)
                Text("Try another genre, category or All languages. Titles without language metadata are listed as Unknown, not English.", style = Look.Body, modifier = Modifier.width(520.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (state.filtered) GlassChip("Clear filters", actions.clear, Modifier.remembered(memory, "grid/0"))
                    if (state.filters.language != "all") GlassChip("All languages", { actions.language("all") })
                }
            }
            return
        }
    }
    val count = total ?: 0
    val rail = remember(state.jumps) { thin(state.jumps, MAX_RAIL) }
    val current by remember(state.jumps) { derivedStateOf { state.jumpAt(gridState.firstVisibleItemIndex) } }
    Row(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            GridCells.Fixed(GRID_COLUMNS),
            state = gridState,
            contentPadding = PaddingValues(start = Look.ContentStart, end = 12.dp, bottom = 60.dp, top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.weight(1f).fillMaxHeight().focusRestorer().testTag("grid"),
        ) {
            items(count, key = { "${state.generation}:$it" }, contentType = { "poster" }) { i ->
                LaunchedEffect(state.generation, i) { actions.ensure(i) }
                val tile = state.tileAt(i)
                // Up from the first row is Sort, wherever the poster sits under the bar.
                val card = Modifier.remembered(memory, "grid/$i").then(if (i < GRID_COLUMNS) Modifier.focusProperties { this.up = up } else Modifier)
                when {
                    tile == null -> PlaceholderCard(card)
                    tile.id in state.removed -> RemovedCard(tile, card)
                    else -> PosterCard(tile, onOpen, onFocus = {}, card, captioned = true, onMenu = onMenu)
                }
            }
        }
        if (rail.size > 1) JumpRail(rail, current, Modifier.padding(end = 14.dp, top = 4.dp, bottom = 20.dp)) { jump ->
            scope.launch {
                gridState.scrollToItem(jump.offset)
                actions.ensure(jump.offset)
                withFrameNanos { }
                memory.request("grid/${jump.offset}")
            }
        }
    }
}

/** Posters across the grid at 960 dp beside the rail. */
private const val GRID_COLUMNS = 6

/** At most this many entries on the rail: A-Z and # fit; a long run of years is thinned. */
private const val MAX_RAIL = 27

/** The jump rail: the listing's letters (or years, ratings, months) down the right edge; OK jumps there. */
@Composable
internal fun JumpRail(jumps: List<com.streamhub.tv.core.data.model.BrowseJump>, current: String?, modifier: Modifier = Modifier, onJump: (com.streamhub.tv.core.data.model.BrowseJump) -> Unit) {
    Column(
        modifier.fillMaxHeight().width(if (jumps.any { it.label.length > 2 }) 54.dp else 26.dp).clip(RoundedCornerShape(13.dp)).background(Color(0x1FFFFFFF)).padding(vertical = 4.dp).testTag("jump-rail"),
        verticalArrangement = Arrangement.SpaceEvenly,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        jumps.forEach { j ->
            val source = remember { MutableInteractionSource() }
            val focused by source.collectIsFocusedAsState()
            val here = j.label == current
            Text(
                j.label,
                style = Look.Small.copy(color = if (focused) Look.Ink else if (here) Look.Accent else Color.White, fontSize = 10.sp),
                textAlign = TextAlign.Center,
                maxLines = 1,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp).clip(CircleShape)
                    .background(if (focused) Color.White else Color.Transparent)
                    .clickable(source, null) { onJump(j) }
                    .semantics { contentDescription = "Jump to ${j.label}"; selected = here }
                    .testTag("jump:${j.label}"),
            )
        }
    }
}

/** A slot whose page has not arrived yet: focusable, so the D-pad walks through it like a poster. */
@Composable
private fun PlaceholderCard(modifier: Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Column(modifier.width(Look.PosterW).clickable(source, null) {}) {
        Box(Modifier.size(Look.PosterW, Look.PosterH).border(if (focused) 2.5.dp else 0.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(Look.CardRadius + 2.dp))
            .clip(RoundedCornerShape(Look.CardRadius)).background(Color(0xFF22252C)))
        Box(Modifier.padding(top = 8.dp).size(80.dp, 9.dp).clip(CircleShape).background(Color(0xFF22252C)).align(Alignment.CenterHorizontally))
    }
}

@Composable
private fun RemovedCard(tile: Tile, modifier: Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Column(modifier.width(Look.PosterW).clickable(source, null) {}.semantics { contentDescription = "${tile.title}, removed from the library" }) {
        Box(Modifier.size(Look.PosterW, Look.PosterH).border(if (focused) 2.5.dp else 1.dp, if (focused) Color.White else Color(0x33FFFFFF), RoundedCornerShape(Look.CardRadius)), contentAlignment = Alignment.Center) {
            Text("Removed from library", style = Look.Small, textAlign = TextAlign.Center, modifier = Modifier.padding(10.dp))
        }
        Text(tile.title, style = Look.Caption.copy(color = Look.Dim), maxLines = 1, overflow = Look.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
    }
}

@Composable
internal fun PosterSkeleton() {
    Row(Modifier.padding(start = Look.ContentStart, top = 6.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        repeat(6) { Box(Modifier.size(Look.PosterW, Look.PosterH).clip(RoundedCornerShape(Look.CardRadius)).background(Color(0xFF22252C))) }
    }
}

// ---- Recommended: the shelves ----

@Composable
private fun Shelves(state: LibraryUi, memory: FocusMemory, onOpen: (Tile) -> Unit, onMenu: (Tile) -> Unit, onSeeAll: (String) -> Unit) {
    val shelves = state.shelves ?: run { PosterSkeleton(); return }
    val listState = rememberLazyListState()
    // The focused row keeps its title in view under the bar.
    com.streamhub.tv.core.ui.focus.PivotScroll(36.dp) {
        LazyColumn(state = listState, contentPadding = PaddingValues(top = 6.dp, bottom = 80.dp), verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxSize().testTag("shelves")) {
            items(shelves, key = { it.name }) { s ->
                CardRow(s.name, "shelf:${s.name}", s.items, CardLayout.Poster, memory, onFocus = {}, onOpen = onOpen, onMenu = onMenu, count = s.count,
                    onSeeAll = if (s.count > s.items.size || s.browsePath != null) ({ onSeeAll(s.name) }) else null)
            }
        }
    }
}

// ---- Categories: genres and collections as tiles ----

@Composable
private fun Categories(state: LibraryUi, memory: FocusMemory, onGenre: (String) -> Unit, onCategory: (String) -> Unit) {
    if (state.genres.isEmpty() && state.categories.isEmpty()) {
        Text("This library has no genres or categories yet.", style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart, top = 12.dp))
        return
    }
    LazyVerticalGrid(
        GridCells.Adaptive(150.dp),
        contentPadding = PaddingValues(start = Look.ContentStart, end = 40.dp, top = 6.dp, bottom = 60.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize().testTag("categories"),
    ) {
        if (state.genres.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Text("Genres", style = Look.RowTitle) }
        items(state.genres, key = { "g:${it.name}" }) { g -> CategoryTile(capital(g.name), g.count, Modifier.remembered(memory, "cat:g:${g.name}")) { onGenre(g.name) } }
        if (state.categories.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Text("Collections", style = Look.RowTitle, modifier = Modifier.padding(top = 8.dp)) }
        items(state.categories, key = { "c:${it.name}" }) { c -> CategoryTile(c.name, c.count, Modifier.remembered(memory, "cat:c:${c.name}")) { onCategory(c.name) } }
    }
}

/** A genre's colour from its name, so the same genre always has the same tile. */
internal fun hueOf(name: String): Float = ((name.lowercase().fold(0) { h, c -> (h * 31 + c.code) and 0x7fffffff }) % 360).toFloat()

@Composable
private fun CategoryTile(name: String, count: Int, modifier: Modifier, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val h = hueOf(name)
    val a = Color.hsl(h, 0.62f, 0.42f)
    val b = Color.hsl((h + 24) % 360, 0.66f, 0.26f)
    Box(
        modifier.height(72.dp).fillMaxWidth()
            .border(if (focused) 2.5.dp else 0.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(10.dp))
            .padding(if (focused) 3.dp else 0.dp)
            .clip(RoundedCornerShape(8.dp)).background(Brush.linearGradient(listOf(a, b)))
            .clickable(source, null, onClick = onClick)
            .semantics { contentDescription = "$name, $count titles" }
            .testTag("category:$name")
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(name, style = Look.Caption.copy(fontSize = 13.sp), maxLines = 2, overflow = Look.Ellipsis, modifier = Modifier.align(Alignment.TopStart))
        Text(String.format(Locale.getDefault(), "%,d", count), style = Look.Small.copy(color = Color.White.copy(alpha = 0.8f)), modifier = Modifier.align(Alignment.BottomEnd))
    }
}

// ---- The drawers ----

@Composable
internal fun SortDrawer(f: LibraryFilters, actions: LibraryActions, onClose: () -> Unit) {
    SidePanel("Sort", onClose, tag = "sort-drawer") { first ->
        PanelSection("Sort by")
        LibrarySort.entries.forEachIndexed { i, s ->
            PanelRow(s.label, { actions.sort(s) }, if (s == f.sort || (i == 0 && LibrarySort.entries.none { it == f.sort })) Modifier.focusRequester(first) else Modifier, checkable = true, checked = s == f.sort)
        }
        PanelSection("Direction")
        SortOrder.entries.forEach { o -> PanelRow(f.sort.direction(o), { actions.order(o) }, icon = if (o == SortOrder.Asc) Icons.ArrowUp else Icons.ArrowDown, checked = f.effectiveOrder == o, checkable = true) }
        Spacer(Modifier.height(8.dp))
        PanelRow("Done", onClose, icon = Icons.Check)
    }
}

/** The Filter drawer's pages: the groups, or one group's choices. */
enum class FilterPage { Main, Category, Genre, Source, Language }

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun FilterDrawer(state: LibraryUi, actions: LibraryActions, onClose: () -> Unit, initialPage: FilterPage = FilterPage.Main, onUnlockAdult: () -> Unit = {}) {
    var page by remember { mutableStateOf(initialPage) }
    var cameFrom by remember { mutableStateOf<FilterPage?>(null) }
    val back = { cameFrom = page; page = FilterPage.Main }
    val f = state.filters
    SidePanel(
        if (page == FilterPage.Main) "Filter" else page.name, onClose, tag = "filter-drawer", width = 320.dp,
        onLeft = if (page == FilterPage.Main) null else back, focusKey = page,
    ) { first ->
        when (page) {
            FilterPage.Main -> {
                val active = state.active
                if (active.isNotEmpty()) {
                    PanelSection("In force")
                    FlowRow(Modifier.padding(horizontal = 8.dp, vertical = 2.dp).testTag("filter-chips"), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        active.forEach { a -> GlassChip(a.text, { actions.remove(a.id) }, trailing = Icons.Close, description = "Remove filter ${a.text}") }
                    }
                    PanelRow("Clear all", actions.clear, icon = Icons.Close)
                }
                PanelSection("Show only")
                fun opener(p: FilterPage) = if (cameFrom == p || (cameFrom == null && p == FilterPage.Category)) Modifier.focusRequester(first) else Modifier
                PanelRow("Category", { page = FilterPage.Category }, opener(FilterPage.Category), detail = state.category.ifEmpty { "All" }, chevron = true)
                PanelRow("Genre", { page = FilterPage.Genre }, opener(FilterPage.Genre), detail = f.genre.ifEmpty { null }?.let(::capital) ?: "All", chevron = true)
                if (state.sources.size > 1) PanelRow("Source", { page = FilterPage.Source }, opener(FilterPage.Source),
                    detail = state.sources.firstOrNull { it.first == f.source }?.second ?: "All", chevron = true)
                if (state.languageOffered) PanelRow("Language", { page = FilterPage.Language }, opener(FilterPage.Language), detail = languageLabel(f.language, state.languageNames), chevron = true)
                if (state.adultOffered) {
                    PanelSection("Adult titles")
                    if (state.adultUnlocked) PanelRow("Lock adult titles", actions.lockAdult, icon = Icons.Lock)
                    else PanelRow("Unlock adult titles", onUnlockAdult, icon = Icons.Lock)
                    PanelNote(if (state.adultUnlocked) "Shown on this device until you lock them, four hours at most." else "Hidden. Your PIN shows them on this device for four hours.")
                }
                if (state.saving) PanelNote("Saving filters…") else state.prefsError?.let { PanelNote(it, color = Danger) }
                Spacer(Modifier.height(8.dp))
                PanelRow("Done", onClose, icon = Icons.Check)
            }
            FilterPage.Category -> Choices(listOf("" to "All categories") + state.categories.map { it.name to it.name }, state.category, state.categories.associate { it.name to it.count }, first) { actions.category(it); back() }
            FilterPage.Genre -> Choices(listOf("" to "All genres") + state.genres.map { it.name to capital(it.name) }, f.genre, state.genres.associate { it.name to it.count }, first) { actions.genre(it); back() }
            FilterPage.Source -> Choices(listOf("" to "All sources") + state.sources, f.source, emptyMap(), first) { actions.source(it); back() }
            FilterPage.Language -> {
                val opts = buildList {
                    if (state.profileLanguages.isNotEmpty()) add("mine" to "My languages")
                    add("eng" to "English"); add("all" to "All languages")
                    state.languages.orEmpty().filter { it.code != "eng" }.forEach { add(it.code to it.name) }
                }
                Choices(opts, f.language, state.languages.orEmpty().associate { it.code to it.count }, first) { actions.language(it); back() }
            }
        }
    }
}

@Composable
private fun Choices(options: List<Pair<String, String>>, current: String, counts: Map<String, Int>, first: FocusRequester, onPick: (String) -> Unit) {
    val focusOn = options.indexOfFirst { it.first == current }.takeIf { it >= 0 } ?: 0
    options.forEachIndexed { i, (id, label) ->
        PanelRow(label, { onPick(id) }, if (i == focusOn) Modifier.focusRequester(first) else Modifier, checkable = true, checked = id == current,
            detail = counts[id]?.let { String.format(Locale.getDefault(), "%,d", it) })
    }
}

package com.streamhub.tv.feature.browse

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.Tile
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Year
import java.util.Locale
import javax.inject.Inject

/*
 * Discover: the wider catalogue of a section (the metadata provider's titles, ones the household's
 * sources do not have yet included), as web-app/src/screens/Discover.tsx: sort, year, languages and
 * source, saved per person in `discoverFilters.v1.{section}`; the list grows as it is scrolled.
 */

data class DiscoverUi(
    val section: String = "",
    val ready: Boolean = false,
    val filters: DiscoverFilters = DiscoverFilters(),
    val tiles: List<Tile> = emptyList(),
    val page: Int = 0,
    val more: Boolean = true,
    val loading: Boolean = false,
    /** Pages in a row that brought nothing new (a restricted profile): after [EMPTY_RUN] the list stops reaching on its own. */
    val emptyRun: Int = 0,
    val total: Int? = null,
    val note: String? = null,
    val error: String? = null,
    val sources: List<Pair<String, String>> = emptyList(),
    val profileLanguages: List<String> = emptyList(),
) {
    /** Loading by itself stops after a run of empty pages; "Look further" asks again. */
    val reaching: Boolean get() = more && error == null && emptyRun < EMPTY_RUN

    companion object {
        const val EMPTY_RUN = 3
        const val LAST_PAGE = 500
    }
}

@HiltViewModel
class DiscoverViewModel @Inject constructor(private val source: BrowseSource) : ViewModel() {
    private val _state = MutableStateFlow(DiscoverUi())
    val state: StateFlow<DiscoverUi> = _state.asStateFlow()
    private var job: Job? = null
    private var profile: String? = null

    fun load(section: String) {
        viewModelScope.launch {
            val who = runCatching { source.profileId() }.getOrNull()
            if (_state.value.section == section && _state.value.ready && who == profile) return@launch
            profile = who
            val languages = runCatching { source.profileLanguages() }.getOrDefault(emptyList())
            val saved = runCatching { DiscoverFilters.fromJson(source.preference(discoverPrefKey(section))) }.getOrNull()
            _state.value = DiscoverUi(section, ready = true, filters = saved ?: DiscoverFilters(), profileLanguages = languages)
            viewModelScope.launch { val s = runCatching { source.librarySources() }.getOrDefault(emptyList()); _state.update { it.copy(sources = s) } }
            restart()
        }
    }

    fun update(edit: (DiscoverFilters) -> DiscoverFilters) {
        val s = _state.value
        val next = edit(s.filters)
        if (next == s.filters) return
        _state.update { it.copy(filters = next) }
        viewModelScope.launch { runCatching { source.savePreference(discoverPrefKey(s.section), next.toJson()) } }
        restart()
    }

    fun reset() = update { DiscoverFilters() }

    private fun restart() {
        job?.cancel()
        _state.update { it.copy(tiles = emptyList(), page = 0, more = true, emptyRun = 0, total = null, error = null, loading = false) }
        more()
    }

    /** The next page, as focus nears the end (or "Look further" after a run of empty pages). */
    fun more(force: Boolean = false) {
        val s = _state.value
        if (!s.ready || s.loading || !s.more || s.page >= DiscoverUi.LAST_PAGE) return
        if (!force && !s.reaching && s.page > 0) return
        _state.update { it.copy(loading = true, emptyRun = if (force) 0 else it.emptyRun) }
        val filters = s.filters.query(s.profileLanguages)
        job = viewModelScope.launch {
            try {
                val p = source.discoverPage(s.section, filters, s.page + 1)
                _state.update {
                    val seen = it.tiles.mapTo(HashSet()) { t -> t.id }
                    val fresh = p.tiles.filter { t -> seen.add(t.id) }
                    it.copy(tiles = it.tiles + fresh, page = p.page, more = p.hasMore, loading = false, total = it.total ?: p.total,
                        emptyRun = if (fresh.isEmpty()) it.emptyRun + 1 else 0, note = p.coverageNote, error = null)
                }
                if (_state.value.tiles.isEmpty() && _state.value.reaching) more()
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = ApiErrors.describe(e).body) }
            }
        }
    }
}

private enum class DiscoverPick { Sort, Year, Language, Source }

/** Discover inside a library screen (its fourth tab). */
@Composable
internal fun DiscoverPane(vm: DiscoverViewModel, section: String, memory: FocusMemory, onOpen: (Tile) -> Unit, onMenu: (Tile) -> Unit, active: Boolean, mayFocus: () -> Boolean = { true }) {
    LaunchedEffect(section) { vm.load(section) }
    val state by vm.state.collectAsStateWithLifecycle()
    DiscoverContent(state, memory, onOpen, onMenu, active, vm::update, { vm.more(it) }, vm::reset, mayFocus)
}

@Composable
internal fun DiscoverContent(
    state: DiscoverUi, memory: FocusMemory, onOpen: (Tile) -> Unit, onMenu: (Tile) -> Unit, active: Boolean,
    onChange: ((DiscoverFilters) -> DiscoverFilters) -> Unit, onMore: (Boolean) -> Unit, onReset: () -> Unit,
    /** False while something of the screen has focus (the Discover tab just chosen): it stays there. */
    mayFocus: () -> Boolean = { true },
) {
    var pick by remember { mutableStateOf<DiscoverPick?>(null) }
    val openers = remember { DiscoverPick.entries.associateWith { FocusRequester() } }
    val scope = rememberCoroutineScope()
    val grid = rememberLazyGridState()
    val f = state.filters
    val close: () -> Unit = { val was = pick; pick = null; if (was != null) scope.launch { focusSoon(openers.getValue(was)) } }
    Box(Modifier.fillMaxSize().testTag("discover")) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(start = Look.ContentStart, end = 40.dp, top = 10.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                GlassChip(f.sort.label, { pick = DiscoverPick.Sort }, Modifier.focusRequester(openers.getValue(DiscoverPick.Sort)), icon = Icons.Sort, trailing = Icons.ChevronDown)
                GlassChip(f.year.ifEmpty { "Any year" }, { pick = DiscoverPick.Year }, Modifier.focusRequester(openers.getValue(DiscoverPick.Year)), trailing = Icons.ChevronDown, selected = f.year.isNotEmpty())
                GlassChip(if (f.language == "mine") "My languages" else "All languages", { pick = DiscoverPick.Language }, Modifier.focusRequester(openers.getValue(DiscoverPick.Language)), trailing = Icons.ChevronDown)
                if (state.sources.size > 1) GlassChip(state.sources.firstOrNull { it.first == f.source }?.second ?: "All sources", { pick = DiscoverPick.Source },
                    Modifier.focusRequester(openers.getValue(DiscoverPick.Source)), trailing = Icons.ChevronDown, selected = f.source.isNotEmpty())
                if (f.changed) GlassChip("Clear all", onReset)
                Spacer(Modifier.weight(1f))
                state.total?.let { Text(String.format(Locale.getDefault(), "%,d titles", it), style = Look.Info) }
            }
            Text("Titles from the wider catalog, including ones your sources do not have yet.", style = Look.Small, modifier = Modifier.padding(start = Look.ContentStart, bottom = 6.dp))
            when {
                state.tiles.isEmpty() && state.error != null -> Column(Modifier.padding(start = Look.ContentStart), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(state.error, style = Look.Body); GlassChip("Try again", { onMore(true) })
                }
                state.tiles.isEmpty() && (state.loading || !state.ready) -> PosterSkeleton()
                state.tiles.isEmpty() -> Text("Nothing matches these filters.", style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart))
                else -> LazyVerticalGrid(
                    GridCells.Adaptive(Look.PosterW + 4.dp), state = grid,
                    contentPadding = PaddingValues(start = Look.ContentStart, end = 40.dp, bottom = 60.dp, top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier.fillMaxSize().focusRestorer().testTag("discover-grid"),
                ) {
                    itemsIndexed(state.tiles, key = { _, t -> t.id }) { i, t ->
                        if (i >= state.tiles.size - 18) LaunchedEffect(state.tiles.size) { onMore(false) }
                        PosterCard(t, onOpen, onFocus = {}, Modifier.remembered(memory, "discover/${t.id}"), captioned = true, onMenu = onMenu)
                    }
                    if (!state.reaching && state.more && state.error == null) item(span = { GridItemSpan(maxLineSpan) }) {
                        Box(Modifier.padding(top = 8.dp)) { GlassChip("Look further", { onMore(true) }) }
                    }
                    state.note?.let { note -> item(span = { GridItemSpan(maxLineSpan) }) { Text(note, style = Look.Small, modifier = Modifier.padding(top = 8.dp)) } }
                }
            }
        }
        AnimatedVisibility(pick != null, Modifier.align(Alignment.CenterEnd),
            enter = fadeIn(tween(120)) + slideInHorizontally(tween(180)) { it / 4 }, exit = fadeOut(tween(100)) + slideOutHorizontally(tween(140)) { it / 4 }) {
            val p = pick ?: return@AnimatedVisibility
            val (title, options, current) = when (p) {
                DiscoverPick.Sort -> Triple("Sort", DiscoverSort.entries.map { it.key to it.label }, f.sort.key)
                DiscoverPick.Year -> Triple("Year", DiscoverFilters.years(Year.now().value).map { it to it.ifEmpty { "Any year" } }, f.year)
                DiscoverPick.Language -> Triple("Languages", listOf("mine" to "My languages", "all" to "All languages"), f.language)
                DiscoverPick.Source -> Triple("Source", listOf("" to "All sources") + state.sources, f.source)
            }
            SidePanel(title, close, tag = "discover-$title", subtitle = if (p == DiscoverPick.Language || p == DiscoverPick.Source) "Only changes which titles are marked as playable here." else null) { first ->
                val focusOn = options.indexOfFirst { it.first == current }.coerceAtLeast(0)
                options.forEachIndexed { i, (id, label) ->
                    PanelRow(label, {
                        onChange { cur ->
                            when (p) {
                                DiscoverPick.Sort -> cur.copy(sort = DiscoverSort.entries.first { it.key == id })
                                DiscoverPick.Year -> cur.copy(year = id)
                                DiscoverPick.Language -> cur.copy(language = id)
                                DiscoverPick.Source -> cur.copy(source = id)
                            }
                        }
                        close()
                    }, if (i == focusOn) Modifier.focusRequester(first) else Modifier, checkable = true, checked = id == current)
                }
            }
        }
    }
    LaunchedEffect(state.tiles.isNotEmpty(), active) {
        if (!active || state.tiles.isEmpty() || pick != null) return@LaunchedEffect
        kotlinx.coroutines.yield()
        if (!mayFocus()) return@LaunchedEffect
        if (!memory.restore()) memory.request("discover/${state.tiles.first().id}")
    }
}

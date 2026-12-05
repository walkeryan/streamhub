package com.streamhub.tv.feature.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.RowLayout
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.core.data.model.TitleRecap
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@Module
@InstallIn(SingletonComponent::class)
abstract class BrowseModule {
    @Binds abstract fun source(repo: BrowseRepository): BrowseSource
    @Binds abstract fun preview(backend: HubLivePreviewBackend): LivePreviewBackend
}

/** Home's sections, as the pills at its top. */
enum class HomeTab(val label: String) { Home("Home"), ForYou("For You"), Popular("Popular") }

data class RowModel(val id: String, val title: String, val layout: CardLayout, val tiles: List<Tile>, val browsePath: String? = null)

data class HomeState(
    val tab: HomeTab = HomeTab.Home,
    val rows: List<RowModel> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    /** Home's featured titles (the hub's hero), for the carousel while the hero's buttons have focus. */
    val featured: List<Tile> = emptyList(),
    /** For You: the line over the rows (why these picks). */
    val note: String? = null,
)

/** What a tab shows once loaded. */
data class TabContent(val rows: List<RowModel>, val featured: List<Tile> = emptyList(), val note: String? = null)

/** The hero: the focused title once focus has rested on it, and its detail once that has loaded. */
data class HeroState(val tile: Tile? = null, val detail: TitleDetail? = null)

/** Home's rows as the hub orders them: Continue Watching first, every row with titles, channels as landscape cards. */
fun homeRows(home: com.streamhub.tv.core.data.model.HomeResponse): List<RowModel> =
    home.rows.filter { it.tiles.isNotEmpty() }.map { r ->
        val layout = if (r.layout == RowLayout.LANDSCAPE || r.layout == RowLayout.CHANNEL || r.tiles.all { it.kind == MediaKind.CHANNEL }) CardLayout.Landscape else CardLayout.Poster
        RowModel(r.id, r.title, layout, r.tiles, r.browsePath)
    }

@HiltViewModel
class HomeViewModel @Inject constructor(private val source: BrowseSource, private val lists: ListsSource) : ViewModel() {
    private val _state = MutableStateFlow((source as? BrowseRepository)?.cachedHome().let { h -> HomeState(rows = h?.let(::homeRows).orEmpty(), featured = h?.hero.orEmpty()) })
    val state: StateFlow<HomeState> = _state.asStateFlow()
    private val _hero = MutableStateFlow(HeroState())
    val hero: StateFlow<HeroState> = _hero.asStateFlow()
    private val cache = HashMap<HomeTab, TabContent>()
    private var loadJob: Job? = null
    private var heroJob: Job? = null

    init { select(HomeTab.Home) }

    fun select(tab: HomeTab, force: Boolean = false) {
        val cached = cache[tab]
        _state.update { it.copy(tab = tab, rows = cached?.rows ?: if (tab == it.tab) it.rows else emptyList(), featured = cached?.featured ?: if (tab == it.tab) it.featured else emptyList(), note = cached?.note ?: if (tab == it.tab) it.note else null, loading = cached == null, error = null) }
        if (cached != null && !force) return
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            try {
                val content = when (tab) {
                    // Rows as the person arranged them on the web (homeRows.v1); the hub does not apply that choice itself.
                    HomeTab.Home -> source.home().let { h -> TabContent(applyRowPrefs(homeRows(h), runCatching { lists.homeRowPrefs() }.getOrDefault(RowPrefs())), h.hero) }
                    HomeTab.ForYou -> source.forYou().let { f -> TabContent(forYouRows(f), note = forYouNote(f)) }
                    else -> TabContent(when (tab) {
                    HomeTab.Popular -> source.popular().mapIndexed { i, (title, tiles) -> RowModel("popular-$i", title, CardLayout.Poster, tiles) }
                    else -> emptyList()
                    })
                }
                val rows = content.rows
                cache[tab] = content
                if (_state.value.tab == tab) _state.update { it.copy(rows = rows, featured = content.featured, note = content.note, loading = false, error = null) }
                if (_hero.value.tile == null) rows.firstOrNull()?.tiles?.firstOrNull()?.let { focus(it, settleMs = 0) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (_state.value.tab == tab) _state.update { it.copy(loading = false, error = ApiErrors.describe(e).body) } }
        }
    }

    /** Progress changed (the player closed) or the profile did: the rows are read again. */
    fun refresh() { cache.clear(); select(_state.value.tab, force = true) }

    /**
     * Focus moved onto [tile]. The hero follows once focus has rested for [settleMs] (a fast run of
     * presses along a row does not redraw it for every card passed), and its detail (synopsis, cast)
     * is read a moment later.
     */
    @OptIn(FlowPreview::class)
    fun focus(tile: Tile, settleMs: Long = HERO_SETTLE_MS) {
        heroJob?.cancel()
        heroJob = viewModelScope.launch {
            if (settleMs > 0) delay(settleMs)
            val cached = (source as? BrowseRepository)?.cachedTitle(tile.id)
            _hero.value = HeroState(tile, cached)
            if (cached != null || tile.kind == MediaKind.CHANNEL) return@launch
            delay(DETAIL_SETTLE_MS)
            val detail = runCatching { source.title(tile.id) }.getOrNull()
            if (_hero.value.tile?.id == tile.id) _hero.value = HeroState(tile, detail)
        }
    }

    companion object {
        const val HERO_SETTLE_MS = 120L
        const val DETAIL_SETTLE_MS = 180L
    }
}

data class TitleState(
    val detail: TitleDetail? = null,
    val seed: Tile? = null,
    val similar: List<Tile> = emptyList(),
    val seasonIndex: Int = 0,
    val episodes: List<Tile> = emptyList(),
    val loading: Boolean = true,
    val error: String? = null,
    /** The full plot behind "Show full plot", for a film or an episode; null until (and unless) the server has one. */
    val recap: TitleRecap? = null,
)

@HiltViewModel
class TitleViewModel @Inject constructor(private val source: BrowseSource) : ViewModel() {
    private val _state = MutableStateFlow(TitleState())
    val state: StateFlow<TitleState> = _state.asStateFlow()
    private var id: String? = null
    private var seasonJob: Job? = null

    fun load(id: String, seed: Tile?) {
        if (this.id == id) return
        this.id = id
        val cached = (source as? BrowseRepository)?.cachedTitle(id)
        _state.value = TitleState(detail = cached, seed = seed, episodes = cached?.episodes.orEmpty(), loading = cached == null)
        reload()
    }

    fun reload() {
        val id = id ?: return
        viewModelScope.launch {
            try {
                val d = source.title(id)
                _state.update { it.copy(detail = d, episodes = d.episodes.ifEmpty { it.episodes }, loading = false, error = null) }
                if (d.episodes.isEmpty() && d.seasons.isNotEmpty()) chooseSeason(seasonToOpen(d))
                if (hasRecap(d.kind) && _state.value.recap?.id != id) loadRecap(id)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(loading = false, error = ApiErrors.describe(e).body) } }
        }
        viewModelScope.launch {
            val similar = runCatching { source.similar(id) }.getOrDefault(emptyList())
            _state.update { it.copy(similar = similar.filter { t -> t.id != id }) }
        }
    }

    /** Asked for after the title (the page never waits for it); a failure just leaves the page without it. */
    private fun loadRecap(id: String) {
        viewModelScope.launch {
            val recap = runCatching { source.recap(id) }.getOrNull()
            if (this@TitleViewModel.id == id && recap != null) _state.update { it.copy(recap = recap) }
        }
    }

    fun chooseSeason(index: Int) {
        val season = _state.value.detail?.seasons?.getOrNull(index) ?: return
        _state.update { it.copy(seasonIndex = index) }
        seasonJob?.cancel()
        seasonJob = viewModelScope.launch {
            val eps = runCatching { source.title(season.id).episodes }.getOrDefault(emptyList())
            if (_state.value.seasonIndex == index) _state.update { it.copy(episodes = eps) }
        }
    }

    /** The season with something in progress, else the first. */
    private fun seasonToOpen(d: TitleDetail): Int = d.seasons.indexOfFirst { (it.progressPct ?: 0.0) in 0.01..99.0 }.takeIf { it >= 0 } ?: 0
}

data class PersonState(val page: PersonPage? = null, val loading: Boolean = true, val error: String? = null)

@HiltViewModel
class PersonViewModel @Inject constructor(private val source: BrowseSource) : ViewModel() {
    private val _state = MutableStateFlow(PersonState())
    val state: StateFlow<PersonState> = _state.asStateFlow()
    private var key: String? = null

    fun load(id: String?, name: String) {
        if (key == "$id|$name") return
        key = "$id|$name"
        viewModelScope.launch {
            try {
                val page = source.person(id, name)
                _state.value = PersonState(page, false, if (page == null) "No details for $name." else null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.value = PersonState(null, false, ApiErrors.describe(e).body) }
        }
    }
}

data class LibraryState(val tiles: List<Tile> = emptyList(), val page: Int = 0, val more: Boolean = true, val loading: Boolean = false, val error: String? = null)

@HiltViewModel
class LibraryViewModel @Inject constructor(private val source: BrowseSource) : ViewModel() {
    private val _state = MutableStateFlow(LibraryState())
    val state: StateFlow<LibraryState> = _state.asStateFlow()
    private var section: String? = null

    fun load(section: String) {
        if (this.section == section) return
        this.section = section
        _state.value = LibraryState()
        more()
    }

    /** The next page, when focus nears the end of what is loaded. */
    fun more() {
        val s = _state.value
        val section = section ?: return
        if (s.loading || !s.more) return
        _state.update { it.copy(loading = true) }
        viewModelScope.launch {
            try {
                val page = source.library(section, s.page + 1)
                _state.update { it.copy(tiles = (it.tiles + page.tiles).distinctBy { t -> t.id }, page = page.page, more = page.more, loading = false, error = null) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(loading = false, more = false, error = ApiErrors.describe(e).body) } }
        }
    }
}

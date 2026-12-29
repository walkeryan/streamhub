package com.streamhub.tv.feature.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.RowLayout
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TitleDetail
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
    }.uniqueBy { it.id }

@HiltViewModel
class HomeViewModel @Inject constructor(private val source: BrowseSource) : ViewModel() {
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
                    HomeTab.Home -> source.home().let { h -> TabContent(applyRowPrefs(homeRows(h), runCatching { rowPrefsOf(source.preference(HOME_ROWS_PREF)) }.getOrDefault(RowPrefs())), h.hero) }
                    HomeTab.ForYou -> source.forYou().let { f -> TabContent(forYouRows(f), note = forYouNote(f)) }
                    else -> TabContent(when (tab) {
                    HomeTab.Popular -> source.popular().mapIndexed { i, (title, tiles) -> RowModel("popular-$i", title, CardLayout.Poster, tiles) }
                    else -> emptyList()
                    })
                }
                // Two rows with one id would stop the app (see uniqueBy).
                val rows = content.rows.uniqueBy { it.id }
                cache[tab] = content.copy(rows = rows)
                if (_state.value.tab == tab) _state.update { it.copy(rows = rows, featured = content.featured, note = content.note, loading = false, error = null) }
                if (_hero.value.tile == null) rows.firstOrNull()?.tiles?.firstOrNull()?.let { focus(it, settleMs = 0) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (_state.value.tab == tab) _state.update { it.copy(loading = false, error = ApiErrors.describe(e).body) } }
        }
    }

    /** Progress changed (the player closed) or the profile did: the rows are read again. */
    fun refresh() { cache.clear(); select(_state.value.tab, force = true) }

    /** The app's refresh count as this model last saw it. It lives with the model, not the screen. */
    private var seenRefresh: Int? = null

    /**
     * The app's refresh count is [key]: it goes up when someone else starts watching or the player
     * closes. The screen can be away when that happens (the "Who's watching?" page, a title page) and
     * comes back new, but this model stays, with the rows it read for the last person. So the count is
     * kept here, and any change since this model last saw it reads the rows again. True when it did, so
     * the screen reads what it keeps beside the rows (banners, a hidden card's Undo) again too.
     */
    fun follow(key: Int): Boolean {
        val last = seenRefresh
        seenRefresh = key
        if (last == null || last == key) return false
        refresh()
        return true
    }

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

    /** The app's refresh count as this model last saw it (see [HomeViewModel.follow]). */
    private var seenRefresh: Int? = null

    /**
     * The app's refresh count is [key]. The page can be away when it goes up (the web app was in front
     * to request this title, the player played it) and comes back new, but this model stays with what
     * it read before. So the count is kept here, and a change since it was last seen reads the title again.
     */
    fun follow(key: Int) {
        val last = seenRefresh
        seenRefresh = key
        if (last != null && last != key) reload()
    }

    fun reload() {
        val id = id ?: return
        viewModelScope.launch {
            try {
                val d = source.title(id)
                _state.update { it.copy(detail = d, episodes = d.episodes.ifEmpty { it.episodes }, loading = false, error = null) }
                if (d.episodes.isEmpty() && d.seasons.isNotEmpty()) chooseSeason(seasonToOpen(d))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(loading = false, error = ApiErrors.describe(e).body) } }
        }
        viewModelScope.launch {
            val similar = runCatching { source.similar(id) }.getOrDefault(emptyList())
            _state.update { it.copy(similar = similar.filter { t -> t.id != id }) }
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

package com.streamhub.tv.feature.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.BrowseJump
import com.streamhub.tv.core.data.model.BrowsePage
import com.streamhub.tv.core.data.model.CatalogFacet
import com.streamhub.tv.core.data.model.LanguageCount
import com.streamhub.tv.core.data.model.Shelf
import com.streamhub.tv.core.data.model.Tile
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

/**
 * Everything a library screen shows. The grid is sparse: [total] slots, of which the pages in [pages]
 * are loaded; a slot past them is a placeholder until its page arrives, so the letter rail can jump
 * anywhere and scrolling back up fills in the pages before it.
 */
data class LibraryUi(
    val section: String = "",
    /** The saved choices have been read (the screen waits for them, as the web app does). */
    val ready: Boolean = false,
    val filters: LibraryFilters = LibraryFilters(),
    val defaults: LibraryFilters = LibraryFilters(),
    /** A shelf's "See all": its category for this visit only, never saved. */
    val linkedCategory: String? = null,
    /** The tab chosen with the pills; null lets the filters decide (see [view]). */
    val chosenTab: LibraryTab? = null,
    val profileLanguages: List<String> = emptyList(),
    /** Null while the first page loads. */
    val total: Int? = null,
    val pageSize: Int = BrowsePage.DEFAULT_PAGE_SIZE,
    val pages: Map<Int, List<Tile>> = emptyMap(),
    /** Bumped when the listing starts over (a new sort or filter): the grid goes back to its top. */
    val generation: Int = 0,
    val jumps: List<BrowseJump> = emptyList(),
    val shelves: List<Shelf>? = null,
    val genres: List<CatalogFacet> = emptyList(),
    val categories: List<CatalogFacet> = emptyList(),
    val languages: List<LanguageCount>? = null,
    val sources: List<Pair<String, String>> = emptyList(),
    val adultOffered: Boolean = false,
    val adultUnlocked: Boolean = false,
    /** Titles the owner took out of the library from this screen: their cards say so. */
    val removed: Set<String> = emptySet(),
    val gridError: String? = null,
    val shelvesError: String? = null,
    val prefsError: String? = null,
    val saving: Boolean = false,
) {
    val category: String get() = linkedCategory ?: filters.category
    val filtered: Boolean get() = filters.isFiltered(defaults) || linkedCategory != null
    /** Shelves when nothing narrower is asked for (and there are shelves), else the grid. */
    val view: LibraryTab get() = chosenTab ?: if (filtered || shelves?.isEmpty() == true || shelvesError != null) LibraryTab.Browse else LibraryTab.Recommended
    val languageOffered: Boolean get() = (languages?.size ?: 0) > 1
    val languageNames: Map<String, String> get() = languages.orEmpty().associate { it.code to it.name }
    val active: List<ActiveFilter> get() = activeFilters(filters, defaults, category, { id -> sources.firstOrNull { it.first == id }?.second }, languageNames)

    fun tileAt(index: Int): Tile? = pages[index / pageSize + 1]?.getOrNull(index % pageSize)

    fun query(adult: Boolean = adultUnlocked): LibraryQuery =
        libraryQuery(filters, profileLanguages, languages?.map { it.code }, linkedCategory, adult)

    /** The jump label of the slot at [index]: the last jump at or before it. */
    fun jumpAt(index: Int): String? = jumps.lastOrNull { it.offset <= index }?.label
}

@HiltViewModel
class LibraryViewModel @Inject constructor(private val source: BrowseSource) : ViewModel() {
    private val _state = MutableStateFlow(LibraryUi())
    val state: StateFlow<LibraryUi> = _state.asStateFlow()
    private var profile: String? = null
    private val loading = HashSet<Int>()
    private var listingJob: Job? = null
    private var facetsJob: Job? = null
    private var shelvesJob: Job? = null
    private val pageJobs = ArrayList<Job>()
    private val saves = Mutex()

    /**
     * Opens [section] (again): its saved choices are read first, then the listing. Opening the same
     * section for the same person keeps what is loaded, so coming back from a title is instant.
     */
    fun load(section: String, linkedCategory: String? = null) {
        viewModelScope.launch {
            val who = runCatching { source.profileId() }.getOrNull()
            val s = _state.value
            if (s.section == section && s.ready && who == profile && (linkedCategory == null || linkedCategory == s.linkedCategory)) return@launch
            profile = who
            val languages = runCatching { source.profileLanguages() }.getOrDefault(emptyList())
            val defaults = LibraryFilters.defaults(languages)
            _state.value = LibraryUi(section = section, defaults = defaults, filters = defaults, profileLanguages = languages, linkedCategory = linkedCategory,
                chosenTab = if (linkedCategory != null) LibraryTab.Browse else null)
            val saved = try {
                LibraryFilters.fromJson(source.preference(libraryPrefKey(section)))
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _state.update { it.copy(prefsError = "Saved filters could not be read: ${ApiErrors.describe(e).body}") }
                null
            }
            val adult = runCatching { source.adultUnlocked() }.getOrDefault(false)
            _state.update { it.copy(filters = saved ?: defaults, ready = true, adultUnlocked = adult) }
            viewModelScope.launch { val list = runCatching { source.librarySources() }.getOrDefault(emptyList()); _state.update { it.copy(sources = list) } }
            reloadLanguagesThenListing()
        }
    }

    /** The adult filter is offered to a holder of watch.adult (the screen knows the permission). */
    fun offerAdult(offered: Boolean) { if (_state.value.adultOffered != offered) _state.update { it.copy(adultOffered = offered) } }

    fun selectTab(tab: LibraryTab) {
        _state.update { it.copy(chosenTab = tab) }
        if (tab == LibraryTab.Recommended && _state.value.shelves == null) loadShelves()
    }

    fun setSort(sort: LibrarySort) = change { it.withSort(sort, _state.value.defaults) }
    fun setOrder(order: SortOrder) = change { it.withOrder(order, _state.value.defaults) }
    fun reverseOrder() = setOrder(if (_state.value.filters.effectiveOrder == SortOrder.Asc) SortOrder.Desc else SortOrder.Asc)
    fun setGenre(genre: String) = change { it.copy(genre = genre) }
    fun setSource(sourceId: String) = change(unlink = true) { it.copy(source = sourceId, category = "") }
    fun setLanguage(language: String) = change { it.copy(language = language) }
    /** A category chosen while a "See all" link is in force replaces the link, as on the web, and is not saved. */
    fun setCategory(category: String) {
        if (_state.value.linkedCategory != null) {
            _state.update { it.copy(linkedCategory = category.ifEmpty { null }) }
            restartListing()
        } else change { it.copy(category = category) }
    }
    fun removeFilter(id: String) {
        if (id == "category" && _state.value.linkedCategory != null) { setCategory(""); return }
        change(unlink = id == "source") { it.without(id, _state.value.defaults) }
    }
    fun clearAll() = change(unlink = true) { _state.value.defaults }

    /** A genre or collection tile of Categories: lists its titles in the grid. */
    fun pickGenre(genre: String) { _state.update { it.copy(chosenTab = LibraryTab.Browse) }; change(unlink = true, keepTab = true) { it.copy(genre = genre, category = "") } }
    fun pickCategory(category: String) { _state.update { it.copy(chosenTab = LibraryTab.Browse) }; change(unlink = true, keepTab = true) { it.copy(category = category, genre = "") } }
    /** A shelf's "See all": its category for this visit, in the grid. */
    fun seeAll(shelf: String) {
        _state.update { it.copy(linkedCategory = shelf, chosenTab = LibraryTab.Browse) }
        restartListing()
    }

    /** Applies a change to the saved choices: saved for this person and section, then the listing starts over. */
    private fun change(unlink: Boolean = false, keepTab: Boolean = false, edit: (LibraryFilters) -> LibraryFilters) {
        val before = _state.value
        val next = edit(before.filters)
        if (next == before.filters && !(unlink && before.linkedCategory != null)) return
        // A filter set from Recommended asks for the grid.
        _state.update {
            it.copy(filters = next, linkedCategory = if (unlink) null else it.linkedCategory,
                chosenTab = if (!keepTab && it.chosenTab == LibraryTab.Recommended) null else it.chosenTab)
        }
        save(before.section, next)
        if (next.source != before.filters.source || next.language != before.filters.language) reloadLanguagesThenListing() else restartListing()
    }

    private fun save(section: String, f: LibraryFilters) {
        _state.update { it.copy(saving = true) }
        viewModelScope.launch {
            // One write at a time, in order, as the web app serializes its preference writes.
            saves.withLock {
                try {
                    source.savePreference(libraryPrefKey(section), f.toJson())
                    _state.update { it.copy(saving = false, prefsError = null) }
                } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    _state.update { it.copy(saving = false, prefsError = "Filters could not be saved: ${ApiErrors.describe(e).body}") }
                }
            }
        }
    }

    /** The catalog's languages decide what "My languages" asks for, so they come before the listing. */
    private fun reloadLanguagesThenListing() {
        listingJob?.cancel()
        listingJob = viewModelScope.launch {
            val s = _state.value
            val langs = runCatching { source.libraryLanguages(s.section, s.filters.source.ifEmpty { null }, s.adultUnlocked) }.getOrNull()
            _state.update { it.copy(languages = langs ?: emptyList()) }
            restartListing()
        }
    }

    /** The listing from its first page: count, jumps, facets and (when shown) the shelves. */
    private fun restartListing() {
        pageJobs.forEach { it.cancel() }; pageJobs.clear(); loading.clear()
        _state.update { it.copy(pages = emptyMap(), total = null, jumps = emptyList(), gridError = null, generation = it.generation + 1) }
        ensure(0)
        val s = _state.value
        val q = s.query()
        facetsJob?.cancel()
        facetsJob = viewModelScope.launch {
            launch { val j = runCatching { source.libraryJumps(s.section, q) }.getOrNull(); if (j != null && _state.value.query() == q) _state.update { it.copy(jumps = j.jumps, pageSize = j.pageSize.takeIf { p -> p > 0 } ?: it.pageSize) } }
            launch { val g = runCatching { source.libraryGenres(s.section, q) }.getOrNull(); if (g != null) _state.update { it.copy(genres = g) } }
            launch { val c = runCatching { source.libraryCategories(s.section, q) }.getOrNull(); if (c != null) _state.update { it.copy(categories = c) } }
        }
        _state.update { it.copy(shelves = null, shelvesError = null) }
        val now = _state.value
        if (now.chosenTab == LibraryTab.Recommended || now.chosenTab == null && !now.filtered) loadShelves()
    }

    private fun loadShelves() {
        shelvesJob?.cancel()
        val s = _state.value
        val q = s.query()
        shelvesJob = viewModelScope.launch {
            try {
                val list = source.libraryShelves(s.section, q)
                _state.update { it.copy(shelves = list, shelvesError = null) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _state.update { it.copy(shelves = emptyList(), shelvesError = ApiErrors.describe(e).body) }
            }
        }
    }

    /**
     * The slot at [index] is on screen (or about to be): its page is loaded if it is not, and when it
     * is in the last part of its page the next page is asked for too, so scrolling never waits.
     */
    fun ensure(index: Int) {
        val s = _state.value
        if (!s.ready) return
        val page = index / s.pageSize + 1
        load(page)
        if (index % s.pageSize >= s.pageSize - PREFETCH) load(page + 1)
    }

    private fun load(page: Int) {
        val s = _state.value
        if (page < 1 || page in s.pages || page in loading) return
        val total = s.total
        if (total != null && (page - 1) * s.pageSize >= total) return
        loading += page
        val gen = s.generation
        val q = s.query()
        pageJobs += viewModelScope.launch {
            try {
                val p = source.libraryPage(s.section, q, page)
                if (_state.value.generation != gen) return@launch
                _state.update {
                    val size = p.pageSize?.takeIf { n -> n > 0 } ?: it.pageSize
                    it.copy(pages = it.pages + (page to p.tiles), total = p.total, pageSize = size, gridError = null)
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (_state.value.generation == gen) _state.update { it.copy(gridError = ApiErrors.describe(e).body, total = it.total ?: 0) }
            } finally { loading -= page }
        }
    }

    /** "Try again" after a page failed. */
    fun retry() { _state.update { it.copy(gridError = null) }; if (_state.value.total == 0 && _state.value.pages.isEmpty()) restartListing() }

    /** A card's menu changed something: a title the owner removed shows as removed until restored. */
    fun cardChanged(change: CardChange) {
        when (change) {
            is CardChange.Removed -> _state.update { it.copy(removed = it.removed + change.id) }
            is CardChange.Restored -> _state.update { it.copy(removed = it.removed - change.id) }
            else -> {}
        }
    }

    // ---- Adult titles ----
    fun unlockAdult(pin: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            try {
                source.unlockAdult(pin)
                _state.update { it.copy(adultUnlocked = true) }
                onResult(null)
                reloadLanguagesThenListing()
            } catch (e: CancellationException) { throw e } catch (e: Exception) { onResult(ApiErrors.describe(e).body) }
        }
    }

    fun lockAdult() {
        viewModelScope.launch {
            runCatching { source.lockAdult() }
            _state.update { it.copy(adultUnlocked = false) }
            reloadLanguagesThenListing()
        }
    }

    companion object {
        /** Within this many slots of a page's end, the next page is asked for. */
        const val PREFETCH = 24
    }
}

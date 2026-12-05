package com.streamhub.tv.feature.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.SearchMatch
import com.streamhub.tv.core.data.model.SearchProgramme
import com.streamhub.tv.core.data.model.SearchResponse
import com.streamhub.tv.core.data.model.Tile
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What a search found, in the rows the screen shows. */
data class SearchResults(
    val q: String,
    val broadcasts: List<SearchProgramme> = emptyList(),
    val channels: List<Channel> = emptyList(),
    val movies: List<Tile> = emptyList(),
    val shows: List<Tile> = emptyList(),
    val people: List<SearchMatch> = emptyList(),
) {
    val empty: Boolean get() = broadcasts.isEmpty() && channels.isEmpty() && movies.isEmpty() && shows.isEmpty() && people.isEmpty()
}

data class SearchState(
    /** What is typed, trailing space and all. */
    val text: String = "",
    val results: SearchResults? = null,
    /** A query is on its way (the results shown, if any, answer an earlier one). */
    val loading: Boolean = false,
    /** The provider's titles and people are still on their way. */
    val discovering: Boolean = false,
    val error: String? = null,
    val recent: List<String> = emptyList(),
    val popular: List<Tile> = emptyList(),
) {
    val query: String get() = text.trim()
    val asked: Boolean get() = query.length >= MIN_QUERY

    companion object { const val MIN_QUERY = 2 }
}

/**
 * Search, as the web app asks it: every query twice, what the hub holds first (shown as soon as it
 * lands), then with the metadata provider's titles and people, whose new titles join the end of the
 * rows. Typing waits [DEBOUNCE_MS] after the last key; a newer query cancels an older one, and an
 * answer to an older query never replaces a newer one.
 */
fun searchResults(q: String, local: SearchResponse, full: SearchResponse?): SearchResults {
    val have = local.titles.map { it.id }.toSet()
    val named = full?.discovered?.toSet()
    val added = full?.titles.orEmpty().filter { it.id !in have && (named == null || it.id in named) }
    val titles = local.titles + added
    return SearchResults(
        q = q,
        broadcasts = local.programmes,
        channels = local.channels,
        movies = titles.filter { it.kind == MediaKind.MOVIE || it.kind == MediaKind.VOD },
        shows = titles.filter { it.kind == MediaKind.SHOW || it.kind == MediaKind.SERIES },
        people = full?.actors.orEmpty(),
    )
}

@HiltViewModel
class SearchViewModel @Inject constructor(private val source: BrowseSource) : ViewModel() {
    private val _state = MutableStateFlow(SearchState())
    val state: StateFlow<SearchState> = _state.asStateFlow()
    private var job: Job? = null

    init {
        viewModelScope.launch { _state.update { it.copy(recent = runCatching { source.recentSearches() }.getOrDefault(emptyList())) } }
        viewModelScope.launch { _state.update { it.copy(popular = runCatching { source.popularSearches() }.getOrDefault(emptyList())) } }
    }

    fun type(text: String) {
        val next = text.take(MAX_TEXT)
        if (next == _state.value.text) return
        val before = _state.value.query
        _state.update { it.copy(text = next) }
        if (next.trim() != before) ask()
    }

    fun key(c: Char) = type(_state.value.text + c)
    fun space() { val t = _state.value.text; if (t.isNotEmpty() && !t.endsWith(' ')) type("$t ") }
    fun delete() = type(_state.value.text.dropLast(1))
    fun clear() = type("")

    private fun ask() {
        job?.cancel()
        val q = _state.value.query
        if (q.length < SearchState.MIN_QUERY) {
            _state.update { it.copy(results = null, loading = false, discovering = false, error = null) }
            return
        }
        _state.update { it.copy(loading = true, error = null) }
        job = viewModelScope.launch {
            delay(DEBOUNCE_MS)
            val local = try { source.search(q, discover = false) } catch (e: CancellationException) { throw e } catch (e: Exception) { null.also { _ -> _state.update { it.copy(error = ApiErrors.describe(e).body) } } }
            if (local != null) _state.update { it.copy(results = searchResults(q, local, null), loading = false, discovering = true) }
            val full = try { source.search(q, discover = true) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            _state.update {
                when {
                    local != null -> it.copy(results = searchResults(q, local, full), loading = false, discovering = false)
                    full != null -> it.copy(results = searchResults(q, full, null).copy(people = full.actors), loading = false, discovering = false, error = null)
                    else -> it.copy(loading = false, discovering = false)
                }
            }
        }
    }

    /** A query that led somewhere is worth offering again; the letters typed on the way to it are not. */
    fun remember() {
        val q = _state.value.query.takeIf { it.length >= SearchState.MIN_QUERY } ?: return
        val next = (listOf(q) + _state.value.recent.filter { it != q }).take(MAX_RECENT)
        _state.update { it.copy(recent = next) }
        viewModelScope.launch { runCatching { source.saveRecentSearches(next) } }
    }

    fun forget(term: String) {
        val next = _state.value.recent - term
        _state.update { it.copy(recent = next) }
        viewModelScope.launch { runCatching { source.saveRecentSearches(next) } }
    }

    fun clearRecent() {
        _state.update { it.copy(recent = emptyList()) }
        viewModelScope.launch { runCatching { source.saveRecentSearches(emptyList()) } }
    }

    companion object {
        const val DEBOUNCE_MS = 250L
        const val MAX_RECENT = 8
        const val MAX_TEXT = 100
    }
}

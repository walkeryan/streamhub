package com.streamhub.tv.feature.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.ChannelGroup
import com.streamhub.tv.core.data.model.LanguageCount
import com.streamhub.tv.core.data.model.LanguageNames
import com.streamhub.tv.core.data.model.Programme
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Live TV's three views, as the pills at its top. */
enum class LiveView(val label: String) { Guide("Guide"), WhatsOn("What's On"), Channels("Channels") }

/** One programme of the guide, with its times read once. */
data class GuideCell(val programme: Programme, val start: Long, val stop: Long) {
    val id: String get() = programme.id
    fun onAt(t: Long) = start <= t && stop > t
}

/** A row of What's On: channels with something on now. */
data class OnNowRow(val id: String, val title: String, val channels: List<Channel>)

/** Live TV's Options as the screen offers them: which rows have more than one choice, and what is chosen. */
data class LiveOptions(
    val saved: SavedLive = SavedLive(),
    /** Ready once the saved choices are read: until then the screen does not ask for channels with defaults. */
    val ready: Boolean = false,
    /** The profile's own languages: "My languages" is offered only when it has some. */
    val mine: List<String> = emptyList(),
    val languages: List<LanguageCount> = emptyList(),
    val regionOffered: Boolean = false,
    val sources: List<LiveSourceChoice> = emptyList(),
    /** The guide lists only channels with schedules (the web app's "With schedules"). */
    val scheduledOnly: Boolean = true,
    val error: String? = null,
) {
    /** A language row earns its place only when the catalogue has more than one language. */
    val languageOffered: Boolean get() = languages.size > 1
    val sourceOffered: Boolean get() = sources.size > 1

    /** What Options changed from the usual, for the line beside the pills. */
    fun notes(view: LiveView): List<String> = listOfNotNull(
        "All channels".takeIf { view == LiveView.Guide && !scheduledOnly },
        saved.source.takeIf { it.isNotBlank() }?.let { id -> sources.firstOrNull { it.id == id }?.name ?: "One source" },
        languageNote(),
        when (saved.country) { "all" -> "All regions"; "und" -> "Unknown region"; else -> null }?.takeIf { regionOffered },
    )

    private fun languageNote(): String? {
        if (!languageOffered) return null
        val usual = if (mine.isNotEmpty()) "mine" else "all"
        if (saved.language == usual) return null
        return when (saved.language) { "mine" -> "My languages"; "all" -> "All languages"; else -> LanguageNames.of(saved.language) }
    }
}

data class LiveState(
    val view: LiveView = LiveView.Guide,
    /** Top-level groups, for the column beside the guide. */
    val groups: List<ChannelGroup> = emptyList(),
    /** Every group, children included: a parent opens to show its children. */
    val allGroups: List<ChannelGroup> = emptyList(),
    val filter: LiveFilter = LiveFilter(),
    val options: LiveOptions = LiveOptions(),
    /** The channel search, as typed (number keys type into it). */
    val query: String = "",
    val channels: List<Channel> = emptyList(),
    val total: Int? = null,
    val more: Boolean = false,
    val loading: Boolean = true,
    val error: String? = null,
    /** Programmes by channel id, in time order, within [fromMs]..[toMs]. */
    val cells: Map<String, List<GuideCell>> = emptyMap(),
    val fromMs: Long = 0,
    val toMs: Long = 0,
    /** How far ahead the guide may be extended. */
    val horizonMs: Long = 0,
    val onNow: List<OnNowRow> = emptyList(),
    val onNowLoading: Boolean = false,
    val canRecord: Boolean = false,
    /** Programme id → recording state, for what was scheduled from this screen. */
    val recorded: Map<String, String> = emptyMap(),
    /** Channel id → favourite, as changed from this screen. */
    val favorites: Map<String, Boolean> = emptyMap(),
    /** A short message (what the web app says in a toast). */
    val toast: String? = null,
) {
    fun isFavorite(c: Channel) = favorites[c.id] ?: c.isFavorite
}

/** The guide's opening window: from [BACK_HOURS] before the current half hour to [AHEAD_HOURS] after it. */
fun guideWindow(now: Long): Pair<Long, Long> {
    val slot = now - Math.floorMod(now, SLOT_MS)
    return slot - BACK_HOURS * HOUR_MS to slot + AHEAD_HOURS * HOUR_MS
}

/** The start of the half hour [now] is in: where the guide opens. */
fun slotOf(now: Long): Long = now - Math.floorMod(now, SLOT_MS)

/** [list] as the guide draws it: in time order, only what overlaps the window, no overlaps. */
fun guideCells(list: List<Programme>, from: Long, to: Long): List<GuideCell> {
    val out = ArrayList<GuideCell>()
    list.map { GuideCell(it, epochOf(it.start), epochOf(it.stop)) }.filter { it.stop > from && it.start < to && it.stop > it.start }.sortedBy { it.start }.forEach { c ->
        val last = out.lastOrNull()
        if (last == null || c.start >= last.stop) out += c
        else if (c.stop > last.stop) out += c.copy(start = last.stop)
    }
    return out
}

/** The cell of [cells] on at [t], else the first after it, else the last. */
fun cellAt(cells: List<GuideCell>, t: Long): GuideCell? = cells.firstOrNull { it.onAt(t) } ?: cells.firstOrNull { it.start > t } ?: cells.lastOrNull()

/**
 * The region as the server is asked for it. A region is a choice only when the United States is some,
 * not all or none, of what is listed; when it is not, every region is listed (unless the saved United
 * States is all there is anyway).
 */
fun effectiveCountry(saved: String, domestic: Int?, anywhere: Int?): Pair<String, Boolean> {
    if (domestic == null || anywhere == null) return saved to false
    val offered = domestic in 1 until anywhere
    return (if (offered || (saved == "US" && domestic == anywhere)) saved else "all") to offered
}

/**
 * The languages as the server is asked for them. With one language in the whole catalogue there is
 * no choice, and a filter must not hide that language from a profile that prefers another.
 */
fun effectiveLanguages(saved: String, mine: List<String>, catalogue: List<LanguageCount>): List<String> {
    val chosen = languagesOf(saved, mine)
    if (catalogue.size != 1) return chosen
    val only = catalogue.first().code
    return if (chosen.isNotEmpty() && only !in chosen) emptyList() else chosen
}

const val SLOT_MS = 30 * 60_000L
const val HOUR_MS = 3_600_000L
const val BACK_HOURS = 3
const val AHEAD_HOURS = 9
/** Later hours come in chunks of this many as the selection nears the end of what is loaded… */
const val EXTEND_HOURS = 4
/** …up to a day ahead. */
const val HORIZON_HOURS = 24

@HiltViewModel
class LiveViewModel @Inject constructor(
    private val source: BrowseSource,
    /** The preview's player: the screen shows its picture. */
    val backend: LivePreviewBackend,
    private val live: LiveTvSource,
) : ViewModel() {
    private val _state = MutableStateFlow(LiveState())
    val state: StateFlow<LiveState> = _state.asStateFlow()
    private var loadJob: Job? = null
    private var onNowJob: Job? = null
    private var queryJob: Job? = null
    private var toastJob: Job? = null
    /** Every programme read, by channel, to redraw cells when later hours arrive. */
    private val programmes = HashMap<String, List<Programme>>()
    /** Whether a preview may start now: set by the screen (permissions, the player, the screen being in front). */
    @Volatile var previewAllowed: () -> Boolean = { false }
    val preview = LivePreviewController(viewModelScope, backend, allowed = { previewAllowed() })
    /** The Record panel. */
    val recorder = Recorder(live, viewModelScope) { message, target, state ->
        if (state != null) _state.update { s -> s.copy(recorded = if (state.isEmpty()) s.recorded + (target.programmeId to "cancelled") else s.recorded + (target.programmeId to state)) }
        say(message)
    }
    /** The channel lineup editor. */
    val lineup = LineupModel(live, viewModelScope) { refresh(); say("Channel lineup saved.") }
    /** Start over / Resume of the programme the details are open on (when it is on now). */
    private val _entries = MutableStateFlow<List<EntryChoice>>(emptyList())
    val entries: StateFlow<List<EntryChoice>> = _entries.asStateFlow()
    private var entriesJob: Job? = null

    fun loadEntries(channelId: String?, start: String?) {
        entriesJob?.cancel()
        _entries.value = emptyList()
        if (channelId == null || start == null) return
        entriesJob = viewModelScope.launch {
            _entries.value = entryChoices(runCatching { live.entry(channelId, start) }.getOrNull(), channelId, start)
        }
    }

    /** Region counts, read once: whether Region is a choice. */
    private var domestic: Int? = null
    private var anywhere: Int? = null

    constructor(source: BrowseSource, backend: LivePreviewBackend) : this(source, backend, NoLiveTv)

    init {
        viewModelScope.launch { _state.update { it.copy(canRecord = source.canRecord()) } }
        viewModelScope.launch { start() }
    }

    private suspend fun start() {
        val saved = runCatching { live.savedLive() }.getOrElse { SavedLive() }
        val mine = runCatching { live.profileLanguages() }.getOrDefault(emptyList())
        val languages = async0 { live.channelLanguages() }
        val sources = async0 { live.liveSources() }
        _state.update { it.copy(options = it.options.copy(saved = saved, mine = mine, languages = languages, sources = sources)) }
        val langs = effectiveLanguages(saved.language, mine, languages)
        domestic = runCatching { topCount(live.channelGroups(langs, "US", null)) }.getOrNull()
        anywhere = runCatching { topCount(live.channelGroups(langs, "all", null)) }.getOrNull()
        // The groups first: the saved group is an id, and the list is asked for by its path.
        val all = groupsFor(langs, effectiveCountry(saved.country, domestic, anywhere).first, saved)
        _state.update { it.copy(allGroups = all, groups = all.filter { g -> g.parent == null }) }
        apply(saved, reloadGroups = false)
    }

    private suspend fun groupsFor(langs: List<String>, country: String, saved: SavedLive): List<ChannelGroup> =
        runCatching { live.channelGroups(langs, country, saved.source.ifBlank { null }) }.getOrDefault(emptyList())
            .ifEmpty { runCatching { source.channelGroups() }.getOrDefault(emptyList()) }

    private suspend fun <T> async0(block: suspend () -> List<T>): List<T> = runCatching { block() }.getOrDefault(emptyList())

    private fun topCount(groups: List<ChannelGroup>): Int = groups.filter { it.parent == null }.sumOf { it.channelCount }

    /** The saved choices put into force: the filter the views list by, the groups of that scope. */
    private fun apply(saved: SavedLive, reloadGroups: Boolean) {
        val o = _state.value.options
        val (country, regionOffered) = effectiveCountry(saved.country, domestic, anywhere)
        val langs = effectiveLanguages(saved.language, o.mine, o.languages)
        val groups = _state.value.allGroups
        val group = groups.firstOrNull { it.id == saved.group }
        val filter = LiveFilter(
            group = group?.groupPath,
            favorites = saved.favorites,
            languages = langs,
            country = country,
            sourceId = saved.source.ifBlank { null },
            q = _state.value.query.ifBlank { null },
            scheduledOnly = o.scheduledOnly && _state.value.view == LiveView.Guide,
        )
        _state.update { it.copy(filter = filter, options = it.options.copy(saved = saved, ready = true, regionOffered = regionOffered)) }
        if (reloadGroups) loadGroups(langs, country, saved)
        load()
    }

    private fun loadGroups(langs: List<String>, country: String, saved: SavedLive) {
        viewModelScope.launch {
            val all = groupsFor(langs, country, saved)
            _state.update { it.copy(allGroups = all, groups = all.filter { g -> g.parent == null }) }
        }
    }

    private fun save(saved: SavedLive, reloadGroups: Boolean = false) {
        apply(saved, reloadGroups)
        viewModelScope.launch {
            try { live.saveLive(saved) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(options = it.options.copy(error = ApiErrors.describe(e).body)) } }
        }
    }

    fun show(view: LiveView) {
        val was = _state.value.view
        _state.update { it.copy(view = view) }
        if (view == LiveView.WhatsOn && _state.value.onNow.isEmpty()) loadOnNow()
        // Only the guide keeps to channels with schedules: Channels lists them all.
        val scheduled = _state.value.options.scheduledOnly && view == LiveView.Guide
        if (view != LiveView.WhatsOn && was != view && _state.value.filter.scheduledOnly != scheduled) {
            _state.update { it.copy(filter = it.filter.copy(scheduledOnly = scheduled)) }
            load()
        }
    }

    /** All, Favorites or a group (by its path) was chosen in the column. */
    fun choose(filter: LiveFilter) {
        if (filter.group == _state.value.filter.group && filter.favorites == _state.value.filter.favorites) return
        val group = _state.value.allGroups.firstOrNull { it.groupPath == filter.group }
        save(_state.value.options.saved.copy(group = group?.id ?: filter.group.orEmpty(), favorites = filter.favorites))
    }

    fun setLanguage(language: String) = save(_state.value.options.saved.copy(language = language, group = ""), reloadGroups = true)
    fun setCountry(country: String) = save(_state.value.options.saved.copy(country = country, group = ""), reloadGroups = true)
    fun setSource(id: String) = save(_state.value.options.saved.copy(source = id, group = ""), reloadGroups = true)
    fun setScheduledOnly(on: Boolean) {
        _state.update { it.copy(options = it.options.copy(scheduledOnly = on)) }
        apply(_state.value.options.saved, reloadGroups = false)
    }

    /** The empty list's way out: every filter off. */
    fun clearFilters() {
        _state.update { it.copy(query = "") }
        save(_state.value.options.saved.copy(group = "", source = "", favorites = false))
    }

    /** The channel search: what is typed is asked for once typing pauses. */
    fun search(q: String) {
        _state.update { it.copy(query = q.take(200)) }
        queryJob?.cancel()
        queryJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE_MS)
            val term = _state.value.query.trim().ifBlank { null }
            if (term == _state.value.filter.q) return@launch
            _state.update { it.copy(filter = it.filter.copy(q = term)) }
            load()
        }
    }

    /** Programmes read again (the hour moved on, the player closed). */
    fun refresh() = load(keep = true)

    private fun load(keep: Boolean = false) {
        loadJob?.cancel()
        if (!_state.value.options.ready) return
        val (from, to) = guideWindow(System.currentTimeMillis())
        val horizon = slotOf(System.currentTimeMillis()) + HORIZON_HOURS * HOUR_MS
        val filter = _state.value.filter
        if (!keep) programmes.clear()
        _state.update { if (keep) it.copy(fromMs = from, toMs = to, horizonMs = horizon) else it.copy(channels = emptyList(), cells = emptyMap(), total = null, loading = true, error = null, fromMs = from, toMs = to, horizonMs = horizon) }
        loadJob = viewModelScope.launch { page(filter, 0, keep) }
    }

    /** Focus is on row [row]: the next page of channels comes before it is reached. */
    fun near(row: Int) {
        val s = _state.value
        if (!s.more || s.loading || row < s.channels.size - NEAR_END) return
        _state.update { it.copy(loading = true) }
        loadJob = viewModelScope.launch { page(s.filter, s.channels.size, false) }
    }

    /** The selection reached the last programme loaded: the next hours, up to a day ahead. */
    fun later() {
        val s = _state.value
        if (s.toMs >= s.horizonMs || s.channels.isEmpty()) return
        val from = s.toMs
        val to = minOf(s.horizonMs, s.toMs + EXTEND_HOURS * HOUR_MS)
        _state.update { it.copy(toMs = to) }
        viewModelScope.launch {
            val ids = s.channels.map { it.id }
            val got = HashMap<String, List<Programme>>()
            ids.chunked(PAGE).forEach { chunk -> got += runCatching { source.epg(chunk, from, to) }.getOrDefault(emptyMap()) }
            got.forEach { (id, list) -> programmes[id] = (programmes[id].orEmpty() + list).distinctBy { it.id } }
            val now = _state.value
            _state.update { it.copy(cells = it.cells + ids.associateWith { id -> guideCells(programmes[id].orEmpty(), now.fromMs, now.toMs) }) }
        }
    }

    private suspend fun page(filter: LiveFilter, offset: Int, replace: Boolean) {
        try {
            val list = source.channels(filter, offset, PAGE)
            val s = _state.value
            val epg = runCatching { source.epg(list.channels.map { it.id }, s.fromMs, s.toMs) }.getOrDefault(emptyMap())
            list.channels.forEach { c -> programmes[c.id] = epg[c.id] ?: listOfNotNull(c.now, c.next) }
            val cells = list.channels.associate { c -> c.id to guideCells(programmes[c.id].orEmpty(), s.fromMs, s.toMs) }
            val all = if (offset == 0) list.channels else (s.channels + list.channels).distinctBy { it.id }
            _state.update {
                it.copy(
                    channels = all,
                    total = list.total,
                    cells = if (offset == 0 && replace) cells else it.cells + cells,
                    more = list.channels.size >= PAGE && (list.total == null || all.size < list.total!!),
                    loading = false, error = null,
                )
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { _state.update { it.copy(loading = false, error = ApiErrors.describe(e).body) } }
    }

    private fun loadOnNow() {
        onNowJob?.cancel()
        _state.update { it.copy(onNowLoading = true) }
        onNowJob = viewModelScope.launch {
            val base = _state.value.filter.copy(group = null, favorites = false, scheduledOnly = false)
            val groups = _state.value.groups.take(6)
            val asks = listOf(
                Triple("favorites", "On now on your favorites", base.copy(favorites = true)),
                Triple("all", "Today's live TV for you", base),
            ) + groups.map { Triple("g-${it.id}", "Tune in now: ${it.name}", base.copy(group = it.groupPath)) }
            val now = System.currentTimeMillis()
            val rows = asks.map { (id, title, f) ->
                async { runCatching { source.channels(f, 0, ROW, hasEpg = true).channels }.getOrDefault(emptyList()).let { OnNowRow(id, title, it.filter { c -> c.now?.let { p -> isOn(p.start, p.stop, now) } == true }) } }
            }.map { it.await() }.filter { it.channels.isNotEmpty() }
            _state.update { it.copy(onNow = rows, onNowLoading = false) }
        }
    }

    fun record(cell: GuideCell) {
        viewModelScope.launch {
            val state = try { source.record(cell.programme) } catch (e: CancellationException) { throw e } catch (e: Exception) { "failed:${ApiErrors.describe(e).body}" }
            _state.update { it.copy(recorded = it.recorded + (cell.id to (state ?: "scheduled"))) }
        }
    }

    /** Adds [c] to the profile's favourites, or takes it off. */
    fun toggleFavorite(c: Channel) {
        val now = !_state.value.isFavorite(c)
        _state.update { it.copy(favorites = it.favorites + (c.id to now)) }
        viewModelScope.launch {
            try {
                live.setFavorite(c.id, now)
                say(if (now) "Added ${c.name} to favorites." else "Removed ${c.name} from favorites.")
                if (_state.value.filter.favorites && !now) load()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                _state.update { it.copy(favorites = it.favorites + (c.id to !now)) }
                say(ApiErrors.describe(e).body)
            }
        }
    }

    fun say(message: String) {
        _state.update { it.copy(toast = message) }
        toastJob?.cancel()
        toastJob = viewModelScope.launch { delay(TOAST_MS); _state.update { it.copy(toast = null) } }
    }

    override fun onCleared() { preview.dispose() }

    companion object {
        const val PAGE = 50
        const val ROW = 20
        const val NEAR_END = 12
        const val SEARCH_DEBOUNCE_MS = 300L
        const val TOAST_MS = 3_500L
    }
}

/** The "My channel lineup" editor: this profile's order and hidden channels, a page at a time. */
class LineupModel(private val live: LiveTvSource, private val scope: kotlinx.coroutines.CoroutineScope, private val onSaved: () -> Unit) {
    data class State(
        val open: Boolean = false,
        val term: String = "",
        val hidden: Boolean = false,
        val page: Int = 0,
        val rows: List<Channel> = emptyList(),
        val total: Int = 0,
        val selected: String? = null,
        val loading: Boolean = false,
        val busy: Boolean = false,
        val error: String? = null,
        val confirmReset: Boolean = false,
    ) {
        val pages: Int get() = maxOf(1, (total + LINEUP_PAGE - 1) / LINEUP_PAGE)
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private var job: Job? = null
    private var hiddenCache: List<Channel>? = null

    fun open() { _state.value = State(open = true); hiddenCache = null; load() }
    fun close() { job?.cancel(); _state.value = State() }
    fun search(term: String) { _state.update { it.copy(term = term.take(200), page = 0, selected = null) }; load(debounce = true) }
    fun tab(hidden: Boolean) { _state.update { it.copy(hidden = hidden, page = 0, selected = null) }; load() }
    fun page(delta: Int) { _state.update { it.copy(page = (it.page + delta).coerceIn(0, it.pages - 1), selected = null) }; load() }
    fun select(id: String?) = _state.update { it.copy(selected = if (it.selected == id) null else id) }
    fun askReset(ask: Boolean) = _state.update { it.copy(confirmReset = ask) }

    private fun load(debounce: Boolean = false) {
        job?.cancel()
        _state.update { it.copy(loading = true, error = null) }
        job = scope.launch {
            if (debounce) delay(250)
            val s = _state.value
            try {
                if (s.hidden) {
                    val all = hiddenCache ?: live.hiddenChannels().also { hiddenCache = it }
                    val term = s.term.trim().lowercase()
                    val match = all.filter { term.isEmpty() || it.name.lowercase().contains(term) || it.number.toString() == term }
                    _state.update { it.copy(rows = match.drop(s.page * LINEUP_PAGE).take(LINEUP_PAGE), total = match.size, loading = false) }
                } else {
                    val list = live.lineup(s.term, s.page * LINEUP_PAGE, LINEUP_PAGE)
                    _state.update { it.copy(rows = list.channels, total = list.total ?: list.channels.size, loading = false) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(loading = false, error = ApiErrors.describe(e).body) } }
        }
    }

    /** `top`, `up`, `down`, `hide` or `show` for the selected channel. */
    fun act(action: String) {
        val s = _state.value
        val id = s.selected ?: return
        if (s.busy) return
        change(keepSelection = action != "hide" && action != "show") { live.changeLineup(id, action) }
    }

    fun reset() {
        if (_state.value.busy) return
        change(keepSelection = false, resetView = true) { live.resetLineup() }
    }

    private fun change(keepSelection: Boolean, resetView: Boolean = false, block: suspend () -> Unit) {
        _state.update { it.copy(busy = true, error = null) }
        scope.launch {
            try {
                block()
                hiddenCache = null
                _state.update {
                    val base = it.copy(busy = false, confirmReset = false, selected = if (keepSelection) it.selected else null)
                    if (resetView) base.copy(hidden = false, page = 0, term = "") else base
                }
                onSaved()
                load()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(busy = false, error = "The lineup could not be saved. ${ApiErrors.describe(e).body}") } }
        }
    }

    companion object { const val LINEUP_PAGE = 20 }
}

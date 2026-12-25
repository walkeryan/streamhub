package com.streamhub.tv.feature.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.CatalogFacet
import com.streamhub.tv.core.data.model.LanguageCount
import com.streamhub.tv.core.data.model.NativeSportsFilters
import com.streamhub.tv.core.data.model.Recording
import com.streamhub.tv.core.data.model.SportsChannel
import com.streamhub.tv.core.data.model.SportsEvent
import com.streamhub.tv.core.data.model.SportsFeed
import com.streamhub.tv.core.data.model.SportsKinds
import com.streamhub.tv.core.data.model.SportsMatchup
import com.streamhub.tv.core.data.model.SportsRecording
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale
import javax.inject.Inject

/** One sport's row: its games (live first, then what is to come) and how many the sport has in all. */
data class SportRow(val name: String, val games: List<SportsEvent>, val total: Int)

data class SportsState(
    val ready: Boolean = false,
    val saved: SavedSports = SavedSports(),
    /** The profile's own languages: "My languages" is offered only when it has some. */
    val mine: List<String> = emptyList(),
    val languages: List<LanguageCount> = emptyList(),
    val today: String = "",
    val date: String = "",
    val query: String = "",
    val page: Int = 0,
    val loading: Boolean = true,
    val error: String? = null,
    /** The day's page (GET /sports/events), which also counts the sports for the sport list. Live sport: no replays. */
    val events: List<SportsEvent> = emptyList(),
    val total: Int = 0,
    val sports: List<CatalogFacet> = emptyList(),
    /** Live now's own answer (status=live), once it has come. */
    val liveRow: List<SportsEvent>? = null,
    val rows: List<SportRow> = emptyList(),
    /** The Replays row's own answer (status=replay). */
    val replays: List<SportsEvent> = emptyList(),
    val networks: List<SportsChannel> = emptyList(),
    val library: List<SportsRecording> = emptyList(),
    val libraryTotal: Int = 0,
    val libraryPage: Int = 0,
    val recordings: List<Recording> = emptyList(),
    val canRecord: Boolean = false,
    /** A live game on several channels: which one to watch. */
    val picker: SportsEvent? = null,
    val toast: String? = null,
) {
    /** No sport picked and nothing searched: rows of tiles (Live now, then one row per sport). */
    val rowsView: Boolean get() = saved.sport.isBlank() && query.isBlank()
    val sportTotal: Int get() = sports.sumOf { it.count }
    /** The sport button's words: the picked sport and its count ("All sports · 588", "Football · 78"). A saved sport with no games reads 0. */
    val sportSummary: String get() {
        val count = if (saved.sport.isBlank()) sportTotal.takeUnless { loading && sports.isEmpty() } else sports.firstOrNull { it.name == saved.sport }?.count ?: 0.takeUnless { loading }
        return (if (saved.sport.isBlank()) "All sports" else sportLabel(saved.sport)) + (count?.let { " · $it" } ?: "")
    }
    /** The sport list under "All sports": every sport with games, and the saved one when it has none. */
    val sportChoices: List<CatalogFacet> get() =
        if (saved.sport.isNotBlank() && !loading && sports.none { it.name == saved.sport }) sports + CatalogFacet(saved.sport, 0) else sports
}

/** What the Sports screen lays out, worked out from [SportsState] at [now]. */
data class SportsLayout(
    val live: List<SportsEvent>,
    val alsoOn: List<SportsEvent>,
    val rows: List<SportRow>,
    /** Games still to come, by day (filtered view). */
    val days: List<Pair<String, List<SportsEvent>>>,
    val gameChannels: List<SportsEvent>,
    val next: SportsEvent?,
    /** Replays, apart from the live sport: those on now, then those to come in time order. */
    val replays: List<SportsEvent> = emptyList(),
) {
    val first: SportsEvent? get() = live.firstOrNull() ?: alsoOn.firstOrNull() ?: rows.firstOrNull { it.games.isNotEmpty() }?.games?.first() ?: days.firstOrNull()?.second?.firstOrNull()
}

fun isLive(e: SportsEvent, now: Long) = e.kind != SportsKinds.CHANNEL && epochOf(e.start) <= now && now < epochOf(e.stop)
fun isAhead(e: SportsEvent, now: Long) = e.kind != SportsKinds.CHANNEL && epochOf(e.start) > now
/** Live with the provider's word for it, and not a replay. */
fun confirmedLive(e: SportsEvent, now: Long) = e.liveEvidence && !e.replay && isLive(e, now)

/** The viewer's own calendar day of [ms], as the server's `date` (yyyy-MM-dd). */
fun dayOf(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()
fun moveDay(day: String, delta: Long): String = LocalDate.parse(day).plusDays(delta).toString()
fun dayLabel(day: String, today: String): String = when (day) {
    today -> "Today"
    moveDay(today, 1) -> "Tomorrow"
    else -> LocalDate.parse(day).let { "${it.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())}, ${it.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())} ${it.dayOfMonth}" }
}

/** The classifier's names, as a row or the sport list reads them (the web app's labels). */
fun sportLabel(sport: String): String = when (sport) {
    "American football" -> "Football"; "Football" -> "Other football"; "Combat sports" -> "Boxing & UFC"
    "Motorsport" -> "Racing"; "Sports" -> "More sports"; else -> sport
}

/** "ESPN · Ch 12" for one channel, "3 channels" for several. */
fun channelLine(feeds: List<SportsFeed>): String = if (feeds.size == 1) feeds[0].let { f -> f.channelName + (f.channelNumber?.let { " · Ch $it" } ?: "") } else "${feeds.size} channels"

fun matchupTitle(m: SportsMatchup): String = "${m.away.rank?.let { "#$it " } ?: ""}${m.away.name} at ${m.home.rank?.let { "#$it " } ?: ""}${m.home.name}"
fun eventTitle(e: SportsEvent): String = e.matchup?.let(::matchupTitle) ?: e.title

/** The sides in the order the title names them. */
fun sidesOf(e: SportsEvent): List<String> = listOfNotNull(e.away, e.home).filter(String::isNotBlank).distinct()
    .sortedBy { e.title.indexOf(it).let { i -> if (i < 0) Int.MAX_VALUE else i } }

/** The household's recording of [e], on whichever of its channels it was scheduled. */
fun recordingFor(recordings: List<Recording>, e: SportsEvent): Recording? =
    e.feeds.firstNotNullOfOrNull { f -> recordingOf(recordings, f.channelId, f.programmeStart ?: e.start) }

/** A game's Record panel target: its first feed. */
fun SportsEvent.asRecordTarget(): RecordTarget? {
    val f = feeds.firstOrNull() ?: return null
    return RecordTarget(f.programmeId, f.channelId, f.channelName, eventTitle(this), f.programmeStart ?: start, stop, sport, isSport = true, teams = sidesOf(this), game = true)
}

/** A listing that names its two sides, not a label alone ("College Football", "NFL Tonight"). */
fun namesSides(e: SportsEvent) = !e.home.isNullOrBlank() && !e.away.isNullOrBlank()

/**
 * A row's order: its live games first in the hub's order, then each day in time order, known sides
 * first. Live or to come, a listing that names two sides is ahead of a label alone: the next real game
 * is never pushed off the screen by one.
 */
private fun rowOrder(now: Long) = Comparator<SportsEvent> { a, b ->
    val live = (if (isLive(a, now)) 0 else 1) - (if (isLive(b, now)) 0 else 1)
    val sides = (if (namesSides(a)) 0 else 1) - (if (namesSides(b)) 0 else 1)
    if (live != 0) live
    else if (isLive(a, now)) sides
    else dayOf(epochOf(a.start)).compareTo(dayOf(epochOf(b.start))).takeIf { it != 0 }
        ?: sides.takeIf { it != 0 }
        ?: ((if (a.matchup == null) 1 else 0) - (if (b.matchup == null) 1 else 0)).takeIf { it != 0 }
        ?: epochOf(a.start).compareTo(epochOf(b.start))
}

fun sportsLayout(s: SportsState, now: Long): SportsLayout {
    val today = s.date == s.today
    // Live sport: a replay an older hub still lists is left to the Replays row.
    val events = s.events.filterNot { it.replay }
    fun listed(e: SportsEvent) = today && isLive(e, now) || isAhead(e, now) && dayOf(epochOf(e.start)) >= s.date
    val onAir = if (today) events.filter { isLive(it, now) } else emptyList()
    val live = onAir.filter { confirmedLive(it, now) }
    val alsoOn = onAir.filterNot { confirmedLive(it, now) }
    val ahead = events.filter { isAhead(it, now) && dayOf(epochOf(it.start)) >= s.date }
    val liveTiles = if (s.rowsView) (s.liveRow?.filter { confirmedLive(it, now) } ?: live) else live
    val rows = if (!s.rowsView) emptyList() else s.rows.map { r ->
        r.copy(games = r.games.filter { !it.replay && listed(it) }.sortedWith(rowOrder(now)))
    }.filter { it.games.isNotEmpty() }
    val days = if (s.rowsView) emptyList() else ahead.groupBy { dayOf(epochOf(it.start)) }.toSortedMap().map { (d, l) -> d to l }
    val replays = s.replays.filter { it.replay && listed(it) }.sortedWith(compareBy<SportsEvent> { !isLive(it, now) }.thenBy { epochOf(it.start) })
    return SportsLayout(liveTiles, alsoOn, rows, days, if (today) events.filter { it.kind == SportsKinds.CHANNEL } else emptyList(), ahead.minByOrNull { epochOf(it.start) }, replays)
}

/**
 * Sports, as the web app's: live games first, then each sport's row (or, with a sport or a search,
 * what is coming by day), the replays in a row of their own, the always-on sports channels and sports
 * videos of the library. One press
 * plays a live game on one channel; on several it asks which; a game to come opens its Record panel.
 */
@HiltViewModel
class SportsViewModel(
    private val live: LiveTvSource,
    private val clock: () -> Long,
) : ViewModel() {
    @Inject constructor(live: LiveTvSource) : this(live, System::currentTimeMillis)

    private val _state = MutableStateFlow(SportsState())
    val state: StateFlow<SportsState> = _state.asStateFlow()
    private var loadJob: Job? = null
    private var libraryJob: Job? = null
    private var queryJob: Job? = null
    private var toastJob: Job? = null
    val recorder = Recorder(live, viewModelScope) { message, _, _ -> say(message); refresh(quiet = true) }

    init { start() }

    private fun start() = viewModelScope.launch {
        val today = dayOf(clock())
        val saved = runCatching { live.savedSports() }.getOrDefault(SavedSports())
        val mine = runCatching { live.profileLanguages() }.getOrDefault(emptyList())
        _state.update { it.copy(ready = true, saved = saved, mine = mine, today = today, date = today) }
        load()
        runCatching { live.channelLanguages() }.getOrNull()?.let { l -> _state.update { it.copy(languages = l) } }
    }

    fun refresh(quiet: Boolean = true) {
        val today = dayOf(clock())
        _state.update { it.copy(today = today, date = if (it.date < today) today else it.date) }
        load(quiet)
    }

    fun setSport(sport: String) = save(_state.value.saved.copy(sport = sport))
    fun setLanguage(language: String) = save(_state.value.saved.copy(language = language))
    fun setDate(day: String) {
        val s = _state.value
        val d = if (day < s.today) s.today else day
        if (d == s.date) return
        _state.update { it.copy(date = d, page = 0) }
        load()
    }
    fun search(q: String) {
        _state.update { it.copy(query = q.take(200), page = 0) }
        queryJob?.cancel()
        queryJob = viewModelScope.launch { delay(300); load() }
    }
    fun page(delta: Int) {
        val s = _state.value
        val last = maxOf(0, (s.total + PAGE - 1) / PAGE - 1)
        _state.update { it.copy(page = (it.page + delta).coerceIn(0, last)) }
        load()
    }
    fun libraryPage(delta: Int) {
        val s = _state.value
        val last = maxOf(0, (s.libraryTotal + LIBRARY - 1) / LIBRARY - 1)
        _state.update { it.copy(libraryPage = (it.libraryPage + delta).coerceIn(0, last)) }
        loadLibrary()
    }
    fun pick(e: SportsEvent?) = _state.update { it.copy(picker = e) }
    fun say(message: String) {
        _state.update { it.copy(toast = message) }
        toastJob?.cancel()
        toastJob = viewModelScope.launch { delay(3_500); _state.update { it.copy(toast = null) } }
    }

    private fun save(v: SavedSports) {
        _state.update { it.copy(saved = v, page = 0, libraryPage = 0, picker = null) }
        viewModelScope.launch { runCatching { live.saveSports(v) }.onFailure { say("This choice could not be saved: ${ApiErrors.describe(it).body}") } }
        load()
    }

    /** The screen's games: live sport, so without the replays (those have a row and a request of their own). */
    private fun filters(s: SportsState) = NativeSportsFilters(
        language = languageParam(s.saved.language, s.mine), sport = s.saved.sport.ifBlank { null }, query = s.query.trim(), replays = false,
    )

    private fun load(quiet: Boolean = false) {
        val s = _state.value
        if (!s.ready) return
        loadJob?.cancel()
        if (!quiet) _state.update { it.copy(loading = true, error = null, liveRow = null) }
        loadJob = viewModelScope.launch {
            val f = filters(s)
            val days = if (s.date == s.today) 2 else 1
            try {
                coroutineScope {
                    val networks = async { runCatching { live.sportsChannels(f.language, f.query.ifBlank { null }, NETWORKS).channels }.getOrDefault(emptyList()) }
                    val recordings = async { runCatching { live.recordings() }.getOrNull() }
                    val replays = async { runCatching { live.sportsEvents(f.copy(status = "replay", replays = true), s.date, days, 0, ROW).events }.getOrDefault(emptyList()) }
                    val liveRow = if (s.rowsView && s.date == s.today) async { runCatching { live.sportsEvents(f.copy(status = "live"), s.date, 1, 0, ROW).events }.getOrNull() } else null
                    val page = live.sportsEvents(f, s.date, days, s.page * PAGE, PAGE)
                    _state.update { it.copy(events = page.events, total = page.total, sports = page.sports, loading = false, error = null) }
                    val names = if (s.rowsView) page.sports.sortedWith(compareBy<CatalogFacet> { it.name == "Sports" }.thenByDescending { it.count }).map { it.name } else emptyList()
                    val rows = names.map { name ->
                        async { runCatching { live.sportsEvents(f.copy(sport = name), s.date, days, 0, ROW) }.getOrNull()?.let { SportRow(name, it.events, it.total) } ?: SportRow(name, emptyList(), 0) }
                    }.awaitAll()
                    val r = recordings.await()
                    _state.update {
                        it.copy(
                            rows = rows, liveRow = liveRow?.await(), replays = replays.await(), networks = networks.await(),
                            recordings = r?.recordings.orEmpty(), canRecord = r != null && r.enabled && r.canSchedule != false,
                        )
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(loading = false, error = ApiErrors.describe(e).body) } }
        }
        loadLibrary()
    }

    private fun loadLibrary() {
        val s = _state.value
        libraryJob?.cancel()
        libraryJob = viewModelScope.launch {
            val f = filters(s)
            runCatching { live.sportsLibrary(f, s.libraryPage * LIBRARY, LIBRARY) }.getOrNull()?.let { p ->
                _state.update { it.copy(library = p.items, libraryTotal = p.total) }
            }
        }
    }

    companion object {
        const val PAGE = 100
        const val ROW = 40
        const val NETWORKS = 24
        const val LIBRARY = 40
    }
}

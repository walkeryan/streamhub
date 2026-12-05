package com.streamhub.tv.feature.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.ChannelGroup
import com.streamhub.tv.core.data.model.Programme
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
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

data class LiveState(
    val view: LiveView = LiveView.Guide,
    val groups: List<ChannelGroup> = emptyList(),
    val filter: LiveFilter = LiveFilter(),
    val channels: List<Channel> = emptyList(),
    val more: Boolean = false,
    val loading: Boolean = true,
    val error: String? = null,
    /** Programmes by channel id, in time order, within [fromMs]..[toMs]. */
    val cells: Map<String, List<GuideCell>> = emptyMap(),
    val fromMs: Long = 0,
    val toMs: Long = 0,
    val onNow: List<OnNowRow> = emptyList(),
    val onNowLoading: Boolean = false,
    val canRecord: Boolean = false,
    /** Programme id → recording state, for what was scheduled from this screen. */
    val recorded: Map<String, String> = emptyMap(),
)

/** The guide's window: from the start of the current half hour, [GUIDE_HOURS] ahead. */
fun guideWindow(now: Long): Pair<Long, Long> {
    val from = now - Math.floorMod(now, SLOT_MS)
    return from to from + GUIDE_HOURS * 3_600_000L
}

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

const val SLOT_MS = 30 * 60_000L
const val GUIDE_HOURS = 12

@HiltViewModel
class LiveViewModel @Inject constructor(
    private val source: BrowseSource,
    /** The preview's player: the screen shows its picture. */
    val backend: LivePreviewBackend,
) : ViewModel() {
    private val _state = MutableStateFlow(LiveState())
    val state: StateFlow<LiveState> = _state.asStateFlow()
    private var loadJob: Job? = null
    private var onNowJob: Job? = null
    /** Whether a preview may start now: set by the screen (permissions, the player, the screen being in front). */
    @Volatile var previewAllowed: () -> Boolean = { false }
    val preview = LivePreviewController(viewModelScope, backend, allowed = { previewAllowed() })

    init {
        viewModelScope.launch {
            val groups = runCatching { source.channelGroups() }.getOrDefault(emptyList())
            _state.update { it.copy(groups = groups.filter { g -> g.parent == null }) }
        }
        viewModelScope.launch { _state.update { it.copy(canRecord = source.canRecord()) } }
        load()
    }

    fun show(view: LiveView) {
        _state.update { it.copy(view = view) }
        if (view == LiveView.WhatsOn && _state.value.onNow.isEmpty()) loadOnNow()
    }

    fun choose(filter: LiveFilter) {
        if (filter == _state.value.filter) return
        _state.update { it.copy(filter = filter) }
        load()
    }

    /** Programmes read again (the hour moved on, the player closed). */
    fun refresh() = load(keep = true)

    private fun load(keep: Boolean = false) {
        loadJob?.cancel()
        val (from, to) = guideWindow(System.currentTimeMillis())
        val filter = _state.value.filter
        _state.update { if (keep) it.copy(fromMs = from, toMs = to) else it.copy(channels = emptyList(), cells = emptyMap(), loading = true, error = null, fromMs = from, toMs = to) }
        loadJob = viewModelScope.launch { page(filter, 0, keep) }
    }

    /** Focus is on row [row]: the next page of channels comes before it is reached. */
    fun near(row: Int) {
        val s = _state.value
        if (!s.more || s.loading || row < s.channels.size - NEAR_END) return
        _state.update { it.copy(loading = true) }
        loadJob = viewModelScope.launch { page(s.filter, s.channels.size, false) }
    }

    private suspend fun page(filter: LiveFilter, offset: Int, replace: Boolean) {
        try {
            val list = source.channels(filter, offset, PAGE)
            val s = _state.value
            val epg = runCatching { source.epg(list.channels.map { it.id }, s.fromMs, s.toMs) }.getOrDefault(emptyMap())
            val cells = list.channels.associate { c -> c.id to guideCells(epg[c.id] ?: listOfNotNull(c.now, c.next), s.fromMs, s.toMs) }
            val all = if (offset == 0) list.channels else (s.channels + list.channels).distinctBy { it.id }
            _state.update {
                it.copy(
                    channels = all,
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
            val groups = _state.value.groups.take(6)
            val asks = listOf(
                Triple("favorites", "On now on your favorites", LiveFilter(favorites = true)),
                Triple("all", "Today's live TV for you", LiveFilter()),
            ) + groups.map { Triple("g-${it.id}", "Tune in now: ${it.name}", LiveFilter(group = it.groupPath)) }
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

    override fun onCleared() { preview.dispose() }

    companion object {
        const val PAGE = 50
        const val ROW = 20
        const val NEAR_END = 12
    }
}

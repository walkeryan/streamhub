package com.streamhub.tv.feature.browse

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.MediaRequest
import com.streamhub.tv.core.data.model.RequestPhases
import com.streamhub.tv.core.data.model.RequestStates
import com.streamhub.tv.core.data.repo.byActivity
import com.streamhub.tv.core.data.repo.progressOrState
import com.streamhub.tv.core.data.repo.requestPhaseLabel
import com.streamhub.tv.core.data.repo.requestPollMs
import com.streamhub.tv.core.data.repo.requestStatus
import com.streamhub.tv.core.ui.components.GlassIcons
import com.streamhub.tv.core.ui.components.RequestStatus
import com.streamhub.tv.core.ui.components.ShTextField
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject

data class RequestsState(
    val all: Boolean = false,
    /** My requests; also says whether this profile may approve (the All tab). */
    val mine: List<MediaRequest>? = null,
    val everyone: List<MediaRequest>? = null,
    val canApprove: Boolean = false,
    val error: String? = null,
    /** A call is on its way (approve, decline, check, request again). */
    val busy: Boolean = false,
    val toast: Toast? = null,
) {
    val scopeAll: Boolean get() = all && canApprove
    /** What is moving first, then what is waiting, then what is over. */
    val list: List<MediaRequest>? get() = (if (scopeAll) everyone else mine)?.let(::byActivity)
}

/** "Season 1, 2", "All seasons"; null for a film. */
fun seasonsLabel(r: MediaRequest): String? =
    if (r.mediaType != "tv") null else r.seasons?.takeIf { it.isNotEmpty() }?.let { "Season${if (it.size > 1) "s" else ""} ${it.joinToString(", ")}" } ?: "All seasons"

/** The web's "Check again": for a request the request manager may have moved on with. */
fun canCheck(r: MediaRequest): Boolean = r.progressOrState().phase in setOf(RequestPhases.STALLED, RequestPhases.UNKNOWN, RequestPhases.APPROVED)

/** A failed request may be asked for again, unless the title was asked for again since. */
fun canRequestAgain(r: MediaRequest, list: List<MediaRequest>): Boolean =
    r.progressOrState().phase == RequestPhases.FAILED && list.none { it.titleId == r.titleId && it.id != r.id && (it.createdAt ?: "") > (r.createdAt ?: "") }

internal fun requestDate(iso: String?): String? = iso?.let {
    runCatching { OffsetDateTime.parse(it).toLocalDate().format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)) }.getOrNull()
}

@HiltViewModel
class RequestsViewModel @Inject constructor(private val lists: ListsSource) : ViewModel() {
    private val _state = MutableStateFlow(RequestsState())
    val state: StateFlow<RequestsState> = _state.asStateFlow()
    private var toastSeq = 0

    private fun toast(text: String) = _state.update { it.copy(toast = Toast(text, ++toastSeq)) }

    fun scope(all: Boolean) {
        if (_state.value.all == all && _state.value.mine != null) return
        _state.update { it.copy(all = all) }
        load()
    }

    /** The list again: mine always (it says who may approve), everyone's on the All tab. */
    fun load() {
        viewModelScope.launch {
            try {
                val mine = lists.requests(all = false)
                _state.update { it.copy(mine = mine.requests, canApprove = mine.canApprove, error = null) }
                if (_state.value.scopeAll) {
                    val all = lists.requests(all = true)
                    _state.update { it.copy(everyone = all.requests) }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(error = ApiErrors.describe(e).body) } }
        }
    }

    private fun act(r: MediaRequest, call: suspend () -> MediaRequest, done: (MediaRequest) -> String) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                val result = call()
                _state.update { it.copy(busy = false) }
                toast(done(result))
                load()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(busy = false) }; toast(ApiErrors.describe(e).body) }
        }
    }

    fun check(r: MediaRequest) = act(r, { lists.refreshRequest(r.id) }) { done -> "Checked ${r.title}: ${requestPhaseLabel(done.progressOrState().phase)?.lowercase()}." }
    fun again(r: MediaRequest) = act(r, { lists.request(r.titleId, r.seasons) }) { "Requested ${r.title} again." }
    fun approve(r: MediaRequest) = act(r, { lists.approve(r.id) }) { done ->
        if (done.state == RequestStates.SENT) "Approved ${r.title}." else "Approved ${r.title}. It will be sent when the request manager answers."
    }
    fun decline(r: MediaRequest, note: String?) = act(r, { lists.decline(r.id, note) }) { "Declined ${r.title}." }
}

/**
 * Requests: what this profile asked for (and, for whoever may approve, everyone's), each with its
 * status and download progress, Details, Check again, Request again, and Approve / Decline with a note.
 */
@Composable
fun RequestsScreen(vm: RequestsViewModel, all: Boolean, memory: FocusMemory, onTitle: (String) -> Unit, onScope: (Boolean) -> Unit, onSearch: () -> Unit, mayRequest: Boolean, active: Boolean = true) {
    LaunchedEffect(all) { vm.scope(all) }
    val state by vm.state.collectAsStateWithLifecycle()
    // Asked again sooner while something downloads, as the web does.
    val phases = state.list.orEmpty().map { it.progressOrState().phase }
    LaunchedEffect(active, phases.joinToString()) { while (active) { delay(requestPollMs(phases)); vm.load() } }
    RequestsContent(state, memory, onTitle, onScope = { onScope(it); vm.scope(it) }, onSearch, mayRequest, vm::check, vm::again, vm::approve, vm::decline, active)
}

@Composable
internal fun RequestsContent(
    state: RequestsState,
    memory: FocusMemory,
    onTitle: (String) -> Unit,
    onScope: (Boolean) -> Unit,
    onSearch: () -> Unit,
    mayRequest: Boolean,
    onCheck: (MediaRequest) -> Unit,
    onAgain: (MediaRequest) -> Unit,
    onApprove: (MediaRequest) -> Unit,
    onDecline: (MediaRequest, String?) -> Unit,
    active: Boolean = true,
) {
    var declining by remember { mutableStateOf<MediaRequest?>(null) }
    val list = state.list
    Box(Modifier.fillMaxSize().background(Brush2.page).testTag("requests")) {
        Clock()
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.padding(start = Look.ContentStart, top = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                Text("Requests", style = Look.Heading)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PillButton("My requests", { onScope(false) }, Modifier.remembered(memory, "tab:mine").testTag("requests-tab-mine"), selected = !state.scopeAll)
                    if (state.canApprove) PillButton("All requests", { onScope(true) }, Modifier.remembered(memory, "tab:all").testTag("requests-tab-all"), selected = state.scopeAll)
                }
            }
            when {
                state.error != null && list == null -> Text(state.error, style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart, top = 16.dp))
                list == null -> Text("Loading…", style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart, top = 16.dp))
                list.isEmpty() -> EmptyState(
                    if (state.scopeAll) "No requests" else "You have not requested anything",
                    "Titles that none of your sources have show a Request button on their page.", "Search for a title", onSearch,
                    Modifier.padding(top = 16.dp), Modifier.remembered(memory, "empty"),
                )
                else -> LazyColumn(contentPadding = PaddingValues(start = Look.ContentStart, end = 48.dp, top = 14.dp, bottom = 80.dp), verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.testTag("request-list")) {
                    items(list, key = { it.id }) { r -> RequestRow(r, list, state, memory, mayRequest, onTitle, onCheck, onAgain, onApprove) { declining = r } }
                }
            }
        }
        ToastHost(state.toast)
        declining?.let { r ->
            var note by remember(r.id) { mutableStateOf("") }
            val close = { declining = null; memory.request("req:${r.id}:open"); Unit }
            SidePanel("Decline ${r.title}?", close, Modifier.align(Alignment.CenterEnd), tag = "decline-panel", width = 340.dp) { first ->
                PanelNote(r.profileName?.let { "$it is told, with your note if you add one." } ?: "The requester is told, with your note if you add one.", color = Look.Muted)
                PanelRow("Keep request", close, Modifier.focusRequester(first), icon = GlassIcons.Close)
                ShTextField(note, { note = it.take(500) }, "Note for the requester (optional)", Modifier.fillMaxWidth().testTag("decline-note"), imeAction = ImeAction.Done)
                PanelRow("Decline request", { onDecline(r, note); close() }, icon = GlassIcons.Close, danger = true)
            }
        }
    }
    LaunchedEffect(active, list != null) {
        if (!active || list == null) return@LaunchedEffect
        withFrameNanos { }
        if (!memory.restore()) memory.request("tab:mine")
    }
}

@Composable
private fun RequestRow(
    r: MediaRequest,
    list: List<MediaRequest>,
    state: RequestsState,
    memory: FocusMemory,
    mayRequest: Boolean,
    onTitle: (String) -> Unit,
    onCheck: (MediaRequest) -> Unit,
    onAgain: (MediaRequest) -> Unit,
    onApprove: (MediaRequest) -> Unit,
    onDecline: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color.Black.copy(alpha = 0.28f)).padding(10.dp).testTag("request:${r.id}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Box(Modifier.size(52.dp, 78.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xFF2A2E37))) {
            r.poster?.let { AsyncImage(sized(it, 52.dp, 78.dp), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(r.title + (r.year?.let { " ($it)" } ?: ""), style = Look.RowTitle, maxLines = 1, overflow = Look.Ellipsis)
            val progress = r.progressOrState()
            RequestStatus(requestStatus(progress), barWidth = 260.dp)
            listOfNotNull(seasonsLabel(r), r.profileName?.takeIf { state.scopeAll }?.let { "Requested by $it" }, requestDate(r.createdAt)).joinToString(" · ").takeIf { it.isNotBlank() }?.let {
                Text(it, style = Look.Small)
            }
            r.note?.takeIf { it.isNotBlank() && it != progress.detail }?.let { Text(it, style = Look.Small.copy(color = Look.Muted), maxLines = 2, overflow = Look.Ellipsis) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(Icons.Info, "Details", { onTitle(r.titleId) }, Modifier.remembered(memory, "req:${r.id}:open"))
            if (canCheck(r)) RoundButton(ListIcons.Refresh, "Check again", { if (!state.busy) onCheck(r) }, Modifier.remembered(memory, "req:${r.id}:check"))
            if (mayRequest && canRequestAgain(r, list)) RoundButton(Icons.Plus, "Request again", { if (!state.busy) onAgain(r) }, Modifier.remembered(memory, "req:${r.id}:again"))
            if (state.scopeAll && r.state == RequestStates.PENDING_APPROVAL) {
                PillButton("Approve", { if (!state.busy) onApprove(r) }, Modifier.remembered(memory, "req:${r.id}:approve").testTag("approve:${r.id}"), icon = Icons.Check, primary = true)
                PillButton("Decline", onDecline, Modifier.remembered(memory, "req:${r.id}:decline").testTag("decline:${r.id}"), icon = GlassIcons.Close)
            }
        }
    }
}

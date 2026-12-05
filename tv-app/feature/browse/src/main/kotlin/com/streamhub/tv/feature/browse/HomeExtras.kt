package com.streamhub.tv.feature.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.Notice
import com.streamhub.tv.core.data.model.RequestStates
import com.streamhub.tv.core.data.model.Room
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TogetherPicks
import com.streamhub.tv.core.data.repo.isOpenRequest
import com.streamhub.tv.core.data.repo.requestTarget
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** A short line at the foot of a screen ("Requested Ironwood"); [seq] makes the same words show again. */
data class Toast(val text: String, val seq: Int)

/** The group of For You's "Find something together": its code, and its picks once read. */
data class TogetherState(val code: String, val picks: TogetherPicks? = null, val error: String? = null)

data class HomeExtrasState(
    /** Unread notices, at most three, as banners over the rows. */
    val notices: List<Notice> = emptyList(),
    /** Public rooms someone else hosts with a free seat, at most two. */
    val rooms: List<Room> = emptyList(),
    /** The title just taken off Continue Watching, while Undo is offered. */
    val removed: Tile? = null,
    /** featuredPaused.v1, once read. */
    val paused: Boolean = false,
    val pausedReady: Boolean = false,
    val together: TogetherState? = null,
    /** A create or join is on its way. */
    val busy: Boolean = false,
    /** Why the last create or join failed, for the group sheet. */
    val groupError: String? = null,
    /** Titles requested from For You here, by id: "Requested" or "Waiting for approval". */
    val requested: Map<String, String> = emptyMap(),
    val toast: Toast? = null,
)

/**
 * Home's extras around the rows: notices and public rooms, Continue Watching's Remove and Undo, the
 * featured rotation's pause (a profile pref), and For You's Together groups and Request.
 */
@HiltViewModel
class HomeExtrasViewModel @Inject constructor(private val source: BrowseSource, private val lists: ListsSource) : ViewModel() {
    private val _state = MutableStateFlow(HomeExtrasState())
    val state: StateFlow<HomeExtrasState> = _state.asStateFlow()
    private var toastSeq = 0

    init { load() }

    private fun toast(text: String) = _state.update { it.copy(toast = Toast(text, ++toastSeq)) }

    /** Everything read again (first show, the player closed, the profile changed). */
    fun load() {
        viewModelScope.launch {
            val code = runCatching { lists.savedTogether() }.getOrNull()
            _state.update { s -> if (s.together?.code == code) s else s.copy(together = code?.let { TogetherState(it) }, removed = null) }
            code?.let { pollTogether() }
        }
        viewModelScope.launch {
            val paused = runCatching { (source.preference(FEATURED_PAUSED_PREF) as? kotlinx.serialization.json.JsonPrimitive)?.content == "true" }.getOrDefault(false)
            _state.update { it.copy(paused = paused, pausedReady = true) }
        }
        poll()
    }

    /** Notices and rooms, as the web asks for them every minute and every 20 s. */
    fun poll() {
        viewModelScope.launch {
            val notices = runCatching { lists.notices() }.getOrNull()
            if (notices != null) _state.update { it.copy(notices = notices.filter { n -> n.readAt == null }.take(3)) }
        }
        viewModelScope.launch {
            val rooms = runCatching { lists.publicRooms() }.getOrNull()
            if (rooms != null) _state.update { it.copy(rooms = joinableRooms(rooms)) }
        }
    }

    /** Dismiss (or open) a notice: it is marked read and leaves the banners at once. */
    fun readNotice(n: Notice) {
        _state.update { it.copy(notices = it.notices.filter { x -> x.id != n.id }) }
        viewModelScope.launch { runCatching { lists.readNotice(n.id) } }
    }

    /** "Remove from Continue Watching": the title is hidden from the row (history and position are kept); Undo is offered. */
    fun removeContinue(tile: Tile, onChanged: () -> Unit) {
        viewModelScope.launch {
            try {
                lists.setContinueHidden(tile.id, true)
                _state.update { it.copy(removed = tile) }
                onChanged()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { toast("Could not update Continue Watching. Try again.") }
        }
    }

    fun undoRemove(onChanged: () -> Unit) {
        val tile = _state.value.removed ?: return
        viewModelScope.launch {
            try {
                lists.setContinueHidden(tile.id, false)
                _state.update { it.copy(removed = null) }
                onChanged()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { toast("Could not update Continue Watching. Try again.") }
        }
    }

    /** The Undo offer goes (focus left it for good, or another screen opened). */
    fun forgetRemoved() = _state.update { it.copy(removed = null) }

    /** Pause or resume the featured rotation, saved for the profile as the web saves it. */
    fun togglePaused() {
        val next = !_state.value.paused
        _state.update { it.copy(paused = next) }
        viewModelScope.launch { runCatching { source.savePreference(FEATURED_PAUSED_PREF, kotlinx.serialization.json.JsonPrimitive(next)) } }
    }

    // ---- Together ----

    fun createGroup(onDone: () -> Unit = {}) = participate(null, onDone)
    fun joinGroup(code: String, onDone: () -> Unit = {}) = participate(code.uppercase().filter { it.isLetterOrDigit() }.take(6), onDone)

    private fun participate(code: String?, onDone: () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, groupError = null) }
        viewModelScope.launch {
            try {
                val picks = if (code == null) lists.createTogether() else lists.joinTogether(code)
                lists.saveTogether(picks.code)
                _state.update { it.copy(busy = false, together = TogetherState(picks.code, picks)) }
                onDone()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(busy = false, groupError = groupError(e)) } }
        }
    }

    /** The group's picks and member count again (every 5 s while For You shows the group). */
    fun pollTogether() {
        val code = _state.value.together?.code ?: return
        viewModelScope.launch {
            try {
                val picks = lists.together(code)
                _state.update { s -> if (s.together?.code == code) s.copy(together = TogetherState(code, picks)) else s }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                _state.update { s -> if (s.together?.code == code) s.copy(together = s.together.copy(error = groupError(e))) else s }
            }
        }
    }

    fun leaveGroup() {
        val code = _state.value.together?.code ?: return
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                lists.leaveTogether(code)
                lists.saveTogether(null)
                _state.update { it.copy(busy = false, together = null) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // A group that is gone already is left all the same.
                if (e is ApiException && e.status in setOf(403, 404, 410)) {
                    runCatching { lists.saveTogether(null) }
                    _state.update { it.copy(busy = false, together = null) }
                } else {
                    _state.update { it.copy(busy = false) }
                    toast(ApiErrors.describe(e).body)
                }
            }
        }
    }

    // ---- Request (For You's card actions) ----

    /** A film is requested here; a series opens its page, where seasons are chosen ([openTitle]). */
    fun request(tile: Tile, openTitle: (Tile) -> Unit) {
        val target = requestTarget(tile.id) ?: return
        if (target.mediaType == "tv") { openTitle(tile); return }
        viewModelScope.launch {
            try {
                val r = lists.request(tile.id)
                _state.update { it.copy(requested = it.requested + (tile.id to if (r.state == RequestStates.PENDING_APPROVAL) "Waiting for approval" else "Requested")) }
                toast("Requested ${tile.title}")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { toast(ApiErrors.describe(e).body) }
        }
    }

    private fun groupError(e: Exception): String =
        if (e is ApiException && (e.status == 403 || e.status == 404)) "This invitation is unavailable or has expired."
        else ApiErrors.describe(e).body
}

/** For You's card actions, as the web lists them: Play or Episodes, then Request (or what the request is doing). */
data class TileAction(val id: String, val label: String, val enabled: Boolean = true)

fun forYouActions(tile: Tile, canRequest: Boolean, requested: String?): List<TileAction> = buildList {
    val series = tile.kind == MediaKind.SHOW || tile.kind == MediaKind.SERIES
    if (tile.playableInApp) add(TileAction(if (series) "episodes" else "play", if (series) "Episodes" else "Play"))
    if (requested != null) add(TileAction("requested", requested, enabled = false))
    else if (!tile.playableInApp && tile.requestable && requestTarget(tile.id) != null && canRequest && !isOpenRequest(tile.requestState)) add(TileAction("request", "Request"))
    add(TileAction("details", "Details"))
}

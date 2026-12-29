package com.streamhub.tv.core.data.repo

import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.api.UserError
import com.streamhub.tv.core.data.auth.SessionStore
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import com.streamhub.tv.core.data.handoff.DeepLinkLauncher
import com.streamhub.tv.core.data.handoff.HandoffResult
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode
import com.streamhub.tv.core.data.model.PlaybackRequest
import com.streamhub.tv.core.data.model.PlaybackOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

sealed interface PlayEvent {
    /** Navigate straight to the full-screen player; descriptor is cached under [key]. */
    data class StartPlayer(val key: String) : PlayEvent
    data class Handoff(val result: HandoffResult) : PlayEvent
    data class ChooseAudio(val request: PlaybackRequest, val options: PlaybackOptions) : PlayEvent
    /** Shown as a dialog; "Try again" calls [PlaybackCoordinator.retryLast] when [UserError.canRetry]. */
    data class Error(val error: UserError) : PlayEvent
}

/**
 * The "press Play" path (ARCHITECTURE.md): POST /playback/resolve, then either hand the
 * descriptor to the player screen with no intermediate screen, or launch the hand-off app.
 * The resolved descriptor is cached so the player does not resolve twice.
 */
@Singleton
class PlaybackCoordinator @Inject constructor(
    private val api: StreamHubApi,
    private val launcher: DeepLinkLauncher,
    private val sessions: SessionStore,
    /** Options asked when a title got focus (see [prepare]); Play takes them from here. */
    val prewarm: PlaybackPrewarm,
    /** Which address video is fetched from; looked up ahead of a press of Play. */
    private val direct: DirectRoute,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + com.streamhub.tv.core.data.crash.BackgroundFailures)
    private val cache = ConcurrentHashMap<String, PlaybackDescriptor>()
    private val requests = ConcurrentHashMap<String, PlaybackRequest>()
    private var inFlight: Job? = null
    /** The attempt behind the last [PlayEvent.Error], kept whole so a retry passes the same checks. */
    private var lastFailed: Attempt? = null
    /** [pressedBy]: who was watching when Play was pressed (null: not known yet when it failed). */
    private data class Attempt(val request: PlaybackRequest, val preflight: Boolean, val expectedOwner: CatalogScope?, val startPositionMs: Long? = null, val pressedBy: CatalogScope? = null)
    private var choiceOwner: CatalogScope? = null
    private var activeOwner: String? = null
    private var stopActive: (suspend () -> Unit)? = null
    fun registerActivePlayer(owner: String, stop: suspend () -> Unit) { activeOwner = owner; stopActive = stop }
    fun unregisterActivePlayer(owner: String) { if(activeOwner == owner) { activeOwner=null; stopActive=null } }


    private val _events = MutableSharedFlow<PlayEvent>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<PlayEvent> = _events

    fun play(id: String, sourceId: String? = null, catchupProgrammeId: String? = null) {
        submit(PlaybackRequest(id = id, sourceId = sourceId, catchupProgrammeId = catchupProgrammeId))
    }

    /**
     * Play pressed in the web app shown by the shell. A variant the web app already chose (its own
     * audio check, or the viewer's consent) is resolved as it is; without one this TV checks the audio
     * itself and may ask. [startPositionMs] starts the player there instead of at the resume position.
     */
    fun playFromShell(request: PlaybackRequest, startPositionMs: Long? = null) {
        submit(request, preflight = request.variantId == null, startPositionMs = startPositionMs)
    }

    /** A failure that happened before anything could be resolved (a room seat that could not be taken up). */
    fun reportError(error: UserError) { _events.tryEmit(PlayEvent.Error(error)) }

    fun chooseAudio(request: PlaybackRequest, variantId: String, confirmed: Boolean) {
        submit(request.copy(variantId = variantId, allowUnverifiedAudio = confirmed), preflight = false, expectedOwner=choiceOwner ?: return)
    }

    /**
     * A title got focus in the web app (the bridge's `prepare()`), in the native browse screens, or is
     * the Up next card's: what Play would ask first is asked now (see [PlaybackPrewarm]). Nothing that
     * starts a stream or counts a play. False when there is nothing to prepare.
     */
    fun prepare(request: PlaybackRequest): Boolean { direct.refreshSoon(); return prewarm.prepare(request) }

    fun cancelPending() { inFlight?.cancel(); choiceOwner=null }

    /** "Try again" on the error dialog. A no-op once the failure has been dismissed or superseded. */
    fun retryLast() { val attempt = lastFailed ?: return; submit(attempt.request, attempt.preflight, retryOwner(attempt.expectedOwner, attempt.pressedBy), attempt.startPositionMs) }
    fun dismissError() { lastFailed = null }

    /**
     * Resolves [request] again without navigating. The player's "Try again" uses this instead of
     * replaying its descriptor: the stream URL in an old descriptor carries a token that may have expired.
     */
    suspend fun resolveAgain(request: PlaybackRequest): PlaybackDescriptor = api.resolve(request)

    /** Called before committing a profile switch, while the old profile can still release its leases. */
    suspend fun clearForProfileSwitch() {
        cancelPending()
        val owner=activeOwner
        val stop=stopActive
        stop?.invoke()
        cache.clear(); requests.clear(); lastFailed = null
        prewarm.clear()
        direct.clear()
        if(activeOwner==owner) { activeOwner=null; stopActive=null }
    }

    /**
     * Someone else is watching now, by a switch made in the web app. The native switch calls
     * [clearForProfileSwitch] before it commits. This one runs after the switch, when the new person
     * may already have pressed Play, so it does not touch a Play in flight (one of the person before
     * stops by itself, see [submit]) or the descriptors kept for the player. It stops the player
     * that still plays for the person before and forgets their failed Play and audio question.
     */
    suspend fun releaseForPersonBefore() {
        val now = runCatching { sessions.current().catalogScope() }.getOrNull()
        if (!keptFor(lastFailed?.pressedBy, now)) lastFailed = null
        if (!keptFor(choiceOwner, now)) choiceOwner = null
        val owner = activeOwner
        stopActive?.invoke()
        if (activeOwner == owner) { activeOwner = null; stopActive = null }
    }

    private fun submit(request: PlaybackRequest, preflight: Boolean = true, expectedOwner: CatalogScope? = null, startPositionMs: Long? = null) {
        inFlight?.cancel()
        lastFailed = null
        inFlight = scope.launch {
            var pressedBy: CatalogScope? = null
            try {
                val owner=sessions.current().catalogScope()
                pressedBy = owner
                if(expectedOwner != null && expectedOwner != owner) return@launch
                direct.settle()
                val result=audioPlaybackAttempt(request, preflight, prewarm::options, api::resolve, {
                    currentCoroutineContext().ensureActive()
                    if(sessions.current().catalogScope()!=owner) throw CancellationException("Profile changed")
                    stopActive?.invoke()
                })
                currentCoroutineContext().ensureActive()
                if(sessions.current().catalogScope()!=owner) return@launch
                when (result) {
                    is AudioPlaybackAttempt.Choice -> { choiceOwner=owner; _events.emit(PlayEvent.ChooseAudio(result.request, result.options)) }
                    is AudioPlaybackAttempt.Ready -> { choiceOwner=null; dispatch(startPositionMs?.let { at -> result.descriptor.copy(resumePositionMs = at) } ?: result.descriptor, result.request) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFailed = Attempt(request, preflight, expectedOwner, startPositionMs, pressedBy)
                _events.emit(PlayEvent.Error(describePlayFailure(request.id, e)))
            }
        }
    }

    private suspend fun dispatch(d: PlaybackDescriptor, request: PlaybackRequest) {
        if (d.mode == PlaybackMode.HANDOFF) {
            val h = d.handoff
            if (h == null) _events.emit(PlayEvent.Error(UserError("Can't open this title", "The server didn't say which app plays it. Try another source from the title's page.", canRetry = false)))
            else _events.emit(PlayEvent.Handoff(launcher.launch(h)))
        } else {
            val key = put(d, request)
            _events.emit(PlayEvent.StartPlayer(key))
        }
    }

    fun put(d: PlaybackDescriptor, request: PlaybackRequest? = null): String {
        val key = "${d.id}#${System.nanoTime()}"
        cache[key] = d
        if (request != null) requests[key] = request
        return key
    }

    /** Opens the player on a descriptor that was [put] here by something other than [play] (a watch room's join). */
    fun open(key: String) { lastFailed = null; _events.tryEmit(PlayEvent.StartPlayer(key)) }

    fun take(key: String): PlaybackDescriptor? = cache[key]
    /** The accepted request (source and audio choice included) that produced [take]'s descriptor. */
    fun requestFor(key: String): PlaybackRequest? = requests[key]
    fun release(key: String) { cache.remove(key); requests.remove(key) }

    // Channel zapping uses the player's scoped audio preflight; no unguarded direct resolver.
}

/**
 * Whose "Try again" a failed Play is: the person it was bound to, or else the person who pressed it.
 * A retry for anyone else does nothing. Before, a plain Play was bound to nobody, so after a switch
 * in the web app "Try again" played the last person's title as the new person.
 */
internal fun retryOwner(expectedOwner: CatalogScope?, pressedBy: CatalogScope?): CatalogScope? = expectedOwner ?: pressedBy

/** Whether something kept for [owner] (a failed Play, an audio question) stays when [now] is watching: only their own. */
internal fun keptFor(owner: CatalogScope?, now: CatalogScope?): Boolean = owner != null && owner == now

/** A failed press of Play, worded by what was asked for: a recording is refused in the server's own words. */
internal fun describePlayFailure(id: String, e: Throwable): UserError =
    if (id.startsWith("rec:")) ApiErrors.describeRecordingPlayback(e) else ApiErrors.describe(e)

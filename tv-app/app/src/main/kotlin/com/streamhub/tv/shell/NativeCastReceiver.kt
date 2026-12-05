package com.streamhub.tv.shell

import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.model.CastDecision
import com.streamhub.tv.core.data.model.CastPlayback
import com.streamhub.tv.core.data.model.CastReceiverState
import com.streamhub.tv.core.data.model.CastReceiverSyncRequest
import com.streamhub.tv.feature.player.MiniPlayerInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The hub's receiver calls (`/cast/receiver/sync`, `/cast/receiver/decision`); faked in tests. */
interface CastReceiverApi {
    suspend fun sync(body: CastReceiverSyncRequest): CastReceiverState
    suspend fun decide(sessionId: String, accept: Boolean)
}

class HubCastReceiverApi(private val api: StreamHubApi) : CastReceiverApi {
    override suspend fun sync(body: CastReceiverSyncRequest) = api.castReceiverSync(body)
    override suspend fun decide(sessionId: String, accept: Boolean) = api.castReceiverDecision(CastDecision(sessionId, accept))
}

/** What the native receiver UI shows: whether phones may connect, a request waiting, who is in control. */
data class ReceiverUi(
    val enabled: Boolean = false,
    val pending: Boolean = false,
    val connected: Boolean = false,
    val controllerName: String? = null,
    val deciding: Boolean = false,
    val error: String? = null,
)

/** What the player is showing, as the phone's controller reads it (web-app/src/player/castNative.ts receiverPlayback). */
fun castPlayback(info: MiniPlayerInfo?): CastPlayback = CastPlayback(
    id = info?.id, title = info?.title.orEmpty(), poster = info?.image, playing = info?.playing ?: false,
    positionMs = info?.positionMs ?: 0, durationMs = info?.durationMs, live = info?.live ?: false,
)

/**
 * The TV's side of "control this TV from a phone", run natively while native browsing shows (the web
 * app's `cast/ReceiverPanel.tsx` does the same in the WebView otherwise, and stands down when the
 * bridge's `castReceiverNative()` says the TV runs it). Every [POLL_MS] it tells the hub what is
 * playing and takes the next command; a command goes to the shell exactly as the bridge's
 * `castCommand` did ([apply] → `MainActivity.receiveCast`), and is acknowledged once the player
 * reports its outcome ([resultOf], CastReceiver's request results) or the wait runs out.
 */
class CastReceiverLoop(
    private val api: CastReceiverApi,
    private val scope: CoroutineScope,
    private val apply: (CastAction) -> Unit,
    private val resultOf: (String) -> String?,
    private val playback: () -> CastPlayback,
) {
    private data class Receipt(val session: String, val seq: Long, val error: String?)

    private val _ui = MutableStateFlow(ReceiverUi())
    val ui: StateFlow<ReceiverUi> = _ui.asStateFlow()
    private var active: String? = null
    private var ack: Receipt? = null
    private var running: String? = null
    private var sessionId: String? = null

    /** Polls while [enabled]; returns when cancelled. */
    suspend fun run(enabled: StateFlow<Boolean>) {
        while (true) {
            if (!enabled.value) {
                if (_ui.value.enabled) disable()
                _ui.value = ReceiverUi(enabled = false)
                enabled.first { it }
            }
            _ui.update { it.copy(enabled = true) }
            delay(syncOnce())
        }
    }

    private suspend fun <T> StateFlow<T>.first(predicate: (T) -> Boolean): T {
        while (!predicate(value)) delay(250)
        return value
    }

    /** One round with the hub; returns how long to wait before the next. */
    suspend fun syncOnce(): Long {
        return try {
            val receipt = ack
            val withReceipt = receipt != null && (active == null || receipt.session == active)
            val next = api.sync(
                CastReceiverSyncRequest(
                    enabled = true,
                    sessionId = if (withReceipt) receipt!!.session else active,
                    playback = playback(),
                    ack = if (withReceipt) receipt!!.seq else null,
                    error = if (withReceipt) receipt!!.error else null,
                ),
            )
            active = next.session?.id
            sessionId = next.session?.id
            if (receipt != null && receipt.session != active) ack = null
            _ui.update { it.copy(enabled = true, pending = next.session?.status == "pending", connected = next.session?.status == "connected", controllerName = next.controllerName, error = null) }
            val command = next.command
            val session = next.session
            val seq = command?.get("seq")?.toString()?.toLongOrNull()
            val commandSession = command?.get("session_id")?.toString()?.trim('"')
            if (command != null && seq != null && session != null && session.status == "connected" &&
                (commandSession == null || commandSession == "null" || commandSession == session.id) &&
                !(ack?.session == session.id && (ack?.seq ?: -1) >= seq) && running == null
            ) {
                val key = "${session.id}:$seq"
                running = key
                scope.launch { execute(session.id, seq, command.toString(), key) }
            }
            POLL_MS
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            _ui.update { it.copy(error = message(e)) }
            ERROR_POLL_MS
        }
    }

    private suspend fun execute(session: String, seq: Long, payload: String, key: String) {
        var failure: String? = null
        val action = parseCastAction(payload)
        if (action == null) failure = "The TV could not accept this command."
        else {
            apply(action)
            val outcome = withTimeoutOrNull(if (action.action == "load") LOAD_WAIT_MS else COMMAND_WAIT_MS) {
                while (true) {
                    when (resultOf(action.request)) {
                        "ok" -> return@withTimeoutOrNull true
                        "error" -> return@withTimeoutOrNull false
                    }
                    delay(200)
                }
                @Suppress("UNREACHABLE_CODE") false
            }
            if (outcome != true) failure = if (outcome == null) "The TV has not confirmed this command." else "The TV could not apply the playback command."
        }
        if (active == session) ack = Receipt(session, seq, failure)
        if (running == key) running = null
    }

    /** Allow or decline the phone waiting for control (focus starts on Decline: a stray press lets nobody in). */
    suspend fun decide(accept: Boolean) {
        val id = sessionId ?: return
        if (_ui.value.deciding) return
        _ui.update { it.copy(deciding = true) }
        try {
            api.decide(id, accept)
            if (!accept) { active = null; sessionId = null; _ui.update { it.copy(pending = false, connected = false, controllerName = null) } }
            else _ui.update { it.copy(pending = false, connected = true) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { _ui.update { it.copy(error = message(e)) } }
        finally { _ui.update { it.copy(deciding = false) } }
    }

    /** Phone control turned off here: the hub is told at once and forgets the connection. */
    suspend fun disable() {
        active = null; ack = null; sessionId = null
        try { api.sync(CastReceiverSyncRequest(enabled = false)) } catch (e: CancellationException) { throw e } catch (_: Exception) {}
        _ui.value = ReceiverUi(enabled = false)
    }

    private fun message(e: Exception) = when ((e as? ApiException)?.status) {
        403 -> "You no longer have access to this TV."
        409 -> "The connection has changed. Check the TV and try again."
        else -> "Could not reach the server. Phone control will retry."
    }

    companion object {
        const val POLL_MS = 2_000L
        const val ERROR_POLL_MS = 4_000L
        const val LOAD_WAIT_MS = 90_000L
        const val COMMAND_WAIT_MS = 8_000L
    }
}

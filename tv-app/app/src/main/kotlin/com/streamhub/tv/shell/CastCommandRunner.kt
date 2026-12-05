package com.streamhub.tv.shell

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/**
 * Carries out one phone command on this TV (what `MainActivity.receiveCast` did inline): a load closes
 * any open player and plays the title through the shell's own play path; play, pause, seek and stop go
 * to the open player ([castControl]). The outcome is recorded in [CastReceiver] once the player shows
 * it has taken effect, which is what the receiver (web or native) acknowledges to the hub.
 */
class CastCommandRunner(
    private val scope: CoroutineScope,
    private val playerState: StateFlow<NativePlayer>,
    private val closeOpenPlayer: () -> Unit,
    private val play: (ShellPlay) -> Unit,
    private val castControl: () -> ((CastAction) -> Boolean)?,
    private val pollMs: Long = 120,
) {
    fun run(action: CastAction) {
        if (!CastReceiver.begin(action)) return
        scope.launch {
            val result = withTimeoutOrNull(if (action.play != null) 85_000L else 6_000L) {
                val load = action.play
                if (load != null) {
                    if (playerState.value != NativePlayer.None) {
                        closeOpenPlayer()
                        playerState.first { it == NativePlayer.None }
                    }
                    play(load)
                } else if (castControl()?.invoke(action) != true) return@withTimeoutOrNull false
                while (true) {
                    if (applied(action)) break
                    delay(pollMs)
                }
                true
            }
            CastReceiver.result(action, if (result == true) "ok" else "error")
        }
    }

    private fun applied(action: CastAction): Boolean {
        val shown = CastReceiver.info
        return when (action.action) {
            "load" -> CastReceiver.playingRequestedTitle(action)
            "stop" -> shown == null
            "play" -> shown?.id == action.id && shown?.playing == true
            "pause" -> shown?.id == action.id && shown?.playing == false
            "seek" -> shown != null && shown.id == action.id &&
                abs(shown.positionMs - action.position!!.coerceAtMost(shown.durationMs ?: Long.MAX_VALUE)) < 2500
            else -> false
        }
    }
}

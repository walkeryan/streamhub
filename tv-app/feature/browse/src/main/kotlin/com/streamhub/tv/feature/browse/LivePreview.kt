package com.streamhub.tv.feature.browse

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode
import com.streamhub.tv.core.data.model.PlaybackRequest
import com.streamhub.tv.core.player.AspectMode
import com.streamhub.tv.core.player.PlayerFactory
import com.streamhub.tv.core.player.StreamHubPlayer
import com.streamhub.tv.core.player.VideoSurface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * What a guide preview needs: the hub's resolve and a muted player. [HubLivePreviewBackend] on a TV;
 * faked in tests. Main thread.
 */
interface LivePreviewBackend {
    /**
     * `POST /playback/resolve` for [channelId] with `preview_only` (no progress session, no buffered
     * history). [replaces] is the channel this TV previewed just before: the hub gives that channel's
     * source connection back at once instead of after its linger. Throws on a refusal.
     */
    suspend fun resolve(channelId: String, replaces: String?): PlaybackDescriptor

    /** Plays [d] with the sound off; [onError] when the stream fails. */
    fun play(d: PlaybackDescriptor, onError: () -> Unit)

    /** Stops the picture and closes the stream's connection at once. */
    fun stop()

    /** Frees the player (the screen is gone). */
    fun dispose()

    /** The picture, while a preview plays. */
    @Composable fun Surface(modifier: Modifier)
}

/** No previews (tests and previews that do not provide one): every resolve is refused. */
object NoPreview : LivePreviewBackend {
    override suspend fun resolve(channelId: String, replaces: String?): PlaybackDescriptor = throw IllegalStateException("no preview")
    override fun play(d: PlaybackDescriptor, onError: () -> Unit) {}
    override fun stop() {}
    override fun dispose() {}
    @Composable override fun Surface(modifier: Modifier) {}
}

/** Where the guide's preview is. */
sealed interface PreviewState {
    data object Idle : PreviewState
    /** Focus rests on [channelId]'s current programme; the preview starts when it has rested long enough. */
    data class Waiting(val channelId: String) : PreviewState
    /** Asking the hub for the stream. */
    data class Starting(val channelId: String) : PreviewState
    data class Playing(val channelId: String) : PreviewState
}

/**
 * The guide's live preview: one at a time, started once focus has rested [delayMs] on a channel's
 * current programme, stopped the moment focus moves. Streams are the hub's to count, so:
 *  - nothing is asked for while [allowed] says no (no Live TV permission or IPTV allowance, the
 *    full-screen or mini player is up, the screen is not in front);
 *  - a stopped preview's player stops at once, which closes its connection to the hub; the next
 *    preview names that channel in `replaces`, so the hub frees its source connection immediately;
 *  - a refusal is quiet: 403 (Live TV not enabled for this person) turns previews off for the
 *    screen, 409 (stream or IPTV limit reached, source busy) pauses them for [cooldownMs], and a
 *    channel that cannot be previewed (a hand-off, a stream that fails) is not tried again.
 */
class LivePreviewController(
    private val scope: CoroutineScope,
    private val backend: LivePreviewBackend,
    private val allowed: () -> Boolean,
    private val clock: () -> Long = System::currentTimeMillis,
    val delayMs: Long = DELAY_MS,
    private val cooldownMs: Long = COOLDOWN_MS,
) {
    private val _state = MutableStateFlow<PreviewState>(PreviewState.Idle)
    val state: StateFlow<PreviewState> = _state.asStateFlow()

    private var job: Job? = null
    /** The channel whose stream was asked for (starting or playing). */
    private var holding: String? = null
    private var left: Pair<String, Long>? = null
    private var disabled = false
    private var cooldownUntil = 0L
    private val failed = HashSet<String>()

    /** Previews are off for this screen: the hub said this person may not watch Live TV. */
    val refused: Boolean get() = disabled

    private val target: String?
        get() = when (val s = _state.value) {
            is PreviewState.Waiting -> s.channelId
            is PreviewState.Starting -> s.channelId
            is PreviewState.Playing -> s.channelId
            PreviewState.Idle -> null
        }

    /** Focus moved: onto [channelId]'s current programme, or (null) onto anything else. */
    fun focus(channelId: String?) {
        if (channelId != null && channelId == target) return
        halt()
        if (channelId == null || !mayStart(channelId)) return
        _state.value = PreviewState.Waiting(channelId)
        job = scope.launch {
            delay(delayMs)
            if (!mayStart(channelId)) { _state.value = PreviewState.Idle; return@launch }
            _state.value = PreviewState.Starting(channelId)
            holding = channelId
            val d = try {
                backend.resolve(channelId, left?.takeIf { (id, at) -> id != channelId && clock() - at < REPLACES_WITHIN_MS }?.first)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                refusedBy(channelId, e)
                holding = null
                _state.value = PreviewState.Idle
                return@launch
            }
            if (d.mode == PlaybackMode.HANDOFF || d.url.isNullOrBlank()) {
                failed += channelId
                holding = null
                _state.value = PreviewState.Idle
                return@launch
            }
            backend.play(d) { onFailure(channelId) }
            _state.value = PreviewState.Playing(channelId)
        }
    }

    /** Stops whatever preview there is (leaving the guide, the menu opening, the app going to the background). */
    fun stop() = halt()

    /**
     * OK on the previewed channel: the player takes the channel over. The picture stops; the stream
     * is the same title on the same TV, so the player's own resolve continues it.
     */
    fun handOff() {
        val playing = _state.value is PreviewState.Playing
        halt()
        if (playing) left = null
    }

    fun dispose() { halt(); backend.dispose() }

    private fun mayStart(channelId: String): Boolean =
        !disabled && clock() >= cooldownUntil && channelId !in failed && allowed()

    private fun halt() {
        job?.cancel()
        job = null
        val held = holding
        holding = null
        if (held != null) {
            backend.stop()
            left = held to clock()
        }
        _state.value = PreviewState.Idle
    }

    private fun onFailure(channelId: String) {
        if (holding != channelId) return
        failed += channelId
        halt()
    }

    private fun refusedBy(channelId: String, e: Exception) {
        when ((e as? ApiException)?.status) {
            401, 403 -> disabled = true
            409, 429, 503 -> cooldownUntil = clock() + cooldownMs
            else -> failed += channelId
        }
    }

    companion object {
        const val DELAY_MS = 600L
        const val COOLDOWN_MS = 60_000L
        /** The channel left within this long is named as `replaces` (its source connection may still be held). */
        const val REPLACES_WITHIN_MS = 120_000L
    }
}

/** Guide previews on a TV: the hub's resolve and a muted, small player of its own (no audio focus, no reports). */
class HubLivePreviewBackend @Inject constructor(
    private val api: StreamHubApi,
    private val factory: PlayerFactory,
) : LivePreviewBackend {
    private var player: StreamHubPlayer? = null
    private var shown by mutableStateOf<StreamHubPlayer?>(null)
    private var onError: (() -> Unit)? = null
    private val errors = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) { onError?.invoke() }
    }

    override suspend fun resolve(channelId: String, replaces: String?): PlaybackDescriptor =
        api.resolve(PlaybackRequest(channelId, previewOnly = true, replaces = replaces))

    override fun play(d: PlaybackDescriptor, onError: () -> Unit) {
        val p = player ?: factory.create(reportProgress = false, handleAudioFocus = false, allowLiveReconnect = false).also {
            it.exoPlayer.addListener(errors)
            player = it
        }
        this.onError = onError
        p.exoPlayer.volume = 0f
        p.play(d)
        p.exoPlayer.volume = 0f
        shown = p
    }

    override fun stop() {
        onError = null
        shown = null
        player?.stop()
    }

    override fun dispose() {
        stop()
        player?.release()
        player = null
    }

    @Composable
    override fun Surface(modifier: Modifier) {
        shown?.let { VideoSurface(it, modifier, AspectMode.ZOOM) }
    }
}

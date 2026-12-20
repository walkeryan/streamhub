package com.streamhub.tv.core.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.perf.LaunchTimeline
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Creates player instances; ViewModels own and release them.
 *
 * Instant start: one full-screen [PlayerEngine] can be built ahead of Play ([warm]: when a title gets
 * focus, and after a player closes) and handed to the next [create], so the player screen does not
 * build its ExoPlayer on the main thread while it opens. Once the title is resolved, [preload] points
 * that engine at it from its start position before the player screen exists, so the stream loads and
 * the decoders start while the activity is still opening. A preload nobody takes within
 * [PRELOAD_KEEP_MS] is unloaded; an idle engine nobody takes within [WARM_KEEP_MS] is released.
 * Only the full-screen player takes these (a two-pane player builds its own, without audio focus).
 * Main thread.
 */
@Singleton
class PlayerFactory @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: StreamHubApi,
    private val sessions: SessionStore,
) {
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var warm: PlayerEngine? = null
    private val unload = Runnable { warm?.unload() }
    private val drop = Runnable { warm?.exo?.release(); warm = null }

    fun create(reportProgress: Boolean = true, handleAudioFocus: Boolean = true, allowLiveReconnect: Boolean = true): StreamHubPlayer {
        val engine = if (reportProgress && handleAudioFocus && allowLiveReconnect) take() else null
        LaunchTimeline.mark(if (engine != null) "engine_warm" else "engine_cold")
        return StreamHubPlayer(context, api, sessions, reportProgress, handleAudioFocus, allowLiveReconnect, engine)
    }

    /**
     * One of two players shown side by side. It reports progress as any player does (a film watched
     * beside a game is still watched; a live channel reports none), leaves audio focus to its screen and
     * decodes its own sound, so the screen's volume decides which of the two is heard. A failure is met by
     * joining its own stream again at the live edge (the pair's address stays good), not by a new request.
     */
    fun createPane(): StreamHubPlayer =
        StreamHubPlayer(
            context, api, sessions, reportProgress = true, handleAudioFocus = false, allowLiveReconnect = false, rejoinInPlace = true,
            engine = PlayerEngine(context, handleAudioFocus = false, decodeAllAudio = true, bufferMs = LoadingPolicy.PANE_BUFFER_MS),
        )

    /** Main thread. Has an idle engine ready for the next player (and the decoder lists read). */
    fun warm() {
        warmCodecs()
        if (warm == null) runCatching { warm = PlayerEngine(context) }.onFailure { Log.w(TAG, "No warm engine: ${it.message}") }
        schedule(drop, WARM_KEEP_MS)
    }

    /**
     * Main thread. Starts loading [d] at [startPositionMs] (see [startPositionOf]) on the engine the
     * next player takes; false when [d] is not one to load ahead ([PlayerEngine.preloadable]).
     */
    fun preload(d: PlaybackDescriptor, startPositionMs: Long): Boolean {
        if (!PlayerEngine.preloadable(d)) return false
        warm()
        val engine = warm ?: return false
        return runCatching { engine.preload(d, startPositionMs) }.isSuccess.also {
            if (it) { LaunchTimeline.mark("preload"); schedule(unload, PRELOAD_KEEP_MS) }
        }
    }

    private fun take(): PlayerEngine? {
        val e = warm ?: return null
        warm = null
        main.removeCallbacks(unload); main.removeCallbacks(drop)
        return e
    }

    private fun schedule(r: Runnable, afterMs: Long) { main.removeCallbacks(r); main.postDelayed(r, afterMs) }

    @OptIn(UnstableApi::class)
    private fun warmCodecs() {
        if (!codecsRead.compareAndSet(false, true)) return
        // The first look-up of a MIME type's decoders asks the system for its whole codec list (tens to
        // hundreds of milliseconds on a TV). Media3 keeps the answers for the life of the process, so
        // they are asked here, off the main thread, rather than by the renderer the first time a title starts.
        Thread({
            for (mime in WARM_MIMES) runCatching { MediaCodecUtil.getDecoderInfos(mime, false, false) }
        }, "codec-warmup").apply { priority = Thread.MIN_PRIORITY; isDaemon = true }.start()
    }

    companion object {
        private const val TAG = "StreamHubPlayer"
        const val PRELOAD_KEEP_MS = 10_000L
        const val WARM_KEEP_MS = 5 * 60_000L
        private val codecsRead = AtomicBoolean(false)
        private val WARM_MIMES = listOf(
            MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H265, MimeTypes.VIDEO_DOLBY_VISION, MimeTypes.VIDEO_AV1,
            MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_TRUEHD, MimeTypes.AUDIO_DTS,
        )
    }
}

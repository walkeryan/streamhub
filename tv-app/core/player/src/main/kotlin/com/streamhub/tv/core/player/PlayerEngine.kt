package com.streamhub.tv.core.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import com.streamhub.tv.core.data.perf.LaunchTimeline
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode

/**
 * The Media3 half of a [StreamHubPlayer]: the ExoPlayer with its renderers, loading rules and HTTP
 * source. Built apart so one can be made ahead of a press of Play ([PlayerFactory.warm]) and even
 * start loading the title while the player screen is still opening ([PlayerFactory.preload]); the
 * player then takes it over as it is. Main thread, like every ExoPlayer call.
 */
@OptIn(UnstableApi::class)
class PlayerEngine(
    context: Context, handleAudioFocus: Boolean = true, decodeAllAudio: Boolean = false,
    /** How far ahead video is loaded. A pane of two loads less: see [LoadingPolicy.PANE_BUFFER_MS]. */
    bufferMs: Int = LoadingPolicy.BUFFER_MS,
) {
    internal val http: DefaultHttpDataSource.Factory = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(true)
        .setConnectTimeoutMs(10_000)
        .setReadTimeoutMs(LoadingPolicy.READ_TIMEOUT_MS)
        .setUserAgent(StreamHubPlayer.DEFAULT_UA)

    private val mediaSources = DefaultMediaSourceFactory(
        // The hub's streams are fetched from its direct address when one has proved itself (DirectRoute).
        DirectStreamDataSource.Factory(http),
        // A 4K Blu-ray's Dolby Vision this TV has no decoder for plays as the HDR10 picture it carries (DolbyVisionBaseLayer).
        BaseLayerExtractorsFactory(streamExtractors()) { DolbyVisionBaseLayer.deviceDecodes(context, it) },
    ).setLoadErrorHandlingPolicy(RefusalAwareLoadErrorPolicy(6))

    val exo: ExoPlayer = ExoPlayer.Builder(context)
        .setRenderersFactory(
            // An FFmpeg audio decoder (if bundled, see README) plays only what the TV's own decoders
            // and passthrough cannot, e.g. DTS. No-op without one.
            SoftwareAudioRenderersFactory(context, decodeAllAudio)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                // If the TV's preferred decoder fails to start (some boxes list codecs they can't run),
                // try the next one instead of stopping playback.
                .setEnableDecoderFallback(true),
        )
        .setMediaSourceFactory(mediaSources)
        // A live channel keeps its distance behind live however short the channel's list gets.
        .setLivePlaybackSpeedControl(SteadyLiveOffset())
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(bufferMs, bufferMs, LoadingPolicy.START_AFTER_MS, LoadingPolicy.START_AFTER_STALL_MS)
                .build(),
        )
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), handleAudioFocus)
        .setHandleAudioBecomingNoisy(true)
        .build()
        .apply {
            addAnalyticsListener(LaunchMarks)
            // Subtitles off by default; the viewer turns them on from the player's menu.
            trackSelectionParameters = trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        }

    /** What [preload] loaded before a player took this engine: the address and the position it starts at. */
    internal var preloaded: Preload? = null
        private set

    internal data class Preload(val url: String, val positionMs: Long)

    /**
     * Points the engine at [d] from [startPositionMs] (a position of the stream, see
     * [StreamHubPlayer.play]) and prepares it, without playing. The one place a media item is set, so a
     * preloaded start and a normal one are the same start.
     */
    internal fun load(d: PlaybackDescriptor, startPositionMs: Long) {
        preloaded = null
        exo.playWhenReady = false
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .setPreferredAudioLanguages(*d.preferredAudioLanguages.toTypedArray()).build()
        http.setDefaultRequestProperties(d.headers.filterKeys { !it.equals("User-Agent", true) })
        http.setUserAgent(d.headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: StreamHubPlayer.DEFAULT_UA)
        val item = MediaItemMapper.toMediaItem(d)
        // A growing playlist started without a position would open at its newest end.
        if (MediaItemMapper.pinsPosition(d)) exo.setMediaItem(item, startPositionMs.coerceAtLeast(0))
        else if (d.live || startPositionMs <= 0) exo.setMediaItem(item) else exo.setMediaItem(item, startPositionMs)
        exo.prepare()
    }

    /** Starts loading [d] ahead of its player ([PlayerFactory.preload]); see [takePreloaded]. */
    internal fun preload(d: PlaybackDescriptor, startPositionMs: Long) {
        load(d, startPositionMs)
        preloaded = d.url?.let { Preload(it, startPositionMs) }
    }

    /**
     * True when [d] at [startPositionMs] is what was preloaded and it is still good (prepared, no
     * error): the player then plays it as it is. Either way the preload is forgotten.
     */
    internal fun takePreloaded(d: PlaybackDescriptor, startPositionMs: Long): Boolean {
        val p = preloaded ?: return false
        preloaded = null
        return p.url == d.url && p.positionMs == startPositionMs && exo.playerError == null && exo.mediaItemCount > 0 &&
            exo.playbackState != androidx.media3.common.Player.STATE_IDLE
    }

    /** Forgets a preload nobody took: the engine stays, empty, for the next player. */
    internal fun unload() {
        if (preloaded == null) return
        preloaded = null
        exo.stop()
        exo.clearMediaItems()
    }

    /** Launch timing (LaunchTimeline): when the picture got its surface and its decoder, and its first frame. */
    private object LaunchMarks : AnalyticsListener {
        override fun onSurfaceSizeChanged(eventTime: AnalyticsListener.EventTime, width: Int, height: Int) {
            if (width > 0) LaunchTimeline.mark("surface")
        }
        override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
            LaunchTimeline.mark("decoder")
        }
        override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) { LaunchTimeline.finish() }
    }

    companion object {
        /** Whether [d] may be loaded before its player opens: a title the player starts as it is (no room, buffer or hand-off). */
        fun preloadable(d: PlaybackDescriptor): Boolean =
            d.mode != PlaybackMode.HANDOFF && !d.url.isNullOrBlank() && !d.live && !d.bufferAvailable && d.streamEpoch == null && d.archiveStart == null
    }
}

/**
 * Where the player starts [d]: [titlePositionMs] (else the descriptor's resume position) on the
 * stream's own timeline. A converted stream that itself starts part-way in (`start_position_ms`)
 * is shifted by that much. The same number for a preload and for the player's own start.
 */
fun startPositionOf(d: PlaybackDescriptor, titlePositionMs: Long? = null): Long {
    val origin = d.startPositionMs?.takeIf { d.mode == PlaybackMode.HLS && !d.live } ?: 0
    return ((titlePositionMs ?: d.resumePositionMs) - origin).coerceAtLeast(0)
}

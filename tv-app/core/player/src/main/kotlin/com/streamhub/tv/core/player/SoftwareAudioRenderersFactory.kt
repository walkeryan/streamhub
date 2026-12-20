package com.streamhub.tv.core.player

import android.content.Context
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector

/**
 * [DefaultRenderersFactory] plus the optional prebuilt FFmpeg audio renderer.
 *
 * The renderer is only on the classpath when the app is built with `-Pstreamhub.ffmpegDecoder=true`
 * (it is GPL-3.0, so the default build leaves it out). It is looked up by name: this file compiles
 * and behaves like the stock factory without it. When present it goes after the platform audio
 * renderers: a track the TV can decode or pass through to a receiver still goes that way, and only a
 * track nothing on the TV can play (DTS on most TVs) is decoded to PCM here, so it has sound instead
 * of being marked "not supported". Video is never decoded in software.
 *
 * [decodeAll]: nothing is passed through to a receiver; every track is decoded on the TV. A player
 * whose sound is turned down while another plays (two channels side by side) needs that: a receiver
 * decoding a passed-through track does not hear this player's volume.
 */
@OptIn(UnstableApi::class)
internal class SoftwareAudioRenderersFactory(context: Context, private val decodeAll: Boolean = false) : DefaultRenderersFactory(context) {
    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        val sink = if (decodeAll) DecodedOnlySink(audioSink) else audioSink
        super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, sink, eventHandler, eventListener, out)
        // Last: Media3 gives a track to the first renderer that handles it, so this is the fallback.
        softwareAudioRenderer(eventHandler, eventListener, sink)?.let { out.add(it) }
    }

    private fun softwareAudioRenderer(handler: Handler, listener: AudioRendererEventListener, sink: AudioSink): Renderer? =
        // Any failure (class absent, constructor changed in a newer artifact, native library missing
        // for this ABI) means "no software decoder": playback carries on with the platform ones.
        runCatching {
            Class.forName(FFMPEG_AUDIO_RENDERER)
                .getConstructor(Handler::class.java, AudioRendererEventListener::class.java, AudioSink::class.java)
                .newInstance(handler, listener, sink) as Renderer
        }.getOrNull()

    private companion object {
        /** In the artifact named by `media3-ffmpeg-decoder` in gradle/libs.versions.toml; kept by proguard-rules.pro. */
        const val FFMPEG_AUDIO_RENDERER = "io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer"
    }
}

/** A sink that takes decoded sound only: asked about a compressed track (AC-3, DTS) it says no, so the track is decoded. */
@OptIn(UnstableApi::class)
internal class DecodedOnlySink(sink: AudioSink) : ForwardingAudioSink(sink) {
    override fun supportsFormat(format: Format): Boolean = isDecoded(format.sampleMimeType) && super.supportsFormat(format)
    override fun getFormatSupport(format: Format): Int = if (isDecoded(format.sampleMimeType)) super.getFormatSupport(format) else AudioSink.SINK_FORMAT_UNSUPPORTED
}

internal fun isDecoded(mime: String?): Boolean = mime == MimeTypes.AUDIO_RAW

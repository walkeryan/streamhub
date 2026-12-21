package com.streamhub.tv

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.view.Display
import android.view.WindowManager
import com.streamhub.tv.core.data.model.PlaybackDevice
import com.streamhub.tv.shell.PlayerLink
import com.streamhub.tv.shell.capabilitiesJson

/** What `capabilities()` reports: read once from the platform, nothing that needs a stream to find out. */
object DeviceCapabilities {
    /** [host]: `tv`, `phone` or `tablet` ([com.streamhub.tv.shell.hostName]); [nativePlayer]: Play opens the native player (a TV). */
    fun json(context: Context, host: String = "tv", nativePlayer: Boolean = true): String = capabilitiesJson(
        versionName = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE,
        hdr = runCatching { hdr(context) }.getOrDefault(emptyList()),
        videoCodecs = runCatching { videoCodecs() }.getOrDefault(emptyList()),
        audioPassthrough = runCatching { passthrough(context) }.getOrDefault(emptyList()),
        miniPlayer = nativePlayer && PlayerLink.pipSupported(context),
        voiceSearch = runCatching { VoiceSearch.available(context) }.getOrDefault(false),
        host = host,
        nativePlayback = nativePlayer,
    )

    /**
     * What the native player can play, by the hub's names, sent with each request for a file
     * ([PlaybackDevice]): the video decoders, whether HEVC decodes 10-bit, and the sound this TV
     * decodes, passes through to a receiver or (with the optional FFmpeg renderer) decodes in software.
     */
    fun playbackDevice(context: Context): PlaybackDevice? = runCatching {
        val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
        val video = decoders.flatMap { it.supportedTypes.toList() }.mapNotNull { PLAYER_VIDEO[it.lowercase()] }.distinct()
        val main10 = decoders.any { codec ->
            codec.supportedTypes.any { it.equals("video/hevc", ignoreCase = true) } &&
                runCatching {
                    codec.getCapabilitiesForType("video/hevc").profileLevels.any {
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                            it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                            it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                    }
                }.getOrDefault(false)
        }
        val dolbyVision = decoders.filter { codec -> codec.supportedTypes.any { it.equals("video/dolby-vision", ignoreCase = true) } }
            .flatMap { codec -> runCatching { codec.getCapabilitiesForType("video/dolby-vision").profileLevels.toList() }.getOrDefault(emptyList()) }
            .mapNotNull { dolbyVisionProfile(it.profile) }
            .distinct().sorted()
        val decoded = decoders.flatMap { it.supportedTypes.toList() }.mapNotNull { AUDIO[it.lowercase()] }
        val passed = runCatching { passthrough(context) }.getOrDefault(emptyList()).map { if (it == "dts_hd") "dts" else it }
        val software = if (softwareAudio()) SOFTWARE_AUDIO else emptyList()
        PlaybackDevice(
            videoCodecs = video,
            hevcMain10 = if ("hevc" in video) main10 else null,
            audioCodecs = (decoded + passed + software).distinct(),
            // Null, not empty, when the screen could not be read: empty says SDR, and gets 4K tone-mapped.
            hdr = runCatching { hdr(context) }.getOrNull(),
            dolbyVisionProfiles = dolbyVision.ifEmpty { null },
            atmos = runCatching { atmos(context) }.getOrNull(),
        )
    }.getOrNull()

    /**
     * The Dolby Vision profile number of a `MediaCodecInfo.CodecProfileLevel.DolbyVisionProfile*` value:
     * each is one bit, from Dvav.Per (profile 0) up. Null for anything else.
     */
    fun dolbyVisionProfile(bit: Int): Int? =
        if (bit > 0 && bit and (bit - 1) == 0) Integer.numberOfTrailingZeros(bit).takeIf { it <= 10 } else null

    /** Whether an HDMI output takes Dolby Digital Plus with Atmos (E-AC-3 JOC), as the receiver or soundbar says it does. */
    private fun atmos(context: Context): Boolean {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_HDMI || it.type == AudioDeviceInfo.TYPE_HDMI_ARC || it.type == AudioDeviceInfo.TYPE_HDMI_EARC }
            .any { device -> AudioFormat.ENCODING_E_AC3_JOC in device.encodings }
    }

    /** The FFmpeg audio renderer is in this build (see SoftwareAudioRenderersFactory): it decodes the sound nothing else on the TV can. */
    private fun softwareAudio(): Boolean =
        runCatching { Class.forName("io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer") }.isSuccess

    private val PLAYER_VIDEO = mapOf(
        "video/avc" to "h264", "video/hevc" to "hevc", "video/x-vnd.on2.vp9" to "vp9", "video/av01" to "av1",
        "video/dolby-vision" to "dolby_vision", "video/mpeg2" to "mpeg2", "video/wvc1" to "vc1", "video/x-ms-wmv" to "vc1",
        "video/mp4v-es" to "mpeg4",
    )

    private val AUDIO = mapOf(
        "audio/mp4a-latm" to "aac", "audio/ac3" to "ac3", "audio/eac3" to "eac3", "audio/eac3-joc" to "eac3",
        "audio/vnd.dts" to "dts", "audio/vnd.dts.hd" to "dts", "audio/true-hd" to "truehd", "audio/flac" to "flac",
        "audio/opus" to "opus", "audio/mpeg" to "mp3", "audio/vorbis" to "vorbis", "audio/mpeg-l2" to "mp2", "audio/raw" to "pcm",
    )

    private val SOFTWARE_AUDIO = listOf("aac", "ac3", "eac3", "dts", "truehd", "flac", "opus", "mp3", "vorbis", "mp2", "pcm")

    @Suppress("DEPRECATION")
    private fun hdr(context: Context): List<String> {
        val display = (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay
        return display.hdrCapabilities?.supportedHdrTypes?.toList().orEmpty().mapNotNull {
            when (it) {
                Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "dolby_vision"
                Display.HdrCapabilities.HDR_TYPE_HDR10 -> "hdr10"
                Display.HdrCapabilities.HDR_TYPE_HLG -> "hlg"
                Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "hdr10_plus"
                else -> null
            }
        }.distinct()
    }

    private val VIDEO = mapOf("video/avc" to "h264", "video/hevc" to "hevc", "video/x-vnd.on2.vp9" to "vp9", "video/av01" to "av1", "video/dolby-vision" to "dolby_vision")

    private fun videoCodecs(): List<String> = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .filter { !it.isEncoder }
        .flatMap { it.supportedTypes.toList() }
        .mapNotNull { VIDEO[it.lowercase()] }
        .distinct()

    private fun passthrough(context: Context): List<String> {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val encodings = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_HDMI || it.type == AudioDeviceInfo.TYPE_HDMI_ARC || it.type == AudioDeviceInfo.TYPE_HDMI_EARC }
            .flatMap { it.encodings.toList() }
        return encodings.mapNotNull {
            when (it) {
                AudioFormat.ENCODING_AC3 -> "ac3"
                AudioFormat.ENCODING_E_AC3 -> "eac3"
                AudioFormat.ENCODING_DTS -> "dts"
                AudioFormat.ENCODING_DTS_HD -> "dts_hd"
                AudioFormat.ENCODING_DOLBY_TRUEHD -> "truehd"
                else -> null
            }
        }.distinct()
    }
}

package com.streamhub.tv.feature.player

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

/** One HEVC decoder of this TV, as far as Quality needs it. */
data class HevcDecoder(
    /** Runs on the TV's chip: a software decoder is too slow for 4K, whatever sizes it lists. */
    val hardware: Boolean,
    /** Decodes 3840 by 2160 at a film's frame rate. */
    val plays2160: Boolean,
    /** Has a 10-bit profile (Main 10), which an HDR picture needs. */
    val main10: Boolean,
)

/**
 * What this TV decodes of HEVC at 4K, as the server is told (`video_hevc`): [MAIN10] when a hardware
 * decoder plays 3840 by 2160 in 10 bits, [MAIN] in 8 bits only, null when none does. The server uses
 * HEVC for the 4K rows and to keep an HDR picture HDR, and only when told the TV can show it.
 */
object HevcDecode {
    const val MAIN = "main"
    const val MAIN10 = "main10"

    /** The decision, apart from the platform so it is tested as it stands. */
    fun best(decoders: List<HevcDecoder>): String? {
        val able = decoders.filter { it.hardware && it.plays2160 }
        return when {
            able.any { it.main10 } -> MAIN10
            able.isNotEmpty() -> MAIN
            else -> null
        }
    }

    /** This TV's answer, read from the platform once; a list that cannot be read is no decoder. */
    val device: String? by lazy { runCatching { best(decoders()) }.getOrNull() }

    private val TEN_BIT = setOf(
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10,
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10,
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus,
    )

    private fun decoders(): List<HevcDecoder> = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }.mapNotNull { info ->
        val type = info.supportedTypes.firstOrNull { it.equals("video/hevc", ignoreCase = true) } ?: return@mapNotNull null
        val capabilities = runCatching { info.getCapabilitiesForType(type) }.getOrNull() ?: return@mapNotNull null
        val video = capabilities.videoCapabilities ?: return@mapNotNull null
        HevcDecoder(
            hardware = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isHardwareAccelerated
                else !info.name.startsWith("OMX.google.", ignoreCase = true) && !info.name.startsWith("c2.android.", ignoreCase = true),
            plays2160 = runCatching { video.areSizeAndRateSupported(3840, 2160, 24.0) }.getOrDefault(false),
            main10 = capabilities.profileLevels.orEmpty().any { it.profile in TEN_BIT },
        )
    }
}

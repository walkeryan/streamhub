package com.streamhub.tv.core.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The HDR10 brightness a picture was made for, when the file says it only inside the picture.
 *
 * An HDR10 picture comes with its mastering display (primaries, white point, peak and black) and
 * its content light levels (MaxCLL, MaxFALL). The TV tone maps by them. Media3 takes them from the
 * Matroska header alone, and many 4K Blu-ray remuxes have no such header entry: the values are
 * in the HEVC stream, as SEI messages (137 and 144) in front of each key frame. Without them the
 * TV is told HDR10 and nothing about it, and falls back on a guess that makes the picture flat.
 * Here they are read from the first frame and put on the track's format, the way Media3 itself
 * would have put the header's.
 */
@OptIn(UnstableApi::class)
internal object HdrStaticInfo {
    private const val NAL_PREFIX_SEI = 39
    private const val SEI_MASTERING_DISPLAY = 137
    private const val SEI_CONTENT_LIGHT_LEVEL = 144

    /** Whether [format] is an HDR10 HEVC picture the file gave no brightness for. */
    fun missing(format: Format): Boolean {
        val color = format.colorInfo ?: return false
        return format.sampleMimeType == MimeTypes.VIDEO_H265 &&
            color.colorTransfer == C.COLOR_TRANSFER_ST2084 &&
            color.hdrStaticInfo == null
    }

    /** [format] with [info] as its HDR static info; [format] itself when there is none. */
    fun withInfo(format: Format, info: ByteArray?): Format {
        val color = format.colorInfo ?: return format
        if (info == null) return format
        return format.buildUpon().setColorInfo(color.buildUpon().setHdrStaticInfo(info).build()).build()
    }

    /**
     * The static info in the frame in [data] from [start], [size] bytes of NAL units each behind a
     * start code (as the Matroska extractor writes them), in the layout Media3 and
     * MediaFormat.KEY_HDR_STATIC_INFO use (CTA-861.3, type 1, little endian). Null without a
     * mastering display message; the frame is not changed.
     */
    fun fromFrame(data: ByteArray, start: Int, size: Int): ByteArray? {
        var mastering: IntArray? = null
        var light: IntArray? = null
        for ((from, to) in units(data, start, start + size)) {
            if (to - from < 3 || (data[from].toInt() shr 1) and 0x3f != NAL_PREFIX_SEI) continue
            val rbsp = unescaped(data, from + 2, to)
            var at = 0
            // sei_message()s until the trailing bits (0x80) or the end.
            while (at < rbsp.size && rbsp[at] != 0x80.toByte()) {
                var type = 0
                while (at < rbsp.size && rbsp[at] == 0xFF.toByte()) { type += 255; at++ }
                if (at >= rbsp.size) break
                type += rbsp[at++].toInt() and 0xFF
                var length = 0
                while (at < rbsp.size && rbsp[at] == 0xFF.toByte()) { length += 255; at++ }
                if (at >= rbsp.size) break
                length += rbsp[at++].toInt() and 0xFF
                if (at + length > rbsp.size) break
                when {
                    type == SEI_MASTERING_DISPLAY && length >= 24 -> mastering = IntArray(10) { i ->
                        // Eight 16-bit values (green, blue, red, white: x then y), then two 32-bit ones.
                        if (i < 8) u16(rbsp, at + 2 * i) else u32(rbsp, at + 16 + 4 * (i - 8))
                    }
                    type == SEI_CONTENT_LIGHT_LEVEL && length >= 4 -> light = intArrayOf(u16(rbsp, at), u16(rbsp, at + 2))
                }
                at += length
            }
        }
        val m = mastering ?: return null
        val l = light ?: intArrayOf(0, 0)
        return ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0)
            // Red, green, blue, white, in units of 0.00002, as the message has them.
            for (i in intArrayOf(4, 5, 0, 1, 2, 3, 6, 7)) putShort(m[i].toShort())
            // Peak in cd/m², black in 0.0001 cd/m² (the message has both in 0.0001 cd/m²).
            putShort((m[8] / 10_000).coerceAtMost(0xFFFF).toShort())
            putShort(m[9].coerceAtMost(0xFFFF).toShort())
            putShort(l[0].toShort())
            putShort(l[1].toShort())
        }.array()
    }

    /** Each NAL unit's bytes, header first, start code left out. */
    private fun units(data: ByteArray, start: Int, end: Int): List<Pair<Int, Int>> {
        val found = mutableListOf<Pair<Int, Int>>()
        var unit = -1
        var i = start
        while (i + 2 < end) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                // A zero before the code (00 00 00 01) belongs to the code, not to the unit before it.
                if (unit >= 0) found += unit to (if (i - 1 >= unit && data[i - 1].toInt() == 0) i - 1 else i)
                unit = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (unit in start until end) found += unit to end
        return found
    }

    /** [data] from [from] to [to] without its emulation prevention bytes (the 3 of 00 00 03). */
    private fun unescaped(data: ByteArray, from: Int, to: Int): ByteArray {
        val out = ByteArray(to - from)
        var n = 0
        var zeros = 0
        for (i in from until to) {
            val b = data[i]
            if (zeros >= 2 && b.toInt() == 3) { zeros = 0; continue }
            zeros = if (b.toInt() == 0) zeros + 1 else 0
            out[n++] = b
        }
        return out.copyOf(n)
    }

    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    private fun u32(b: ByteArray, at: Int): Int {
        val v = (u16(b, at).toLong() shl 16) or u16(b, at + 2).toLong()
        return v.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}

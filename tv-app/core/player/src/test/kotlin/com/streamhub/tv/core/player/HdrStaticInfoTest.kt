package com.streamhub.tv.core.player

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.test.utils.FakeTrackOutput
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HdrStaticInfoTest {
    private val pq = ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020).setColorTransfer(C.COLOR_TRANSFER_ST2084).setColorRange(C.COLOR_RANGE_LIMITED).build()
    private fun hevc(color: ColorInfo? = pq, mime: String = MimeTypes.VIDEO_H265) =
        Format.Builder().setSampleMimeType(mime).setWidth(3840).setHeight(2160).setColorInfo(color).build()

    private val code = byteArrayOf(0, 0, 0, 1)
    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32(v: Int) = u16(v ushr 16) + u16(v and 0xFFFF)

    /** A 4K Blu-ray's: BT.2020 primaries, D65, 1000 cd/m² peak, 0.005 cd/m² black; MaxCLL 1000, MaxFALL 400. */
    private val masteringPayload = u16(8500) + u16(39850) + u16(6550) + u16(2300) + u16(35400) + u16(14600) +
        u16(15635) + u16(16450) + u32(10_000_000) + u32(50)
    private val lightPayload = u16(1000) + u16(400)

    /** A prefix SEI NAL unit with the two messages, escaped as the bitstream has it (00 00 0x → 00 00 03 0x). */
    private fun sei(withLight: Boolean = true): ByteArray {
        val rbsp = byteArrayOf(137.toByte(), 24) + masteringPayload +
            (if (withLight) byteArrayOf(144.toByte(), 4) + lightPayload else ByteArray(0)) + byteArrayOf(0x80.toByte())
        val escaped = mutableListOf<Byte>()
        var zeros = 0
        for (b in rbsp) {
            if (zeros >= 2 && (b.toInt() and 0xFF) <= 3) { escaped += 3; zeros = 0 }
            escaped += b
            zeros = if (b.toInt() == 0) zeros + 1 else 0
        }
        return code + byteArrayOf(0x4E, 0x01) + escaped.toByteArray()
    }

    private fun unit(type: Int, mark: Int) = code + byteArrayOf((type shl 1).toByte(), 1, mark.toByte(), 0x80.toByte())
    private val aud = unit(35, 1)
    private val slice = unit(19, 2)

    private val expected: ByteArray = ByteBuffer.allocate(25).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(0)
        for (v in intArrayOf(35400, 14600, 8500, 39850, 6550, 2300, 15635, 16450, 1000, 50, 1000, 400)) putShort(v.toShort())
    }.array()

    @Test
    fun `the brightness is read from the messages in front of a key frame`() {
        val frame = aud + sei() + slice
        // Not at the start of the buffer, with bytes after it that are not the frame's.
        val data = byteArrayOf(9, 9) + frame + byteArrayOf(7, 7)
        assertTrue(sei().size > 4 + 2 + 1 + 1 + 24 + 1 + 1 + 4 + 1) // escaped: longer than the plain messages
        assertArrayEquals(expected, HdrStaticInfo.fromFrame(data, 2, frame.size))
        assertArrayEquals(byteArrayOf(9, 9) + frame + byteArrayOf(7, 7), data)
    }

    @Test
    fun `without a light level message the levels are unknown, and without a mastering display there is nothing`() {
        val frame = aud + sei(withLight = false) + slice
        val info = HdrStaticInfo.fromFrame(frame, 0, frame.size)!!
        assertArrayEquals(expected.copyOf(21), info.copyOf(21))
        assertArrayEquals(ByteArray(4), info.copyOfRange(21, 25))
        assertNull(HdrStaticInfo.fromFrame(aud + slice, 0, (aud + slice).size))
        assertNull(HdrStaticInfo.fromFrame(ByteArray(0), 0, 0))
    }

    @Test
    fun `only an HDR10 HEVC picture with no brightness of its own is filled in`() {
        assertTrue(HdrStaticInfo.missing(hevc()))
        assertFalse(HdrStaticInfo.missing(hevc(pq.buildUpon().setHdrStaticInfo(expected).build())))
        assertFalse(HdrStaticInfo.missing(hevc(pq.buildUpon().setColorTransfer(C.COLOR_TRANSFER_HLG).build())))
        assertFalse(HdrStaticInfo.missing(hevc(ColorInfo.SDR_BT709_LIMITED)))
        assertFalse(HdrStaticInfo.missing(hevc(null)))
        assertFalse(HdrStaticInfo.missing(hevc(mime = MimeTypes.VIDEO_DOLBY_VISION)))
        assertFalse(HdrStaticInfo.missing(hevc(mime = MimeTypes.VIDEO_H264)))
        val format = hevc()
        assertSame(format, HdrStaticInfo.withInfo(format, null))
    }

    private fun write(track: BaseLayerTrackOutput, vararg units: ByteArray) = units.forEach { u ->
        // As the extractor writes them: start code and payload apart.
        track.sampleData(ParsableByteArray(u.copyOfRange(0, 4)), 4)
        track.sampleData(ParsableByteArray(u.copyOfRange(4, u.size)), u.size - 4)
    }

    @Test
    fun `the player is told the brightness again before the first frame, and every frame reaches it whole`() {
        val out = FakeTrackOutput(C.TRACK_TYPE_VIDEO, /* deduplicateConsecutiveFormats = */ true)
        val track = BaseLayerTrackOutput(out, decodes = { true })
        track.format(hevc())
        // Told at once, as the file has it, so the player reads the tracks as soon as ever.
        assertEquals(hevc(), out.lastFormat)
        val first = aud + sei() + slice
        write(track, aud, sei(), slice)
        // The next frame is partly written when the first is committed (offset).
        write(track, aud)
        track.sampleMetadata(1_000, C.BUFFER_FLAG_KEY_FRAME, first.size, aud.size, null)
        assertArrayEquals(expected, out.lastFormat?.colorInfo?.hdrStaticInfo)
        assertEquals(C.COLOR_TRANSFER_ST2084, out.lastFormat?.colorInfo?.colorTransfer)
        assertEquals(3840, out.lastFormat?.width)
        // From here frames pass straight through.
        write(track, slice)
        track.sampleMetadata(2_000, 0, aud.size + slice.size, 0, null)
        write(track, aud, slice)
        track.sampleMetadata(3_000, 0, aud.size + slice.size, 0, null)
        out.assertSampleCount(3)
        out.assertSample(0, first, 1_000, C.BUFFER_FLAG_KEY_FRAME, null)
        out.assertSample(1, aud + slice, 2_000, 0, null)
        out.assertSample(2, aud + slice, 3_000, 0, null)
    }

    @Test
    fun `a first frame with no brightness leaves the format as the file has it`() {
        val out = FakeTrackOutput(C.TRACK_TYPE_VIDEO, false)
        val track = BaseLayerTrackOutput(out, decodes = { true })
        val format = hevc()
        track.format(format)
        write(track, aud, slice)
        track.sampleMetadata(1_000, C.BUFFER_FLAG_KEY_FRAME, aud.size + slice.size, 0, null)
        assertSame(format, out.lastFormat)
        out.assertSample(0, aud + slice, 1_000, C.BUFFER_FLAG_KEY_FRAME, null)
    }

    @Test
    fun `a Blu-ray Dolby Vision base layer gets the brightness too, and still loses its Dolby Vision units`() {
        val out = FakeTrackOutput(C.TRACK_TYPE_VIDEO, /* deduplicateConsecutiveFormats = */ true)
        val track = BaseLayerTrackOutput(out, decodes = { false })
        track.format(hevc(mime = MimeTypes.VIDEO_DOLBY_VISION).buildUpon().setCodecs("dvhe.07.06").build())
        val rpu = unit(62, 3)
        write(track, aud, sei(), slice, rpu)
        track.sampleMetadata(1_000, C.BUFFER_FLAG_KEY_FRAME, (aud + sei() + slice + rpu).size, 0, null)
        assertEquals(MimeTypes.VIDEO_H265, out.lastFormat?.sampleMimeType)
        assertArrayEquals(expected, out.lastFormat?.colorInfo?.hdrStaticInfo)
        out.assertSample(0, aud + sei() + slice, 1_000, C.BUFFER_FLAG_KEY_FRAME, null)
    }
}

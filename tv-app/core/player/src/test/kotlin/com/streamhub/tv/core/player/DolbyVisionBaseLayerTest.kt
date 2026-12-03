package com.streamhub.tv.core.player

import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.test.utils.FakeExtractorOutput
import androidx.media3.test.utils.FakeTrackOutput
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DolbyVisionBaseLayerTest {
    private val hdr10 = ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020).setColorTransfer(C.COLOR_TRANSFER_ST2084).setColorRange(C.COLOR_RANGE_LIMITED).build()

    private fun dolbyVision(codecs: String) = Format.Builder()
        .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).setCodecs(codecs).setWidth(3840).setHeight(2160).setColorInfo(hdr10).build()

    private val noDecoder: (Format) -> Boolean = { false }

    @Test
    fun `a profile 7 picture this TV has no Dolby Vision decoder for is its HEVC base layer`() {
        val shown = DolbyVisionBaseLayer.playable(dolbyVision("dvhe.07.06"), noDecoder)
        assertEquals(MimeTypes.VIDEO_H265, shown.sampleMimeType)
        // Nothing claims a Dolby Vision profile any more; the picture's size and HDR10 colours are the file's.
        assertEquals(null, shown.codecs)
        assertEquals(3840, shown.width)
        assertEquals(2160, shown.height)
        assertEquals(hdr10, shown.colorInfo)
        assertEquals(MimeTypes.VIDEO_H265, DolbyVisionBaseLayer.playable(dolbyVision("dvh1.07.09"), noDecoder).sampleMimeType)
    }

    @Test
    fun `everything else is left as the file says`() {
        // This TV decodes the profile: it gets the Dolby Vision track.
        val seven = dolbyVision("dvhe.07.06")
        assertSame(seven, DolbyVisionBaseLayer.playable(seven, decodes = { true }))
        // Profile 5 has no base layer an HEVC decoder can show; profile 8 is the library's own to hand over.
        for (codecs in listOf("dvhe.05.06", "dvh1.05.06", "hev1.08.06", "dvhe.04.06")) {
            val format = dolbyVision(codecs)
            assertSame(format, DolbyVisionBaseLayer.playable(format, noDecoder))
        }
        val noCodecs = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION).build()
        assertSame(noCodecs, DolbyVisionBaseLayer.playable(noCodecs, noDecoder))
        val hevc = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs("hvc1.2.4.L153.B0").build()
        assertSame(hevc, DolbyVisionBaseLayer.playable(hevc, noDecoder))
    }

    @Test
    fun `only the video track of a Matroska file passes through it`() {
        val factory = BaseLayerExtractorsFactory(streamExtractors(), noDecoder)
        val extractors = factory.createExtractors()
        assertEquals(1, extractors.count { it !is MatroskaExtractor && it.underlyingImplementation is MatroskaExtractor })
        // Live MPEG-TS is read by the extractor itself, as ExtractorsTest pins it.
        assertTrue(extractors.any { it is TsExtractor })
        assertEquals(streamExtractors().createExtractors().size, extractors.size)
        assertSame(factory, factory.setParseHagcMetadata(false))

        val audio = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_TRUEHD).build()
        val file = object : Extractor {
            override fun sniff(input: ExtractorInput) = true
            override fun init(output: ExtractorOutput) {
                output.track(1, C.TRACK_TYPE_VIDEO).format(dolbyVision("dvhe.07.06"))
                output.track(2, C.TRACK_TYPE_AUDIO).format(audio)
                output.endTracks()
            }
            override fun read(input: ExtractorInput, seekPosition: PositionHolder) = Extractor.RESULT_END_OF_INPUT
            override fun seek(position: Long, timeUs: Long) = Unit
            override fun release() = Unit
        }
        val output = FakeExtractorOutput()
        BaseLayerExtractor(file, noDecoder).init(output)
        assertEquals(MimeTypes.VIDEO_H265, output.trackOutputs[1].lastFormat?.sampleMimeType)
        assertSame(audio, output.trackOutputs[2].lastFormat)
        assertTrue(output.tracksEnded)
    }

    // ---- The Dolby Vision units of a frame ----

    private val code4 = byteArrayOf(0, 0, 0, 1)
    private val code3 = byteArrayOf(0, 0, 1)
    /** A NAL unit of [type] with a payload that says which one it is. */
    private fun unit(type: Int, mark: Int, code: ByteArray = code4) = code + byteArrayOf((type shl 1).toByte(), 1, mark.toByte(), 0x80.toByte())
    private val aud = unit(35, 1)
    private val slice = unit(1, 2)
    private val rpu = unit(62, 3)
    private val layer = unit(63, 4)

    private fun stripped(vararg units: ByteArray): ByteArray {
        val frame = units.fold(ByteArray(0)) { all, u -> all + u }
        // Not at the start of the buffer, and with bytes after it that are not the frame's.
        val data = byteArrayOf(9, 9) + frame + byteArrayOf(7, 7, 7)
        val kept = DolbyVisionBaseLayer.withoutDolbyVisionUnits(data, 2, frame.size)
        assertEquals(listOf<Byte>(7, 7, 7), data.drop(2 + frame.size))
        return data.copyOfRange(2, 2 + kept)
    }

    @Test
    fun `a frame loses its Dolby Vision units and nothing else`() {
        assertArrayEquals(aud + slice, stripped(aud, slice, layer, rpu))
        assertArrayEquals(aud + slice + slice, stripped(aud, rpu, slice, layer, layer, slice))
        assertArrayEquals(aud + slice, stripped(aud, slice))
        assertArrayEquals(ByteArray(0), stripped(rpu, layer))
        // Three-byte start codes, and a mix of both.
        val short = unit(1, 5, code3)
        assertArrayEquals(short + aud, stripped(unit(62, 6, code3), short, unit(63, 7, code3), aud))
        // Bytes that are no NAL units at all are passed on as they are.
        val odd = byteArrayOf(1, 2, 3, 4, 5)
        assertArrayEquals(odd, stripped(odd))
        assertArrayEquals(ByteArray(0), stripped())
    }

    @Test
    fun `frames reach the player whole, in order and without the Dolby Vision units`() {
        val out = FakeTrackOutput(C.TRACK_TYPE_VIDEO, false)
        val track = BaseLayerTrackOutput(out, noDecoder)
        track.format(dolbyVision("dvhe.07.06"))
        // Written the way the extractor does: start code and payload apart, the frame's end said afterwards.
        fun write(vararg units: ByteArray) = units.forEach { u ->
            track.sampleData(ParsableByteArray(u.copyOfRange(0, 4)), 4)
            track.sampleData(ParsableByteArray(u.copyOfRange(4, u.size)), u.size - 4)
        }
        write(aud, slice, rpu, layer)
        track.sampleMetadata(1_000, C.BUFFER_FLAG_KEY_FRAME, aud.size + slice.size + rpu.size + layer.size, 0, null)
        // The next frame is partly written when this one is committed (offset).
        write(aud, slice, layer, rpu)
        write(aud)
        track.sampleMetadata(2_000, 0, aud.size + slice.size + layer.size + rpu.size, aud.size, null)
        write(slice)
        track.sampleMetadata(3_000, 0, aud.size + slice.size, 0, null)
        out.assertSampleCount(3)
        out.assertSample(0, aud + slice, 1_000, C.BUFFER_FLAG_KEY_FRAME, null)
        out.assertSample(1, aud + slice, 2_000, 0, null)
        out.assertSample(2, aud + slice, 3_000, 0, null)

        // A seek drops what was read of a frame that will never be finished.
        write(aud, rpu)
        track.reset()
        write(aud, slice)
        track.sampleMetadata(9_000, C.BUFFER_FLAG_KEY_FRAME, aud.size + slice.size, 0, null)
        out.assertSample(3, aud + slice, 9_000, C.BUFFER_FLAG_KEY_FRAME, null)
    }

    @Test
    fun `a track that stays as it is passes through untouched`() {
        val out = FakeTrackOutput(C.TRACK_TYPE_VIDEO, false)
        val track = BaseLayerTrackOutput(out, noDecoder)
        val hevc = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H265).build()
        track.format(hevc)
        val frame = aud + slice + rpu
        track.sampleData(ParsableByteArray(frame), frame.size)
        track.sampleMetadata(5_000, C.BUFFER_FLAG_KEY_FRAME, frame.size, 0, null)
        assertSame(hevc, out.lastFormat)
        out.assertSample(0, frame, 5_000, C.BUFFER_FLAG_KEY_FRAME, null)
    }
}

package com.streamhub.tv.core.player

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractor
import androidx.media3.extractor.ForwardingExtractorOutput
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.SubtitleParser
import java.io.EOFException

/**
 * A Dolby Vision profile 7 picture (a 4K Blu-ray's) on a TV with no decoder for that profile.
 *
 * Such a track is an ordinary HEVC picture in HDR10 with the Dolby Vision layer beside it, in NAL
 * units of two types HEVC leaves unspecified (62: the metadata, 63: the enhancement layer). Media3
 * hands a Dolby Vision track to an HEVC decoder for profiles 4 and 8 only, so without this a TV
 * that plays 4K HDR HEVC refuses the whole file and is sent a conversion of it. Here the track is
 * named for what its base layer is, HEVC, and the file itself plays: 4K, in HDR10. The Dolby
 * Vision units are taken out of each frame on the way, so the decoder is given HEVC and nothing
 * it would have to know to pass over.
 *
 * Profile 5 has no such base layer (its colours mean nothing without the Dolby Vision layer) and is
 * left alone, as is any track this TV does decode as Dolby Vision.
 */
@OptIn(UnstableApi::class)
internal object DolbyVisionBaseLayer {
    private val PROFILE_7 = Regex("""^dvh[e1]\.07\..*""")

    /** [format] as the player is to see it; [decodes] is whether this TV has a decoder for a format as it stands. */
    fun playable(format: Format, decodes: (Format) -> Boolean): Format {
        if (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) return format
        if (format.codecs?.let(PROFILE_7::matches) != true || decodes(format)) return format
        // The base layer's own profile and level, read from its parameter sets; unknown is no claim at all.
        val codecs = runCatching { NalUnitUtil.getH265BaseLayerCodecsString(format.initializationData) }.getOrNull()
        return format.buildUpon().setSampleMimeType(MimeTypes.VIDEO_H265).setCodecs(codecs).build()
    }

    /**
     * Takes the Dolby Vision units out of the frame in [data] from [start], [size] bytes of NAL
     * units each behind a start code (as the Matroska extractor writes them), moving what is kept
     * up to [start]. Returns the size that is left.
     */
    fun withoutDolbyVisionUnits(data: ByteArray, start: Int, size: Int): Int {
        val end = start + size
        var kept = start
        var unit = start
        while (unit < end) {
            // The unit runs to the next start code; a zero before that code belongs to the code.
            var next = end
            var i = startCode(data, unit, end)?.plus(3) ?: end
            while (i + 2 < end) {
                if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
                    next = if (data[i - 1].toInt() == 0) i - 1 else i
                    break
                }
                i++
            }
            val header = startCode(data, unit, next)?.plus(3)
            val type = if (header != null && header < next) (data[header].toInt() shr 1) and 0x3f else -1
            if (type != NAL_DOLBY_VISION_RPU && type != NAL_DOLBY_VISION_EL) {
                if (kept != unit) System.arraycopy(data, unit, data, kept, next - unit)
                kept += next - unit
            }
            unit = next
        }
        return kept - start
    }

    /** Where the start code (00 00 01) of the unit at [from] begins, when the unit begins with one (after at most one more zero). */
    private fun startCode(data: ByteArray, from: Int, end: Int): Int? {
        for (at in from..minOf(from + 1, end - 3)) {
            if (data[at].toInt() == 0 && data[at + 1].toInt() == 0 && data[at + 2].toInt() == 1) return at
        }
        return null
    }

    private const val NAL_DOLBY_VISION_RPU = 62
    private const val NAL_DOLBY_VISION_EL = 63

    /** Whether one of this TV's decoders takes [format]; a list that cannot be read is none. */
    fun deviceDecodes(context: Context, format: Format): Boolean {
        val mime = format.sampleMimeType ?: return false
        return try {
            MediaCodecUtil.getDecoderInfos(mime, false, false).any { it.isFormatSupported(context, format) }
        } catch (_: MediaCodecUtil.DecoderQueryException) {
            false
        }
    }
}

/**
 * [delegate]'s extractors, with [DolbyVisionBaseLayer.playable] applied to the video tracks of
 * Matroska files, the container such films come in. Every other extractor is the delegate's own.
 */
@OptIn(UnstableApi::class)
internal class BaseLayerExtractorsFactory(
    private val delegate: ExtractorsFactory,
    private val decodes: (Format) -> Boolean,
) : ExtractorsFactory {
    override fun createExtractors(): Array<Extractor> = wrapped(delegate.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        wrapped(delegate.createExtractors(uri, responseHeaders))

    // The delegate's setters answer with the delegate: answered with this factory instead, so a caller that keeps the answer keeps the wrapping.
    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory =
        apply { delegate.setSubtitleParserFactory(subtitleParserFactory) }

    @Deprecated("As the interface's.")
    @Suppress("DEPRECATION")
    override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory =
        apply { delegate.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled) }

    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies: Int): ExtractorsFactory =
        apply { delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(codecsToParseWithinGopSampleDependencies) }

    override fun setParseHagcMetadata(parseHagcMetadata: Boolean): ExtractorsFactory =
        apply { delegate.setParseHagcMetadata(parseHagcMetadata) }

    private fun wrapped(extractors: Array<Extractor>): Array<Extractor> =
        Array(extractors.size) { i -> extractors[i].let { if (it is MatroskaExtractor) BaseLayerExtractor(it, decodes) else it } }
}

@OptIn(UnstableApi::class)
internal class BaseLayerExtractor(delegate: Extractor, private val decodes: (Format) -> Boolean) : ForwardingExtractor(delegate) {
    private val tracks = mutableListOf<BaseLayerTrackOutput>()

    override fun init(output: ExtractorOutput) = super.init(object : ForwardingExtractorOutput(output) {
        override fun track(id: Int, type: Int): TrackOutput {
            val track = super.track(id, type)
            return if (type == C.TRACK_TYPE_VIDEO) BaseLayerTrackOutput(track, decodes).also(tracks::add) else track
        }
    })

    override fun seek(position: Long, timeUs: Long) {
        // What was read of a frame before the seek is not part of any frame after it.
        tracks.forEach(BaseLayerTrackOutput::reset)
        super.seek(position, timeUs)
    }
}

/**
 * A video track on its way to the player: its format as [DolbyVisionBaseLayer.playable] has it, and
 * when that made it HEVC, each frame without its Dolby Vision units. A frame is held here until the
 * extractor says where it ends ([sampleMetadata]), since only a whole frame can be taken apart.
 *
 * An HDR10 track the file gave no brightness for ([HdrStaticInfo]) is told to the player as the file
 * has it, and again, with the brightness its first frame carries, just before that frame: the
 * player then reads the tracks as soon as before, and the decoder starts with the brightness.
 */
@OptIn(UnstableApi::class)
internal class BaseLayerTrackOutput(private val output: TrackOutput, private val decodes: (Format) -> Boolean) : TrackOutput {
    private var baseLayer = false
    /** The format to give again, with the HDR brightness, once the first frame has said it. */
    private var pending: Format? = null
    private val holding get() = baseLayer || pending != null
    private var held = ByteArray(0)
    private var length = 0
    /** Bytes held that are not picture data (encryption or supplemental): a frame with any is passed on whole. */
    private var other = 0
    private val scratch = ParsableByteArray()

    fun reset() { length = 0; other = 0 }

    override fun durationUs(durationUs: Long) = output.durationUs(durationUs)

    override fun format(format: Format) {
        val shown = DolbyVisionBaseLayer.playable(format, decodes)
        baseLayer = shown !== format
        reset()
        pending = shown.takeIf(HdrStaticInfo::missing)
        output.format(shown)
    }

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        if (!holding) return output.sampleData(input, length, allowEndOfInput, sampleDataPart)
        room(length)
        val read = input.read(held, this.length, length)
        if (read == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw EOFException()
        }
        this.length += read
        if (sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) other += read
        return read
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        if (!holding) return output.sampleData(data, length, sampleDataPart)
        room(length)
        data.readBytes(held, this.length, length)
        this.length += length
        if (sampleDataPart != TrackOutput.SAMPLE_DATA_PART_MAIN) other += length
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        if (!holding) return output.sampleMetadata(timeUs, flags, size, offset, cryptoData)
        // Held: this frame's [size] bytes, then [offset] bytes of what follows it.
        val start = length - offset - size
        if (start < 0) { reset(); return }
        pending?.let { format ->
            // Read before the Dolby Vision units go: they are not where the brightness is, but the frame is the file's.
            val info = if (other == 0) HdrStaticInfo.fromFrame(held, start, size) else null
            if (info != null) output.format(HdrStaticInfo.withInfo(format, info))
            pending = null
        }
        val kept = if (baseLayer && other == 0) DolbyVisionBaseLayer.withoutDolbyVisionUnits(held, start, size) else size
        scratch.reset(held, start + kept)
        scratch.setPosition(start)
        output.sampleData(scratch, kept)
        output.sampleMetadata(timeUs, flags, kept, 0, cryptoData)
        if (!holding && offset > 0) {
            // Frames pass straight through from here: what is held of the next one goes ahead of it.
            scratch.reset(held, length)
            scratch.setPosition(length - offset)
            output.sampleData(scratch, offset)
            length = 0
        } else {
            System.arraycopy(held, length - offset, held, 0, offset)
            length = offset
        }
        other = 0
    }

    private fun room(more: Int) {
        if (length + more > held.size) held = held.copyOf(maxOf(length + more, held.size * 2, 1 shl 16))
    }
}

package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackRequest

/** What the viewer chose under Quality in the player's settings; remembered by the TV for later titles. */
sealed interface QualityChoice {
    /** The original, lowered when the picture keeps stalling (see [QualityPolicy.stepDown]). The default. */
    data object Auto : QualityChoice

    /** The file as it is, whatever the connection does. */
    data object Original : QualityChoice

    /**
     * One row of [QualityPolicy.LADDER]: a picture of at most this class ([height]: 2160, 1080, 720
     * or 480) whose video is held to [kbps]. Also what is in force on a converted stream.
     */
    data class Cap(val height: Int, val kbps: Int) : QualityChoice
}

/** One row of the Quality section: [checked] is the tick, [detail] the small word at the row's end. */
data class QualityRow(val choice: QualityChoice, val label: String, val detail: String? = null, val checked: Boolean = false)

/**
 * The file being played, as far as Quality needs it: the server's probe (`media_info`), else the
 * height this TV's decoder showed. [kbps] is the whole file's rate; [dynamicRange] is sdr, hdr10 or
 * hlg, null when nobody knows.
 */
data class QualitySource(val width: Int? = null, val height: Int? = null, val kbps: Int? = null, val dynamicRange: String? = null)

/** What Auto remembers about one playback (one title in the player): a new title starts again from nothing. */
data class AutoQuality(
    /** When the picture stalled for lack of data, oldest first; only those inside the window are kept. */
    val stalls: List<Long> = emptyList(),
    /** When Auto last lowered the quality; null while it has not. */
    val steppedAtMs: Long? = null,
)

/**
 * The player's Quality choice: Auto, the original, and a ladder of sizes and bit rates.
 *
 * A row is the server's `max_height` and `max_bitrate_kbps`: the film is converted on the server,
 * scaled down to that class when it is larger, and its video held to that rate. The choices for a
 * title are Auto, the uncapped stream, and each row of [LADDER] that is no larger than the file and
 * below its bit rate; a row that would cost more than the file itself is not offered, and a file of
 * unknown height offers none (the section is then hidden). The 4K rows need more: a server that
 * encodes HEVC and a TV that decodes it at that size (see [fourK]).
 *
 * Auto plays the original and lowers it when the picture keeps stalling: [STALLS_TO_STEP] stalls
 * within [STALL_WINDOW_MS], where a stall is the picture stopping for data while it was playing
 * (the wait after a seek, a start or a track change is not one; the player counts them). Each step
 * goes to the best row at no more than [STEP_SHARE] of the rate that stalled, at most once per
 * [STEP_SPACING_MS], and never raises the quality again during the same playback: a link that could
 * not carry the film a minute ago is not tried again behind the viewer's back. While subtitles are
 * on it leaves the quality alone, because a converted stream carries none.
 *
 * Pure: no Android types, so the rule is unit-tested as it stands.
 */
object QualityPolicy {
    /** Every row the server offers, best first: 4K, 1080p, 720p and 480p, each at the video rates in kbit/s. */
    val LADDER: List<QualityChoice.Cap> = listOf(
        2160 to 40_000, 2160 to 25_000, 2160 to 15_000,
        1080 to 20_000, 1080 to 12_000, 1080 to 8_000, 1080 to 5_000,
        720 to 4_000, 720 to 2_800,
        480 to 1_400,
    ).map { (height, kbps) -> QualityChoice.Cap(height, kbps) }

    /** The rate a class had while a cap was a height alone: what an older stored choice, or a server that names no rate, means. */
    val DEFAULT_KBPS = mapOf(1080 to 5_000, 720 to 2_800, 480 to 1_400)

    const val STALLS_TO_STEP = 2
    const val STALL_WINDOW_MS = 120_000L
    const val STEP_SPACING_MS = 300_000L

    /** Auto lowers to a row of at most this share of the rate that stalled: a clear step, not a nudge. */
    const val STEP_SHARE = 0.6

    /** What the server holds the converted form of a file to when this TV cannot decode the file itself. */
    const val CONVERTED_CEILING = 1080

    /** The video rate of that uncapped converted form, in kbit/s: the rows on offer beside it are the ones below it. */
    const val CONVERTED_KBPS = 8_000

    /** Said under the rows: what a converted quality costs besides sharpness. */
    const val CONVERTED_NOTE = "Qualities other than the original are converted by the server: one audio track, and no subtitles from the file."

    /**
     * The class of a picture: 2160 (4K), 1080, 720 or 480, by whichever of its sides is the larger
     * for its shape, so a wide film that is 3840 by 1600 is still 4K. Height alone when the width is
     * unknown; null when the height is.
     */
    fun sourceClass(width: Int?, height: Int?): Int? {
        val h = height?.takeIf { it > 0 } ?: return null
        val w = width?.takeIf { it > 0 } ?: 0
        return when {
            w > 1920 || h > 1080 -> 2160
            w > 1280 || h > 720 -> 1080
            w > 854 || h > 480 -> 720
            else -> 480
        }
    }

    fun sourceClass(source: QualitySource): Int? = sourceClass(source.width, source.height)

    /**
     * Whether the 4K rows can be had for a file of [dynamicRange]: the server encodes HEVC
     * ([serverHevc], the descriptor's `tv_hevc_available`) and this TV decodes it at 3840 by 2160
     * ([tvHevc], see [HevcDecode]). An HDR picture is kept HDR, which is 10-bit: "main10" then, and
     * also for a picture whose range nobody knows.
     */
    fun fourK(serverHevc: Boolean, tvHevc: String?, dynamicRange: String?): Boolean =
        serverHevc && (tvHevc == HevcDecode.MAIN10 || (tvHevc == HevcDecode.MAIN && dynamicRange == "sdr"))

    /**
     * The rows [source] offers, best first. [convertedOnly]: this TV cannot decode the file and is
     * not sent HEVC either, so even its uncapped stream is the server's converted H.264 one, which is
     * [CONVERTED_CEILING] and [CONVERTED_KBPS] at most: the rows are the ones below that. [fourK]:
     * see the function of that name.
     */
    fun caps(source: QualitySource, convertedOnly: Boolean = false, fourK: Boolean = false): List<QualityChoice.Cap> {
        val sourceClass = sourceClass(source) ?: return emptyList()
        val top = if (convertedOnly) minOf(sourceClass, CONVERTED_CEILING) else sourceClass
        val rate = uncappedKbps(source, convertedOnly)
        return LADDER.filter { it.height <= top && (it.height < 2160 || (fourK && !convertedOnly)) && (rate == null || it.kbps < rate) }
    }

    /** The rate of the uncapped stream: the file's own, or the converted form's ceiling when that is lower or the only one there is. */
    private fun uncappedKbps(source: QualitySource, convertedOnly: Boolean): Int? {
        val rate = source.kbps?.takeIf { it > 0 }
        return if (convertedOnly) minOf(rate ?: CONVERTED_KBPS, CONVERTED_KBPS) else rate
    }

    /**
     * The row [choice] asks for on a title that offers [caps]; null is the uncapped stream. A row
     * the title does not offer (the file is smaller, or 4K cannot be had here) reads as the best
     * offered row at or below its rate, since the rate is what the connection was chosen for; with
     * none that low, as the original. Auto asks for none: what it lowers to is decided while the
     * title plays.
     */
    fun wanted(choice: QualityChoice, caps: List<QualityChoice.Cap>): QualityChoice.Cap? {
        val cap = choice as? QualityChoice.Cap ?: return null
        return if (cap in caps) cap else caps.filter { it.kbps <= cap.kbps }.maxByOrNull { it.kbps }
    }

    /**
     * The row a choice that names none (Auto, Original) plays at: none, which is the uncapped
     * stream, unless there is no such stream to have ([rowsOnly], see [rows]). The best row is then
     * the best there is, since the server's own uncapped converted form stops at 1080p.
     */
    fun unrowed(caps: List<QualityChoice.Cap>, rowsOnly: Boolean): QualityChoice.Cap? = caps.firstOrNull().takeIf { rowsOnly }

    /**
     * What a converted stream is held to, from what the server says of it (`media_info.max_height`
     * and `max_bitrate_kbps`); null for the uncapped one. A server that names no rate gave the one
     * asked for ([asked]) when the class is the same, else the class's rate of old.
     */
    fun inForce(maxHeight: Int?, maxKbps: Int?, asked: QualityChoice.Cap? = null): QualityChoice.Cap? {
        val height = maxHeight ?: return null
        val kbps = maxKbps ?: asked?.takeIf { it.height == height }?.kbps ?: DEFAULT_KBPS[height] ?: return null
        return QualityChoice.Cap(height, kbps)
    }

    /** "4K · 25 Mbps", "720p · 2.8 Mbps": a row as the viewer reads it. */
    fun label(cap: QualityChoice.Cap): String {
        val size = if (cap.height >= 2160) "4K" else "${cap.height}p"
        val whole = cap.kbps / 1000
        val tenth = cap.kbps % 1000 / 100
        return "$size · ${if (tenth == 0) "$whole" else "$whole.$tenth"} Mbps"
    }

    /** The file's size as the uncapped row says it: its class, or its height when it is smaller than 720p. */
    private fun sizeLabel(source: QualitySource, ceiling: Int = Int.MAX_VALUE): String? {
        val sourceClass = sourceClass(source) ?: return null
        return when {
            minOf(sourceClass, ceiling) >= 2160 -> "4K"
            sourceClass >= 1080 -> "1080p"
            (source.width ?: 0) > 854 -> "720p"
            else -> "${source.height}p"
        }
    }

    /**
     * The Quality section's rows; empty when the title offers no row. The tick is on what is in
     * force: Auto while Auto decides (with the row it lowered to at the row's end), else the row of
     * the stream that is playing ([inForce], null for the uncapped one), which is the viewer's
     * choice unless the server could not give it. [rowsOnly]: this TV's decoder refused the file
     * but is still sent HEVC, so there is no uncapped stream to name: the best row is the best there is.
     */
    fun rows(
        choice: QualityChoice, source: QualitySource, caps: List<QualityChoice.Cap>, inForce: QualityChoice.Cap?,
        convertedOnly: Boolean = false, rowsOnly: Boolean = false,
    ): List<QualityRow> {
        if (caps.isEmpty()) return emptyList()
        val auto = choice is QualityChoice.Auto
        val uncapped = when {
            convertedOnly -> "Best for this TV" + (sizeLabel(source, CONVERTED_CEILING)?.let { " ($it)" } ?: "")
            else -> "Original" + (sizeLabel(source)?.let { " ($it)" } ?: "")
        }
        return buildList {
            add(QualityRow(QualityChoice.Auto, "Auto", detail = inForce?.takeIf { auto }?.let { "${label(it)} now" }, checked = auto))
            if (!rowsOnly) add(QualityRow(QualityChoice.Original, uncapped, checked = !auto && inForce == null))
            caps.forEach { cap -> add(QualityRow(cap, label(cap), checked = !auto && inForce == cap)) }
        }
    }

    /** The picture stalled for lack of data at [nowMs]; stalls older than the window are forgotten. */
    fun stalled(state: AutoQuality, nowMs: Long): AutoQuality =
        state.copy(stalls = (state.stalls + nowMs).filter { nowMs - it in 0..STALL_WINDOW_MS })

    /**
     * The row Auto lowers to at [nowMs]; null leaves the quality alone: too few recent stalls, a
     * step taken too recently, subtitles showing, or nothing lower to go to. The row is the best one
     * at no more than [STEP_SHARE] of the rate that stalled: the row in force ([inForce]), else the
     * uncapped stream's rate (the file's own, or the converted form's when [convertedOnly]). A file
     * whose rate nobody knows goes to the best row of the class below it, or to the lowest row
     * there is. Never a larger picture than the one in force.
     */
    fun stepDown(
        state: AutoQuality, nowMs: Long, caps: List<QualityChoice.Cap>, inForce: QualityChoice.Cap?,
        source: QualitySource = QualitySource(), subtitlesOn: Boolean = false, convertedOnly: Boolean = false,
    ): QualityChoice.Cap? {
        if (subtitlesOn) return null
        if (state.stalls.count { nowMs - it in 0..STALL_WINDOW_MS } < STALLS_TO_STEP) return null
        if (state.steppedAtMs != null && nowMs - state.steppedAtMs < STEP_SPACING_MS) return null
        val rate = inForce?.kbps ?: uncappedKbps(source, convertedOnly)
        if (rate != null) {
            return caps.filter { it.kbps <= rate * STEP_SHARE && (inForce == null || it.height <= inForce.height) }.maxByOrNull { it.kbps }
        }
        val sourceClass = sourceClass(source)
        return caps.filter { sourceClass != null && it.height < sourceClass }.maxByOrNull { it.kbps } ?: caps.minByOrNull { it.kbps }
    }

    /** Auto lowered the quality at [nowMs]: the stalls that caused it are spent. */
    fun stepped(nowMs: Long): AutoQuality = AutoQuality(steppedAtMs = nowMs)

    /** What the screen says when Auto lowers the quality. */
    fun loweredNotice(cap: QualityChoice.Cap): String = "Quality lowered to ${label(cap)} to stop buffering"

    /** The choice as the TV stores it: "auto", "original" or a row as "<height>@<kbps>". */
    fun stored(choice: QualityChoice): String = when (choice) {
        QualityChoice.Auto -> "auto"
        QualityChoice.Original -> "original"
        is QualityChoice.Cap -> "${choice.height}@${choice.kbps}"
    }

    /**
     * A stored choice; anything unreadable, or nothing stored yet, is Auto. A bare height is a
     * choice stored while a cap was a height alone: that class at the rate it had then.
     */
    fun parse(stored: String?): QualityChoice {
        if (stored == "original") return QualityChoice.Original
        val height = stored?.substringBefore('@')?.toIntOrNull()
        val kbps = if (stored != null && '@' in stored) stored.substringAfter('@').toIntOrNull() else DEFAULT_KBPS[height]
        return LADDER.firstOrNull { it.height == height && it.kbps == kbps } ?: QualityChoice.Auto
    }
}

/**
 * The requests a change of quality sends. The server gives this TV a row only on the converted form
 * of a selected file: `prefer_hls` with the file's `variant_id`, and `max_height` with
 * `max_bitrate_kbps` beside them; it stops the stream being left when `replaces` names the title
 * itself. Pure, so the shape the server depends on is pinned by tests.
 */
object QualityRequests {
    /**
     * The converted form of the file [d] is, at [cap] (null: uncapped, which the server holds to
     * 1080p). The server puts one audio track in that form: the one [request] already names, else
     * [heard] (the track playing now, counted as the server counts the file's audio streams), else
     * the one it chose before, else its own choice. [hevc] is what this TV decodes of HEVC at 4K
     * ([HevcDecode.device]), which lets the server send the 4K rows and keep an HDR picture HDR. It
     * is left out for a title HEVC was refused on (the file's own HEVC, or a converted stream),
     * which then comes as H.264.
     */
    fun converted(request: PlaybackRequest, d: PlaybackDescriptor, cap: QualityChoice.Cap?, heard: Int? = null, hevc: String? = null): PlaybackRequest =
        request.copy(id = d.id, variantId = d.variantId ?: request.variantId, preferHls = true, maxHeight = cap?.height, maxBitrateKbps = cap?.kbps,
            videoHevc = hevc, audioTrack = request.audioTrack ?: heard ?: d.audioTrack, replaces = d.id)

    /**
     * The file itself again: [kept] is the request it was first played with (before any converted
     * form), else [request] without what made it converted. Names the title, so the server stops the
     * converted stream at once instead of letting its encode run on unwatched.
     */
    fun file(request: PlaybackRequest, kept: PlaybackRequest?, d: PlaybackDescriptor): PlaybackRequest =
        (kept ?: request.copy(audioTrack = null)).copy(preferHls = false, maxHeight = null, maxBitrateKbps = null, videoHevc = null, burnSubtitle = null, startPositionMs = null, replaces = d.id)

    /**
     * The converted form [request] is, with picture subtitle [number] drawn in (null: none), for the
     * stream [d] that plays now. The file itself carries its picture subtitles as tracks: unchanged.
     */
    fun burned(request: PlaybackRequest, d: PlaybackDescriptor, number: Int?): PlaybackRequest =
        if (!request.preferHls) request else request.copy(burnSubtitle = number, replaces = d.id)

    /** [request] as it is sent for a title at [positionMs]: a converted stream is started there by the server; the file itself is seeked by the player. */
    fun positioned(request: PlaybackRequest, positionMs: Long?): PlaybackRequest =
        if (request.preferHls) request.copy(startPositionMs = positionMs) else request
}

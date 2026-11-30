package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackRequest

/** What the viewer chose under Quality in the player's settings; remembered by the TV for later titles. */
sealed interface QualityChoice {
    /** The original, lowered a step when the picture keeps stalling (see [QualityPolicy.stepDown]). The default. */
    data object Auto : QualityChoice

    /** The file as it is, whatever the connection does. */
    data object Original : QualityChoice

    /** At most this tall: one of [QualityPolicy.CAPS]. */
    data class Cap(val height: Int) : QualityChoice
}

/** One row of the Quality section: [checked] is the tick, [detail] the small word at the row's end. */
data class QualityRow(val choice: QualityChoice, val label: String, val detail: String? = null, val checked: Boolean = false)

/** What Auto remembers about one playback (one title in the player): a new title starts again from nothing. */
data class AutoQuality(
    /** When the picture stalled for lack of data, oldest first; only those inside the window are kept. */
    val stalls: List<Long> = emptyList(),
    /** When Auto last lowered the quality; null while it has not. */
    val steppedAtMs: Long? = null,
)

/**
 * The player's Quality choice, as the web player has it (`web-app/src/player/quality.ts`), plus Auto.
 *
 * A cap is the server's `max_height`: the film is converted on the server and scaled down to that
 * height. The choices for a title are Auto, the uncapped stream, and each cap below the file's
 * height; a cap the file already meets would change nothing, so it is not offered, and a file of
 * unknown height offers none (the section is then hidden).
 *
 * Auto plays the original and lowers it one cap when the picture keeps stalling: [STALLS_TO_STEP]
 * stalls within [STALL_WINDOW_MS], where a stall is the picture stopping for data while it was
 * playing (the wait after a seek, a start or a track change is not one; the player counts them).
 * It lowers at most once per [STEP_SPACING_MS] and never raises the quality again during the same
 * playback: a link that could not carry the film a minute ago is not tried again behind the viewer's
 * back. While subtitles are on it leaves the quality alone, because a converted stream carries none.
 *
 * Pure: no Android types, so the rule is unit-tested as it stands.
 */
object QualityPolicy {
    /** The caps the server offers, tallest first. */
    val CAPS = listOf(1080, 720, 480)

    const val STALLS_TO_STEP = 2
    const val STALL_WINDOW_MS = 120_000L
    const val STEP_SPACING_MS = 300_000L

    /** What the server holds the converted form of a file to when no cap is asked for. */
    const val CONVERTED_CEILING = 1080

    /** Said under the rows: what a lower quality costs besides sharpness. */
    const val CONVERTED_NOTE = "Lower qualities are converted by the server: one audio track, and no subtitles from the file."

    /**
     * The caps a file of [sourceHeight] offers. [convertedOnly]: this TV cannot decode the file, so
     * even its uncapped stream is the server's converted one, which is [CONVERTED_CEILING] at most.
     */
    fun caps(sourceHeight: Int?, convertedOnly: Boolean = false): List<Int> {
        val height = sourceHeight?.takeIf { it > 0 } ?: return emptyList()
        val top = if (convertedOnly) minOf(height, CONVERTED_CEILING) else height
        return CAPS.filter { it < top }
    }

    /**
     * The cap [choice] asks for on a title that offers [caps]; null is the uncapped stream. A cap
     * the title does not offer (the file is no taller) reads as the original, as in the web player.
     * Auto asks for none: what it lowers to is decided while the title plays.
     */
    fun wanted(choice: QualityChoice, caps: List<Int>): Int? = (choice as? QualityChoice.Cap)?.height?.takeIf { it in caps }

    /**
     * The Quality section's rows; empty when the title offers no cap. The tick is on what is in
     * force: Auto while Auto decides (with the cap it lowered to at the row's end), else the row of
     * the stream that is playing ([inForce] is its cap, null for the uncapped one), which is the
     * viewer's choice unless the server could not give it.
     */
    fun rows(choice: QualityChoice, sourceHeight: Int?, caps: List<Int>, inForce: Int?, convertedOnly: Boolean = false): List<QualityRow> {
        if (caps.isEmpty()) return emptyList()
        val auto = choice is QualityChoice.Auto
        val height = sourceHeight?.takeIf { it > 0 }
        val uncapped = when {
            convertedOnly -> "Best for this TV" + (height?.let { " (${minOf(it, CONVERTED_CEILING)}p)" } ?: "")
            else -> "Original" + (height?.let { " (${it}p)" } ?: "")
        }
        return buildList {
            add(QualityRow(QualityChoice.Auto, "Auto", detail = inForce?.takeIf { auto }?.let { "${it}p now" }, checked = auto))
            add(QualityRow(QualityChoice.Original, uncapped, checked = !auto && inForce == null))
            caps.forEach { cap -> add(QualityRow(QualityChoice.Cap(cap), "${cap}p", checked = !auto && inForce == cap)) }
        }
    }

    /** The picture stalled for lack of data at [nowMs]; stalls older than the window are forgotten. */
    fun stalled(state: AutoQuality, nowMs: Long): AutoQuality =
        state.copy(stalls = (state.stalls + nowMs).filter { nowMs - it in 0..STALL_WINDOW_MS })

    /**
     * The cap Auto lowers to at [nowMs], one step below what is playing ([inForce], null for the
     * original); null leaves the quality alone: too few recent stalls, a step taken too recently,
     * subtitles showing, or nothing lower to go to.
     */
    fun stepDown(state: AutoQuality, nowMs: Long, caps: List<Int>, inForce: Int?, subtitlesOn: Boolean = false): Int? {
        if (subtitlesOn) return null
        if (state.stalls.count { nowMs - it in 0..STALL_WINDOW_MS } < STALLS_TO_STEP) return null
        if (state.steppedAtMs != null && nowMs - state.steppedAtMs < STEP_SPACING_MS) return null
        return caps.filter { inForce == null || it < inForce }.maxOrNull()
    }

    /** Auto lowered the quality at [nowMs]: the stalls that caused it are spent. */
    fun stepped(nowMs: Long): AutoQuality = AutoQuality(steppedAtMs = nowMs)

    /** What the screen says when Auto lowers the quality. */
    fun loweredNotice(cap: Int): String = "Quality lowered to ${cap}p to stop buffering"

    /** The choice as the TV stores it: "auto", "original" or the cap's height. */
    fun stored(choice: QualityChoice): String = when (choice) {
        QualityChoice.Auto -> "auto"
        QualityChoice.Original -> "original"
        is QualityChoice.Cap -> choice.height.toString()
    }

    /** A stored choice; anything unreadable, or nothing stored yet, is Auto. */
    fun parse(stored: String?): QualityChoice = when (stored) {
        "original" -> QualityChoice.Original
        else -> stored?.toIntOrNull()?.takeIf { it in CAPS }?.let { QualityChoice.Cap(it) } ?: QualityChoice.Auto
    }
}

/**
 * The requests a change of quality sends. The server gives this TV a cap only on the converted form
 * of a selected file: `prefer_hls` with the file's `variant_id`, and `max_height` beside them; it
 * stops the stream being left when `replaces` names the title itself. Pure, so the shape the server
 * depends on is pinned by tests.
 */
object QualityRequests {
    /**
     * The converted form of the file [d] is, at [cap] (null: uncapped, which the server holds to
     * 1080p). The server puts one audio track in that form: the one [request] already names, else
     * [heard] (the track playing now, counted as the server counts the file's audio streams), else
     * the one it chose before, else its own choice.
     */
    fun converted(request: PlaybackRequest, d: PlaybackDescriptor, cap: Int?, heard: Int? = null): PlaybackRequest =
        request.copy(id = d.id, variantId = d.variantId ?: request.variantId, preferHls = true, maxHeight = cap,
            audioTrack = request.audioTrack ?: heard ?: d.audioTrack, replaces = d.id)

    /**
     * The file itself again: [kept] is the request it was first played with (before any converted
     * form), else [request] without what made it converted. Names the title, so the server stops the
     * converted stream at once instead of letting its encode run on unwatched.
     */
    fun file(request: PlaybackRequest, kept: PlaybackRequest?, d: PlaybackDescriptor): PlaybackRequest =
        (kept ?: request.copy(audioTrack = null)).copy(preferHls = false, maxHeight = null, startPositionMs = null, replaces = d.id)

    /** [request] as it is sent for a title at [positionMs]: a converted stream is started there by the server; the file itself is seeked by the player. */
    fun positioned(request: PlaybackRequest, positionMs: Long?): PlaybackRequest =
        if (request.preferHls) request.copy(startPositionMs = positionMs) else request
}

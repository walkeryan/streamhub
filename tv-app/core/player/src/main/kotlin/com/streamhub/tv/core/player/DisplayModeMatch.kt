package com.streamhub.tv.core.player

import kotlin.math.abs
import kotlin.math.roundToInt

/** One of the screen's modes, as `Display.Mode` gives it: its id, its size in pixels and its refresh rate. */
data class ScreenMode(val id: Int, val width: Int, val height: Int, val refreshHz: Float)

/**
 * Which screen mode suits a picture, for "Match frame rate" and "Match resolution".
 *
 * A film made at 23.976 frames a second judders on a 60 Hz screen, because frames are held for
 * alternately two and three refreshes. A refresh rate that is a whole multiple of the frame rate
 * (23.976 Hz, or 47.952 Hz) holds every frame equally long. The lowest multiple is preferred, and
 * the screen is left alone when it already shows a whole multiple, since each switch blanks it.
 */
object DisplayModeMatch {
    /** How far a refresh rate may sit from a multiple of the frame rate, as a share of it: 24 is not 23.976. */
    private const val TOLERANCE = 0.0005f
    private const val MAX_MULTIPLE = 5

    /**
     * The mode to switch to, or [current] where no switch is needed.
     *
     * [fps] is the picture's frame rate, or null where it is unknown or frame rate matching is off; the
     * refresh rate then stays as it is. [contentWidth] and [contentHeight] are the picture's size, or 0
     * where resolution matching is off; the smallest mode that holds the whole picture is then chosen,
     * so the TV's own scaler fills the screen.
     */
    fun pick(modes: List<ScreenMode>, current: ScreenMode, fps: Float?, contentWidth: Int = 0, contentHeight: Int = 0): ScreenMode {
        val (w, h) = size(modes, current, contentWidth, contentHeight)
        val sized = modes.filter { it.width == w && it.height == h }.ifEmpty { return current }
        val rate = fps?.takeIf { it.isFinite() && it in 10f..121f }
        if (rate != null) {
            val fitting = sized.mapNotNull { m -> multiple(m.refreshHz, rate)?.let { k -> m to k } }
            fitting.firstOrNull { it.first.id == current.id }?.let { return current }
            fitting.minWithOrNull(compareBy<Pair<ScreenMode, Int>> { it.second }.thenBy { abs(it.first.refreshHz - it.second * rate) })
                ?.let { return it.first }
        }
        // No frame rate to match (or no mode that fits it): the size changes, the refresh rate stays.
        if (sized.any { it.id == current.id }) return current
        return sized.minBy { abs(it.refreshHz - current.refreshHz) }
    }

    /** The whole number of refreshes [refreshHz] gives each frame at [fps], or null where it is not a whole number. */
    fun multiple(refreshHz: Float, fps: Float): Int? {
        val k = (refreshHz / fps).roundToInt()
        if (k < 1 || k > MAX_MULTIPLE) return null
        return k.takeIf { abs(refreshHz / k - fps) <= fps * TOLERANCE }
    }

    private fun size(modes: List<ScreenMode>, current: ScreenMode, cw: Int, ch: Int): Pair<Int, Int> {
        if (cw <= 0 || ch <= 0) return current.width to current.height
        // Never above the screen's own size: a 4K file on a screen left at 1080p stays at 1080p.
        val holding = modes.filter { it.width >= cw && it.height >= ch && it.width * it.height <= current.width * current.height }
        val best = holding.minByOrNull { it.width.toLong() * it.height } ?: return current.width to current.height
        return best.width to best.height
    }
}

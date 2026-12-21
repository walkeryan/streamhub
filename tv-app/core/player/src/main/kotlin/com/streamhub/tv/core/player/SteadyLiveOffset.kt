package com.streamhub.tv.core.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.LivePlaybackSpeedControl

/**
 * Keeps a live channel [LoadingPolicy.LIVE_BEHIND_MS] behind the live moment for as long as it plays.
 *
 * The HLS source cuts the distance it was asked for down to the length of the channel's list, and
 * then remembers the cut value as if it had been asked for: one short list (the first seconds after
 * tuning, or a run of one-frame pieces) and the channel plays that close to live from then on, with
 * nothing in hand when a piece is a moment late. Here the distance asked for is put back each time
 * the source reports it, so the player drifts back out (at most 3 % slow) once the list allows.
 *
 * A stream pinned to 1× (a watch room) is left alone, and so is a distance the viewer chose by
 * seeking: that goes to the wrapped control as an override, which this does not touch.
 */
internal class SteadyLiveOffset(
    private val inner: LivePlaybackSpeedControl = DefaultLivePlaybackSpeedControl.Builder().build(),
    private val behindMs: Long = LoadingPolicy.LIVE_BEHIND_MS,
) : LivePlaybackSpeedControl by inner {
    override fun setLiveConfiguration(liveConfiguration: MediaItem.LiveConfiguration) =
        inner.setLiveConfiguration(steady(liveConfiguration, behindMs))

    companion object {
        fun steady(c: MediaItem.LiveConfiguration, behindMs: Long): MediaItem.LiveConfiguration {
            val pinned = c.minPlaybackSpeed == 1f && c.maxPlaybackSpeed == 1f
            if (pinned || c.targetOffsetMs == C.TIME_UNSET || c.targetOffsetMs >= behindMs) return c
            return c.buildUpon().setTargetOffsetMs(behindMs).build()
        }
    }
}

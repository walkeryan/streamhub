package com.streamhub.tv.core.player

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.LivePlaybackSpeedControl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SteadyLiveOffsetTest {
    private fun live(targetMs: Long, min: Float = 0.97f, max: Float = 1.03f) =
        MediaItem.LiveConfiguration.Builder().setTargetOffsetMs(targetMs).setMinPlaybackSpeed(min).setMaxPlaybackSpeed(max).build()

    @Test
    fun `a distance the source cut down to a short list is put back`() {
        val steady = SteadyLiveOffset.steady(live(4_600), 16_000)
        assertEquals(16_000, steady.targetOffsetMs)
        assertEquals(0.97f, steady.minPlaybackSpeed)
        assertEquals(1.03f, steady.maxPlaybackSpeed)
    }

    @Test
    fun `a longer distance, an unset one and a stream pinned to 1x are left as they are`() {
        for (c in listOf(live(16_000), live(30_000), live(C.TIME_UNSET), live(4_000, 1f, 1f))) assertSame(c, SteadyLiveOffset.steady(c, 16_000))
    }

    @Test
    fun `the wrapped control is given the steady distance and everything else passes through`() {
        val seen = mutableListOf<MediaItem.LiveConfiguration>()
        var override = 0L
        val inner = object : LivePlaybackSpeedControl {
            override fun setLiveConfiguration(liveConfiguration: MediaItem.LiveConfiguration) { seen += liveConfiguration }
            override fun setTargetLiveOffsetOverrideUs(liveOffsetUs: Long) { override = liveOffsetUs }
            override fun notifyRebuffer() = Unit
            override fun getAdjustedPlaybackSpeed(liveOffsetUs: Long, bufferedDurationUs: Long) = 0.97f
            override fun getTargetLiveOffsetUs() = 16_000_000L
        }
        val control = SteadyLiveOffset(inner)
        control.setLiveConfiguration(live(5_000))
        control.setTargetLiveOffsetOverrideUs(60_000_000)
        assertEquals(LoadingPolicy.LIVE_BEHIND_MS, seen.single().targetOffsetMs)
        assertEquals(60_000_000, override)
        assertEquals(0.97f, control.getAdjustedPlaybackSpeed(4_000_000, 2_000_000))
    }
}

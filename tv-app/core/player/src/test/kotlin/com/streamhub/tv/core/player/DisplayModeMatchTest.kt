package com.streamhub.tv.core.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DisplayModeMatchTest {
    private var next = 1
    private fun modes(w: Int, h: Int, vararg hz: Float) = hz.map { ScreenMode(next++, w, h, it) }

    private val uhd = modes(3840, 2160, 23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f)
    private val fhd = modes(1920, 1080, 23.976f, 24f, 25f, 50f, 59.94f, 60f)
    private val hd = modes(1280, 720, 50f, 60f)
    private val all = uhd + fhd + hd
    private fun mode(list: List<ScreenMode>, hz: Float) = list.first { it.refreshHz == hz }
    private val uhd60 = mode(uhd, 60f)

    @Test fun aFilmAt23976PicksThatRateNot24() {
        assertEquals(mode(uhd, 23.976f), DisplayModeMatch.pick(all, uhd60, 23.976f))
        assertEquals(mode(uhd, 24f), DisplayModeMatch.pick(all, uhd60, 24f))
    }

    @Test fun broadcastRatesPickTheirOwn() {
        assertEquals(mode(uhd, 25f), DisplayModeMatch.pick(all, uhd60, 25f))
        assertEquals(mode(uhd, 50f), DisplayModeMatch.pick(all, uhd60, 50f))
        assertEquals(mode(uhd, 59.94f), DisplayModeMatch.pick(all, uhd60, 59.94f))
    }

    @Test fun aScreenAlreadyAtAWholeMultipleIsLeftAlone() {
        val at5994 = mode(uhd, 59.94f)
        assertEquals(at5994, DisplayModeMatch.pick(all, at5994, 29.97f))
        assertEquals(uhd60, DisplayModeMatch.pick(all, uhd60, 30f))
    }

    @Test fun aRateNoModeFitsLeavesTheScreenAlone() {
        val only = modes(1920, 1080, 50f, 60f)
        assertEquals(only[1], DisplayModeMatch.pick(only, only[1], 23.976f))
        assertEquals(uhd60, DisplayModeMatch.pick(all, uhd60, null))
        assertEquals(uhd60, DisplayModeMatch.pick(all, uhd60, Float.NaN))
    }

    @Test fun theLowestWholeMultipleWins() {
        val doubled = modes(1920, 1080, 47.952f, 60f)
        assertEquals(doubled[0], DisplayModeMatch.pick(doubled, doubled[1], 23.976f))
    }

    @Test fun resolutionMatchingPicksTheSmallestModeThatHoldsThePicture() {
        assertEquals(mode(fhd, 60f), DisplayModeMatch.pick(all, uhd60, null, 1920, 1080))
        assertEquals(mode(fhd, 60f), DisplayModeMatch.pick(all, uhd60, null, 1920, 800))
        assertEquals(mode(hd, 60f), DisplayModeMatch.pick(all, uhd60, null, 1280, 720))
        assertEquals(mode(fhd, 23.976f), DisplayModeMatch.pick(all, uhd60, 23.976f, 1920, 1080))
    }

    @Test fun resolutionMatchingNeverGoesAboveTheScreensOwnSize() {
        val fhd60 = mode(fhd, 60f)
        assertEquals(fhd60, DisplayModeMatch.pick(all, fhd60, null, 3840, 2160))
        assertEquals(mode(fhd, 24f), DisplayModeMatch.pick(all, fhd60, 24f, 3840, 2160))
    }

    @Test fun multipleIsAWholeNumberOrNothing() {
        assertEquals(1, DisplayModeMatch.multiple(23.976f, 23.976f))
        assertEquals(2, DisplayModeMatch.multiple(47.952f, 23.976f))
        assertEquals(2, DisplayModeMatch.multiple(59.94f, 29.97f))
        assertNull(DisplayModeMatch.multiple(24f, 23.976f))
        assertNull(DisplayModeMatch.multiple(60f, 23.976f))
        assertNull(DisplayModeMatch.multiple(60f, 25f))
    }
}

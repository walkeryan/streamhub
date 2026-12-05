package com.streamhub.tv.core.player

import org.robolectric.RuntimeEnvironment
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Instant start: where a title starts, which titles load before their player opens, and handing a preload over. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class InstantStartTest {
    private val film = PlaybackDescriptor(id = "lib:p:film", mode = PlaybackMode.DIRECT, url = "http://hub.test/media/film.mkv", resumePositionMs = 95_000, durationMs = 6_000_000)
    private var engine: PlayerEngine? = null

    @After fun tearDown() { engine?.exo?.release() }

    @Test fun aTitleStartsAtItsResumePositionOrWhereThePlayerWasAsked() {
        assertEquals(95_000L, startPositionOf(film))
        assertEquals(0L, startPositionOf(film, 0))
        assertEquals(12_000L, startPositionOf(film, 12_000))
    }

    @Test fun aConvertedStreamThatStartsPartWayInIsShiftedByThatMuch() {
        val hls = film.copy(mode = PlaybackMode.HLS, startPositionMs = 60_000)
        assertEquals(35_000L, startPositionOf(hls))
        assertEquals(0L, startPositionOf(hls, 30_000))
        // Live has no such origin.
        assertEquals(95_000L, startPositionOf(hls.copy(live = true)))
    }

    @Test fun onlyATitleThePlayerStartsAsItIsLoadsAhead() {
        assertTrue(PlayerEngine.preloadable(film))
        assertFalse(PlayerEngine.preloadable(film.copy(mode = PlaybackMode.HANDOFF)))
        assertFalse(PlayerEngine.preloadable(film.copy(url = null)))
        assertFalse(PlayerEngine.preloadable(film.copy(live = true)))
        assertFalse(PlayerEngine.preloadable(film.copy(bufferAvailable = true)))
        assertFalse(PlayerEngine.preloadable(film.copy(streamEpoch = 3)))
        assertFalse(PlayerEngine.preloadable(film.copy(archiveStart = "2026-01-01T20:00:00Z")))
    }

    @Test fun thePlayerTakesAPreloadOnlyForTheSameAddressAndPosition() {
        val e = PlayerEngine(RuntimeEnvironment.getApplication()).also { engine = it }
        e.preload(film, 95_000)
        assertFalse(e.takePreloaded(film.copy(url = "http://hub.test/media/other.mkv"), 95_000))
        // Asked once: a preload is forgotten either way.
        assertFalse(e.takePreloaded(film, 95_000))
        e.preload(film, 95_000)
        assertFalse(e.takePreloaded(film, 0))
        e.preload(film, 95_000)
        assertTrue(e.takePreloaded(film, 95_000))
        assertEquals(1, e.exo.mediaItemCount)
        assertEquals(95_000L, e.exo.currentPosition)
        assertFalse(e.exo.playWhenReady)
    }

    @Test fun aStoppedOrUnloadedPreloadIsNotTaken() {
        val e = PlayerEngine(RuntimeEnvironment.getApplication()).also { engine = it }
        e.preload(film, 95_000)
        e.exo.stop()
        assertFalse(e.takePreloaded(film, 95_000))
        e.preload(film, 95_000)
        e.unload()
        assertEquals(0, e.exo.mediaItemCount)
        assertFalse(e.takePreloaded(film, 95_000))
    }
}

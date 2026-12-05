package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.api.ApiException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The guide's preview: one at a time, only after focus rests, released when focus moves, quiet when refused. */
@OptIn(ExperimentalCoroutinesApi::class)
class LivePreviewControllerTest {
    private val backend = FakePreview()
    private var allowed = true

    private fun TestScope.controller() = LivePreviewController(backgroundScope, backend, allowed = { allowed }, clock = { testScheduler.currentTime })

    private fun TestScope.rest(ms: Long = LivePreviewController.DELAY_MS) { advanceTimeBy(ms); runCurrent() }

    @Test fun startsOnlyOnceFocusHasRested() = runTest {
        val c = controller()
        c.focus("ch:1")
        rest(300)
        assertTrue(c.state.value is PreviewState.Waiting)
        assertTrue(backend.resolves.isEmpty())
        rest(300)
        assertEquals(PreviewState.Playing("ch:1"), c.state.value)
        assertEquals(listOf("ch:1" to null), backend.resolves)
        assertEquals("ch:1", backend.playing)
    }

    @Test fun aRunOfMovesAsksForNothing() = runTest {
        val c = controller()
        listOf("ch:1", "ch:2", "ch:3", "ch:4").forEach { c.focus(it); rest(200) }
        assertTrue(backend.resolves.isEmpty())
        rest(400)
        assertEquals(listOf("ch:4" to null), backend.resolves)
    }

    @Test fun movingStopsThePreviewAndTheNextNamesTheChannelItReplaces() = runTest {
        val c = controller()
        c.focus("ch:1"); rest()
        c.focus("ch:2")
        // Stopped the moment focus moved: one stream at a time.
        assertNull(backend.playing)
        assertEquals(1, backend.stops)
        rest()
        assertEquals("ch:2" to "ch:1", backend.resolves.last())
        assertEquals("ch:2", backend.playing)
        assertEquals(1, backend.plays - backend.stops)
    }

    @Test fun focusOffAProgrammeOnNowStopsIt() = runTest {
        val c = controller()
        c.focus("ch:1"); rest()
        c.focus(null)
        assertEquals(PreviewState.Idle, c.state.value)
        assertNull(backend.playing)
    }

    @Test fun refocusingTheSameChannelKeepsItsPreview() = runTest {
        val c = controller()
        c.focus("ch:1"); rest()
        c.focus("ch:1"); rest()
        assertEquals(1, backend.resolves.size)
        assertEquals(0, backend.stops)
    }

    @Test fun stopAndDisposeReleaseThePlayer() = runTest {
        val c = controller()
        c.focus("ch:1"); rest()
        c.stop()
        assertNull(backend.playing)
        c.focus("ch:2"); rest()
        c.dispose()
        assertNull(backend.playing)
        assertTrue(backend.disposed)
    }

    @Test fun nothingIsAskedForWithoutTheAllowance() = runTest {
        allowed = false
        val c = controller()
        c.focus("ch:1"); rest(2_000)
        assertEquals(PreviewState.Idle, c.state.value)
        assertTrue(backend.resolves.isEmpty())
    }

    @Test fun theAllowanceGoingAwayWhileWaitingStartsNothing() = runTest {
        val c = controller()
        c.focus("ch:1"); rest(300)
        allowed = false
        rest(400)
        assertTrue(backend.resolves.isEmpty())
        assertEquals(PreviewState.Idle, c.state.value)
    }

    @Test fun liveTvNotAllowedTurnsPreviewsOffQuietly() = runTest {
        backend.refuse = ApiException(403, null, "iptv_disabled")
        val c = controller()
        c.focus("ch:1"); rest()
        assertEquals(PreviewState.Idle, c.state.value)
        assertTrue(c.refused)
        backend.refuse = null
        c.focus("ch:2"); rest(5_000)
        assertEquals(1, backend.resolves.size)
    }

    @Test fun aStreamLimitPausesPreviewsForAWhile() = runTest {
        backend.refuse = ApiException(409, null, "user_stream_limit")
        val c = controller()
        c.focus("ch:1"); rest()
        backend.refuse = null
        c.focus("ch:2"); rest()
        assertEquals(1, backend.resolves.size)
        advanceTimeBy(LivePreviewController.COOLDOWN_MS)
        c.focus("ch:3"); rest()
        assertEquals(PreviewState.Playing("ch:3"), c.state.value)
    }

    @Test fun aChannelThatCannotBePreviewedIsNotTriedAgain() = runTest {
        backend.handoff = true
        val c = controller()
        c.focus("ch:1"); rest()
        assertEquals(PreviewState.Idle, c.state.value)
        backend.handoff = false
        c.focus("ch:2"); rest()
        c.focus("ch:1"); rest()
        assertEquals(listOf("ch:1", "ch:2"), backend.resolves.map { it.first })
    }

    @Test fun aFailingStreamStopsThePreview() = runTest {
        val c = controller()
        c.focus("ch:1"); rest()
        backend.onError!!.invoke()
        assertEquals(PreviewState.Idle, c.state.value)
        assertNull(backend.playing)
    }

    @Test fun handingOffToThePlayerStopsThePreviewWithoutReplacingIt() = runTest {
        val c = controller()
        c.focus("ch:1"); rest()
        c.handOff()
        assertNull(backend.playing)
        // Back from the player: the next preview does not give back the channel the player took over.
        c.focus("ch:2"); rest()
        assertEquals("ch:2" to null, backend.resolves.last())
    }
}

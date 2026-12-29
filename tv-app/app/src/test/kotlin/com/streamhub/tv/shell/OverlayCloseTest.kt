package com.streamhub.tv.shell

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The web app steps back: native browsing shows after the web app's person is known, unless the page asks to stay. */
@OptIn(ExperimentalCoroutinesApi::class)
class OverlayCloseTest {
    private class Screen(scope: TestScope, waitMs: Long = 1_500) {
        val events = mutableListOf<String>()
        var adopted = CompletableDeferred<Unit>()
        val close = OverlayClose(
            scope.backgroundScope, waitMs,
            adopt = { events += "ask"; adopted.await(); events += "adopted" },
            adoptLater = { events += "later" },
            show = { events += "native" },
        )
    }

    @Test fun nativeBrowsingShowsAfterTheWebAppsPersonIsKnown() = runTest {
        val s = Screen(this)
        s.close.close(); runCurrent()
        assertEquals("not yet: whose Home would it draw?", listOf("ask"), s.events)
        s.adopted.complete(Unit); runCurrent()
        assertEquals(listOf("ask", "adopted", "native"), s.events)
        assertFalse(s.close.pending)
    }

    @Test fun aPageThatAsksToBeInFrontAgainDuringTheWaitStaysInFront() = runTest {
        // Amy hands the TV to Barry in "Who's watching?". The page says "done" and, one answer of the
        // server later, "in front again" (Barry has a disclaimer to accept), while the TV still waits
        // for the page's person. The close must not happen: before, the disclaimer was hidden behind
        // native browsing and never accepted.
        val s = Screen(this)
        s.close.close(); runCurrent()
        assertTrue(s.close.pending)
        s.close.keep()                       // attention(gate, true)
        s.adopted.complete(Unit); runCurrent()
        advanceTimeBy(10_000); runCurrent()
        assertFalse("native browsing was put in front of a page that asked to stay", "native" in s.events)
        assertEquals("the person is still taken, just not waited for", listOf("ask", "later"), s.events)
        assertFalse(s.close.pending)
    }

    @Test fun afterThePageStayedALaterCloseWorksAgain() = runTest {
        val s = Screen(this)
        s.close.close(); runCurrent()
        s.close.keep()
        s.events.clear()
        s.adopted = CompletableDeferred()
        // Before, a close request was dropped while an earlier one was "active", and the earlier one
        // closed nothing because the overlay had changed: the overlay stayed up.
        s.close.close(); runCurrent()
        s.adopted.complete(Unit); runCurrent()
        assertEquals(listOf("ask", "adopted", "native"), s.events)
    }

    @Test fun aSecondCloseWhileOneWaitsChangesNothing() = runTest {
        val s = Screen(this)
        s.close.close(); s.close.close(); runCurrent()
        s.adopted.complete(Unit); runCurrent()
        assertEquals(listOf("ask", "adopted", "native"), s.events)
    }

    @Test fun aPageThatDoesNotSayInTimeIsNotWaitedFor() = runTest {
        val events = mutableListOf<String>()
        val close = OverlayClose(backgroundScope, 1_500, adopt = { awaitCancellation() }, adoptLater = { events += "later" }, show = { events += "native" })
        close.close(); runCurrent()
        advanceTimeBy(1_499); runCurrent()
        assertEquals(emptyList<String>(), events)
        advanceTimeBy(2); runCurrent()
        assertEquals(listOf("native", "later"), events)
    }

    @Test fun closingNowDoesNotWaitAndCallsOffAWaitingClose() = runTest {
        val s = Screen(this)
        s.close.close(); runCurrent()
        s.close.closeNow()
        assertEquals(listOf("ask", "native", "later"), s.events)
        s.adopted.complete(Unit); runCurrent()
        assertEquals("shown once", 1, s.events.count { it == "native" })
    }

    @Test fun keepingWithNothingWaitingDoesNothing() = runTest {
        val s = Screen(this)
        s.close.keep()
        assertEquals(emptyList<String>(), s.events)
    }
}

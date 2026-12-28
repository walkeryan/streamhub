package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.api.StreamRefusals
import com.streamhub.tv.core.data.model.ApiError
import com.streamhub.tv.core.data.model.InboxStop
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The owner stopped this TV's stream: the player stops and says so, and nothing starts it again by itself. */
class OwnerStopTest {
    private val stop = InboxStop(contentIds = listOf("ch:panel:101", "ch:game:7", "v-9"))
    private fun refusal(code: String) = ApiException(403, ApiError(code, "server text"), "x")

    @Test fun aStopMatchesTheTitleByAnyOfItsIds() {
        assertTrue("the id the server resolved", OwnerStop.matches(stop, listOf("ch:panel:101", null, null)))
        assertTrue("the id the player asked for", OwnerStop.matches(stop, listOf("ch:other", "ch:game:7", null)))
        assertTrue("the file being played", OwnerStop.matches(stop, listOf("tmdb:movie:1", null, "v-9")))
    }

    @Test fun aStopOfSomethingElseIsIgnored() {
        assertFalse(OwnerStop.matches(stop, listOf("ch:panel:102", "ch:game:8", "v-1")))
        assertFalse(OwnerStop.matches(stop, listOf(null, null, null)))
        assertFalse(OwnerStop.matches(stop, emptyList()))
        assertFalse(OwnerStop.matches(InboxStop(), listOf("ch:panel:101")))
        assertFalse("an empty id names nothing", OwnerStop.matches(InboxStop(listOf("")), listOf("")))
    }

    @Test fun theNoticeSaysWhoStoppedItAndLeavesTryAgainToTheViewer() {
        assertEquals("Stream stopped", OwnerStop.notice.title)
        assertEquals("The owner stopped this stream. You can start it again.", OwnerStop.notice.body)
        assertTrue(OwnerStop.notice.canRetry)
        assertEquals(OwnerStop.notice.body, OwnerStop.LINE)
        assertTrue(OwnerStop.isStop(refusal("stream_stopped")))
        assertFalse(OwnerStop.isStop(refusal("playback_paused")))
        assertFalse(OwnerStop.isStop(null))
    }

    @Test fun aStoppedStreamIsNeverRetriedSilently() {
        // Whatever else is true of the playback: no token refresh, no fresh generation, no room recovery.
        for (reauthorized in listOf(false, true)) for (room in listOf(false, true))
            assertEquals(RefusalStep.OwnerStopped, refusalStep(StreamRefusals.STREAM_STOPPED, reauthorized, room))
        assertNotEquals("not the silent retry of playback_paused", refusalStep(StreamRefusals.PLAYBACK_PAUSED, false, false), refusalStep(StreamRefusals.STREAM_STOPPED, false, false))
    }

    @Test fun theOtherRefusalsKeepTheirOwnSteps() {
        assertEquals(RefusalStep.Reauthorize, refusalStep("session_stale", reauthorized = false, roomCanRecover = false))
        assertEquals("only once", RefusalStep.Show, refusalStep("session_stale", reauthorized = true, roomCanRecover = false))
        assertEquals(RefusalStep.ResumeAfterPause, refusalStep(StreamRefusals.PLAYBACK_PAUSED, reauthorized = true, roomCanRecover = false))
        assertEquals(RefusalStep.RecoverRoom, refusalStep(StreamRefusals.STREAM_EPOCH_STALE, reauthorized = false, roomCanRecover = true))
        assertEquals(RefusalStep.Show, refusalStep(StreamRefusals.STREAM_EPOCH_STALE, reauthorized = false, roomCanRecover = false))
        assertEquals(RefusalStep.Show, refusalStep("remote_access_denied", reauthorized = false, roomCanRecover = false))
        assertEquals(RefusalStep.Show, refusalStep(null, reauthorized = false, roomCanRecover = false))
    }

    @Test fun aStoppedStreamIsNotAFeedThatFailed() {
        // The dialog is up, so the feed watch counts the channel as held: however long nothing arrives, no other feed is taken.
        var watch = FeedFailover.observe(FeedFailover.watchChannel("ch:panel:101", 0), 1_000, progressing = true, paused = false, arriving = true, atLiveEdge = true)
        for (now in 2_000L..120_000L step 1_000L) {
            watch = FeedFailover.observe(watch, now, progressing = false, paused = true, arriving = false, atLiveEdge = true)
            assertFalse(FeedFailover.shouldSwitch(watch, now))
            assertFalse(FeedFailover.retrySame(watch, gaveUp = false, retrying = false, retries = 0))
        }
    }

    @Test fun aSplitScreenPairStopsWhenEitherPaneWasStopped() {
        assertTrue(pairStoppedByOwner(listOf(null, "stream_stopped")))
        assertTrue(pairStoppedByOwner(listOf("stream_stopped", null)))
        assertFalse(pairStoppedByOwner(listOf(null, null)))
        assertFalse("another refusal is not the owner's stop", pairStoppedByOwner(listOf("playback_paused", null)))
        assertTrue(pairStoppedByOwner(emptyList(), stop, listOf("ch:a", null, "ch:game:7", null)))
        assertFalse(pairStoppedByOwner(emptyList(), stop, listOf("ch:a", null, "ch:b", null)))
        assertEquals(OwnerStop.LINE, multiviewFailure("stream_stopped"))
    }
}

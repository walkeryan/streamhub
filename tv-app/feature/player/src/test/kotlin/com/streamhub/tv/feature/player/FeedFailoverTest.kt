package com.streamhub.tv.feature.player

import com.streamhub.tv.feature.player.FeedFailover.STALL_SWITCH_MS
import com.streamhub.tv.feature.player.FeedFailover.STARTUP_GRACE_MS
import com.streamhub.tv.feature.player.FeedFailover.STEADY_RESET_MS
import com.streamhub.tv.feature.player.FeedFailover.Watch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The auto tuner's rules: when a stalled game feed moves on, and where to. */
class FeedFailoverTest {
    /** One look a second from [from] to [to] (exclusive). */
    private fun Watch.run(from: Long, to: Long, progressing: Boolean, paused: Boolean = false, arriving: Boolean = false): Watch {
        var w = this
        var t = from
        while (t < to) { w = FeedFailover.observe(w, t, progressing, paused, arriving); t += 1_000 }
        return w
    }

    private fun playing(channel: String = "ch:a") = FeedFailover.watchChannel(channel, 0).run(0, 3_000, progressing = true)

    @Test fun aChannelThatPlayedAndThenStopsForLongerThanTheWindowSwitches() {
        val w = FeedFailover.observe(playing(), 20_000, progressing = false, paused = false)
        assertFalse(FeedFailover.shouldSwitch(w, 20_000 + STALL_SWITCH_MS))
        assertTrue(FeedFailover.shouldSwitch(w, 20_000 + STALL_SWITCH_MS + 1))
    }

    @Test fun aFrozenPictureWhileVideoStillArrivesNeverSwitches() {
        // A gap, then a hold for the reserve: the picture stands still while video keeps coming in.
        val w = playing().run(3_000, 6_000, progressing = false).run(6_000, 40_000, progressing = false, arriving = true)
        assertNull(w.troubleSince)
        assertNull("a hold is not steady play", w.steadySince)
        assertFalse(FeedFailover.shouldSwitch(w, 40_000))
    }

    @Test fun noPictureProgressAndNoNewVideoForLongerThanTheWindowSwitches() {
        var w = playing().run(3_000, 8_000, progressing = false, arriving = true)
        w = FeedFailover.observe(w, 8_000, progressing = false, paused = false, arriving = false)
        assertFalse(FeedFailover.shouldSwitch(w, 8_000 + STALL_SWITCH_MS))
        assertTrue("the clock starts when the video stops arriving", FeedFailover.shouldSwitch(w, 8_000 + STALL_SWITCH_MS + 1))
    }

    @Test fun videoArrivingDoesNotCountAsHavingPlayed() {
        var w = FeedFailover.watchSwitched(playing(), "ch:b", 10_000).run(10_000, 50_000, progressing = false, arriving = true)
        assertFalse(w.played)
        assertEquals(listOf("ch:a", "ch:b"), w.tried)
        // Once the video stops arriving, a feed that never started has used up its start-up grace.
        w = FeedFailover.observe(w, 50_000, progressing = false, paused = false, arriving = false)
        assertTrue(FeedFailover.shouldSwitch(w, 50_000))
    }

    @Test fun startUpOfAChannelTheViewerChoseIsNeverAStall() {
        val w = FeedFailover.watchChannel("ch:a", 0).run(0, 60_000, progressing = false)
        assertFalse(FeedFailover.shouldSwitch(w, 60_000))
    }

    @Test fun aPauseByTheViewerIsNotAStall() {
        val w = playing().run(3_000, 60_000, progressing = false, paused = true)
        assertNull(w.troubleSince)
        assertFalse(FeedFailover.shouldSwitch(w, 60_000))
    }

    @Test fun aShortGapThatRecoversResetsTheClock() {
        var w = playing().run(3_000, 7_000, progressing = false)
        w = FeedFailover.observe(w, 7_000, progressing = true, paused = false)
        w = FeedFailover.observe(w, 8_000, progressing = false, paused = false)
        assertFalse(FeedFailover.shouldSwitch(w, 12_000))
        assertTrue(FeedFailover.shouldSwitch(w, 13_001))
    }

    @Test fun theNextFeedSkipsTheCurrentOneAndEveryFeedThisRunTried() {
        var w = playing("ch:b")
        assertEquals("ch:c", FeedFailover.nextFeed(w, listOf("ch:c", "ch:d", "ch:a")))
        w = FeedFailover.watchSwitched(w, "ch:c", 10_000)
        assertEquals(listOf("ch:b", "ch:c"), w.tried)
        assertEquals("ch:d", FeedFailover.nextFeed(w, listOf("ch:d", "ch:a", "ch:b")))
        w = FeedFailover.watchSwitched(w, "ch:d", 20_000)
        w = FeedFailover.watchSwitched(w, "ch:a", 30_000)
        assertNull("each feed at most once per run", FeedFailover.nextFeed(w, listOf("ch:b", "ch:c", "ch:d")))
        assertNull(FeedFailover.nextFeed(w, emptyList()))
    }

    @Test fun aFeedSwitchedToHasAGraceToStartAfterWhichNotStartingIsAFailure() {
        val w = FeedFailover.watchSwitched(playing(), "ch:b", 10_000).run(10_000, 10_000 + STARTUP_GRACE_MS + 1_000, progressing = false)
        assertFalse(FeedFailover.shouldSwitch(w, 10_000 + STARTUP_GRACE_MS))
        assertTrue(FeedFailover.shouldSwitch(w, 10_000 + STARTUP_GRACE_MS + 1))
    }

    @Test fun aRunEndsOnceAFeedHasPlayedSteadily() {
        var w = FeedFailover.watchSwitched(playing(), "ch:b", 10_000)
        w = w.run(10_000, 10_000 + STEADY_RESET_MS - 1_000, progressing = true)
        assertEquals(listOf("ch:a", "ch:b"), w.tried)
        w = w.run(10_000 + STEADY_RESET_MS - 1_000, 10_000 + STEADY_RESET_MS + 2_000, progressing = true)
        assertTrue(w.tried.isEmpty())
        assertEquals("ch:c", FeedFailover.nextFeed(w, listOf("ch:c", "ch:a")))
    }

    @Test fun givingUpHandsTheStallToThePlayerUntilAFeedPlaysSteadily() {
        var w = playing().run(3_000, 10_000, progressing = false)
        assertTrue(FeedFailover.shouldSwitch(w, 10_000))
        w = FeedFailover.giveUp(w)
        assertFalse(FeedFailover.shouldSwitch(w, 60_000))
        w = w.run(60_000, 60_000 + STEADY_RESET_MS + 1_000, progressing = true)
        assertFalse(w.exhausted)
        w = w.run(100_000, 110_000, progressing = false)
        assertTrue(FeedFailover.shouldSwitch(w, 110_000))
    }

    @Test fun theNoticeNamesBothChannels() {
        assertEquals("Harbor Sports 1 stopped — switched to Ridge Sports", FeedFailover.notice("Harbor Sports 1", "Ridge Sports"))
    }

    // ---- The early move at the live edge, and a player that gave up ----

    private fun played(now: Long = 0L) = FeedFailover.observe(FeedFailover.watchChannel("a", now), now, progressing = true, paused = false, arriving = true, atLiveEdge = true)

    @Test fun noNewVideoAtTheLiveEdgeSwitchesWhileThePictureStillPlays() {
        var w = played()
        // The picture keeps moving on the seconds in hand; nothing new arrives.
        for (t in 1_000L..6_000L step 1_000L) { w = FeedFailover.observe(w, t, progressing = true, paused = false, arriving = false, atLiveEdge = true); assertFalse(FeedFailover.shouldSwitch(w, t)) }
        w = FeedFailover.observe(w, 7_100, progressing = true, paused = false, arriving = false, atLiveEdge = true)
        assertTrue(FeedFailover.shouldSwitch(w, 7_100))
    }

    @Test fun piecesFiveSecondsApartNeverCountAsNoNewVideo() {
        var w = played()
        for (t in 1_000L..60_000L step 1_000L) {
            w = FeedFailover.observe(w, t, progressing = true, paused = false, arriving = t % 5_000L == 0L, atLiveEdge = true)
            assertFalse(FeedFailover.shouldSwitch(w, t))
        }
    }

    @Test fun behindLiveOrPausedThereIsNoEarlyMove() {
        var behind = played()
        var paused = played()
        for (t in 1_000L..30_000L step 1_000L) {
            behind = FeedFailover.observe(behind, t, progressing = true, paused = false, arriving = false, atLiveEdge = false)
            paused = FeedFailover.observe(paused, t, progressing = false, paused = true, arriving = false, atLiveEdge = true)
            assertFalse(FeedFailover.shouldSwitch(behind, t))
            assertFalse(FeedFailover.shouldSwitch(paused, t))
        }
    }

    @Test fun aPlayerThatGaveUpSwitchesAtOnceButNotOnceEveryFeedWasTried() {
        val w = FeedFailover.observe(played(), 1_000, progressing = false, paused = false, arriving = false, atLiveEdge = true)
        assertFalse(FeedFailover.shouldSwitch(w, 1_000))
        assertTrue(FeedFailover.shouldSwitch(w, 1_000, gaveUp = true))
        assertFalse(FeedFailover.shouldSwitch(FeedFailover.giveUp(w), 1_000, gaveUp = true))
    }

    @Test fun aChannelTheViewerChoseThatFailsBeforeItPlaysIsNotSwitched() {
        val w = FeedFailover.observe(FeedFailover.watchChannel("a", 0), 20_000, progressing = false, paused = false, arriving = false, atLiveEdge = true)
        assertFalse(FeedFailover.shouldSwitch(w, 20_000, gaveUp = true))
    }

    // ---- No other feed: the same channel again, before the viewer is asked ----

    @Test fun withEveryFeedTriedTheSameChannelIsAskedForAgainTwiceAtMost() {
        val w = FeedFailover.giveUp(played())
        assertTrue(FeedFailover.retrySame(w, gaveUp = true, retrying = false, retries = 0))
        assertTrue(FeedFailover.retrySame(w, gaveUp = true, retrying = false, retries = FeedFailover.MAX_LIVE_RETRIES - 1))
        assertFalse(FeedFailover.retrySame(w, gaveUp = true, retrying = false, retries = FeedFailover.MAX_LIVE_RETRIES))
    }

    @Test fun theSameChannelIsNotAskedForAgainWhileARetryIsOnItsWayOrThePlayerHasNotGivenUp() {
        val w = FeedFailover.giveUp(played())
        assertFalse(FeedFailover.retrySame(w, gaveUp = true, retrying = true, retries = 0))
        assertFalse(FeedFailover.retrySame(w, gaveUp = false, retrying = false, retries = 0))
    }

    @Test fun aChannelThatHasOtherFeedsLeftMovesOnInsteadOfAskingAgain() {
        // It played and no feed was tried yet: shouldSwitch moves it on, so it is not asked for again.
        assertFalse(FeedFailover.retrySame(played(), gaveUp = true, retrying = false, retries = 0))
        // A feed this run moved to that never started: the run goes on to the next feed.
        val moved = FeedFailover.watchChannel("b", 0).copy(tried = listOf("a"))
        assertFalse(FeedFailover.retrySame(moved, gaveUp = true, retrying = false, retries = 0))
    }

    @Test fun aChannelTheViewerChoseThatStopsBeforeItPlaysIsAskedForAgain() {
        val w = FeedFailover.watchChannel("a", 0)
        assertTrue(FeedFailover.retrySame(w, gaveUp = true, retrying = false, retries = 0))
    }

    @Test fun thirtySecondsOfSteadyPlayStartTheRetriesAgain() {
        var w = played()
        for (t in 1_000L..STEADY_RESET_MS step 1_000L) {
            assertFalse(FeedFailover.playedSteadily(w, t - 1))
            w = FeedFailover.observe(w, t, progressing = true, paused = false, arriving = true, atLiveEdge = true)
        }
        assertTrue(FeedFailover.playedSteadily(w, STEADY_RESET_MS))
        assertFalse(FeedFailover.playedSteadily(FeedFailover.observe(w, STEADY_RESET_MS + 1_000, progressing = false, paused = false), STEADY_RESET_MS + 1_000))
    }

    /**
     * A healthy channel whose list is full: every 2 s the list drops its oldest piece and gains one, so
     * positions counted from the list's start stand still. Measured on the stream they grow, and the
     * channel is neither stalled nor starved, however long it plays.
     */
    @Test fun aHealthyChannelWhoseListSlidesIsNotTakenForADeadFeed() {
        fun run(onStream: Boolean): Boolean {
            var w = FeedFailover.watchChannel("ch:a", 0)
            var last: Long? = null; var lastBuffered: Long? = null
            for (t in 1..120) {
                val now = t * 1_000L
                val slid = (t / 2) * 2_000L             // the list's start moves on 2 s every 2 s
                val listPosition = 12_000L + now - slid  // the picture, counted from the list's start
                val listBuffered = 28_000L + (t / 2) * 2_000L - slid // a piece arrives as the list moves on
                val position = if (onStream) FeedFailover.onStream(listPosition, slid) else listPosition
                val buffered = if (onStream) FeedFailover.onStream(listBuffered, slid) else listBuffered
                val progressing = last?.let { position - it in 1..3_000L } ?: false
                val arriving = lastBuffered?.let { buffered > it } ?: false
                last = position; lastBuffered = buffered
                w = FeedFailover.observe(w, now, progressing, paused = false, arriving = arriving, atLiveEdge = true)
                if (FeedFailover.shouldSwitch(w, now)) return true
            }
            return false
        }
        assertTrue("counted from the list's start the rule fires on a healthy channel: the fault this guards against", run(onStream = false))
        assertFalse(run(onStream = true))
    }
}

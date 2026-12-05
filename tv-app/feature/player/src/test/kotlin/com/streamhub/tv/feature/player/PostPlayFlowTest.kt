package com.streamhub.tv.feature.player

import android.view.KeyEvent
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMarker
import com.streamhub.tv.core.data.model.PlaybackMode
import com.streamhub.tv.core.data.model.SourceBadge
import com.streamhub.tv.core.data.model.SourceType
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.UpNext
import com.streamhub.tv.feature.player.PostPlayFlow.COUNTDOWN_MS
import com.streamhub.tv.feature.player.PostPlayFlow.Effect
import com.streamhub.tv.feature.player.PostPlayFlow.Phase
import com.streamhub.tv.feature.player.PostPlayFlow.State
import com.streamhub.tv.feature.player.UpNextFlow.Look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The post-play screen of a film (or the last episode there is): when it opens, its countdown, and its cards. */
class PostPlayFlowTest {
    private val duration = 6_000_000L
    private val credits = PlaybackMarker("credits", 5_700_000, 6_000_000)

    private fun film(markers: List<PlaybackMarker> = listOf(credits), live: Boolean = false) =
        PlaybackDescriptor(id = "lib:p:film", mode = PlaybackMode.DIRECT, live = live, durationMs = duration, markers = markers)

    private fun plan(d: PlaybackDescriptor = film()) = UpNextFlow.plan(d, null, false)

    private fun tile(id: String, playable: Boolean = true, year: Int? = 2021) = Tile(
        id = id, kind = MediaKind.MOVIE, title = "Title $id", year = year, backdrop = "art://$id.jpg",
        sources = listOf(SourceBadge("plex", SourceType.PLEX, "Plex", playableInApp = playable)),
    )

    private fun look(now: Long, pos: Long, ended: Boolean = false, playing: Boolean = !ended) = Look(now, pos, duration, playing, ended)

    /** Feeds a look every 250 ms for [forMs] at the end of the title; returns the state and the first effect. */
    private fun atEnd(state: State, forMs: Long, hasUpNext: Boolean = true, autoplay: Boolean = true, startNow: Long = 0): Pair<State, Effect> {
        var s = state
        var now = startNow
        while (now - startNow <= forMs) {
            val (n, e) = PostPlayFlow.observe(s, plan(), look(now, duration, ended = true), hasUpNext, autoplay)
            s = n
            if (e != Effect.None) return s to e
            now += 250
        }
        return s to Effect.None
    }

    @Test fun onlyAFilmOrTheLastEpisodeGetsIt() {
        assertTrue(PostPlayFlow.applies(plan()))
        val episode = film().copy(id = "lib:p:ep:1", next = UpNext("lib:p:ep:2", "Episode 2", "S1 · E2"))
        assertFalse(PostPlayFlow.applies(plan(episode)))
        assertFalse(PostPlayFlow.applies(plan(film(live = true))))
    }

    @Test fun itOpensWhereTheCreditsStartOrHalfAMinuteBeforeTheEndWithoutAMarker() {
        assertEquals(credits.startMs, PostPlayFlow.startMs(plan(), duration))
        assertEquals(duration - UpNextFlow.NO_MARKER_LEAD_MS, PostPlayFlow.startMs(plan(film(markers = emptyList())), duration))
        assertNull(PostPlayFlow.startMs(plan(film(markers = emptyList())), 10_000))

        val (before, _) = PostPlayFlow.observe(State(), plan(), look(0, credits.startMs - 5_000), true, true)
        assertEquals(Phase.Waiting, before.phase)
        val (open, effect) = PostPlayFlow.observe(before, plan(), look(250, credits.startMs), true, true)
        assertEquals(Phase.Showing, open.phase)
        assertTrue(PostPlayFlow.showing(open))
        assertEquals(Effect.None, effect)
    }

    @Test fun nothingCountsDownWhileTheCreditsPlay() {
        var s = PostPlayFlow.observe(State(), plan(), look(0, credits.startMs), true, true).first
        var now = 0L
        while (now < 60_000) { now += 250; s = PostPlayFlow.observe(s, plan(), look(now, credits.startMs + now), true, true).first }
        assertEquals(Phase.Showing, s.phase)
        assertFalse(PostPlayFlow.counting(s))
        assertEquals(0L, s.countedMs)
    }

    @Test fun atTheEndTheCountdownPlaysUpNext() {
        val showing = State(phase = Phase.Showing)
        val (s, e) = atEnd(showing, COUNTDOWN_MS + 1_000)
        assertEquals(Effect.PlayUpNext, e)
        assertEquals(Phase.Done, s.phase)
    }

    @Test fun withoutAutoplayOrAnythingToPlayTheCountdownGoesBackToTheTitle() {
        assertEquals(Effect.Close, atEnd(State(), COUNTDOWN_MS + 1_000, autoplay = false).second)
        assertEquals(Effect.Close, atEnd(State(), COUNTDOWN_MS + 1_000, hasUpNext = false).second)
    }

    @Test fun theCountdownTakesTenSecondsAndShowsWholeSecondsLeft() {
        val (s, e) = atEnd(State(), 5_000)
        assertEquals(Effect.None, e)
        assertEquals(Phase.AtEnd, s.phase)
        assertTrue(PostPlayFlow.counting(s))
        assertEquals(5, PostPlayFlow.secondsLeft(s))
        assertEquals(10, PostPlayFlow.secondsLeft(State(phase = Phase.AtEnd)))
    }

    @Test fun aGapBetweenLooksNeverCountsAsMoreThanASecond() {
        val (s, _) = PostPlayFlow.observe(State(phase = Phase.AtEnd, lastLookMs = 0), plan(), look(0, duration, ended = true), true, true)
        val (later, e) = PostPlayFlow.observe(s, plan(), look(60_000, duration, ended = true), true, true)
        assertEquals(Effect.None, e)
        assertEquals(1_000L, later.countedMs)
    }

    @Test fun movingAroundTheScreenStopsTheCountdownForGood() {
        val (counting, _) = atEnd(State(), 3_000)
        val touched = PostPlayFlow.interact(counting)
        assertFalse(PostPlayFlow.counting(touched))
        val (s, e) = atEnd(touched, 60_000, startNow = 10_000)
        assertEquals(Effect.None, e)
        assertEquals(Phase.AtEnd, s.phase)
    }

    @Test fun backDuringTheCreditsShowsTheFullPictureUntilTheEnd() {
        val dismissed = PostPlayFlow.dismiss(State(phase = Phase.Showing))
        assertEquals(Phase.Dismissed, dismissed.phase)
        assertFalse(PostPlayFlow.showing(dismissed))
        val (still, _) = PostPlayFlow.observe(dismissed, plan(), look(0, credits.startMs + 10_000), true, true)
        assertEquals(Phase.Dismissed, still.phase)
        val (end, _) = PostPlayFlow.observe(still, plan(), look(250, duration, ended = true), true, true)
        assertEquals(Phase.AtEnd, end.phase)
        // Back at the very end is the player's to close: dismiss leaves it.
        assertEquals(Phase.AtEnd, PostPlayFlow.dismiss(end).phase)
    }

    @Test fun seekingBackBeforeTheCreditsClosesTheScreenAndArmsItAgain() {
        val (s, _) = PostPlayFlow.observe(State(phase = Phase.Showing), plan(), look(0, 1_000_000), true, true)
        assertEquals(Phase.Waiting, s.phase)
        val (fromEnd, _) = PostPlayFlow.observe(State(phase = Phase.AtEnd, interacted = true), plan(), look(0, 1_000_000), true, true)
        assertEquals(Phase.Waiting, fromEnd.phase)
        assertFalse(fromEnd.interacted)
    }

    @Test fun skipCreditsOpensItAtOnceAndReplayStartsOver() {
        val open = PostPlayFlow.open(State())
        assertEquals(Phase.Showing, open.phase)
        assertEquals(open, PostPlayFlow.open(open))
        assertEquals(Phase.Done, PostPlayFlow.open(State(phase = Phase.Done)).phase)
        assertEquals(State(), PostPlayFlow.replay())
    }

    @Test fun cardsAreWhatPlaysHereNeverTheTitleJustWatchedAndAtMostEight() {
        val tiles = listOf(tile("lib:p:film"), tile("lib:x"), tile("lib:x"), tile("tmdb:movie:7", playable = false), tile("lib:show")) +
            (1..10).map { tile("lib:m$it") }
        val cards = PostPlayFlow.cards(tiles, playedId = "lib:p:film", showId = "lib:show")
        assertEquals(PostPlayFlow.MAX_CARDS, cards.size)
        assertEquals("lib:x", cards.first().id)
        assertTrue(cards.none { it.id == "lib:p:film" || it.id == "lib:show" || it.id == "tmdb:movie:7" })
        assertEquals(cards.map { it.id }.distinct(), cards.map { it.id })
    }

    @Test fun aCardBecomesTheTitleThePlayerMovesOnTo() {
        val next = PostPlayFlow.asUpNext(tile("lib:x").copy(subtitle = "Drama"))
        assertEquals("lib:x", next.id)
        assertEquals("Title lib:x", next.title)
        assertEquals("2021 · Drama", next.subtitle)
        assertEquals("art://lib:x.jpg", next.image)
        assertEquals("", PostPlayFlow.asUpNext(tile("lib:y", year = null)).subtitle)
    }

    @Test fun theKeysThePlayerStillReadsOnTheScreen() {
        assertTrue(PostPlayKeys.isBack(KeyEvent.KEYCODE_BACK))
        assertTrue(PostPlayKeys.isBack(KeyEvent.KEYCODE_ESCAPE))
        assertTrue(PostPlayKeys.isPlayPause(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertTrue(PostPlayKeys.movesFocus(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertFalse(PostPlayKeys.movesFocus(KeyEvent.KEYCODE_DPAD_CENTER))
        assertFalse(PostPlayKeys.isBack(KeyEvent.KEYCODE_DPAD_CENTER))
    }

    @Test fun thePictureShrinksIntoItsCorner() {
        val full = pictureRect(0f, androidx.compose.ui.unit.Dp(960f), androidx.compose.ui.unit.Dp(540f))
        assertEquals(listOf(0f, 0f, 960f, 540f), full.map { it.value })
        val corner = pictureRect(1f, androidx.compose.ui.unit.Dp(960f), androidx.compose.ui.unit.Dp(540f))
        assertEquals(listOf(PostPlayLayout.PictureX, PostPlayLayout.PictureY, PostPlayLayout.PictureWidth, PostPlayLayout.PictureHeight), corner)
    }
}

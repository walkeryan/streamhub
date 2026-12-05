package com.streamhub.tv.core.data.repo

import com.streamhub.tv.core.data.model.PlaybackOptions
import com.streamhub.tv.core.data.model.PlaybackRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Prepare-on-focus asks only GET /playback/options early, per person, and Play uses the answer once fresh. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackPrewarmTest {
    private var now = 0L
    private var owner: Any = "alice"
    private val asked = mutableListOf<String>()

    private fun TestScope.prewarm(answer: suspend (String) -> PlaybackOptions = { PlaybackOptions(it, automaticVariantId = "$it:v1") }) =
        PlaybackPrewarm(fetch = { id, _ -> asked += id; answer(id) }, owner = { owner }, clock = { now }, scope = backgroundScope)

    @Test fun onlyTitlesThatAskForTheirCopyArePrepared() = runTest {
        val p = prewarm()
        assertTrue(p.prewarmable(PlaybackRequest("tmdb:movie:1")))
        assertTrue(p.prewarmable(PlaybackRequest("lib:plex:9")))
        assertFalse(p.prewarmable(PlaybackRequest("ch:bbc1")))
        assertFalse(p.prewarmable(PlaybackRequest("rec:1")))
        assertFalse(p.prewarmable(PlaybackRequest("lib:plex:9", variantId = "lib:plex:9:v2")))
        assertFalse(p.prewarmable(PlaybackRequest("tmdb:movie:1", catchupProgrammeId = "p1")))
        assertFalse(p.prepare(PlaybackRequest("ch:bbc1")))
        runCurrent()
        assertEquals(emptyList<String>(), asked)
    }

    @Test fun playUsesThePreparedAnswerInsteadOfAskingAgain() = runTest {
        val p = prewarm()
        assertTrue(p.prepare(PlaybackRequest("tmdb:movie:1")))
        runCurrent()
        assertEquals("tmdb:movie:1:v1", p.options("tmdb:movie:1", null).automaticVariantId)
        assertEquals(listOf("tmdb:movie:1"), asked)
        assertEquals(1, p.hits); assertEquals(0, p.misses)
    }

    @Test fun focusingTheSameTitleAgainDoesNotAskTwice() = runTest {
        val p = prewarm()
        p.prepare(PlaybackRequest("tmdb:movie:1")); runCurrent()
        p.prepare(PlaybackRequest("tmdb:movie:1")); runCurrent()
        assertEquals(listOf("tmdb:movie:1"), asked)
    }

    @Test fun playDuringThePrepareWaitsForItRatherThanAskingTwice() = runTest {
        val gate = CompletableDeferred<Unit>()
        val p = prewarm { gate.await(); PlaybackOptions(it, automaticVariantId = "late") }
        p.prepare(PlaybackRequest("lib:a")); runCurrent()
        val answer = async { p.options("lib:a", null) }
        runCurrent()
        gate.complete(Unit)
        assertEquals("late", answer.await().automaticVariantId)
        assertEquals(listOf("lib:a"), asked)
    }

    @Test fun aStaleAnswerIsAskedAfresh() = runTest {
        val p = prewarm()
        p.prepare(PlaybackRequest("lib:a")); runCurrent()
        now += PlaybackPrewarm.TTL_MS + 1
        p.options("lib:a", null)
        assertEquals(listOf("lib:a", "lib:a"), asked)
        assertEquals(1, p.misses)
    }

    @Test fun anAnswerIsNeverUsedForSomebodyElseAndASwitchClearsEverything() = runTest {
        val p = prewarm()
        p.prepare(PlaybackRequest("lib:a")); runCurrent()
        owner = "bob"
        p.options("lib:a", null)
        assertEquals(listOf("lib:a", "lib:a"), asked)
        owner = "alice"
        p.clear()
        p.options("lib:a", null)
        assertEquals(3, asked.size)
    }

    @Test fun aFailedPrepareIsAskedAgainAtPlay() = runTest {
        var fail = true
        val p = prewarm { if (fail) error("hub down") else PlaybackOptions(it) }
        p.prepare(PlaybackRequest("lib:a")); runCurrent()
        fail = false
        assertEquals("lib:a", p.options("lib:a", null).id)
        assertEquals(2, asked.size)
    }

    @Test fun aNewerFocusSupersedesAnOlderPrepareStillUnderWay() = runTest {
        val gate = CompletableDeferred<Unit>()
        val p = prewarm { if (it == "lib:a") gate.await(); PlaybackOptions(it) }
        p.prepare(PlaybackRequest("lib:a")); runCurrent()
        p.prepare(PlaybackRequest("lib:b")); runCurrent()
        // lib:a's ask was given up: Play asks for it afresh (and lib:b is answered from the prepare).
        p.options("lib:b", null)
        assertEquals(1, p.hits)
        gate.complete(Unit)
        p.options("lib:a", null)
        assertEquals(listOf("lib:a", "lib:b", "lib:a"), asked)
    }
}

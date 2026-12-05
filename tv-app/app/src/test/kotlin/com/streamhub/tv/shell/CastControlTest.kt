package com.streamhub.tv.shell

import com.streamhub.tv.feature.player.MiniPlayerInfo
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Commands from the phone (cast play/pause/seek/stop) reach the open player through
 * PlayerLink.castControl, as PlayerActivity registers it; the shell then acknowledges "ok" once
 * castApplied sees the result, else "error".
 */
class CastControlTest {
    private val requestId = "b5769cac-71ff-40ce-9880-18640c074aa0"
    private val owner = Any()
    private val player = FakePlayer()
    private var shown: MiniPlayerInfo? = MiniPlayerInfo("lib:p:film", "Film", null, null, 600_000, 6_000_000, true, false, false, false)

    private class FakePlayer : CastTarget {
        override var inRoom = false
        override var postPlay = false
        override var ended = false
        val calls = mutableListOf<String>()
        override fun userInteracted() { calls += "interacted" }
        override fun resume() { calls += "resume" }
        override fun pause() { calls += "pause" }
        override fun seekBy(deltaMs: Long) { calls += "seekBy $deltaMs" }
        override fun replay() { calls += "replay" }
        override fun showControls(timeline: Boolean) { calls += "controls${if (timeline) " timeline" else ""}" }
        override fun close() { calls += "close" }
    }

    private fun action(action: String, id: String? = "lib:p:film", position: Long? = null) =
        requireNotNull(parseCastAction(buildString {
            append("""{"request_id":"$requestId","action":"$action"""")
            if (id != null) append(""","id":"$id"""")
            if (position != null) append(""","position_ms":$position""")
            append("}")
        }))

    private fun send(a: CastAction): Boolean = PlayerLink.castControl?.invoke(a) ?: false

    @Before fun setUp() {
        PlayerLink.attach(owner)
        PlayerLink.registerCast(owner) { applyCastCommand(player, it, shown) }
    }

    @After fun tearDown() { PlayerLink.detach(owner) }

    @Test fun playAndPauseActAndBringUpTheControlRowAsTheRemoteDoes() {
        assertTrue(send(action("pause")))
        assertTrue(send(action("play")))
        assertEquals(listOf("interacted", "pause", "controls", "interacted", "resume", "controls"), player.calls)
    }

    @Test fun aSeekMovesLikeLeftAndRightWithTheTimelineFocused() {
        assertTrue(send(action("seek", position = 900_000)))
        assertEquals(listOf("interacted", "seekBy 300000", "controls timeline"), player.calls)
        player.calls.clear()
        // Past the end it stops at the end.
        assertTrue(send(action("seek", position = 99_000_000)))
        assertEquals("seekBy 5400000", player.calls[1])
    }

    @Test fun aLiveTitleOrOneWithoutALengthIsNotSeeked() {
        shown = shown!!.copy(live = true)
        assertFalse(send(action("seek", position = 900_000)))
        shown = shown!!.copy(live = false, durationMs = null)
        assertFalse(send(action("seek", position = 900_000)))
        assertTrue(player.calls.none { it.startsWith("seekBy") })
    }

    @Test fun stopClosesThePlayer() {
        assertTrue(send(action("stop")))
        assertEquals(listOf("interacted", "close"), player.calls)
    }

    @Test fun onThePostPlayScreenTheControlRowStaysAwayAndStopClosesIt() {
        player.postPlay = true
        assertTrue(send(action("pause")))
        assertTrue(send(action("play")))
        assertTrue(send(action("seek", position = 1_000_000)))
        assertTrue(send(action("stop")))
        assertTrue(player.calls.none { it.startsWith("controls") })
        assertEquals(listOf("pause", "resume", "seekBy 400000", "close"), player.calls.filter { it != "interacted" })
    }

    @Test fun playAfterTheEndReplaysTheTitle() {
        player.postPlay = true
        player.ended = true
        assertTrue(send(action("play")))
        assertEquals(listOf("interacted", "replay"), player.calls)
    }

    @Test fun anotherTitlesCommandsOrARoomsAreRefused() {
        assertFalse(send(action("pause", id = "lib:other")))
        player.inRoom = true
        assertFalse(send(action("pause")))
        player.inRoom = false
        shown = null
        assertFalse(send(action("pause")))
        assertEquals(emptyList<String>(), player.calls)
    }

    @Test fun aClosedPlayerTakesNoCommands() {
        PlayerLink.detach(owner)
        assertNull(PlayerLink.castControl)
        assertFalse(send(action("pause")))
        // Another player cannot register over the one that owns the link.
        val other = Any()
        PlayerLink.attach(owner)
        PlayerLink.registerCast(other) { true }
        assertNull(PlayerLink.castControl)
    }

    // ---- Acknowledgements -----------------------------------------------------------------------

    @Test fun acksReportOkOnlyOnceThePlayerShowsTheResult() {
        val info = shown!!
        assertTrue(castApplied(action("play"), info, null))
        assertFalse(castApplied(action("play"), info.copy(playing = false), null))
        assertTrue(castApplied(action("pause"), info.copy(playing = false), null))
        assertFalse(castApplied(action("pause"), info.copy(id = "lib:other", playing = false), null))
        assertTrue(castApplied(action("seek", position = 900_000), info.copy(positionMs = 899_000), null))
        assertFalse(castApplied(action("seek", position = 900_000), info, null))
        assertTrue(castApplied(action("seek", position = 99_000_000), info.copy(positionMs = 6_000_000), null))
        assertTrue(castApplied(action("stop"), null, null))
        assertFalse(castApplied(action("stop"), info, null))
    }

    @Test fun aLoadIsOkOnlyWhenTheNewTitlePlays() {
        val load = action("load", id = "tmdb:movie:7")
        val playingOld = shown!!
        // During the post-play screen the old title is still on: not yet.
        assertFalse(castApplied(load, playingOld, "lib:p:film"))
        assertFalse(castApplied(load, playingOld.copy(id = "lib:plex:7", playing = false), "tmdb:movie:7"))
        assertTrue(castApplied(load, playingOld.copy(id = "lib:plex:7", playing = true), "tmdb:movie:7"))
    }
}

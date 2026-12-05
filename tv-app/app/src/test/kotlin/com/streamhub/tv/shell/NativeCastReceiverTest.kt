package com.streamhub.tv.shell

import com.streamhub.tv.core.data.api.StreamHubJson
import com.streamhub.tv.core.data.model.CastLink
import com.streamhub.tv.core.data.model.CastReceiverState
import com.streamhub.tv.core.data.model.CastReceiverSyncRequest
import com.streamhub.tv.feature.player.MiniPlayerInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.UUID

/**
 * Phone control while native browsing shows: the native receiver loop against a fake hub, driving the
 * same command runner the web bridge's `castCommand` used, with a fake player in place of
 * PlayerActivity. Covers a phone casting a title (the player opens), pause/seek/stop, failures,
 * accepting and declining a waiting phone, and turning phone control off.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NativeCastReceiverTest {
    /** The hub: answers each sync with the next queued state (the last one repeats) and records what the TV sent. */
    private class FakeHub : CastReceiverApi {
        val answers = ArrayDeque<CastReceiverState>()
        val syncs = mutableListOf<CastReceiverSyncRequest>()
        val decisions = mutableListOf<Pair<String, Boolean>>()
        var failSync = false
        override suspend fun sync(body: CastReceiverSyncRequest): CastReceiverState {
            syncs += body
            if (failSync) error("offline")
            return if (answers.size > 1) answers.removeFirst() else answers.firstOrNull() ?: CastReceiverState()
        }
        override suspend fun decide(sessionId: String, accept: Boolean) { decisions += sessionId to accept }
    }

    /** PlayerActivity as the runner sees it: what it was asked to play, and what it shows. */
    private inner class FakePlayer {
        val state = MutableStateFlow<NativePlayer>(NativePlayer.None)
        val played = mutableListOf<ShellPlay>()
        val controls = mutableListOf<String>()
        var closes = 0
        var refuse = false

        fun play(p: ShellPlay) {
            played += p
            val id = (p as ShellPlay.Title).request.id
            state.value = NativePlayer.FullScreen
            CastReceiver.attach(id)
            CastReceiver.info = MiniPlayerInfo(id, "Harbor Lights", null, null, p.startPositionMs ?: 0, 6_000_000, true, false, false, false)
        }

        fun close() { closes++; CastReceiver.info = null; state.value = NativePlayer.None }

        fun control(a: CastAction): Boolean {
            if (refuse) return false
            controls += a.action + (a.position?.let { "@$it" } ?: "")
            val shown = CastReceiver.info ?: return false
            CastReceiver.info = when (a.action) {
                "pause" -> shown.copy(playing = false)
                "play" -> shown.copy(playing = true)
                "seek" -> shown.copy(positionMs = a.position!!)
                "stop" -> { state.value = NativePlayer.None; null }
                else -> shown
            }
            return true
        }
    }

    private val hub = FakeHub()
    private val player = FakePlayer()

    @Before fun clean() = CastReceiver.reset()
    @After fun after() = CastReceiver.reset()

    private fun TestScope.receiver(): CastReceiverLoop {
        val runner = CastCommandRunner(backgroundScope, player.state, player::close, player::play, { player::control })
        return CastReceiverLoop(hub, backgroundScope, runner::run, CastReceiver::resultOf) { castPlayback(CastReceiver.info) }
    }

    private fun connected(command: String? = null) = CastReceiverState(
        session = CastLink("s1", status = "connected"), controllerName = "Alex's phone",
        command = command?.let { StreamHubJson.parseToJsonElement(it).jsonObject },
    )

    private fun command(seq: Long, action: String, extra: String = "") =
        """{"seq":$seq,"session_id":"s1","request_id":"${UUID.randomUUID()}","action":"$action","id":"lib:movie:1"$extra}"""

    /** One sync, then time for the command to run and the player to show it. */
    private suspend fun TestScope.round(loop: CastReceiverLoop) {
        loop.syncOnce()
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
    }

    @Test fun castingATitleWhileBrowsingOpensThePlayerAndIsAcknowledged() = runTest {
        val loop = receiver()
        hub.answers += connected(command(1, "load", ""","position_ms":120000"""))
        hub.answers += connected()
        round(loop)
        val play = player.played.single() as ShellPlay.Title
        assertEquals("lib:movie:1", play.request.id)
        assertEquals(120_000L, play.startPositionMs)
        assertEquals(NativePlayer.FullScreen, player.state.value)
        assertTrue(loop.ui.value.connected)
        assertEquals("Alex's phone", loop.ui.value.controllerName)
        loop.syncOnce()
        val receipt = hub.syncs.last()
        assertEquals("s1", receipt.sessionId)
        assertEquals(1L, receipt.ack)
        assertNull(receipt.error)
        // What the phone's controller reads: the title now playing on this TV.
        assertEquals("lib:movie:1", receipt.playback?.id)
        assertTrue(receipt.playback!!.playing)
    }

    @Test fun aSecondTitleClosesTheOpenPlayerFirst() = runTest {
        val loop = receiver()
        hub.answers += connected(command(1, "load"))
        hub.answers += connected(command(2, "load").replace("lib:movie:1", "lib:movie:2"))
        hub.answers += connected()
        round(loop)
        round(loop)
        assertEquals(1, player.closes)
        assertEquals(listOf("lib:movie:1", "lib:movie:2"), player.played.map { (it as ShellPlay.Title).request.id })
        loop.syncOnce()
        assertEquals(2L, hub.syncs.last().ack)
    }

    @Test fun pauseSeekAndStopFromThePhoneReachThePlayer() = runTest {
        val loop = receiver()
        hub.answers += connected(command(1, "load"))
        hub.answers += connected(command(2, "pause"))
        hub.answers += connected(command(3, "seek", ""","position_ms":600000"""))
        hub.answers += connected(command(4, "play"))
        hub.answers += connected(command(5, "stop"))
        hub.answers += connected()
        repeat(5) { round(loop) }
        assertEquals(listOf("pause", "seek@600000", "play", "stop"), player.controls)
        assertNull(CastReceiver.info)
        assertEquals(NativePlayer.None, player.state.value)
        loop.syncOnce()
        assertEquals(5L, hub.syncs.last().ack)
        assertNull(hub.syncs.last().error)
        // Each command was acknowledged once it had taken effect, in order.
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), hub.syncs.mapNotNull { it.ack }.distinct())
    }

    @Test fun aCommandThePlayerCannotApplyIsAcknowledgedWithAnError() = runTest {
        val loop = receiver()
        player.refuse = true
        hub.answers += connected(command(1, "pause"))
        hub.answers += connected()
        round(loop)
        loop.syncOnce()
        assertEquals(1L, hub.syncs.last().ack)
        assertEquals("The TV could not apply the playback command.", hub.syncs.last().error)
    }

    @Test fun theSameCommandIsCarriedOutOnce() = runTest {
        val loop = receiver()
        val load = command(1, "load")
        hub.answers += connected(load)
        hub.answers += connected(load) // the hub resends until it has the receipt
        hub.answers += connected()
        round(loop)
        round(loop)
        assertEquals(1, player.played.size)
    }

    @Test fun aWaitingPhoneIsShownAndCanBeAllowed() = runTest {
        val loop = receiver()
        hub.answers += CastReceiverState(CastLink("s1", status = "pending"), "Alex's phone", command(1, "load").json())
        loop.syncOnce()
        runCurrent()
        assertTrue(loop.ui.value.pending)
        assertEquals("Alex's phone", loop.ui.value.controllerName)
        assertTrue(player.played.isEmpty()) // nothing plays before the phone is allowed
        loop.decide(true)
        assertEquals(listOf("s1" to true), hub.decisions)
        assertFalse(loop.ui.value.pending)
        assertTrue(loop.ui.value.connected)
    }

    @Test fun aWaitingPhoneCanBeDeclined() = runTest {
        val loop = receiver()
        hub.answers += CastReceiverState(CastLink("s1", status = "pending"), "Unknown phone")
        loop.syncOnce()
        loop.decide(false)
        assertEquals(listOf("s1" to false), hub.decisions)
        assertFalse(loop.ui.value.pending)
        assertFalse(loop.ui.value.connected)
        assertNull(loop.ui.value.controllerName)
    }

    @Test fun turningPhoneControlOffTellsTheHub() = runTest {
        val loop = receiver()
        hub.answers += connected()
        loop.syncOnce()
        loop.disable()
        assertFalse(hub.syncs.last().enabled)
        assertFalse(loop.ui.value.enabled)
    }

    @Test fun anUnreachableHubIsRetriedMoreSlowly() = runTest {
        val loop = receiver()
        hub.failSync = true
        assertEquals(CastReceiverLoop.ERROR_POLL_MS, loop.syncOnce())
        assertEquals("Could not reach the server. Phone control will retry.", loop.ui.value.error)
        hub.failSync = false
        hub.answers += connected()
        assertEquals(CastReceiverLoop.POLL_MS, loop.syncOnce())
        assertNull(loop.ui.value.error)
    }

    private fun String.json(): JsonObject = StreamHubJson.parseToJsonElement(this).jsonObject
}

package com.streamhub.tv.core.data.repo

import com.streamhub.tv.core.data.api.StreamHubJson
import com.streamhub.tv.core.data.model.Inbox
import com.streamhub.tv.core.data.model.InboxMessage
import com.streamhub.tv.core.data.model.InboxStop
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

/** The TV's inbox: asked only while a screen is on show, each message shown once, each stop passed on. */
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceSignalsTest {
    private var asks = 0
    private var signedIn = true
    private val answers = ArrayDeque<() -> Inbox>()

    private fun TestScope.signals() = DeviceSignals(
        fetch = { asks++; answers.removeFirstOrNull()?.invoke() ?: Inbox() },
        signedIn = { signedIn },
        scope = backgroundScope,
        now = { testScheduler.currentTime },
    )

    private fun message(id: String, text: String) = InboxMessage(id, text, fromName = "Ryan")

    @Test fun theServersAnswerIsRead() {
        val inbox = StreamHubJson.decodeFromString(Inbox.serializer(), """{"poll_s":10,"messages":[{"id":"9f3c","text":"Dinner in 5 minutes","from_name":"Ryan","sent_at":"2026-12-28T18:00:00Z"}],"stopped":[{"content_ids":["ch:panel:101","tmdb:movie:12"],"at":"2026-12-28T18:00:01Z"}],"later":1}""")
        assertEquals(10, inbox.pollS)
        assertEquals("Dinner in 5 minutes", inbox.messages.single().text)
        assertEquals("Ryan", inbox.messages.single().fromName)
        assertEquals(listOf("ch:panel:101", "tmdb:movie:12"), inbox.stopped.single().contentIds)
        assertNull(StreamHubJson.decodeFromString(Inbox.serializer(), """{"messages":[{"id":"1","text":"Hi","from_name":null}]}""").messages.single().fromName)
    }

    @Test fun nothingIsAskedWhileNoScreenIsOnShow() = runTest {
        signals()
        advanceTimeBy(60_000)
        assertEquals(0, asks)
    }

    @Test fun nothingIsAskedWhileSignedOut() = runTest {
        signedIn = false
        val signals = signals()
        backgroundScope.launch { signals.watch() }
        advanceTimeBy(60_000)
        assertEquals(0, asks)
        signedIn = true
        advanceTimeBy(10_000)
        assertEquals(1, asks)
    }

    @Test fun asksAtOnceAndThenAsOftenAsTheServerSays() = runTest {
        answers += { Inbox(pollS = 30) }
        val signals = signals()
        backgroundScope.launch { signals.watch() }
        runCurrent()
        assertEquals("the first ask does not wait", 1, asks)
        advanceTimeBy(29_000); runCurrent()
        assertEquals(1, asks)
        advanceTimeBy(1_000); runCurrent()
        assertEquals(2, asks)
        // The second answer says nothing unusual: every 10 s from here.
        advanceTimeBy(10_000); runCurrent()
        assertEquals(3, asks)
    }

    @Test fun aWaitTheServerGivesIsKeptWithinBounds() = runTest {
        answers += { Inbox(pollS = 0) }
        answers += { Inbox(pollS = 3600) }
        val signals = signals()
        backgroundScope.launch { signals.watch() }
        runCurrent()
        advanceTimeBy(4_999); runCurrent()
        assertEquals(1, asks)
        advanceTimeBy(1); runCurrent()
        assertEquals(2, asks)
        advanceTimeBy(60_000); runCurrent()
        assertEquals(3, asks)
    }

    @Test fun aMessageIsShownOnceForTwelveSeconds() = runTest {
        answers += { Inbox(messages = listOf(message("1", "Dinner in 5 minutes"))) }
        val signals = signals()
        assertNull(signals.message.value)
        backgroundScope.launch { signals.watch() }
        runCurrent()
        assertEquals("Dinner in 5 minutes", signals.message.value?.text)
        assertEquals("Ryan", signals.message.value?.fromName)
        advanceTimeBy(DeviceSignals.SHOW_MS - 1); runCurrent()
        assertEquals("1", signals.message.value?.id)
        advanceTimeBy(1); runCurrent()
        assertNull(signals.message.value)
        advanceTimeBy(120_000); runCurrent()
        assertNull("not shown a second time", signals.message.value)
    }

    @Test fun twoMessagesAreShownOneAfterTheOther() = runTest {
        answers += { Inbox(messages = listOf(message("1", "First"), message("2", "Second"), message("3", " "))) }
        val signals = signals()
        backgroundScope.launch { signals.watch() }
        runCurrent()
        assertEquals("First", signals.message.value?.text)
        advanceTimeBy(DeviceSignals.SHOW_MS); runCurrent()
        assertNull("a short gap", signals.message.value)
        advanceTimeBy(DeviceSignals.GAP_MS); runCurrent()
        assertEquals("Second", signals.message.value?.text)
        advanceTimeBy(DeviceSignals.SHOW_MS + DeviceSignals.GAP_MS); runCurrent()
        assertNull("an empty message is not shown", signals.message.value)
    }

    @Test fun aStopIsPassedOn() = runTest {
        val stop = InboxStop(listOf("ch:panel:101", "ch:alias"))
        answers += { Inbox(stopped = listOf(stop)) }
        val signals = signals()
        val seen = mutableListOf<InboxStop>()
        backgroundScope.launch { signals.stops.toList(seen) }
        runCurrent()
        backgroundScope.launch { signals.watch() }
        runCurrent()
        assertEquals(listOf(stop), seen)
    }

    @Test fun askingNowReturnsTheStopsAndStillPassesThemOn() = runTest {
        val stop = InboxStop(listOf("ch:panel:101"))
        answers += { Inbox(messages = listOf(message("1", "Hello")), stopped = listOf(stop)) }
        val signals = signals()
        val seen = mutableListOf<InboxStop>()
        backgroundScope.launch { signals.stops.toList(seen) }
        runCurrent()
        assertEquals(listOf(stop), signals.stopsNow())
        runCurrent()
        assertEquals(listOf(stop), seen)
        assertEquals("a message that came with it is not lost", "Hello", signals.message.value?.text)
        answers += { throw IOException("offline") }
        assertEquals(emptyList<InboxStop>(), signals.stopsNow())
    }

    @Test fun aFailedAskWaitsTwentySecondsAndCarriesOn() = runTest {
        answers += { throw IOException("offline") }
        answers += { Inbox(messages = listOf(message("1", "Back"))) }
        val signals = signals()
        backgroundScope.launch { signals.watch() }
        runCurrent()
        assertEquals(1, asks)
        advanceTimeBy(DeviceSignals.FAILED_WAIT_MS - 1); runCurrent()
        assertEquals(1, asks)
        advanceTimeBy(1); runCurrent()
        assertEquals(2, asks)
        assertEquals("Back", signals.message.value?.text)
    }

    @Test fun askingStopsWhenTheLastScreenGoes() = runTest {
        val signals = signals()
        val first = backgroundScope.launch { signals.watch() }
        val second = backgroundScope.launch { signals.watch() }
        runCurrent()
        assertEquals(1, asks)
        first.cancel()
        advanceTimeBy(10_000); runCurrent()
        assertEquals("one screen is still on show", 2, asks)
        second.cancel()
        advanceTimeBy(60_000); runCurrent()
        assertEquals(2, asks)
        // Back on show soon after an ask: the next one keeps its distance from the last.
        backgroundScope.launch { signals.watch() }
        runCurrent()
        assertEquals(3, asks)
    }
}

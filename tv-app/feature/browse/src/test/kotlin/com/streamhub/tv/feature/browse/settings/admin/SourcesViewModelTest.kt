package com.streamhub.tv.feature.browse.settings.admin

import com.streamhub.tv.core.data.api.PollResult
import com.streamhub.tv.core.data.model.SourceType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Sources: sync, test, enable, remove, the forms' checks and bodies, and Plex's PIN polled as the web polls it. */
@OptIn(ExperimentalCoroutinesApi::class)
class SourcesViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val fake = FakeAdmin()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun syncTestEnableAndRemoveCallTheHub() = runTest(dispatcher) {
        val vm = SourcesViewModel(fake)
        vm.start(); advanceUntilIdle()
        assertEquals(3, vm.state.value.libraries.size)
        assertEquals(1, vm.state.value.services.size)
        val plex = vm.state.value.libraries.first()
        vm.sync(plex); advanceUntilIdle()
        assertEquals("Syncing Home Plex…", vm.state.value.notice?.message)
        vm.test(plex); advanceUntilIdle()
        assertFalse(vm.state.value.tests.getValue("src1").ok)
        assertEquals("Could not reach the server", vm.state.value.notice?.message)
        assertTrue(vm.state.value.notice!!.error)
        vm.setEnabled(plex, false); advanceUntilIdle()
        vm.remove(plex); advanceUntilIdle()
        assertEquals(listOf("sync:src1", "test:src1", "enabled:src1:false", "delete:src1"), fake.calls.filter { ':' in it && !it.startsWith("poll") })
    }

    @Test fun servicesToggleByAddingAndRemoving() = runTest(dispatcher) {
        val vm = SourcesViewModel(fake)
        vm.start(); advanceUntilIdle()
        vm.toggleService(ServiceChoice("netflix", "Netflix")); advanceUntilIdle()
        assertTrue("delete:svc1" in fake.calls)
        vm.toggleService(ServiceChoice("hulu", "Hulu")); advanceUntilIdle()
        assertEquals(SourceType.STREAMING_SERVICE, fake.created?.type)
        assertEquals("hulu", fake.created?.serviceKey)
    }

    @Test fun plexPinIsPolledEveryTwoSecondsUntilLinked() = runTest(dispatcher) {
        val vm = SourcesViewModel(fake)
        fake.polls = mutableListOf(PollResult.Pending, PollResult.Pending, PollResult.Done(emptyList()))
        vm.startPlex(); runCurrent()
        assertEquals("AB12", vm.state.value.plex?.code)
        advanceTimeBy(2_001)
        assertEquals(1, fake.calls.count { it == "poll:77" })
        advanceTimeBy(2_000)
        assertEquals("AB12", vm.state.value.plex?.code)
        advanceTimeBy(2_000); runCurrent()
        assertEquals(3, fake.calls.count { it == "poll:77" })
        assertNull(vm.state.value.plex)
        assertEquals("Plex linked. Your libraries are syncing.", vm.state.value.notice?.message)
    }

    @Test fun anExpiredPlexCodeSaysSoAndCancelStopsPolling() = runTest(dispatcher) {
        val vm = SourcesViewModel(fake)
        val expired = object : AdminSource by fake {
            override suspend fun pollPlexPin(pinId: Int): PollResult<List<com.streamhub.tv.core.data.model.Source>> = throw FakeAdmin.refusal(410, "gone", "Gone")
        }
        val vm2 = SourcesViewModel(expired)
        vm2.startPlex(); advanceTimeBy(2_001)
        assertEquals("That code has expired. Close this and start again for a new one.", vm2.state.value.plex?.error)
        vm.startPlex(); runCurrent()
        vm.cancelPlex(); advanceTimeBy(10_000)
        assertEquals(0, fake.calls.count { it.startsWith("poll") })
    }

    @Test fun formsAreCheckedAsTheWebChecksThem() {
        val jelly = SourcesViewModel.validate(AddKind.Jellyfin, mapOf("name" to "", "server_url" to "192.168.1.10", "username" to "", "password" to ""))
        assertEquals(listOf("name", "server_url", "username", "password"), jelly.keys.toList())
        assertEquals("Enter a full address starting with http:// or https://", jelly["server_url"])
        assertEquals("Address must start with http:// or https://", SourcesViewModel.validate(AddKind.Xtream, mapOf("name" to "x", "server_url" to "ftp://a.b", "username" to "u", "password" to "p"))["server_url"])
        val m3u = SourcesViewModel.validate(AddKind.M3u, mapOf("name" to "List", "url" to "", "epg_url" to "guide.xml", "refresh_hours" to "200"))
        assertEquals(setOf("url", "epg_url", "refresh_hours"), m3u.keys)
        assertTrue(SourcesViewModel.validate(AddKind.M3u, mapOf("name" to "List", "url" to "https://x/p.m3u", "refresh_hours" to "")).isEmpty())
    }

    @Test fun bodiesCarryTheConfigAndLeaveAnM3usEmptyFieldsOut() {
        val x = SourcesViewModel.body(AddKind.Xtream, mapOf("name" to " Provider ", "server_url" to " http://p.tv ", "username" to " me ", "password" to " pw ", "output" to "m3u8"))
        assertEquals("Provider", x.name)
        assertEquals(mapOf("server_url" to JsonPrimitive("http://p.tv"), "username" to JsonPrimitive("me"), "password" to JsonPrimitive(" pw "), "output" to JsonPrimitive("m3u8")), x.config)
        val m = SourcesViewModel.body(AddKind.M3u, mapOf("name" to "List", "url" to "https://x/p.m3u", "epg_url" to "", "refresh_hours" to "12"))
        assertEquals(mapOf("url" to JsonPrimitive("https://x/p.m3u"), "refresh_hours" to JsonPrimitive(12)), m.config)
    }

    @Test fun notAcceptedNoticeGatesXtreamAnd412AsksForIt() = runTest(dispatcher) {
        val vm = SourcesViewModel(fake)
        fake.accepted = false
        var opened = false
        vm.openAdd(AddKind.Xtream) { opened = true }; advanceUntilIdle()
        assertFalse(opened)
        assertTrue(vm.state.value.needsDisclaimer)
        vm.disclaimerShown()
        vm.openAdd(AddKind.Jellyfin) { opened = true }
        assertTrue(opened)
        fake.createFailure = FakeAdmin.refusal(412, "disclaimer_required", "Accept the disclaimer")
        var closed = false
        vm.add(AddKind.M3u, mapOf("name" to "List", "url" to "https://x/p.m3u", "refresh_hours" to "12"), ok = { closed = true }, errors = {}, fail = {}); advanceUntilIdle()
        assertTrue(closed)
        assertTrue(vm.state.value.needsDisclaimer)
    }

    @Test fun credentialsAreRedacted() {
        assertEquals("http://10.0.0.5:8096/", redactUrl("http://bob:secret@10.0.0.5:8096"))
        assertEquals("http://h:1/get.php?username=•••&type=m3u", redactUrl("http://h:1/get.php?username=bob&type=m3u"))
    }
}

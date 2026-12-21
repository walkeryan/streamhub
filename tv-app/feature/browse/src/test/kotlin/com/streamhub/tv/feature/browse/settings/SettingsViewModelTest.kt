package com.streamhub.tv.feature.browse.settings

import com.streamhub.tv.core.data.api.AccountApi
import com.streamhub.tv.feature.browse.BrowseAccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Settings reads and writes as the web app's Settings does: same defaults, same bodies, same notices. */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val fake = FakeAccount()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun started(): SettingsViewModel = SettingsViewModel(fake).also { it.start() }

    @Test fun preferencesReadAsTheWebReadsThem() {
        val none = JsonObject(emptyMap())
        assertTrue(autoplayOf(none))
        assertFalse(autoplayOf(JsonObject(mapOf(PREF_AUTOPLAY to JsonPrimitive(false)))))
        assertFalse(backMinimisesOf(none))
        assertEquals(0, idleOf(JsonObject(mapOf(PREF_IDLE to JsonPrimitive(5000)))))
        assertEquals(15, idleOf(JsonObject(mapOf(PREF_IDLE to JsonPrimitive(15)))))
        assertEquals("standard", readingOf(JsonObject(mapOf(PREF_READING to JsonPrimitive("huge")))))
        assertEquals(Captions(), captionsOf(JsonObject(mapOf(PREF_CAPTIONS to JsonObject(mapOf("size" to JsonPrimitive("large")))))))
        assertEquals(HomeRowPrefs(), homeRowPrefsOf(JsonObject(mapOf(PREF_HOME_ROWS to JsonObject(mapOf("order" to JsonArray(listOf(JsonPrimitive(1)))))))))
        val rows = HomeRowPrefs(listOf("b", "a"), listOf("c"))
        assertEquals(rows, homeRowPrefsOf(JsonObject(mapOf(PREF_HOME_ROWS to rows.json()))))
    }

    @Test fun homeRowsMoveInTheProfilesOrderAndWriteItInFull() {
        val rows = listOf(HomeRowName("a", "A"), HomeRowName("b", "B"), HomeRowName("c", "C"))
        val prefs = HomeRowPrefs(order = listOf("c"))
        assertEquals(listOf("c", "a", "b"), orderedRows(rows, prefs).map { it.id })
        assertEquals(listOf("c", "b", "a"), movedRows(rows, prefs, "b", -1)!!.order)
        assertNull(movedRows(rows, prefs, "c", -1))
    }

    @Test fun aPreferenceShowsAtOnceAndIsPutBackWhenItFails() = runTest(dispatcher) {
        val vm = started(); advanceUntilIdle()
        vm.setAutoplay(false)
        assertFalse(autoplayOf(vm.state.value.prefs))
        advanceUntilIdle()
        assertEquals(listOf(PREF_AUTOPLAY to JsonPrimitive(false)), fake.prefWrites)

        fake.failPrefs = true
        vm.setBackMinimises(true)
        assertTrue(backMinimisesOf(vm.state.value.prefs))
        advanceUntilIdle()
        assertFalse(backMinimisesOf(vm.state.value.prefs))
        assertTrue(vm.state.value.notice!!.error)
    }

    @Test fun renameChecksTheNameAndSendsOnlyIt() = runTest(dispatcher) {
        val vm = started(); advanceUntilIdle()
        vm.rename("   ")
        assertEquals("Enter a name.", vm.state.value.nameError)
        assertTrue(fake.patches.isEmpty())
        vm.rename("  Alex   Smith ")
        advanceUntilIdle()
        assertEquals(listOf(JsonObject(mapOf("name" to JsonPrimitive("Alex Smith")))), fake.patches)
        assertEquals("Alex Smith", vm.state.value.profile!!.name)
        assertEquals("Alex Smith", fake.saved!!.name)
        assertEquals("You're now Alex Smith.", vm.state.value.notice!!.message)
        assertEquals(1, vm.state.value.profileVersion)
    }

    @Test fun languagesToggleOneAtATimeAndAllClears() = runTest(dispatcher) {
        val vm = started(); advanceUntilIdle()
        vm.toggleLanguage("es"); advanceUntilIdle()
        assertEquals(listOf("en", "es"), vm.state.value.profile!!.languages)
        vm.toggleLanguage(null); advanceUntilIdle()
        assertEquals(JsonObject(mapOf("languages" to JsonArray(emptyList()))), fake.patches.last())
    }

    @Test fun changingASecretAsksForTheCurrentOneWhenTheHubDoes() = runTest(dispatcher) {
        val vm = started(); advanceUntilIdle()
        fake.wantCurrent = true
        assertEquals(SecretResult.CurrentRequired, vm.saveSecret("2468", "arrows"))
        assertTrue(fake.secrets.isEmpty())
        assertEquals(SecretResult.Saved, vm.saveSecret("2468", "arrows", current = "1234"))
        assertEquals(Triple("2468", "arrows", "1234"), fake.secrets.single())
        val p = vm.state.value.profile!!
        assertEquals("arrows", p.pinKind); assertEquals(4, p.pinArrows); assertTrue(p.hasPin)
        assertEquals("Signs in with an arrow pattern of 4 arrows", signsInWith(p.pinKind, p.hasPin, p.pinArrows))
    }

    @Test fun theSecretBodyIsTheWebs() {
        assertEquals(JsonObject(mapOf("pin" to JsonPrimitive("2468"), "kind" to JsonPrimitive("arrows"), "arrows" to JsonPrimitive(true))), AccountApi.secretBody("2468", "arrows", null))
        assertEquals(JsonObject(mapOf("pin" to JsonNull, "current_pin" to JsonPrimitive("1234"))), AccountApi.secretBody(null, null, "1234"))
    }

    @Test fun aServerWithoutUsersHasNoDevicesOrUsers() = runTest(dispatcher) {
        fake.me = null
        val vm = started(); advanceUntilIdle()
        assertFalse(vm.state.value.hasUsers)
        val all = BrowseAccess("Alex", permissions = setOf("users.manage", "sources.manage", "system.manage"))
        val shown = visibleSections(all, hasUsers = false, restricted = false)
        assertFalse(SettingsSection.Devices in shown); assertFalse(SettingsSection.Users in shown)
        assertTrue(SettingsSection.Sources in shown)
        val viewer = visibleSections(BrowseAccess("Sam"), hasUsers = true, restricted = false)
        assertEquals(listOf(false, false, false), listOf(SettingsSection.Services, SettingsSection.Analysis, SettingsSection.Users).map { it in viewer })
        assertFalse(SettingsSection.Users in visibleSections(all, hasUsers = true, restricted = true))
    }

    @Test fun streamRecoveryPollsOnlyWhilePlaybackIsOpen() = runTest(dispatcher) {
        val vm = started(); advanceUntilIdle()
        vm.opened(SettingsSection.Playback); runCurrent()
        assertEquals(1, fake.recoveryCalls)
        advanceTimeBy(SettingsViewModel.RECOVERY_POLL_MS + 1)
        assertEquals(2, fake.recoveryCalls)
        vm.opened(SettingsSection.About)
        advanceTimeBy(SettingsViewModel.RECOVERY_POLL_MS * 3)
        assertEquals(2, fake.recoveryCalls)
        assertNotNull(vm.state.value.recovery)
    }

    @Test fun stopAllStreamsSaysWhatWasStopped() = runTest(dispatcher) {
        val vm = started(); advanceUntilIdle()
        var done = false
        vm.recover(stop = true) { done = true }; advanceUntilIdle()
        assertTrue(done)
        val f = vm.state.value.recoveryFeedback!!
        assertFalse(f.error)
        assertTrue(f.message.startsWith("Stopped 3 Streamhub-owned"))
        assertTrue(vm.state.value.recovery!!.paused)
    }

    @Test fun servicesAreSourcesOfTypeStreamingService() = runTest(dispatcher) {
        val vm = started(); vm.opened(SettingsSection.Services); advanceUntilIdle()
        assertEquals(listOf("netflix", "disney", "max", "hulu"), serviceList(vm.state.value).map { it.first }.take(4))
        vm.toggleService("disney", "Disney+"); advanceUntilIdle()
        assertEquals(listOf("disney"), fake.added)
        assertEquals("Disney+ added.", vm.state.value.notice!!.message)
        vm.toggleService("netflix", "Netflix"); advanceUntilIdle()
        assertEquals(listOf("s2"), fake.deleted)
    }

    @Test fun homeShelvesAreSavedInOrderAndShownUntilReadAgain() = runTest(dispatcher) {
        val vm = started(); vm.opened(SettingsSection.Rows); advanceUntilIdle()
        assertEquals(listOf("Trending", "Award Winners", "Classics", "Family Night"), vm.state.value.shelves["movies"]!!.drop(1))
        vm.saveShelves(listOf("A")); vm.saveShelves(listOf("A", "B"))
        assertEquals(listOf("A", "B"), vm.state.value.shelvesSaved)
        advanceUntilIdle()
        assertEquals(listOf(listOf("A"), listOf("A", "B")).map { JsonObject(mapOf("home_shelves" to JsonArray(it.map(::JsonPrimitive)))) }, fake.settingsPatches)
        assertNull(vm.state.value.shelvesSaved)
    }

    @Test fun formatsAsTheWebDoes() {
        assertEquals("640 MB", formatBytes(640L * 1024 * 1024))
        assertEquals("3.2 GB", formatBytes(3_400_000_000))
        assertEquals("512 bytes", formatBytes(512))
        assertEquals("TV on Android", deviceLabel(null, "tv", "Linux; Android 12"))
        assertEquals("Kitchen", deviceLabel(" Kitchen ", "browser", null))
        val (share, counts) = kindProgress(com.streamhub.tv.core.data.model.MediaAnalysisKind(true, mapOf("done" to 3, "queued" to 1, "skipped" to 2)))
        assertEquals(0.75f, share)
        assertEquals("3 done · 1 queued · 0 failed · 2 not needed", counts)
        assertEquals("A username is 3 to 32 letters, digits, dots, dashes or underscores.", usernameProblem("Al"))
        assertEquals("The password cannot contain the username.", passwordProblem("alex", "alex-is-great", null))
    }
}

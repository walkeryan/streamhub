package com.streamhub.tv.feature.browse.settings.admin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Users makes the web's calls with the web's bodies, and polls only while shown. */
@OptIn(ExperimentalCoroutinesApi::class)
class UsersViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val fake = FakeAdmin()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    /** Runs [block] on a started view model, and always stops its polling: a poll left running would keep the test's clock going forever. */
    private fun withVm(block: suspend kotlinx.coroutines.test.TestScope.(UsersViewModel) -> Unit) = runTest(dispatcher) {
        val vm = started()
        try { block(vm) } finally { vm.stop() }
    }

    private fun kotlinx.coroutines.test.TestScope.started(): UsersViewModel {
        val vm = UsersViewModel(fake)
        vm.start(); runCurrent(); advanceTimeBy(1)
        return vm
    }

    @Test fun loadsAndSplitsTheQueueAndPollsEveryTwentySecondsUntilStopped() = withVm { vm ->
        val s = vm.state.value
        assertFalse(s.loading)
        assertEquals("u1", s.meId)
        assertEquals(listOf("Casey Moreau"), s.pending.map { it.displayName })
        assertEquals(4, s.others.size)
        assertEquals("family", s.fallbackRole?.id)
        val reads = fake.calls.count { it == "users" }
        advanceTimeBy(20_001)
        assertEquals(reads + 1, fake.calls.count { it == "users" })
        vm.stop()
        advanceTimeBy(60_000)
        assertEquals(reads + 1, fake.calls.count { it == "users" })
    }

    @Test fun approveSendsTheChosenRoleAndDenyAsksNothingElse() = withVm { vm ->
        vm.approve(AdminSamples.casey, AdminSamples.friend); runCurrent()
        assertTrue("approve:u5:friend" in fake.calls)
        assertEquals("Casey Moreau can now sign in as Friend.", vm.state.value.notice?.message)
        vm.deny(AdminSamples.casey); runCurrent()
        assertTrue("deny:u5" in fake.calls)
        assertEquals("Declined Casey Moreau.", vm.state.value.notice?.message)
        vm.stop()
    }

    @Test fun roleChangeAndPermissionTogglesBuildOverridesAgainstTheRole() = withVm { vm ->
        vm.openUser("u2"); runCurrent()
        assertEquals("Sam Okafor", vm.state.value.detail?.displayName)
        vm.setRole(AdminSamples.kids); runCurrent()
        assertEquals(JsonObject(mapOf("role_id" to JsonPrimitive("kids"))), fake.bodies.last())
        // Live TV is the role's but denied: switching it on lifts the denial, adds no grant.
        vm.setPermission("watch.live", true); runCurrent()
        var body = fake.bodies.last()
        assertEquals(listOf("recordings.view"), body["grants"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(emptyList<String>(), body["denials"]!!.jsonArray.map { it.jsonPrimitive.content })
        // Starting rooms is not the role's: on is a grant.
        vm.setPermission("rooms.create", true); runCurrent()
        body = fake.bodies.last()
        assertEquals(listOf("recordings.view", "rooms.create"), body["grants"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("watch.live"), body["denials"]!!.jsonArray.map { it.jsonPrimitive.content })
        vm.stop()
    }

    @Test fun limitsAreSentWholeWithNullLiftingAndResetDroppingTheKey() = withVm { vm ->
        vm.openUser("u2"); runCurrent()
        vm.setLimit("rating_ceiling_movie", JsonNull); runCurrent()
        assertEquals(JsonObject(mapOf("max_streams" to JsonPrimitive(3), "rating_ceiling_movie" to JsonNull)), fake.bodies.last()["limits"])
        vm.resetLimit("max_streams"); runCurrent()
        assertEquals(JsonObject(emptyMap()), fake.bodies.last()["limits"])
        vm.setShared(null); runCurrent()
        assertEquals(JsonObject(mapOf("on_shared_devices" to JsonNull)), fake.bodies.last())
        vm.stop()
    }

    @Test fun aChangeToOnesOwnSecretAsksForTheCurrentOneAndSendsItAgain() = withVm { vm ->
        vm.openUser("u2"); runCurrent()
        fake.pinFailure = FakeAdmin.refusal(403, "current_pin_required", "Enter your current PIN")
        var asked = false
        var done = false
        vm.setPin("2468", "arrows", null, needCurrent = { asked = true }, ok = {}, fail = {}); runCurrent()
        assertTrue(asked)
        vm.setPin("2468", "arrows", "1234", needCurrent = {}, ok = { done = true }, fail = {}); runCurrent()
        assertTrue(done)
        assertEquals(listOf("pin:u2:2468:arrows:null", "pin:u2:2468:arrows:1234"), fake.calls.filter { it.startsWith("pin:") })
        assertEquals("Sam Okafor now signs in with an arrow pattern.", vm.state.value.notice?.message)
        vm.stop()
    }

    @Test fun addManagedChecksTheSecretAsTheWebDoes() = withVm { vm ->
        var error: String? = null
        vm.addManaged("Mia", "kids", "12", "pin", "fox", ok = {}, fail = { error = it })
        assertEquals("A PIN is 4 to 8 digits.", error)
        vm.addManaged(" ", "kids", "", "pin", "fox", ok = {}, fail = { error = it })
        assertEquals("Give them a name.", error)
        vm.addManaged("Mia", "kids", "abc", "password", "fox", ok = {}, fail = { error = it })
        assertEquals("A password is 6 to 64 characters.", error)
        vm.stop()
    }

    @Test fun invitesAndAddPersonShowTheirLinkOnce() = withVm { vm ->
        // No polling here: advanceUntilIdle would follow it forever.
        vm.stop()
        vm.createInvite("family", 168, 5); advanceUntilIdle()
        val body = fake.bodies.last()
        assertEquals("family", body["role_id"]!!.jsonPrimitive.content)
        assertEquals(168, body["expires_in_hours"]!!.jsonPrimitive.content.toInt())
        assertEquals(5, body["max_uses"]!!.jsonPrimitive.content.toInt())
        assertNull(body["name"])
        assertEquals("http://hub.local/invite/tok", vm.state.value.link?.url)
        vm.linkShown()
        var closed = false
        vm.addPerson("Robin", "friend", ok = { closed = true }, fail = {}); advanceUntilIdle()
        assertTrue(closed)
        assertEquals("Robin", fake.bodies.last()["name"]!!.jsonPrimitive.content)
        assertEquals(1, fake.bodies.last()["max_uses"]!!.jsonPrimitive.content.toInt())
        assertEquals("Setup link for Robin", vm.state.value.link?.title)
    }

    @Test fun aBuiltInRoleKeepsItsNameAndANewOneNeedsOne() = withVm { vm ->
        var error: String? = null
        vm.saveRole(null, "", NEW_ROLE_PERMISSIONS, com.streamhub.tv.core.data.model.AccessLimits(), true, ok = {}, fail = { error = it })
        assertEquals("Give the role a name.", error)
        vm.saveRole(AdminSamples.family, "ignored", listOf("watch.library"), AdminSamples.family.limits, false, ok = {}, fail = {}); runCurrent()
        val body = fake.bodies.last()
        assertTrue("patchRole:family" in fake.calls)
        assertNull(body["name"])
        assertEquals(JsonNull, body["limits"]!!.jsonObject["rating_ceiling_tv"])
        assertEquals(JsonPrimitive(false), body["on_shared_devices"])
        vm.stop()
    }

    @Test fun auditAboutOnePersonMovesToActivity() = withVm { vm ->
        vm.openUser("u2"); runCurrent()
        vm.showAudit("u2"); runCurrent()
        assertEquals(UsersTab.Activity, vm.state.value.tab)
        assertNull(vm.state.value.openUserId)
        assertTrue("audit:u2" in fake.calls)
        assertEquals("Alex Rivera approved Sam Okafor as Family", auditLine(vm.state.value.audit!!.first(), vm.state.value::roleName))
        vm.stop()
    }
}

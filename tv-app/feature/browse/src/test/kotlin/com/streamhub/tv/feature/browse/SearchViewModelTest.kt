package com.streamhub.tv.feature.browse

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Search asks after typing pauses, drops what an older query answers, and keeps the queries that led somewhere. */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val source = FakeSource()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun aRunOfKeysAsksOnceForWhatIsTyped() = runTest(dispatcher) {
        val vm = SearchViewModel(source)
        "glass".forEach { vm.key(it); advanceTimeBy(100) }
        advanceUntilIdle()
        assertEquals(listOf("glass" to false, "glass" to true), source.searches)
        val r = vm.state.value.results!!
        assertEquals("glass", r.q)
        assertEquals(listOf("lib:movie:5"), r.movies.map { it.id })
        assertTrue(r.people.isNotEmpty())
    }

    @Test fun deletingBelowTwoLettersClearsTheResults() = runTest(dispatcher) {
        val vm = SearchViewModel(source)
        "ha".forEach(vm::key)
        advanceUntilIdle()
        vm.delete()
        advanceUntilIdle()
        assertNull(vm.state.value.results)
        assertEquals("h", vm.state.value.text)
    }

    @Test fun spaceIsNotDoubledAndClearEmpties() = runTest(dispatcher) {
        val vm = SearchViewModel(source)
        vm.space()
        assertEquals("", vm.state.value.text)
        "low".forEach(vm::key); vm.space(); vm.space()
        assertEquals("low ", vm.state.value.text)
        vm.clear()
        assertEquals("", vm.state.value.text)
    }

    @Test fun recentSearchesAreRememberedForgottenAndCleared() = runTest(dispatcher) {
        val vm = SearchViewModel(source)
        advanceUntilIdle()
        assertEquals(listOf("harbour", "cinder lake"), vm.state.value.recent)
        vm.type("cinder lake"); vm.remember()
        advanceUntilIdle()
        assertEquals(listOf("cinder lake", "harbour"), source.recent)
        vm.forget("harbour"); advanceUntilIdle()
        assertEquals(listOf("cinder lake"), source.recent)
        vm.clearRecent(); advanceUntilIdle()
        assertTrue(source.recent.isEmpty())
    }
}

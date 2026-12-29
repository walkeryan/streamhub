package com.streamhub.tv.feature.browse

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * A title page that comes back after the web app was in front (to request the title) or after the
 * player reads the title again, so its buttons say what is true now.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TitleViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val source = FakeSource()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun theTitleIsReadAgainWhenThePageComesBackAfterTheAppsCountWentUp() = runTest(dispatcher) {
        val vm = TitleViewModel(source)
        vm.load(Fixtures.MISSING, null); vm.follow(3)
        advanceUntilIdle()
        assertEquals(null, vm.state.value.detail?.requestState)

        // The web app was in front and the title was requested there. The page is composed anew:
        // it loads the same id (nothing happens) and hands over the count, which went up meanwhile.
        source.detailOf = { Fixtures.detail(Fixtures.REQUESTED).copy(id = it) }
        vm.load(Fixtures.MISSING, null); vm.follow(4)
        advanceUntilIdle()
        assertEquals("sent", vm.state.value.detail?.requestState)
    }

    @Test fun theSameCountReadsNothingAgain() = runTest(dispatcher) {
        val vm = TitleViewModel(source)
        vm.load("lib:movie:1", null); vm.follow(3)
        advanceUntilIdle()
        val reads = source.titleCalls.size
        vm.load("lib:movie:1", null); vm.follow(3)
        advanceUntilIdle()
        assertEquals(reads, source.titleCalls.size)
    }
}

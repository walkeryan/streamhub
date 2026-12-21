package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.model.Row
import com.streamhub.tv.core.data.model.RowLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Home shows the rows of whoever is watching now, even when it comes back after someone else started. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val source = FakeSource()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun amysHome() = Fixtures.home.copy(
        rows = listOf(Row("continue_watching", "Continue Watching", RowLayout.POSTER, Fixtures.showsRow.take(2))),
    )

    @Test fun anotherPersonsRowsAreReadWhenHomeComesBack() = runTest(dispatcher) {
        val vm = HomeViewModel(source)
        vm.follow(0)
        advanceUntilIdle()
        assertEquals(Fixtures.continueRow.map { it.id }, vm.state.value.rows.first().tiles.map { it.id })

        // Amy picks herself on "Who's watching?" while Home is off screen; the app's count went up.
        source.homeResponse = amysHome()
        vm.follow(1)
        advanceUntilIdle()
        assertEquals(listOf("continue_watching"), vm.state.value.rows.map { it.id })
        assertEquals(Fixtures.showsRow.take(2).map { it.id }, vm.state.value.rows.first().tiles.map { it.id })
    }

    @Test fun theSameCountDoesNotReadTheRowsAgain() = runTest(dispatcher) {
        val vm = HomeViewModel(source)
        vm.follow(3)
        advanceUntilIdle()
        source.homeResponse = amysHome()
        vm.follow(3)
        advanceUntilIdle()
        assertEquals(Fixtures.continueRow.map { it.id }, vm.state.value.rows.first().tiles.map { it.id })
    }

    /** Home reads its banners again only when the rows were read again (see HomeScreen). */
    @Test fun followSaysWhetherItReadTheRowsAgain() = runTest(dispatcher) {
        val vm = HomeViewModel(source)
        assertFalse(vm.follow(0))
        assertFalse(vm.follow(0))
        assertTrue(vm.follow(1))
        advanceUntilIdle()
        assertFalse(vm.follow(1))
    }
}

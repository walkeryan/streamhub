package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.model.ForYouFeed
import com.streamhub.tv.core.data.model.MediaRequest
import com.streamhub.tv.core.data.model.Notice
import com.streamhub.tv.core.data.model.RequestProgress
import com.streamhub.tv.core.data.model.Room
import com.streamhub.tv.core.data.model.TogetherPicks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Home, For You, My List and Requests: what each view model asks of the hub and what it then shows. */
@OptIn(ExperimentalCoroutinesApi::class)
class HomeListsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val source = FakeSource()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun homeKeepsTheFeaturedTitlesAndTheWebsRowChoices() = runTest(dispatcher) {
        source.savePreference(HOME_ROWS_PREF, Json.parseToJsonElement("""{"order":["recent-shows"],"hidden":["recent-movies"]}"""))
        source.prefWrites.clear()
        val vm = HomeViewModel(source)
        advanceUntilIdle()
        val s = vm.state.value
        assertEquals(listOf("recent-shows", "continue_watching"), s.rows.map { it.id })
        assertEquals(Fixtures.home.hero.map { it.id }, s.featured.map { it.id })
    }

    @Test fun homeRowsCarryTheirSeeAllRoute() = runTest(dispatcher) {
        val vm = HomeViewModel(source)
        advanceUntilIdle()
        assertEquals("/browse/movies?category=Recently%20Added", vm.state.value.rows.first { it.id == "recent-movies" }.browsePath)
    }

    @Test fun forYouHasComingUpTheNoteAndNoThumbsDown() = runTest(dispatcher) {
        source.feed = ForYouFeed(movies = Fixtures.recentRow.take(3), feedback = mapOf(Fixtures.recentRow[0].id to "down"), reason = "Because you watched Northbound")
        val vm = HomeViewModel(source)
        vm.select(HomeTab.ForYou)
        advanceUntilIdle()
        val s = vm.state.value
        assertEquals(listOf(Fixtures.recentRow[1].id, Fixtures.recentRow[2].id), s.rows.single().tiles.map { it.id })
        assertEquals("Because you watched Northbound", s.note)
    }

    @Test fun extrasReadNoticesRoomsAndThePausedRotation() = runTest(dispatcher) {
        source.lists.notices += listOf(Notice("n1", title = "Ironwood is available"), Notice("n2", title = "Old", readAt = "2026-01-01T00:00:00Z"))
        source.lists.rooms = listOf(Room(code = "R1", hostName = "Sam", maxMembers = 4), Room(code = "R2", isHost = true))
        source.savePreference(FEATURED_PAUSED_PREF, JsonPrimitive(true))
        source.prefWrites.clear()
        val vm = HomeExtrasViewModel(source, source)
        advanceUntilIdle()
        assertEquals(listOf("n1"), vm.state.value.notices.map { it.id })
        assertEquals(listOf("R1"), vm.state.value.rooms.map { it.code })
        assertTrue(vm.state.value.paused)
        vm.readNotice(vm.state.value.notices.first())
        vm.togglePaused()
        advanceUntilIdle()
        assertTrue(vm.state.value.notices.isEmpty())
        assertEquals(listOf("n1"), source.lists.read)
        assertEquals(listOf(FEATURED_PAUSED_PREF to JsonPrimitive(false)), source.prefWrites)
    }

    @Test fun removeFromContinueWatchingThenUndo() = runTest(dispatcher) {
        val vm = HomeExtrasViewModel(source, source)
        var changed = 0
        val tile = Fixtures.continueRow[1]
        vm.removeContinue(tile) { changed++ }
        advanceUntilIdle()
        assertEquals(tile, vm.state.value.removed)
        vm.undoRemove { changed++ }
        advanceUntilIdle()
        assertNull(vm.state.value.removed)
        assertEquals(listOf(tile.id to true, tile.id to false), source.lists.hidden)
        assertEquals(2, changed)
    }

    @Test fun togetherCreateJoinPollAndLeave() = runTest(dispatcher) {
        val vm = HomeExtrasViewModel(source, source)
        vm.joinGroup("zz99yy")
        advanceUntilIdle()
        assertEquals("This invitation is unavailable or has expired.", vm.state.value.groupError)
        assertNull(vm.state.value.together)
        vm.joinGroup("ab12cd")
        advanceUntilIdle()
        assertEquals(listOf("ZZ99YY", "AB12CD"), source.lists.joined)
        assertEquals("AB12CD", vm.state.value.together?.code)
        assertEquals(2, vm.state.value.together?.picks?.memberCount)
        assertEquals("AB12CD", source.lists.saved)
        source.lists.group = TogetherPicks("AB12CD", 3, tiles = Fixtures.recentRow)
        vm.pollTogether()
        advanceUntilIdle()
        assertEquals(3, vm.state.value.together?.picks?.memberCount)
        vm.leaveGroup()
        advanceUntilIdle()
        assertNull(vm.state.value.together)
        assertNull(source.lists.saved)
        assertEquals(1, source.lists.left)
    }

    @Test fun aSavedGroupComesBackAndAFilmIsRequested() = runTest(dispatcher) {
        source.lists.saved = "K7Q2PZ"
        source.lists.group = TogetherPicks("K7Q2PZ", 1)
        val vm = HomeExtrasViewModel(source, source)
        advanceUntilIdle()
        assertEquals("K7Q2PZ", vm.state.value.together?.picks?.code)
        val film = Fixtures.movie(1, "Ironwood").copy(id = "tmdb:movie:42", requestable = true)
        vm.request(film) {}
        advanceUntilIdle()
        assertEquals("Waiting for approval", vm.state.value.requested[film.id])
        assertEquals("Requested Ironwood", vm.state.value.toast?.text)
        // A series opens its page, where seasons are chosen.
        var opened: String? = null
        vm.request(film.copy(id = "tmdb:tv:7")) { opened = it.id }
        assertEquals("tmdb:tv:7", opened)
        assertEquals(listOf("request:tmdb:movie:42"), source.lists.calls)
    }

    @Test fun myListLoadsATabAndRatesTheHistoryCard() = runTest(dispatcher) {
        val vm = MyListViewModel(source, source)
        vm.open(MyListTab.Watchlist)
        advanceUntilIdle()
        assertEquals(source.lists.watchlist, vm.state.value.items)
        vm.select(MyListTab.History)
        advanceUntilIdle()
        val first = source.lists.history.first()
        vm.current(first)
        advanceUntilIdle()
        vm.rate("up")
        vm.toggleSaved()
        advanceUntilIdle()
        assertEquals(listOf("rate:${first.id}:up", "saved:${first.id}:true"), source.cardCalls)
        vm.rate("up")
        advanceUntilIdle()
        assertEquals("rate:${first.id}:null", source.cardCalls.last())
        assertFalse(vm.state.value.feedback?.vote == "up")
    }

    @Test fun myListFollowsTheCardMenu() = runTest(dispatcher) {
        val vm = MyListViewModel(source, source)
        vm.open(MyListTab.Watchlist)
        advanceUntilIdle()
        val gone = source.lists.watchlist.first()
        vm.changed(CardChange.Saved(gone.id, false))
        assertFalse(vm.state.value.items.any { it.id == gone.id })
    }

    @Test fun myListReadsItselfAgainWhenTheCountMovedWhileItWasAway() = runTest(dispatcher) {
        val vm = MyListViewModel(source, source)
        vm.open(MyListTab.Watchlist)
        vm.follow(0)
        advanceUntilIdle()
        // Someone else picked on "Who's watching?" while My List was off screen.
        source.lists.watchlist = Fixtures.recentRow.take(2)
        vm.follow(0)
        advanceUntilIdle()
        assertEquals(Fixtures.showsRow.take(3), vm.state.value.items)
        vm.follow(1)
        advanceUntilIdle()
        assertEquals(Fixtures.recentRow.take(2), vm.state.value.items)
    }

    @Test fun requestsListMineAndForApproversEveryones() = runTest(dispatcher) {
        val pending = MediaRequest("r1", titleId = "tmdb:movie:1", title = "Ironwood", state = "pending_approval", progress = RequestProgress("requested"), profileName = "Kim")
        val moving = MediaRequest("r2", titleId = "tmdb:movie:2", title = "Low Tide", state = "sent", progress = RequestProgress("downloading", percent = 40))
        source.lists.mine = listOf(pending.copy(id = "m1"))
        source.lists.everyone = listOf(pending, moving)
        source.lists.canApprove = true
        val vm = RequestsViewModel(source)
        vm.scope(true)
        advanceUntilIdle()
        val s = vm.state.value
        assertTrue(s.scopeAll)
        // What is downloading comes first.
        assertEquals(listOf("r2", "r1"), s.list!!.map { it.id })
        vm.approve(pending)
        advanceUntilIdle()
        assertEquals("Approved Ironwood.", vm.state.value.toast?.text)
        vm.decline(pending, "Not on this server")
        advanceUntilIdle()
        assertEquals(listOf("approve:r1", "decline:r1:Not on this server"), source.lists.calls)
    }

    @Test fun requestsWithoutApprovalStayOnMine() = runTest(dispatcher) {
        source.lists.mine = listOf(MediaRequest("m1", title = "A"))
        val vm = RequestsViewModel(source)
        vm.scope(true)
        advanceUntilIdle()
        assertFalse(vm.state.value.scopeAll)
        assertEquals(listOf("m1"), vm.state.value.list!!.map { it.id })
    }
}

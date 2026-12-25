package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.model.CatalogFacet
import com.streamhub.tv.core.data.model.ChannelGroup
import com.streamhub.tv.core.data.model.MatchupTeam
import com.streamhub.tv.core.data.model.SportsEvent
import com.streamhub.tv.core.data.model.SportsMatchup
import com.streamhub.tv.core.data.model.RecordingPlan
import com.streamhub.tv.core.data.model.DvrAiring
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Live TV's options, favourites and lineup; the Record panel; Sports' layout; Recordings' tabs and changes. */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveTvModelsTest {
    private val dispatcher = StandardTestDispatcher()
    private val source = FakeSource()
    private val live = FakeLiveTv()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun liveVm() = LiveViewModel(source, FakePreview(), live)

    // ---- Live TV ----

    @Test fun regionIsOfferedWhenTheUnitedStatesIsSomeOfTheGroupsAndLanguagesWhenThereAreSeveral() = runTest(dispatcher) {
        val vm = liveVm()
        advanceUntilIdle()
        val o = vm.state.value.options
        assertTrue(o.ready)
        assertTrue(o.regionOffered)
        assertTrue(o.languageOffered)
        assertTrue(o.sourceOffered)
        assertEquals("US", vm.state.value.filter.country)
        assertEquals(listOf("eng"), vm.state.value.filter.languages)
        assertEquals(listOf("News", "Sport", "Movies"), vm.state.value.groups.map { it.name })
    }

    @Test fun regionIsNoChoiceWhenEveryGroupIsDomestic() = runTest(dispatcher) {
        live.groupsAll = live.groupsUs
        val vm = liveVm()
        advanceUntilIdle()
        assertFalse(vm.state.value.options.regionOffered)
    }

    @Test fun choosingALanguageSavesItToTheProfileAndAsksAgain() = runTest(dispatcher) {
        val vm = liveVm()
        advanceUntilIdle()
        vm.setLanguage("spa")
        advanceUntilIdle()
        assertEquals("spa", live.savedLives.last().language)
        assertEquals(listOf("spa"), vm.state.value.filter.languages)
        assertEquals(listOf("Spanish"), vm.state.value.options.notes(LiveView.Guide))
        vm.setCountry("all")
        advanceUntilIdle()
        assertEquals("all", vm.state.value.filter.country)
        assertTrue(vm.state.value.groups.any { it.name == "Regional" })
    }

    @Test fun choosingAGroupSavesItsIdNotItsName() = runTest(dispatcher) {
        val vm = liveVm()
        advanceUntilIdle()
        vm.choose(LiveFilter(group = "Sport"))
        advanceUntilIdle()
        assertEquals("g1", live.savedLives.last().group)
        assertEquals("Sport", vm.state.value.filter.group)
    }

    @Test fun theGuideAloneListsOnlyChannelsWithSchedules() = runTest(dispatcher) {
        val vm = liveVm()
        advanceUntilIdle()
        assertTrue(vm.state.value.filter.scheduledOnly)
        vm.show(LiveView.Channels)
        advanceUntilIdle()
        assertFalse(vm.state.value.filter.scheduledOnly)
        vm.show(LiveView.Guide)
        vm.setScheduledOnly(false)
        advanceUntilIdle()
        assertFalse(vm.state.value.filter.scheduledOnly)
        assertEquals(listOf("All channels"), vm.state.value.options.notes(LiveView.Guide))
    }

    @Test fun favouriteTogglesOnTheServerAndOnScreen() = runTest(dispatcher) {
        val vm = liveVm()
        advanceUntilIdle()
        val c = vm.state.value.channels.first()
        val was = vm.state.value.isFavorite(c)
        vm.toggleFavorite(c)
        advanceUntilIdle()
        assertEquals(c.id to !was, live.favorites.single())
        assertEquals(!was, vm.state.value.isFavorite(c))
    }

    @Test fun theLineupMovesHidesAndRestores() = runTest(dispatcher) {
        val vm = liveVm()
        advanceUntilIdle()
        vm.lineup.open()
        advanceUntilIdle()
        val s = vm.lineup.state.value
        assertTrue(s.open)
        assertEquals(20, s.rows.size)
        assertEquals(2, s.pages)
        vm.lineup.select("ch:5")
        vm.lineup.act("up")
        advanceUntilIdle()
        assertEquals("ch:5" to "up", live.lineupChanges.last())
        assertEquals("ch:5", vm.lineup.state.value.selected)
        vm.lineup.act("hide")
        advanceUntilIdle()
        assertNull(vm.lineup.state.value.selected)
        vm.lineup.tab(hidden = true)
        advanceUntilIdle()
        assertEquals(listOf("ch:11"), vm.lineup.state.value.rows.map { it.id })
        vm.lineup.askReset(true)
        vm.lineup.reset()
        advanceUntilIdle()
        assertEquals(1, live.resets)
        assertFalse(vm.lineup.state.value.confirmReset)
        assertFalse(vm.lineup.state.value.hidden)
    }

    @Test fun startOverAndResumeComeFromTheLiveBuffer() = runTest(dispatcher) {
        val vm = liveVm()
        advanceUntilIdle()
        vm.loadEntries("ch:1", "2026-12-05T10:00:00Z")
        advanceUntilIdle()
        val e = vm.entries.value
        assertEquals(2, e.size)
        assertTrue(e[0].label.startsWith("Start over"))
        assertEquals("ch:1", e[0].request.id)
        assertNotNull(e[0].request.bufferAt)
        assertTrue(e[1].label.startsWith("Resume"))
    }

    @Test fun groupsWithChildrenOpenToAllAndTheirChildren() {
        val top = listOf(ChannelGroup("g9", "src", "Regional", 4, false), ChannelGroup("g0", "src", "News", 6, false))
        val all = top + ChannelGroup("g10", "src", "North", 2, false, parent = "Regional", path = "Regional/North")
        val closed = groupEntries(top, all, open = null)
        assertEquals(listOf("All", "Favorites", "Regional", "News"), closed.map { it.label })
        assertNull(closed[2].filter)
        val opened = groupEntries(top, all, open = "Regional")
        assertEquals(listOf("All", "Favorites", "Regional", "All Regional", "North", "News"), opened.map { it.label })
        assertEquals("Regional/North", opened[4].filter?.group)
    }

    // ---- The Record panel ----

    @Test fun recordingOnceSendsWhatThePlanShowedAndRulesCarryTheirWindow() = runTest(dispatcher) {
        live.plan = RecordingPlan(conflictCount = 1, connectionLimit = 1, alternates = listOf(DvrAiring("p:alt", "Again", "ch:4", "Cinema Nine", "2026-12-06T20:00:00Z")))
        var said: String? = null
        val r = Recorder(live, kotlinx.coroutines.CoroutineScope(dispatcher)) { m, _, _ -> said = m }
        val t = RecordTarget("p:1", "ch:2", "Northline News", "Evening Edition (New)", "2026-12-05T20:00:00Z", "2026-12-05T21:00:00Z")
        r.open(t)
        advanceUntilIdle()
        assertEquals(1, r.state.value.plan?.conflictCount)
        assertNotNull(conflictLine(r.state.value.plan!!))
        r.setPriority(1)
        r.recordOnce()
        advanceUntilIdle()
        assertEquals(1, live.scheduled.single().priority)
        assertEquals(1, live.scheduled.single().confirmedConflicts)
        assertNull(r.state.value.target)
        assertNotNull(said)

        r.open(t)
        advanceUntilIdle()
        r.cyclePadBefore(); r.cyclePadBefore() // auto → 0 → 2
        r.recordSeries()
        advanceUntilIdle()
        val rule = live.created.single()
        assertEquals("series", rule.kind)
        assertEquals("Evening Edition", rule.match)
        assertEquals(120, rule.padBeforeS)
        assertNull(rule.padAfterS)
    }

    @Test fun aFailedRecordingKeepsThePanelOpenWithTheReason() = runTest(dispatcher) {
        live.fail = IllegalStateException("Tuner busy")
        val r = Recorder(live, kotlinx.coroutines.CoroutineScope(dispatcher)) { _, _, _ -> }
        r.open(RecordTarget("p:1", "ch:2", "Northline News", "Evening Edition", "2026-12-05T20:00:00Z", "2026-12-05T21:00:00Z"))
        advanceUntilIdle()
        r.recordOnce()
        advanceUntilIdle()
        assertNotNull(r.state.value.target)
        assertNotNull(r.state.value.error)
        assertFalse(r.state.value.busy)
    }

    @Test fun aTeamRuleNeedsATeam() = runTest(dispatcher) {
        val r = Recorder(live, kotlinx.coroutines.CoroutineScope(dispatcher)) { _, _, _ -> }
        r.open(RecordTarget("p:1", "ch:3", "Field Sport", "A v B", "2026-12-05T20:00:00Z", "2026-12-05T21:00:00Z", isSport = true, game = true))
        advanceUntilIdle()
        r.recordTeam("  ")
        assertEquals("Type the team to follow first.", r.state.value.error)
        r.recordTeam("Lakeview Kestrels")
        advanceUntilIdle()
        assertEquals("team", live.created.single().kind)
        assertNull(live.created.single().channelId)
    }

    // ---- Sports ----

    @Test fun sportsLaysOutLiveAlsoOnAndOneRowPerSport() = runTest(dispatcher) {
        val now = System.currentTimeMillis()
        val vm = SportsViewModel(live) { now }
        advanceUntilIdle()
        val s = vm.state.value
        assertTrue(s.rowsView)
        assertEquals(dayOf(now), s.date)
        val layout = sportsLayout(s, now)
        assertEquals(listOf("e1"), layout.live.map { it.id })
        assertEquals(listOf("e2"), layout.alsoOn.map { it.id })
        // Busiest first; each row's live games lead.
        assertEquals("American football", layout.rows.first().name)
        assertEquals(listOf("e1", "e4"), layout.rows.first().games.map { it.id })
        assertEquals(2, s.networks.size)
        assertEquals(2, s.library.size)
        assertTrue(s.canRecord)
        // The language saved is the profile's own; the live row asks for live games alone.
        assertTrue(live.eventCalls.any { it.first.status == "live" })
        assertTrue(live.eventCalls.all { it.first.language == "eng" })
    }

    @Test fun theScreenAsksForLiveSportWithoutReplaysAndForTheReplaysApart() = runTest(dispatcher) {
        val now = System.currentTimeMillis()
        val vm = SportsViewModel(live) { now }
        advanceUntilIdle()
        // The page, Live now and each sport's row leave the replays out; one request asks for them alone.
        val (replays, games) = live.eventCalls.withIndex().partition { it.value.first.status == "replay" }
        assertEquals(1, replays.size)
        assertTrue(replays.single().value.first.replays)
        assertEquals(Triple(2, 0, SportsViewModel.ROW), live.eventPages[replays.single().index])
        assertTrue(games.size >= 6)
        assertTrue(games.all { !it.value.first.replays })
        val s = vm.state.value
        assertEquals(5, s.sportTotal)
        assertTrue((s.events + s.liveRow.orEmpty() + s.rows.flatMap { it.games }).none { it.replay })
        // Those on now first, then those to come in time order.
        assertEquals(listOf("r1", "r3", "r2"), sportsLayout(s, now).replays.map { it.id })
        // A sport and a search: the replays are asked for with the same ones, and come again with the rest.
        live.eventCalls.clear()
        vm.setSport("Golf")
        vm.search("Summit")
        advanceUntilIdle()
        val asked = live.eventCalls.map { it.first }
        assertTrue(asked.filter { it.status != "replay" }.all { !it.replays && it.sport == "Golf" })
        assertEquals("Summit", asked.last { it.status == "replay" }.query)
        assertEquals("Golf", asked.last { it.status == "replay" }.sport)
        assertEquals(asked.last { it.status != "replay" }.language, asked.last { it.status == "replay" }.language)
        assertEquals(listOf("r2"), sportsLayout(vm.state.value, now).replays.map { it.id })
        assertEquals(listOf("e3"), sportsLayout(vm.state.value, now).days.flatMap { it.second }.map { it.id })
    }

    @Test fun anOlderHubsReplaysAreKeptOutOfTheLiveSport() = runTest(dispatcher) {
        live.oldHub = true
        val now = System.currentTimeMillis()
        val vm = SportsViewModel(live) { now }
        advanceUntilIdle()
        assertTrue(vm.state.value.events.any { it.replay })
        val layout = sportsLayout(vm.state.value, now)
        assertEquals(listOf("e1"), layout.live.map { it.id })
        assertEquals(listOf("e2"), layout.alsoOn.map { it.id })
        assertEquals(listOf("e1", "e4"), layout.rows.first { it.name == "American football" }.games.map { it.id })
        assertTrue(layout.rows.flatMap { it.games }.none { it.replay })
        assertEquals("e1", layout.first?.id)
        assertEquals("e3", layout.next?.id)
        assertEquals(listOf("r1", "r3", "r2"), layout.replays.map { it.id })
        vm.setSport("Golf")
        advanceUntilIdle()
        assertEquals(listOf("e3"), sportsLayout(vm.state.value, now).days.flatMap { it.second }.map { it.id })
    }

    @Test fun aSportsRowListsLiveThenToComeWithNamedSidesBeforeLabels() {
        val zone = java.time.ZoneId.systemDefault()
        val now = java.time.LocalDate.now(zone).atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val h = 3_600_000L
        fun iso(ms: Long) = java.time.Instant.ofEpochMilli(ms).toString()
        fun game(id: String, from: Long, sides: Boolean, matchup: Boolean = false) = SportsEvent(
            id, if (sides) "Miners at Herons" else "College Football", "American football", iso(now + from), iso(now + from + 3 * h), if (from <= 0) "live" else "upcoming",
            liveEvidence = from <= 0, home = if (sides) "Herons" else null, away = if (sides) "Miners" else null,
            matchup = if (matchup) SportsMatchup(MatchupTeam("Miners", "Miners", "#c77d1a"), MatchupTeam("Herons", "Herons", "#2e7d5b")) else null,
        )
        val games = listOf(
            game("tomorrow-label", 25 * h, sides = false), game("label-1", 1 * h, sides = false), game("live-label", -h, sides = false),
            game("tomorrow-sides", 26 * h, sides = true), game("sides-4", 4 * h, sides = true), game("live-sides", -h / 2, sides = true),
            game("matchup-5", 5 * h, sides = true, matchup = true), game("sides-2", 2 * h, sides = true), game("live-sides-2", -2 * h, sides = true),
            game("ended", -5 * h, sides = true), game("replay", 3 * h, sides = true).copy(replay = true),
        )
        val today = dayOf(now)
        val s = SportsState(ready = true, today = today, date = today, loading = false, rows = listOf(SportRow("American football", games, games.size)))
        // Live first (two sides, in the hub's order, then the label), then to come, today before tomorrow:
        // in each day two sides (a known matchup first, then by time) and only then the label, though it starts first.
        assertEquals(
            listOf("live-sides", "live-sides-2", "live-label", "matchup-5", "sides-2", "sides-4", "label-1", "tomorrow-sides", "tomorrow-label"),
            sportsLayout(s, now).rows.single().games.map { it.id },
        )
        // Tomorrow's page: nothing of today.
        val next = s.copy(date = moveDay(today, 1))
        assertEquals(listOf("tomorrow-sides", "tomorrow-label"), sportsLayout(next, now).rows.single().games.map { it.id })
    }

    @Test fun theSportButtonReadsThePickedSportAndItsCount() {
        val sports = listOf(CatalogFacet("American football", 78), CatalogFacet("Golf", 10), CatalogFacet("Sports", 500))
        val all = SportsState(ready = true, loading = false, sports = sports)
        assertEquals("All sports · 588", all.sportSummary)
        assertEquals(sports, all.sportChoices)
        assertEquals("All sports", SportsState().sportSummary)
        val football = all.copy(saved = SavedSports(sport = "American football"))
        assertEquals("Football · 78", football.sportSummary)
        assertEquals(sports, football.sportChoices)
        // A saved sport with no games today is still the picked value, and is in the list to say so.
        val none = all.copy(saved = SavedSports(sport = "Tennis"))
        assertEquals("Tennis · 0", none.sportSummary)
        assertEquals(sports + CatalogFacet("Tennis", 0), none.sportChoices)
        // While its count is on the way it claims none.
        assertEquals("Tennis", none.copy(loading = true).sportSummary)
        assertEquals(sports, none.copy(loading = true).sportChoices)
    }

    @Test fun aSportChipIsSavedAndListsByDay() = runTest(dispatcher) {
        val now = System.currentTimeMillis()
        val vm = SportsViewModel(live) { now }
        advanceUntilIdle()
        vm.setSport("Golf")
        advanceUntilIdle()
        assertEquals("Golf", live.savedSports.last().sport)
        val layout = sportsLayout(vm.state.value, now)
        assertFalse(vm.state.value.rowsView)
        assertEquals(listOf("e3"), layout.days.flatMap { it.second }.map { it.id })
        vm.setDate(moveDay(vm.state.value.today, -1))
        assertEquals(vm.state.value.today, vm.state.value.date)
        vm.setDate(moveDay(vm.state.value.today, 1))
        advanceUntilIdle()
        assertEquals(moveDay(vm.state.value.today, 1), live.eventCalls.last().second)
    }

    @Test fun aGameRecordsOnItsFirstFeedWithItsSides() {
        val now = System.currentTimeMillis()
        val e = LiveFixtures.events(now).first { it.id == "e4" }
        val t = e.asRecordTarget()!!
        assertEquals("p:e4", t.programmeId)
        assertEquals("ch:3", t.channelId)
        assertTrue(t.game)
        assertEquals(listOf("Copper Valley Miners", "Riverside Herons"), t.teams)
        assertEquals("Copper Valley Miners at #4 Riverside Herons", t.title)
        assertEquals("Football", sportLabel("American football"))
        assertEquals("2 channels", channelLine(LiveFixtures.events(now)[0].feeds))
    }

    // ---- Recordings ----

    @Test fun recordingsSplitIntoUpcomingAndRecordedNewestFirst() = runTest(dispatcher) {
        val vm = RecordingsViewModel(live)
        advanceUntilIdle()
        val s = vm.state.value
        assertTrue(s.enabled)
        assertEquals(listOf("r1", "r2", "r5"), s.upcoming.map { it.id })
        assertEquals(listOf("r4", "r3"), s.recorded.map { it.id })
        assertEquals(3, s.rules?.size)
        assertTrue(playable(s.recorded[1]))
        assertFalse(playable(s.recorded[0]))
    }

    @Test fun cancellingAndDeletingAskTheServerAndDeletingAsksFirst() = runTest(dispatcher) {
        val vm = RecordingsViewModel(live)
        advanceUntilIdle()
        vm.cancel(vm.state.value.upcoming.first { it.id == "r2" })
        advanceUntilIdle()
        assertEquals(listOf("r2"), live.deleted)
        val done = vm.state.value.recorded.first { it.id == "r3" }
        vm.askDelete(done)
        assertEquals(done, vm.state.value.deleting)
        vm.confirmDelete()
        advanceUntilIdle()
        assertEquals(listOf("r2", "r3"), live.deleted)
        assertNull(vm.state.value.deleting)
        assertTrue(vm.state.value.recorded.none { it.id == "r3" })
    }

    @Test fun thePlanChangesPriorityAndAiring() = runTest(dispatcher) {
        val vm = RecordingsViewModel(live)
        advanceUntilIdle()
        vm.review(vm.state.value.upcoming.first { it.id == "r5" })
        advanceUntilIdle()
        assertNotNull(vm.state.value.plan)
        vm.setPriority(1)
        advanceUntilIdle()
        assertEquals("r5" to 1, live.changes.single().let { it.first to it.second.priority })
        assertNull(vm.state.value.review)
    }

    @Test fun rulesToggleAndSaveTheirEdits() = runTest(dispatcher) {
        val vm = RecordingsViewModel(live)
        advanceUntilIdle()
        val off = vm.state.value.rules!!.first { it.id == "rule3" }
        vm.toggleRule(off)
        advanceUntilIdle()
        assertEquals(JsonPrimitive(true), live.patches.single().second["enabled"])
        assertTrue(vm.state.value.rules!!.first { it.id == "rule3" }.enabled)

        vm.edit(vm.state.value.rules!!.first { it.id == "rule2" })
        assertEquals(RuleDraft("Lakeview Kestrels", false, null, null, 5), vm.state.value.draft)
        vm.draft(vm.state.value.draft.copy(match = "", keep = null))
        vm.saveRule()
        assertNotNull(vm.state.value.panelError)
        vm.draft(vm.state.value.draft.copy(match = "Lakeview Kestrels ", padAfter = 30))
        vm.saveRule()
        advanceUntilIdle()
        val patch = live.patches.last().second
        assertEquals(JsonPrimitive("Lakeview Kestrels"), patch["match"])
        assertEquals(JsonNull, patch["keep"])
        assertEquals(JsonPrimitive(1800), patch["pad_after_s"])
        assertEquals(JsonNull, patch["pad_before_s"])
        assertNull(vm.state.value.editing)

        vm.askDeleteRule(vm.state.value.rules!!.first { it.id == "rule1" })
        vm.confirmDeleteRule()
        advanceUntilIdle()
        assertTrue(vm.state.value.rules!!.none { it.id == "rule1" })
    }

    @Test fun aServerThatDoesNotRecordSaysSo() = runTest(dispatcher) {
        live.enabled = false
        val vm = RecordingsViewModel(live)
        advanceUntilIdle()
        assertFalse(vm.state.value.enabled)
        assertNull(vm.state.value.rules)
    }
}

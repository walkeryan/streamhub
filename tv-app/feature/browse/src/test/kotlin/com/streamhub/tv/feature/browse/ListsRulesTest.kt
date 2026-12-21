package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.model.ForYouFeed
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.MediaRequest
import com.streamhub.tv.core.data.model.RequestProgress
import com.streamhub.tv.core.data.model.Room
import com.streamhub.tv.core.data.model.RoomMember
import com.streamhub.tv.core.data.model.RoomTitle
import com.streamhub.tv.core.data.model.SourceBadge
import com.streamhub.tv.core.data.model.SourceType
import com.streamhub.tv.core.data.model.UpcomingEpisode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules of Home's extras, For You, My List and Requests, as the web app applies them. */
class ListsRulesTest {
    private fun row(id: String) = RowModel(id, id, CardLayout.Poster, listOf(Fixtures.movie(1, "A")))

    @Test fun rowPrefsReadTheWebShapeOnly() {
        assertEquals(RowPrefs(listOf("a", "b"), listOf("c")), rowPrefsOf(Json.parseToJsonElement("""{"order":["a","b"],"hidden":["c"]}""")))
        assertEquals(RowPrefs(), rowPrefsOf(Json.parseToJsonElement("""{"order":["a"]}""")))
        assertEquals(RowPrefs(), rowPrefsOf(Json.parseToJsonElement("""{"order":[1],"hidden":[]}""")))
        assertEquals(RowPrefs(), rowPrefsOf(JsonPrimitive("x")))
        assertEquals(RowPrefs(), rowPrefsOf(null))
    }

    @Test fun rowPrefsHideAndOrderRowsTheRestKeepTheHubOrder() {
        val rows = listOf(row("continue_watching"), row("recent"), row("trending"), row("shelf:movies:Drama"))
        val out = applyRowPrefs(rows, RowPrefs(order = listOf("trending", "continue_watching"), hidden = listOf("recent")))
        assertEquals(listOf("trending", "continue_watching", "shelf:movies:Drama"), out.map { it.id })
        assertEquals(rows, applyRowPrefs(rows, RowPrefs()))
    }

    @Test fun forYouLeavesOutThumbsDownAndListsComingUp() {
        val show = Fixtures.movie(30, "Harbour Lights").copy(kind = MediaKind.SHOW)
        val feed = ForYouFeed(
            newEpisodes = listOf(Fixtures.movie(1, "One")),
            movies = listOf(Fixtures.movie(2, "Two"), Fixtures.movie(3, "Three")),
            series = listOf(Fixtures.movie(4, "Four")),
            comingUp = listOf(UpcomingEpisode(show, 2, 5, "The Return", "2026-12-09"), UpcomingEpisode(show, 2, 6, "Later", "2026-12-16")),
            feedback = mapOf("lib:movie:2" to "down", "lib:movie:4" to "down", "lib:movie:3" to "up"),
        )
        val rows = forYouRows(feed)
        assertEquals(listOf("fy-episodes", "fy-coming", "fy-movies"), rows.map { it.id })
        assertEquals(listOf("lib:movie:3"), rows[2].tiles.map { it.id })
        // One card per series: its next episode.
        assertEquals(listOf("S2 E5 · The Return · 2026-12-09"), rows[1].tiles.map { it.subtitle })
        assertEquals(CardLayout.Landscape, rows[1].layout)
    }

    @Test fun forYouNoteSaysWhyThePicks() {
        assertEquals("Because you watched Ironwood", forYouNote(ForYouFeed(reason = "Because you watched Ironwood")))
        assertEquals("Based on your viewing history.", forYouNote(ForYouFeed(historyUsed = true)))
        assertTrue(forYouNote(ForYouFeed()).startsWith("Watch a title"))
        assertEquals("Pilot", upcomingLine(null, null, "Pilot", ""))
    }

    @Test fun routesTheHubHandsOutOpenNativeScreens() {
        assertEquals(Dest.MyList(MyListTab.Favorites), routeDest("/favorites"))
        assertEquals(Dest.MyList(MyListTab.Watchlist), routeDest("/favorites?tab=watchlist"))
        assertEquals(Dest.Requests(all = true), routeDest("/requests?scope=all"))
        assertEquals(Dest.Live, routeDest("/live"))
        assertEquals(Dest.Library("movies", "Movies"), routeDest("/browse/movies"))
        // A shelf has no native screen of its own yet: the web app opens it.
        assertNull(routeDest("/browse/movies?category=New%20Releases"))
        assertNull(routeDest("/sources"))
    }

    @Test fun homeOffersOthersRoomsWithASeat() {
        fun room(code: String, host: Boolean = false, member: Boolean = false, seats: Int = 0) =
            Room(code = code, hostName = "Sam", isHost = host, isMember = member, maxMembers = 4, members = List(seats) { RoomMember("m$it") }, title = RoomTitle("e", "episode", "Pilot", "Harbour Lights · S01E01"))
        val rooms = listOf(room("A", host = true), room("B", member = true), room("C", seats = 4), room("D", seats = 1), room("E"), room("F"))
        assertEquals(listOf("D", "E"), joinableRooms(rooms).map { it.code })
        assertEquals("Harbour Lights · S01E01", roomTitle(rooms[3]))
    }

    @Test fun forYouActionsFollowTheWeb() {
        val playable = Fixtures.movie(1, "A").copy(sources = listOf(SourceBadge("s", SourceType.PLEX, "Plex", true)))
        assertEquals(listOf("play", "details"), forYouActions(playable, true, null).map { it.id })
        assertEquals("Episodes", forYouActions(playable.copy(kind = MediaKind.SHOW), true, null).first().label)
        val wanted = Fixtures.movie(2, "B").copy(id = "tmdb:movie:42", requestable = true)
        assertEquals(listOf("request", "details"), forYouActions(wanted, true, null).map { it.id })
        assertEquals(listOf("details"), forYouActions(wanted, false, null).map { it.id })
        assertEquals(listOf("details"), forYouActions(wanted.copy(requestState = "approved"), true, null).map { it.id })
        assertEquals(listOf("requested", "details"), forYouActions(wanted, true, "Waiting for approval").map { it.id })
    }

    @Test fun myListFiltersByKindAndNameAndPagesByEighty() {
        val channel = Fixtures.movie(9, "Harbour One").copy(id = "ch:1", kind = MediaKind.CHANNEL)
        val many = (1..100).map { Fixtures.movie(it, "Title $it") }
        var s = MyListState(items = many + channel, loading = false)
        assertEquals(listOf(KindFilter.Movies, KindFilter.Channels), s.kinds)
        assertEquals(2, s.pages)
        assertEquals(80, s.visible.size)
        assertTrue(s.searchable)
        s = s.copy(page = 5)
        assertEquals(21, s.visible.size)
        s = s.copy(kind = KindFilter.Channels)
        assertEquals(listOf("ch:1"), s.filtered.map { it.id })
        s = s.copy(kind = KindFilter.Shows) // not on the list: All
        assertEquals(KindFilter.All, s.shownKind)
        s = s.copy(query = "title 10")
        assertEquals(listOf("lib:movie:10", "lib:movie:100"), s.filtered.map { it.id })
    }

    @Test fun historySaysWhatHappened() {
        assertEquals(Happened("You started", "42% watched", false), happened(Fixtures.movie(1, "A", 42.0)))
        assertEquals(Happened("You watched", "Watched", true), happened(Fixtures.movie(1, "A", 95.0)))
        assertEquals("You tuned in to", happened(Fixtures.movie(1, "A").copy(kind = MediaKind.CHANNEL)).verb)
    }

    @Test fun requestRowActions() {
        fun r(id: String, phase: String, title: String = "tmdb:movie:1", created: String = "2026-12-01T10:00:00Z") =
            MediaRequest(id, titleId = title, title = "T", mediaType = "movie", progress = RequestProgress(phase), createdAt = created)
        assertTrue(canCheck(r("1", "stalled")))
        assertTrue(canCheck(r("1", "approved")))
        assertFalse(canCheck(r("1", "downloading")))
        val failed = r("1", "failed")
        assertTrue(canRequestAgain(failed, listOf(failed)))
        assertFalse(canRequestAgain(failed, listOf(failed, r("2", "searching", created = "2026-12-02T10:00:00Z"))))
        assertEquals("Seasons 1, 3", seasonsLabel(MediaRequest("x", mediaType = "tv", seasons = listOf(1, 3))))
        assertEquals("All seasons", seasonsLabel(MediaRequest("x", mediaType = "tv")))
        assertNull(seasonsLabel(MediaRequest("x", mediaType = "movie")))
    }
}

package com.streamhub.tv.googletv

import com.streamhub.tv.core.data.model.HomeResponse
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.Row
import com.streamhub.tv.core.data.model.RowLayout
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TitleDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Continue Watching as the launcher's Watch Next row: which tiles become programs, of which type,
 * with which position, and what changes in the row when Continue Watching changes.
 */
class WatchNextTest {
    private val server = "192.0.2.10:8787"
    private val now = 1_800_000_000_000L

    private fun home(vararg tiles: Tile, rowId: String = "continue_watching") = HomeResponse(
        rows = listOf(
            Row("on_now", "On Now", RowLayout.CHANNEL, listOf(Tile("ch:1", MediaKind.CHANNEL, "News"))),
            Row(rowId, "Continue Watching", RowLayout.LANDSCAPE, tiles.toList()),
            Row("recently_added", "Recently Added", RowLayout.POSTER, listOf(Tile("tmdb:movie:9", MediaKind.MOVIE, "New film", progressPct = 50.0))),
        ),
    )

    private val film = Tile("lib:plex-1:100", MediaKind.MOVIE, "The Film", poster = "https://img.example/film.jpg",
        backdrop = "https://img.example/film-wide.jpg", progressPct = 40.0, runtimeMin = 100)
    /** As Home lists the next episode of a series (PR #155): the series' name and poster, the episode's still and code. */
    private val nextEpisode = Tile("lib:plex-1:204", MediaKind.EPISODE, "Severance", subtitle = "S2 · E4 · Woe's Hollow",
        poster = "https://img.example/series.jpg", backdrop = "/api/v1/images/still-204", runtimeMin = 50)
    private val startedEpisode = Tile("lib:plex-1:301", MediaKind.EPISODE, "Slow Horses", subtitle = "S1 · E3",
        poster = "https://img.example/sh.jpg", progressPct = 20.0)

    // ---- Tiles to entries ------------------------------------------------------------------------

    @Test fun aFilmLeftPartwayContinuesFromItsPosition() {
        val e = watchNextEntries(home(film), server, now).single()
        assertEquals(WatchNextKind.Continue, e.kind)
        assertEquals("The Film", e.title)
        assertEquals(6_000_000L, e.durationMs)
        assertEquals("40 % of 100 min", 2_400_000L, e.positionMs)
        assertEquals("https://img.example/film-wide.jpg", e.art)
        assertTrue(e.wideArt)
        assertNull(e.episodeTitle)
        assertEquals("streamhub://play/lib:plex-1:100", e.link)
        assertEquals(now, e.engagedAtMs)
    }

    @Test fun theNextEpisodeOfASeriesIsNextWithItsNumbersAndName() {
        val e = watchNextEntries(home(nextEpisode), server, now).single()
        assertEquals(WatchNextKind.Next, e.kind)
        assertEquals(MediaKind.EPISODE, e.mediaKind)
        assertEquals("Severance", e.title)
        assertEquals("Woe's Hollow", e.episodeTitle)
        assertEquals(2, e.season)
        assertEquals(4, e.episode)
        assertEquals(3_000_000L, e.durationMs)
        assertNull("not started: no position", e.positionMs)
        assertEquals("the still, made absolute on the hub", "http://192.0.2.10:8787/api/v1/images/still-204", e.art)
        assertTrue(e.wideArt)
    }

    @Test fun anEpisodeLeftPartwayContinuesAndAGenericNameIsLeftOut() {
        val e = watchNextEntries(home(startedEpisode), server, now).single()
        assertEquals(WatchNextKind.Continue, e.kind)
        assertEquals(1, e.season)
        assertEquals(3, e.episode)
        assertNull("S1 · E3 has no name of its own", e.episodeTitle)
        assertNull("no length: no position", e.durationMs)
        assertNull(e.positionMs)
        assertEquals("no still: the poster", "https://img.example/sh.jpg", e.art)
        assertFalse(e.wideArt)
    }

    @Test fun theDetailGivesTheResumePositionAndLength() {
        val detail = TitleDetail(id = startedEpisode.id, kind = MediaKind.EPISODE, title = "The Last Stand", runtimeMin = 60, resumePositionMs = 754_000)
        val e = watchNextEntries(home(startedEpisode), server, now, mapOf(startedEpisode.id to detail)).single()
        assertEquals(3_600_000L, e.durationMs)
        assertEquals(754_000L, e.positionMs)
        assertEquals("the detail only fills in what the tile lacks", listOf(startedEpisode.id), needsDetail(home(film, startedEpisode, nextEpisode)))
    }

    @Test fun aNextEpisodeWithAResumePositionInItsDetailContinues() {
        val detail = TitleDetail(id = nextEpisode.id, kind = MediaKind.EPISODE, title = "Woe's Hollow", runtimeMin = 50, resumePositionMs = 60_000)
        val e = watchNextEntries(home(nextEpisode), server, now, mapOf(nextEpisode.id to detail)).single()
        assertEquals(WatchNextKind.Continue, e.kind)
        assertEquals(60_000L, e.positionMs)
    }

    @Test fun onlyContinueWatchingInItsOrderAndNoChannelsOrFinishedTitles() {
        val finished = film.copy(id = "lib:plex-1:101", progressPct = 100.0)
        val channel = Tile("ch:7", MediaKind.CHANNEL, "Sports", progressPct = 10.0)
        val entries = watchNextEntries(home(startedEpisode, channel, finished, film, nextEpisode, film), server, now)
        assertEquals(listOf(startedEpisode.id, film.id, nextEpisode.id), entries.map { it.id })
        assertEquals("newest first", listOf(now, now - 1_000, now - 2_000), entries.map { it.engagedAtMs })
    }

    @Test fun atMostTenAndAnOlderServersRowId() {
        val many = (1..15).map { film.copy(id = "lib:plex-1:$it") }.toTypedArray()
        assertEquals(MAX_WATCH_NEXT, watchNextEntries(home(*many), server, now).size)
        assertEquals(listOf(film.id), watchNextEntries(home(film, rowId = "continue"), server, now).map { it.id })
        assertTrue(watchNextEntries(home(film, rowId = "watchlist"), server, now).isEmpty())
    }

    @Test fun artTheLauncherCannotLoadIsLeftOut() {
        assertNull(absoluteArt("content://media/1", server))
        assertNull(absoluteArt("//cdn.example/a.jpg", server))
        assertNull(absoluteArt("/api/v1/images/x", null))
        assertNull(absoluteArt("  ", server))
        assertEquals("https://img.example/a.jpg", absoluteArt("https://img.example/a.jpg", server))
        val noArt = film.copy(poster = "file:///sdcard/a.jpg", backdrop = null)
        assertNull(watchNextEntries(home(noArt), server, now).single().art)
    }

    @Test fun episodeCodesAsHomeWritesThem() {
        assertEquals(EpisodeCode(2, 4, "Woe's Hollow"), episodeCode("S2 · E4 · Woe's Hollow"))
        assertEquals(EpisodeCode(10, 112, null), episodeCode("S10 · E112"))
        assertEquals("a name with the separator in it", EpisodeCode(1, 1, "Pilot · Part 1"), episodeCode("S1 · E1 · Pilot · Part 1"))
        assertNull(episodeCode("Season finale"))
        assertNull(episodeCode("Plex · 4K"))
    }

    // ---- What changes in the row -----------------------------------------------------------------

    private fun entry(id: String) = WatchNextEntry(id, WatchNextKind.Continue, MediaKind.MOVIE, id, engagedAtMs = now)

    @Test fun newEntriesAreInsertedOldOnesUpdatedAndThoseThatLeftRemoved() {
        val published = mapOf("a" to PublishedProgram(1), "b" to PublishedProgram(2), "c" to PublishedProgram(3))
        val plan = watchNextPlan(published, listOf(entry("a"), entry("d"), entry("b")))
        assertEquals(listOf("d"), plan.insert.map { it.id })
        assertEquals(listOf(1L to "a", 2L to "b"), plan.update.map { it.first to it.second.id })
        assertEquals("c left Continue Watching", listOf(3L), plan.remove)
        assertTrue(plan.keep.isEmpty())
    }

    @Test fun whatThePersonRemovedFromTheRowStaysRemovedUntilItLeavesContinueWatching() {
        val published = mapOf("a" to PublishedProgram(1, dismissed = true), "b" to PublishedProgram(2, dismissed = true))
        val plan = watchNextPlan(published, listOf(entry("a")))
        assertTrue("not put back", plan.insert.isEmpty())
        assertTrue("not updated", plan.update.isEmpty())
        assertEquals(mapOf("a" to 1L), plan.keep)
        assertEquals("gone from Continue Watching: its row goes too", listOf(2L), plan.remove)
    }

    @Test fun anEmptyContinueWatchingEmptiesTheRow() {
        val plan = watchNextPlan(mapOf("a" to PublishedProgram(1), "b" to PublishedProgram(2)), emptyList())
        assertEquals(listOf(1L, 2L), plan.remove.sorted())
        assertTrue(plan.insert.isEmpty() && plan.update.isEmpty())
        assertEquals(listOf("a", "b"), watchNextPlan(emptyMap(), listOf(entry("a"), entry("b"))).insert.map { it.id })
    }

    @Test fun theRowBelongsToOnePersonOnOneServer() {
        assertEquals("http://192.0.2.10:8787|p1", watchNextOwner(server, "p1", signedIn = true))
        assertEquals(watchNextOwner("http://192.0.2.10:8787/", "p1", true), watchNextOwner(server, "p1", true))
        assertTrue(watchNextOwner(server, "p1", true) != watchNextOwner(server, "p2", true))
        assertNull("signed out", watchNextOwner(server, "p1", signedIn = false))
        assertNull(watchNextOwner(server, null, signedIn = true))
        assertNull(watchNextOwner(null, "p1", signedIn = true))
    }
}

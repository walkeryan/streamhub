package com.streamhub.tv.core.data

import com.streamhub.tv.core.data.api.StreamHubJson
import com.streamhub.tv.core.data.model.*
import com.streamhub.tv.core.data.repo.profilePreferencePatch
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CatalogFiltersTest {
    @Test fun nativeFilterSavePreservesOtherScreensAndWebPreferences() {
        val movies = StreamHubJson.encodeToJsonElement(NativeBrowseFilters(source = "source-a", genre = "horror", language = "all"))
        val patch = profilePreferencePatch("native_browse_movies", movies)
        assertEquals(setOf("native_browse_movies"), patch.keys)
        assertEquals("all", patch.getValue("native_browse_movies").jsonObject["language"]!!.jsonPrimitive.content)
    }
    @Test fun missingPreferenceUsesProfileLanguagesWhileAllAndUnknownRemainExplicit() {
        assertNull(StreamHubJson.decodeFromString(NativeBrowseFilters.serializer(), "{}").language)
        for (language in listOf("all", "und", "fra")) {
            val saved = NativeBrowseFilters(language = language)
            assertEquals(saved, StreamHubJson.decodeFromString(NativeBrowseFilters.serializer(), StreamHubJson.encodeToString(NativeBrowseFilters.serializer(), saved)))
        }
    }
    @Test fun livePreferencesKeepRegionIndependentOfAllAndUnknownLanguages() {
        for (languages in listOf(null, setOf("und"), setOf("eng"))) {
            val filters = LiveFilters(languages = languages, group = "HBO MAX SERIES", country = "all", favorites = true)
            val restored = StreamHubJson.decodeFromJsonElement<LiveFilters>(StreamHubJson.encodeToJsonElement(filters))
            assertEquals(filters, restored)
            assertEquals("all", restored.country)
        }
    }
    @Test fun sportsWatchUsesActualChannelIdAndRetainsCoverage() {
        val page = StreamHubJson.decodeFromString(SportsPage.serializer(), """{"items":[{"id":"4:12","sport":"Tennis","title":"Final replay","channel_id":"ch:provider:44","channel_name":"Sports One","source_name":"Provider","start":"2026-11-01T10:00:00Z","stop":"2026-11-01T12:00:00Z","extra":"ignored"}],"total":81,"sports":[{"name":"Tennis","count":81}],"coverage":{"eligible_channels":1000,"channels_with_current_schedule":85}}""")
        assertEquals("ch:provider:44", page.items.single().channelId)
        assertEquals(81, page.total)
        assertEquals(85, page.coverage.scheduledChannels)
        assertEquals(1, page.items.size)
    }
    @Test fun sportsEventsAskForLiveSportWithoutReplaysAndForTheReplaysApart() {
        val games = sportsEventParameters(NativeSportsFilters(language = "eng", sport = "Tennis", query = " open ", replays = false), "2026-12-25", 2, "America/New_York", 0, 100)
        assertEquals("false", games["replays"])
        assertEquals("active", games["status"])
        assertEquals(listOf("eng", "Tennis", "open", "2026-12-25", "2"), listOf("language", "sport", "q", "date", "days").map { games[it] })
        assertEquals("live", sportsEventParameters(NativeSportsFilters(status = "live", replays = false), "2026-12-25", 1, "UTC", 0, 40)["status"])
        // The Replays row: the same day, language, sport and search, with the replays alone. The server's default lists them.
        val replays = sportsEventParameters(NativeSportsFilters(language = "eng", sport = "Tennis", query = "open", status = "replay"), "2026-12-25", 2, "America/New_York", 0, 40)
        assertEquals("replay", replays["status"])
        assertFalse("replays" in replays)
        assertEquals("40", replays["limit"])
        assertEquals(games - setOf("replays", "status", "limit"), replays - setOf("status", "limit"))
        assertFalse("replays" in sportsEventParameters(NativeSportsFilters(), "2026-12-25", 1, "UTC", 0))
    }
}

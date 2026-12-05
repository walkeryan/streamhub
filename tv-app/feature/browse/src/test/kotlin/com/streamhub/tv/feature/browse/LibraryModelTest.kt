package com.streamhub.tv.feature.browse

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The saved shapes are the web app's (zod schemas in Browse.tsx and Discover.tsx), read and written alike. */
class LibraryModelTest {
    private fun json(s: String) = Json.parseToJsonElement(s)

    @Test fun libraryFiltersRoundTrip() {
        val f = LibraryFilters(source = "plex-1", sort = LibrarySort.Rating, order = SortOrder.Asc, language = "mine", category = "4K", genre = "drama")
        assertEquals(f, LibraryFilters.fromJson(f.toJson()))
        assertEquals(json("""{"source":"plex-1","sort":"rating","order":"asc","language":"mine","category":"4K","genre":"drama"}"""), f.toJson())
    }

    @Test fun libraryFiltersAreCheckedAsTheWebChecksThem() {
        // Saved before there was a direction: the natural one.
        assertEquals(LibraryFilters(sort = LibrarySort.Title), LibraryFilters.fromJson(json("""{"source":"","sort":"title","language":"all","category":"","genre":""}""")))
        assertEquals(null, LibraryFilters.fromJson(json("""{"source":"","sort":"title","order":"sideways","language":"all","category":"","genre":""}"""))?.order)
        assertNull(LibraryFilters.fromJson(json("""{"source":"","sort":"title","order":"","language":"all","category":""}""")))
        assertNull(LibraryFilters.fromJson(json("""{"source":1,"sort":"title","order":"","language":"all","category":"","genre":""}""")))
        assertNull(LibraryFilters.fromJson(json("[]")))
        assertNull(LibraryFilters.fromJson(null))
    }

    @Test fun discoverFiltersRoundTripInTheWebShape() {
        val f = DiscoverFilters(DiscoverSort.Rating, "1999", "all", "plex-1")
        assertEquals(json("""{"sort":"rating","year":"1999","page":1,"source":"plex-1","language":"all"}"""), f.toJson())
        assertEquals(f, DiscoverFilters.fromJson(f.toJson()))
        assertNull(DiscoverFilters.fromJson(json("""{"sort":"rating","year":"19999","page":1,"source":"","language":"all"}""")))
        assertEquals("eng,fra", f.copy(language = "mine").query(listOf("eng", "fra")).language)
        assertEquals("all", f.copy(language = "mine").query(emptyList()).language)
        assertEquals(1999, f.query(emptyList()).year)
    }

    @Test fun theRailThinsLongRunsAndKeepsBothEnds() {
        val years = (1950..2026).toList()
        val thinned = thin(years, 27)
        assertEquals(27, thinned.size)
        assertEquals(1950, thinned.first())
        assertEquals(2026, thinned.last())
        val letters = listOf("#") + ('A'..'Z').map { it.toString() }
        assertEquals(letters, thin(letters, 27))
    }

    @Test fun activeFilterChipsReadAsOnTheWeb() {
        val d = LibraryFilters.defaults(emptyList())
        val f = d.copy(genre = "science fiction", sort = LibrarySort.Title, order = SortOrder.Desc, language = "eng")
        assertEquals(listOf("Genre: Science fiction", "Sort: Title, z to a", "Language: English"), activeFilters(f, d, "", { null }).map { it.text })
        assertEquals(d, f.without("genre", d).without("sort", d).without("language", d))
    }
}

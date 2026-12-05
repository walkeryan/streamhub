package com.streamhub.tv.feature.browse

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * A library's sort and filters become the same /browse query the web app sends, and are saved where
 * the web app saves them (hub profile prefs `browseFilters.v1.{section}`, per person), in its shape.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val source = FakeSource()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    private fun lastListing(): Map<String, String> = source.pageCalls.last().second.listing(source.pageCalls.last().third)
    private fun saved(section: String = "movies") = source.prefs[source.profile]?.get(libraryPrefKey(section)) as JsonObject?
    private fun json(s: String) = Json.parseToJsonElement(s)

    @Test fun opensWithTheWebDefaults() = runTest(dispatcher) {
        val vm = LibraryViewModel(source)
        vm.load("movies"); advanceUntilIdle()
        val s = vm.state.value
        assertTrue(s.ready)
        assertEquals(LibraryFilters(language = "all"), s.filters)
        assertEquals(LibraryTab.Recommended, s.view)
        // Recently added, newest first: no order sent (the server's natural direction), every language.
        assertEquals(mapOf("sort" to "added", "page" to "1", "language" to "all"), lastListing())
        assertEquals(150, s.total)
        // Nothing chosen yet, nothing written.
        assertTrue(source.prefWrites.isEmpty())
    }

    @Test fun sortAndDirectionMapToTheQueryAndAreSavedInTheWebShape() = runTest(dispatcher) {
        val vm = LibraryViewModel(source)
        vm.load("movies"); advanceUntilIdle()
        vm.setSort(LibrarySort.Title); advanceUntilIdle()
        assertEquals(mapOf("sort" to "title", "page" to "1", "language" to "all"), lastListing())
        assertEquals(json("""{"source":"","sort":"title","order":"","language":"all","category":"","genre":""}"""), saved())
        assertEquals(LibraryTab.Browse, vm.state.value.view)

        vm.reverseOrder(); advanceUntilIdle()
        assertEquals(mapOf("sort" to "title", "order" to "desc", "page" to "1", "language" to "all"), lastListing())
        assertEquals("desc", (saved()!!["order"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertEquals("Z to A", vm.state.value.filters.sort.direction(vm.state.value.filters.effectiveOrder))

        // Back to the natural direction of a sort other than the default: stored as "natural".
        vm.setOrder(SortOrder.Asc); advanceUntilIdle()
        assertEquals(mapOf("sort" to "title", "page" to "1", "language" to "all"), lastListing())
        assertNull(vm.state.value.filters.order)

        // The jump rail asks the same listing without a page.
        assertEquals(mapOf("sort" to "title", "language" to "all"), source.jumpCalls.last().listing(null))
    }

    @Test fun choosingTheDefaultSortKeepsAnExplicitDirection() = runTest(dispatcher) {
        val vm = LibraryViewModel(source)
        vm.load("movies"); advanceUntilIdle()
        vm.setSort(LibrarySort.Rating); advanceUntilIdle()
        vm.setSort(LibrarySort.Added); advanceUntilIdle()
        // As on the web: picking "Recently added" explicitly stores desc, which counts as a choice.
        assertEquals(mapOf("sort" to "added", "order" to "desc", "page" to "1", "language" to "all"), lastListing())
        assertTrue(vm.state.value.filtered)
    }

    @Test fun filtersMapToTheirParameters() = runTest(dispatcher) {
        val vm = LibraryViewModel(source)
        vm.load("shows"); advanceUntilIdle()
        vm.setGenre("drama"); advanceUntilIdle()
        vm.setCategory("New Releases"); advanceUntilIdle()
        vm.setLanguage("fra"); advanceUntilIdle()
        assertEquals(mapOf("sort" to "added", "page" to "1", "language" to "fra", "genre" to "drama", "category" to "New Releases"), lastListing())
        // Genres are counted within the category; categories within source and language only.
        assertEquals(mapOf("language" to "fra", "category" to "New Releases"), vm.state.value.query().genres())
        assertEquals(mapOf("language" to "fra"), vm.state.value.query().categories())

        // A new source clears the category (another source has other categories).
        vm.setSource("plex-1"); advanceUntilIdle()
        assertEquals(mapOf("source_id" to "plex-1", "sort" to "added", "page" to "1", "language" to "fra", "genre" to "drama"), lastListing())
        assertEquals(listOf("Genre: Drama", "Source: Living Room Plex", "Language: French"), vm.state.value.active.map { it.text })

        vm.removeFilter("genre"); advanceUntilIdle()
        assertFalse("genre" in lastListing())
        vm.clearAll(); advanceUntilIdle()
        assertEquals(mapOf("sort" to "added", "page" to "1", "language" to "all"), lastListing())
        assertEquals(json("""{"source":"","sort":"added","order":"","language":"all","category":"","genre":""}"""), saved("shows"))
    }

    @Test fun myLanguagesAsksForTheProfileLanguages() = runTest(dispatcher) {
        source.languages = listOf("eng", "fra")
        val vm = LibraryViewModel(source)
        vm.load("movies"); advanceUntilIdle()
        assertEquals("mine", vm.state.value.filters.language)
        assertEquals("eng,fra", lastListing()["language"])
    }

    @Test fun aCatalogInOneLanguageIsNeverHiddenByTheChoice() = runTest(dispatcher) {
        source.catalogLanguages = listOf(com.streamhub.tv.core.data.model.LanguageCount("jpn", "Japanese", 40))
        source.prefs["p1"] = mutableMapOf(libraryPrefKey("movies") to json("""{"source":"","sort":"added","order":"","language":"eng","category":"","genre":""}"""))
        val vm = LibraryViewModel(source)
        vm.load("movies"); advanceUntilIdle()
        assertEquals("all", lastListing()["language"])
        assertFalse(vm.state.value.languageOffered)
    }

    @Test fun savedChoicesAreReadPerSectionAndPerson() = runTest(dispatcher) {
        source.prefs["p1"] = mutableMapOf(libraryPrefKey("movies") to json("""{"source":"","sort":"year","order":"asc","language":"all","category":"","genre":"comedy"}"""))
        source.prefs["p2"] = mutableMapOf(libraryPrefKey("movies") to json("""{"source":"","sort":"title","order":"","language":"all","category":"","genre":""}"""))
        val vm = LibraryViewModel(source)
        vm.load("movies"); advanceUntilIdle()
        // A saved "year" reads as Release date, as on the web.
        assertEquals(LibraryFilters(sort = LibrarySort.Release, order = SortOrder.Asc, language = "all", genre = "comedy"), vm.state.value.filters)
        assertEquals(mapOf("sort" to "release", "order" to "asc", "page" to "1", "language" to "all", "genre" to "comedy"), lastListing())

        // TV Shows has nothing saved: the defaults.
        val shows = LibraryViewModel(source)
        shows.load("shows"); advanceUntilIdle()
        assertEquals(LibrarySort.Added, shows.state.value.filters.sort)

        // Another person on the same TV: their own choice.
        source.profile = "p2"
        vm.load("movies"); advanceUntilIdle()
        assertEquals(LibrarySort.Title, vm.state.value.filters.sort)
        vm.setGenre("drama"); advanceUntilIdle()
        assertEquals("drama", (source.prefs["p2"]!![libraryPrefKey("movies")] as JsonObject)["genre"].toString().trim('"'))
        assertEquals("comedy", (source.prefs["p1"]!![libraryPrefKey("movies")] as JsonObject)["genre"].toString().trim('"'))
    }

    @Test fun aMalformedSavedValueIsIgnored() = runTest(dispatcher) {
        source.prefs["p1"] = mutableMapOf(libraryPrefKey("movies") to json("""{"sort":"shuffle"}"""))
        val vm = LibraryViewModel(source)
        vm.load("movies"); advanceUntilIdle()
        assertEquals(LibraryFilters(language = "all"), vm.state.value.filters)
    }

    @Test fun seeAllHoldsForTheVisitAndIsNotSaved() = runTest(dispatcher) {
        val vm = LibraryViewModel(source)
        vm.load("movies"); advanceUntilIdle()
        vm.seeAll("New Releases"); advanceUntilIdle()
        assertEquals("New Releases", lastListing()["category"])
        assertEquals(LibraryTab.Browse, vm.state.value.view)
        assertTrue(source.prefWrites.isEmpty())
        assertEquals(listOf("Category: New Releases"), vm.state.value.active.map { it.text })
        vm.removeFilter("category"); advanceUntilIdle()
        assertFalse("category" in lastListing())
        assertTrue(source.prefWrites.isEmpty())
    }

    @Test fun categoryTilesOpenTheGrid() = runTest(dispatcher) {
        val vm = LibraryViewModel(source)
        vm.load("movies"); advanceUntilIdle()
        vm.selectTab(LibraryTab.Categories)
        vm.pickGenre("thriller"); advanceUntilIdle()
        assertEquals(LibraryTab.Browse, vm.state.value.view)
        assertEquals("thriller", lastListing()["genre"])
        vm.pickCategory("4K"); advanceUntilIdle()
        assertEquals("4K", lastListing()["category"])
        assertFalse("genre" in lastListing())
    }

    @Test fun pagesLoadAsTheGridNearsThemAndTheRailJumpsAnywhere() = runTest(dispatcher) {
        source.libraryTotal = 400
        val vm = LibraryViewModel(source)
        vm.load("movies"); advanceUntilIdle()
        assertEquals(listOf(1), source.pageCalls.map { it.third })
        // Within the last part of a page, the next one is asked for too.
        vm.ensure(50); advanceUntilIdle()
        assertEquals(listOf(1, 2), source.pageCalls.map { it.third })
        // A jump to slot 300 loads page 6 (and only it): the slots between stay placeholders.
        vm.ensure(300); advanceUntilIdle()
        assertEquals(listOf(1, 2, 6), source.pageCalls.map { it.third })
        assertNull(vm.state.value.tileAt(200))
        assertEquals(source.libraryTile(300).id, vm.state.value.tileAt(300)?.id)
        // Nothing past the end.
        vm.ensure(399); advanceUntilIdle()
        vm.ensure(450); advanceUntilIdle()
        assertEquals(listOf(1, 2, 6, 7), source.pageCalls.map { it.third })
        // A new sort starts over from page 1.
        vm.setSort(LibrarySort.Title); advanceUntilIdle()
        assertEquals(1, source.pageCalls.last().third)
        assertEquals(1, vm.state.value.pages.size)
        assertEquals("A", vm.state.value.jumpAt(20))
    }

    @Test fun aTitleRemovedByTheOwnerIsMarkedUntilRestored() = runTest(dispatcher) {
        val vm = LibraryViewModel(source)
        vm.load("movies"); advanceUntilIdle()
        vm.cardChanged(CardChange.Removed("lib:movie:100"))
        assertTrue("lib:movie:100" in vm.state.value.removed)
        vm.cardChanged(CardChange.Restored("lib:movie:100"))
        assertTrue(vm.state.value.removed.isEmpty())
    }
}

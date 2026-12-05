package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.model.ForYouFeed
import com.streamhub.tv.core.data.model.HomeResponse
import com.streamhub.tv.core.data.model.NativeDiscoveryFilters
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.core.data.model.TitleRecap
import com.streamhub.tv.core.data.model.BrowsePage
import com.streamhub.tv.core.data.model.ChannelGroup
import com.streamhub.tv.core.data.model.ChannelList
import com.streamhub.tv.core.data.model.Programme
import com.streamhub.tv.core.data.model.RecordRequest
import com.streamhub.tv.core.data.model.SearchResponse
import com.streamhub.tv.core.data.model.BrowseJumps
import com.streamhub.tv.core.data.model.CatalogFacet
import com.streamhub.tv.core.data.model.DiscoveryPage
import com.streamhub.tv.core.data.model.LanguageCount
import com.streamhub.tv.core.data.model.MediaState
import com.streamhub.tv.core.data.model.Shelf
import com.streamhub.tv.core.data.model.SourceType
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.Instant
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/** A person page: who they are and what they are in, from whichever call the server has. */
data class PersonPage(
    val name: String,
    val photo: String?,
    val department: String?,
    val birthday: String?,
    val birthplace: String?,
    val biography: String?,
    val credits: List<com.streamhub.tv.core.data.model.PersonCredit>,
)

/** What the native browsing screens read. Implemented over the hub API; faked in tests. */
interface BrowseSource {
    suspend fun home(): HomeResponse
    suspend fun forYou(): ForYouFeed
    suspend fun popular(): List<Pair<String, List<Tile>>>
    suspend fun title(id: String): TitleDetail
    suspend fun similar(id: String): List<Tile>
    /** The full plot of a film or an episode (GET /titles/{id}/recap); null when there is none or the server is older. */
    suspend fun recap(id: String): TitleRecap? = null
    /** A person of a cast: by the id the cast carries, else found by name. Null when nobody is found. */
    suspend fun person(id: String?, name: String): PersonPage?
    suspend fun library(section: String, page: Int): BrowsePage

    // ---- Libraries (Movies, TV Shows): the web app's Browse screen ----
    /** One page of [section] as [query] asks (GET /browse/{section}). */
    suspend fun libraryPage(section: String, query: LibraryQuery, page: Int): BrowsePage = library(section, page)
    suspend fun libraryJumps(section: String, query: LibraryQuery): BrowseJumps = BrowseJumps()
    /** The shelves of Recommended (GET /browse/{section}/shelves): the query's source, language and adult scope. */
    suspend fun libraryShelves(section: String, query: LibraryQuery): List<Shelf> = emptyList()
    suspend fun libraryGenres(section: String, query: LibraryQuery): List<CatalogFacet> = emptyList()
    suspend fun libraryCategories(section: String, query: LibraryQuery): List<CatalogFacet> = emptyList()
    /** Languages of the catalog in [sourceId]'s scope; the filter offers a choice only when there is more than one. */
    suspend fun libraryLanguages(section: String, sourceId: String?, adult: Boolean): List<LanguageCount> = emptyList()
    /** The household's enabled library sources (not streaming services): id to name. */
    suspend fun librarySources(): List<Pair<String, String>> = emptyList()
    /** The person's own languages (their profile), for "My languages". */
    suspend fun profileLanguages(): List<String> = emptyList()
    /** Who is browsing: a change (a switch in the web app) reads a library's saved choices again. */
    suspend fun profileId(): String? = null
    /** GET /discover/{section}: the metadata provider's titles (Popular). */
    suspend fun discoverPage(section: String, filters: NativeDiscoveryFilters, page: Int): DiscoveryPage = DiscoveryPage()

    /** A profile preference (GET /profiles/{id}/prefs), synced across the person's devices; null when unset. */
    suspend fun preference(key: String): JsonElement? = null
    /** Saves one profile preference (PATCH /profiles/{id}/prefs, merged with the others). */
    suspend fun savePreference(key: String, value: JsonElement) {}

    // ---- Adult titles (a holder of watch.adult unlocks them on this session with their PIN) ----
    suspend fun adultUnlocked(): Boolean = false
    suspend fun unlockAdult(pin: String) {}
    suspend fun lockAdult() {}

    // ---- A card's menu (see CardMenu.kt) ----
    /** This person's thumbs and My List state of [id] (GET /for-you/feedback). */
    suspend fun mediaState(id: String): MediaState = MediaState(id)
    /** My List, as the web app's card menu keeps it: the watchlist. */
    suspend fun setSaved(id: String, saved: Boolean) {}
    /** Thumbs: up, down, or null to clear. */
    suspend fun rate(id: String, vote: String?) {}
    /** Owner only: takes the title out of the household library; [restoreToLibrary] undoes it. */
    suspend fun removeFromLibrary(id: String) {}
    suspend fun restoreToLibrary(id: String) {}

    // ---- Search ----
    /** GET /search: [discover] false is what the hub holds (titles, channels, broadcasts); true adds the metadata provider's titles and people. */
    suspend fun search(q: String, discover: Boolean): SearchResponse = SearchResponse()
    /** "Popular Searches" beside the keyboard: the provider's popular films. */
    suspend fun popularSearches(): List<Tile> = emptyList()
    /** What this person searched for on this TV, newest first. */
    suspend fun recentSearches(): List<String> = emptyList()
    suspend fun saveRecentSearches(terms: List<String>) {}

    // ---- Live TV ----
    suspend fun channelGroups(): List<ChannelGroup> = emptyList()
    suspend fun channels(filter: LiveFilter, offset: Int, limit: Int, hasEpg: Boolean? = null): ChannelList = ChannelList()
    /** The guide of [ids] between [fromMs] and [toMs]. */
    suspend fun epg(ids: List<String>, fromMs: Long, toMs: Long): Map<String, List<Programme>> = emptyMap()
    /** Recording is on on the server and this person may schedule. */
    suspend fun canRecord(): Boolean = false
    /** Schedules [p] once; answers its recording state. */
    suspend fun record(p: Programme): String? = null
}

/**
 * Which channels a Live TV view lists: all, the person's favourites, or one group (its path or id).
 * The rest is Live TV's Options and search, as `liveFilters.v1` keeps them: [languages] (null: the
 * profile's own, empty: every language), [country] (null: the saved one), one [sourceId], a search
 * [q], and [scheduledOnly] (only channels with a guide). Null and blank leave a choice to the server.
 */
data class LiveFilter(
    val group: String? = null,
    val favorites: Boolean = false,
    val languages: List<String>? = null,
    val country: String? = null,
    val sourceId: String? = null,
    val q: String? = null,
    val scheduledOnly: Boolean = false,
) {
    val key: String get() = if (favorites) "fav" else group ?: "all"
}

/**
 * The hub API as the native browsing screens use it, with a small in-memory cache so that going back
 * to Home or re-opening a title draws at once (stale-while-revalidate: the screen shows what is cached
 * and asks again). Everything is keyed by profile, so a switch in the web app never shows another
 * person's rows.
 */
@Singleton
class BrowseRepository @Inject constructor(
    private val api: StreamHubApi,
    private val sessions: SessionStore,
    @ApplicationContext private val context: Context,
) : BrowseSource {
    private val lock = Mutex()
    private var scope: String? = null
    private val titles = object : LinkedHashMap<String, TitleDetail>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TitleDetail>) = size > 120
    }
    private var homeCache: HomeResponse? = null

    private suspend fun scoped() {
        val s = sessions.current()
        val key = "${s.serverUrl}|${s.profile?.id}"
        lock.withLock { if (scope != key) { scope = key; titles.clear(); homeCache = null; liveScope = null } }
    }

    /** The web app's saved Live TV choices (profile prefs `liveFilters.v1`): language and region. */
    private data class LiveScope(val languages: List<String>?, val country: String?)
    @Volatile private var liveScope: LiveScope? = null

    private suspend fun live(): LiveScope {
        scoped()
        liveScope?.let { return it }
        val profile = sessions.current().profile?.id
        val saved = profile?.let { runCatching { api.profilePrefs(it)["liveFilters.v1"] as? JsonObject }.getOrNull() }
        fun str(k: String) = (saved?.get(k) as? JsonPrimitive)?.contentOrNull
        val languages = when (val l = str("language")) { null, "", "mine" -> null; "all" -> emptyList(); else -> l.split(',').filter { it.isNotBlank() } }
        val country = when (val c = str("country")) { null, "" -> "US"; else -> c }
        return LiveScope(languages, country).also { liveScope = it }
    }

    private val prefs by lazy { context.getSharedPreferences("browse_search", Context.MODE_PRIVATE) }
    private suspend fun recentKey() = "recent:${sessions.current().profile?.id ?: "anyone"}"

    /** What was last loaded for Home, for an instant first frame; null before the first load. */
    fun cachedHome(): HomeResponse? = homeCache
    fun cachedTitle(id: String): TitleDetail? = synchronized(titles) { titles[id] }

    /** Progress changed (the player closed): rows and resume points are read again. */
    fun invalidateProgress() { homeCache = null; synchronized(titles) { titles.clear() } }

    override suspend fun home(): HomeResponse { scoped(); return api.home().also { homeCache = it } }
    override suspend fun forYou(): ForYouFeed { scoped(); return api.forYou(TimeZone.getDefault().id) }
    override suspend fun popular(): List<Pair<String, List<Tile>>> = coroutineScope {
        scoped()
        val movies = async { runCatching { api.discover("movies", NativeDiscoveryFilters()).tiles }.getOrDefault(emptyList()) }
        val shows = async { runCatching { api.discover("shows", NativeDiscoveryFilters()).tiles }.getOrDefault(emptyList()) }
        listOf("Popular movies" to movies.await(), "Popular shows" to shows.await()).filter { it.second.isNotEmpty() }
    }
    override suspend fun title(id: String): TitleDetail {
        scoped()
        return api.title(id).also { synchronized(titles) { titles[id] = it } }
    }
    override suspend fun similar(id: String): List<Tile> { scoped(); return api.similar(id).tiles }
    override suspend fun recap(id: String): TitleRecap? { scoped(); return api.recap(id).takeIf { it.available && it.paragraphs.isNotEmpty() } }
    override suspend fun person(id: String?, name: String): PersonPage? {
        scoped()
        val personId = id ?: api.findActor(name) ?: return null
        val detail = runCatching { api.person(personId) }.getOrNull()
        if (detail != null) return PersonPage(detail.name, detail.photo, detail.knownForDepartment, detail.birthday, detail.placeOfBirth, detail.biography, (detail.knownFor + detail.credits).distinctBy { it.id })
        val credits = api.actorCredits(personId)
        return PersonPage(credits.name.ifBlank { name }, credits.photo, "Acting", null, null, null, (credits.knownFor + credits.credits).distinctBy { it.id })
    }
    override suspend fun library(section: String, page: Int): BrowsePage { scoped(); return api.browse(section, page = page) }

    override suspend fun libraryPage(section: String, query: LibraryQuery, page: Int): BrowsePage {
        scoped()
        return api.browse(section, query.sourceId, query.genre, query.sort, page, query.language, query.category, order = query.order, includeAdult = query.includeAdult)
    }
    override suspend fun libraryJumps(section: String, query: LibraryQuery): BrowseJumps {
        scoped()
        return api.browseJumps(section, query.sourceId, query.genre, query.sort, query.language, query.category, order = query.order, includeAdult = query.includeAdult)
    }
    override suspend fun libraryShelves(section: String, query: LibraryQuery): List<Shelf> {
        scoped()
        return api.browseShelves(section, query.sourceId, query.language, SHELF_ROWS, SHELF_ITEMS, query.includeAdult).shelves
    }
    override suspend fun libraryGenres(section: String, query: LibraryQuery): List<CatalogFacet> {
        scoped(); return api.browseGenres(section, query.sourceId, query.language, query.category, includeAdult = query.includeAdult)
    }
    override suspend fun libraryCategories(section: String, query: LibraryQuery): List<CatalogFacet> {
        scoped(); return api.browseCategories(section, query.sourceId, query.language, includeAdult = query.includeAdult)
    }
    override suspend fun libraryLanguages(section: String, sourceId: String?, adult: Boolean): List<LanguageCount> {
        scoped(); return api.browseLanguages(section, sourceId, adult)
    }
    override suspend fun librarySources(): List<Pair<String, String>> {
        scoped(); return api.sources().filter { it.enabled && it.type != SourceType.STREAMING_SERVICE }.map { it.id to it.name }
    }
    override suspend fun profileLanguages(): List<String> = sessions.current().profile?.languages.orEmpty()
    override suspend fun profileId(): String? = sessions.current().profile?.id
    override suspend fun discoverPage(section: String, filters: NativeDiscoveryFilters, page: Int): DiscoveryPage { scoped(); return api.discover(section, filters, page) }

    override suspend fun preference(key: String): JsonElement? {
        scoped()
        val profile = sessions.current().profile?.id ?: return null
        return api.profilePrefs(profile)[key]
    }
    override suspend fun savePreference(key: String, value: JsonElement) {
        scoped()
        val profile = sessions.current().profile?.id ?: return
        api.patchProfilePrefs(profile, buildJsonObject { put(key, value) })
    }

    override suspend fun adultUnlocked(): Boolean { scoped(); return api.me().adultUnlocked }
    override suspend fun unlockAdult(pin: String) { scoped(); api.adultUnlock(pin) }
    override suspend fun lockAdult() { scoped(); api.adultLock() }

    override suspend fun mediaState(id: String): MediaState { scoped(); return api.mediaState(id) }
    override suspend fun setSaved(id: String, saved: Boolean) { scoped(); if (saved) api.addToWatchlist(id) else api.removeFromWatchlist(id); homeCache = null }
    override suspend fun rate(id: String, vote: String?) { scoped(); api.rate(id, vote); homeCache = null }
    override suspend fun removeFromLibrary(id: String) { scoped(); api.removeFromLibrary(id); homeCache = null }
    override suspend fun restoreToLibrary(id: String) { scoped(); api.restoreToLibrary(id); homeCache = null }

    override suspend fun search(q: String, discover: Boolean): SearchResponse { scoped(); return api.search(q, discover, people = discover) }
    override suspend fun popularSearches(): List<Tile> { scoped(); return api.discover("movies", NativeDiscoveryFilters()).tiles.take(18) }
    override suspend fun recentSearches(): List<String> =
        prefs.getString(recentKey(), null)?.split('\n')?.filter { it.isNotBlank() }.orEmpty()
    override suspend fun saveRecentSearches(terms: List<String>) { prefs.edit().putString(recentKey(), terms.take(MAX_RECENT).joinToString("\n")).apply() }

    override suspend fun channelGroups(): List<ChannelGroup> {
        val l = live()
        return api.channelGroups(l.languages, null, l.country).filter { !it.hidden }
    }
    override suspend fun channels(filter: LiveFilter, offset: Int, limit: Int, hasEpg: Boolean?): ChannelList {
        val l = live()
        val languages = filter.languages ?: l.languages
        val country = filter.country ?: l.country
        val epg = hasEpg ?: filter.scheduledOnly.takeIf { it }
        val q = filter.q?.trim()?.take(200)?.takeIf { it.isNotEmpty() }
        val list = api.channels(sourceId = filter.sourceId, group = filter.group, languages = languages, favorites = filter.favorites.takeIf { it }, q = q, hasEpg = epg, limit = limit, offset = offset, country = country)
        // A region that lists nothing (a household outside the United States) is not a choice: everything is.
        if (offset == 0 && list.channels.isEmpty() && country == "US" && filter.country == null && q == null && !filter.favorites) {
            liveScope = l.copy(country = "all")
            return api.channels(sourceId = filter.sourceId, group = filter.group, languages = languages, favorites = filter.favorites.takeIf { it }, q = q, hasEpg = epg, limit = limit, offset = offset, country = "all")
        }
        return list
    }
    override suspend fun epg(ids: List<String>, fromMs: Long, toMs: Long): Map<String, List<Programme>> {
        if (ids.isEmpty()) return emptyMap()
        scoped()
        return api.epg(ids, Instant.ofEpochMilli(fromMs).toString(), Instant.ofEpochMilli(toMs).toString(), live().country)
    }
    override suspend fun canRecord(): Boolean {
        scoped()
        return runCatching { api.recordings().let { it.enabled && it.canSchedule != false } }.getOrDefault(false)
    }
    override suspend fun record(p: Programme): String? { scoped(); return api.record(RecordRequest(p.id, p.channelId, p.start)).state }

    private companion object {
        const val MAX_RECENT = 8
        /** As the web app asks: enough rows to browse, each a short walk ending in See all. */
        const val SHELF_ROWS = 24
        const val SHELF_ITEMS = 12
    }
}

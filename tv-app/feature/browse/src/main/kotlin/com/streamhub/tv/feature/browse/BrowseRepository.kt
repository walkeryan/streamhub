package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.model.ForYouFeed
import com.streamhub.tv.core.data.model.HomeResponse
import com.streamhub.tv.core.data.model.NativeDiscoveryFilters
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.core.data.model.BrowsePage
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
    /** A person of a cast: by the id the cast carries, else found by name. Null when nobody is found. */
    suspend fun person(id: String?, name: String): PersonPage?
    suspend fun library(section: String, page: Int): BrowsePage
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
        lock.withLock { if (scope != key) { scope = key; titles.clear(); homeCache = null } }
    }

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
    override suspend fun person(id: String?, name: String): PersonPage? {
        scoped()
        val personId = id ?: api.findActor(name) ?: return null
        val detail = runCatching { api.person(personId) }.getOrNull()
        if (detail != null) return PersonPage(detail.name, detail.photo, detail.knownForDepartment, detail.birthday, detail.placeOfBirth, detail.biography, (detail.knownFor + detail.credits).distinctBy { it.id })
        val credits = api.actorCredits(personId)
        return PersonPage(credits.name.ifBlank { name }, credits.photo, "Acting", null, null, null, (credits.knownFor + credits.credits).distinctBy { it.id })
    }
    override suspend fun library(section: String, page: Int): BrowsePage { scoped(); return api.browse(section, page = page) }
}

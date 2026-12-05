package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.model.ForYouFeed
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.MediaRequest
import com.streamhub.tv.core.data.model.Notice
import com.streamhub.tv.core.data.model.RequestCreate
import com.streamhub.tv.core.data.model.Room
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TitleFeedback
import com.streamhub.tv.core.data.model.TogetherPicks
import com.streamhub.tv.core.data.repo.RequestList
import com.streamhub.tv.core.data.repo.requestTarget
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.net.URLDecoder
import javax.inject.Inject
import javax.inject.Singleton

/*
 * Home's extras, For You's groups, My List and Requests: what the native screens read and change,
 * through the same hub endpoints and profile prefs keys as the web app.
 */

/** The web app's Home row choices (profile prefs `homeRows.v1`): an order of row ids and the rows hidden. */
data class RowPrefs(val order: List<String> = emptyList(), val hidden: List<String> = emptyList())

/** Implemented over the hub API; faked in tests. Every call has a harmless default so a fake fills in only what it needs. */
interface ListsSource {
    suspend fun homeRowPrefs(): RowPrefs = RowPrefs()
    /** `featuredPaused.v1`: the person paused Home's featured rotation. */
    suspend fun featuredPaused(): Boolean = false
    suspend fun setFeaturedPaused(paused: Boolean) {}
    /** Unread notices for this profile. */
    suspend fun notices(): List<Notice> = emptyList()
    suspend fun readNotice(id: String) {}
    /** Public watch rooms this profile could join now. */
    suspend fun publicRooms(): List<Room> = emptyList()
    suspend fun setContinueHidden(id: String, hidden: Boolean) {}

    // ---- For You: Together ----
    suspend fun createTogether(): TogetherPicks = throw UnsupportedOperationException()
    suspend fun joinTogether(code: String): TogetherPicks = throw UnsupportedOperationException()
    suspend fun together(code: String): TogetherPicks = throw UnsupportedOperationException()
    suspend fun leaveTogether(code: String) {}
    /** The group this profile is in on this TV (the web keeps it for the browser session). */
    suspend fun savedTogether(): String? = null
    suspend fun saveTogether(code: String?) {}

    // ---- My List ----
    suspend fun favorites(): List<Tile> = emptyList()
    suspend fun watchlist(): List<Tile> = emptyList()
    suspend fun history(): List<Tile> = emptyList()
    suspend fun feedback(id: String): TitleFeedback = TitleFeedback(id)
    /** "up", "down" or null. */
    suspend fun rate(id: String, vote: String?) {}
    suspend fun setSaved(id: String, saved: Boolean) {}

    // ---- Requests ----
    suspend fun requests(all: Boolean): RequestList = RequestList(emptyList(), false)
    /** Asks for a title by its hub id (a TMDB film or series); [seasons] null = the whole series. */
    suspend fun request(titleId: String, seasons: List<Int>? = null): MediaRequest = throw UnsupportedOperationException()
    suspend fun refreshRequest(id: String): MediaRequest = throw UnsupportedOperationException()
    suspend fun approve(id: String): MediaRequest = throw UnsupportedOperationException()
    suspend fun decline(id: String, note: String?): MediaRequest = throw UnsupportedOperationException()
}

/** For a [BrowseSource] that is not also a [ListsSource] (older test fakes): nothing to show, nothing to change. */
internal object NoLists : ListsSource

internal fun listsOf(source: BrowseSource): ListsSource = source as? ListsSource ?: NoLists

@Singleton
class ListsRepository @Inject constructor(
    private val api: StreamHubApi,
    private val sessions: SessionStore,
) : ListsSource {
    private val groups = HashMap<String, String>()
    private suspend fun profile(): String? = sessions.current().profile?.id

    private suspend fun prefs(): JsonObject? = profile()?.let { runCatching { api.profilePrefs(it) }.getOrNull() }

    override suspend fun homeRowPrefs(): RowPrefs = rowPrefsOf(prefs()?.get("homeRows.v1"))
    override suspend fun featuredPaused(): Boolean = (prefs()?.get("featuredPaused.v1") as? JsonPrimitive)?.booleanOrNull ?: false
    override suspend fun setFeaturedPaused(paused: Boolean) {
        val id = profile() ?: return
        api.patchProfilePrefs(id, buildJsonObject { put("featuredPaused.v1", paused) })
    }
    override suspend fun notices(): List<Notice> =
        try { api.notices().notices.filter { it.readAt == null } }
        catch (e: CancellationException) { throw e }
        // A server without notices (404) or a profile that may not see them (403) simply has none.
        catch (e: ApiException) { if (e.status == 404 || e.status == 403) emptyList() else throw e }
    override suspend fun readNotice(id: String) = api.markNoticeRead(id)
    override suspend fun publicRooms(): List<Room> =
        try { api.publicRooms().rooms }
        catch (e: CancellationException) { throw e }
        catch (e: ApiException) { if (e.status == 404 || e.status == 403) emptyList() else throw e }
    override suspend fun setContinueHidden(id: String, hidden: Boolean) = api.setContinueWatchingHidden(id, hidden)

    override suspend fun createTogether(): TogetherPicks = api.createTogether()
    override suspend fun joinTogether(code: String): TogetherPicks = api.joinTogether(code.uppercase())
    override suspend fun together(code: String): TogetherPicks = api.together(code)
    override suspend fun leaveTogether(code: String) = api.leaveTogether(code)
    override suspend fun savedTogether(): String? { val p = profile() ?: "anyone"; return synchronized(groups) { groups[p] } }
    override suspend fun saveTogether(code: String?) { val p = profile() ?: "anyone"; synchronized(groups) { if (code == null) groups.remove(p) else groups[p] = code } }

    override suspend fun favorites(): List<Tile> = api.favorites()
    override suspend fun watchlist(): List<Tile> = api.watchlist()
    override suspend fun history(): List<Tile> = api.history()
    override suspend fun feedback(id: String): TitleFeedback = api.titleFeedback(id)
    override suspend fun rate(id: String, vote: String?) { api.rateTitle(id, vote) }
    override suspend fun setSaved(id: String, saved: Boolean) = if (saved) api.addToWatchlist(id) else api.removeFromWatchlist(id)

    override suspend fun requests(all: Boolean): RequestList = api.requests(all).let { RequestList(it.requests, it.canApprove ?: false) }
    override suspend fun request(titleId: String, seasons: List<Int>?): MediaRequest {
        val target = requestTarget(titleId) ?: throw IllegalArgumentException("This title cannot be requested.")
        return api.createRequest(RequestCreate(target.mediaType, target.tmdbId, seasons?.takeIf { target.mediaType == "tv" && it.isNotEmpty() }))
    }
    override suspend fun refreshRequest(id: String): MediaRequest = api.refreshRequest(id)
    override suspend fun approve(id: String): MediaRequest = api.approveRequest(id)
    override suspend fun decline(id: String, note: String?): MediaRequest = api.declineRequest(id, note?.trim()?.takeIf { it.isNotEmpty() })
}

@Module
@InstallIn(SingletonComponent::class)
abstract class ListsModule {
    @Binds abstract fun lists(repo: ListsRepository): ListsSource
}

// ---- Rules (pure, unit-tested) ------------------------------------------------------------------

/** `homeRows.v1` as the web app reads it: both lists of strings, else nothing chosen. */
fun rowPrefsOf(raw: kotlinx.serialization.json.JsonElement?): RowPrefs {
    val o = raw as? JsonObject ?: return RowPrefs()
    fun list(k: String): List<String>? = (o[k] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.contentOrNull ?: return null }
    val order = list("order") ?: return RowPrefs()
    val hidden = list("hidden") ?: return RowPrefs()
    return RowPrefs(order, hidden)
}

/** Home's rows as the person arranged them on the web: hidden rows left out, the chosen order first, the rest after in the hub's order. */
fun applyRowPrefs(rows: List<RowModel>, prefs: RowPrefs): List<RowModel> {
    if (prefs.order.isEmpty() && prefs.hidden.isEmpty()) return rows
    val shown = rows.filter { it.id !in prefs.hidden }
    fun pos(id: String) = prefs.order.indexOf(id).let { if (it < 0) 1000 else it }
    return shown.sortedBy { pos(it.id) }
}

/** "S2 E5 · The Return · 2026-12-09" for a Coming up card. */
fun upcomingLine(season: Int?, episode: Int?, title: String, airDate: String): String =
    listOf(if (season != null && episode != null) "S$season E$episode" else "", title, airDate).filter { it.isNotBlank() }.joinToString(" · ")

/**
 * For You's rows as the web lists them: New episodes, Coming up (one card per series, its next episode),
 * Movies for you, Series for you. Titles this profile voted down are left out.
 */
fun forYouRows(f: ForYouFeed): List<RowModel> {
    fun liked(tiles: List<Tile>) = tiles.filter { f.feedback[it.id] != "down" }
    val coming = f.comingUp.distinctBy { it.show.id }.map { it.show.copy(subtitle = upcomingLine(it.season, it.episode, it.title, it.airDate)) }
    return listOfNotNull(
        liked(f.newEpisodes).takeIf { it.isNotEmpty() }?.let { RowModel("fy-episodes", "New episodes", CardLayout.Poster, it) },
        coming.takeIf { it.isNotEmpty() }?.let { RowModel("fy-coming", "Coming up", CardLayout.Landscape, it) },
        liked(f.movies).takeIf { it.isNotEmpty() }?.let { RowModel("fy-movies", "Movies for you", CardLayout.Poster, it) },
        liked(f.series).takeIf { it.isNotEmpty() }?.let { RowModel("fy-series", "Series for you", CardLayout.Poster, it) },
    )
}

/** The line over For You's rows: the server's reason, else what the picks follow. */
fun forYouNote(f: ForYouFeed): String =
    f.reason.ifBlank { if (f.historyUsed) "Based on your viewing history." else "Watch a title or rate a recommendation to personalize these picks." }

/** A tile plays at once from Home's hero: a channel, or a title a source here can play. */
internal fun playable(t: Tile): Boolean = t.kind == MediaKind.CHANNEL || t.playableInApp

/**
 * The native screen of a web route the hub hands out ("See all", notices): My List, Requests, Live TV,
 * a whole library, Search. Null for a route with no native screen yet (a shelf of a library): it opens in the web app.
 */
fun routeDest(path: String): Dest? {
    val route = path.substringBefore('?').trimEnd('/')
    val query = path.substringAfter('?', "").split('&').filter { it.isNotBlank() }.associate {
        it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
    }
    return when (route) {
        "/favorites" -> Dest.MyList(MyListTab.entries.firstOrNull { it.id == query["tab"] } ?: MyListTab.Favorites)
        "/requests" -> Dest.Requests(all = query["scope"] == "all")
        "/live" -> Dest.Live
        "/search" -> Dest.Search
        "/browse/movies" -> if (query.isEmpty()) Dest.Library("movies", "Movies") else null
        "/browse/shows" -> if (query.isEmpty()) Dest.Library("shows", "TV Shows") else null
        else -> null
    }
}

/** What a room banner calls the room's title: an episode by its show and number, anything else by its name. */
internal fun roomTitle(room: Room): String = if (room.title.kind == "episode" && !room.title.subtitle.isNullOrBlank()) room.title.subtitle!! else room.title.title

/** Rooms Home offers: someone else's, with a free seat; at most two. */
fun joinableRooms(rooms: List<Room>): List<Room> =
    rooms.filter { !it.isHost && !it.isMember && (it.maxMembers <= 0 || it.members.size < it.maxMembers) }.take(2)

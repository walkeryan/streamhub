package com.streamhub.tv.feature.browse

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.streamhub.tv.core.data.model.BrowsePage
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.ChannelGroup
import com.streamhub.tv.core.data.model.ChannelList
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode
import com.streamhub.tv.core.data.model.Programme
import com.streamhub.tv.core.data.model.SearchMatch
import com.streamhub.tv.core.data.model.SearchResponse
import java.time.Instant
import com.streamhub.tv.core.data.model.CastMember
import com.streamhub.tv.core.data.model.CrewMember
import com.streamhub.tv.core.data.model.ForYouFeed
import com.streamhub.tv.core.data.model.HomeResponse
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.MediaQuality
import com.streamhub.tv.core.data.model.PersonCredit
import com.streamhub.tv.core.data.model.Row
import com.streamhub.tv.core.data.model.RowLayout
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TileRequestProgress
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.core.data.model.TitleRating
import com.streamhub.tv.core.data.model.TitleRecap
import com.streamhub.tv.core.data.model.MediaRequest
import com.streamhub.tv.core.data.model.MediaState
import com.streamhub.tv.core.data.model.Notice
import com.streamhub.tv.core.data.model.Room
import com.streamhub.tv.core.data.model.TogetherPicks
import com.streamhub.tv.core.data.model.BrowseJump
import com.streamhub.tv.core.data.model.BrowseJumps
import com.streamhub.tv.core.data.model.CatalogFacet
import com.streamhub.tv.core.data.model.DiscoveryPage
import com.streamhub.tv.core.data.model.LanguageCount
import com.streamhub.tv.core.data.model.NativeDiscoveryFilters
import com.streamhub.tv.core.data.model.Shelf
import com.streamhub.tv.core.data.model.SourceBadge
import com.streamhub.tv.core.data.model.SourceType
import kotlinx.serialization.json.JsonElement

/** Fictional catalogue for the browsing tests and screenshots: no real titles, people or brands. */
object Fixtures {
    fun movie(n: Int, title: String, progress: Double? = null) = Tile(
        id = "lib:movie:$n", kind = MediaKind.MOVIE, title = title, year = 2020 + n % 6,
        poster = "art://poster/$n", backdrop = "art://backdrop/$n", logo = null, progressPct = progress,
    )

    val continueRow = listOf(movie(1, "The Lantern Keeper", 42.0), movie(2, "Northbound", 70.0), movie(3, "Paper Comets", 12.0), movie(4, "Salt and Ember", 88.0), movie(5, "Glasshouse", 30.0), movie(6, "Quiet Harbour", 55.0), movie(7, "Low Tide", 20.0))
    val recentRow = (10..17).map { movie(it, listOf("Ironwood", "Morning Static", "The Long Field", "Cinder Lake", "Halfway Home", "Blue Hour", "Wild Orchard", "Copper Sky")[it - 10]) }
    val showsRow = (20..27).map { movie(it, "Series $it").copy(kind = MediaKind.SHOW) }

    val home = HomeResponse(
        hero = continueRow.take(3),
        rows = listOf(
            Row("continue_watching", "Continue Watching", RowLayout.POSTER, continueRow),
            Row("recent-movies", "Recently Added in Movies", RowLayout.POSTER, recentRow, browsePath = "/browse/movies?category=Recently%20Added"),
            Row("recent-shows", "Recently Added in TV Shows", RowLayout.POSTER, showsRow),
        ),
    )

    fun detail(id: String): TitleDetail {
        val tile = (continueRow + recentRow + showsRow).firstOrNull { it.id == id } ?: movie(99, "Unknown")
        return TitleDetail(
            id = tile.id, kind = tile.kind, title = tile.title, year = tile.year, poster = tile.poster, backdrop = tile.backdrop,
            progressPct = tile.progressPct, overview = "A lighthouse keeper on a remote island finds a lantern that shows the way to people lost at sea, and must decide whom to guide home before the winter storms arrive.",
            genres = listOf("Drama", "Adventure"), runtimeMin = 106, contentRating = "PG-13",
            cast = listOf(CastMember("Ada Moreno", "Keeper"), CastMember("Ravi Lund", "Captain"), CastMember("June Okafor", "Signalwoman"), CastMember("Theo Brandt", "Harbourmaster"), CastMember("Mira Sato", "Cartographer")),
            crew = listOf(CrewMember("Lena Hartley", "Director")),
            ratings = listOf(TitleRating("imdb", 7.4, 10.0), TitleRating("rt_critics", 91.0, 100.0), TitleRating("rt_audience", 84.0, 100.0)),
            mediaQuality = MediaQuality("4k", "dolby_vision", 6, true),
            resumePositionMs = if (tile.progressPct != null) 1_800_000 else 0,
        ).let { d ->
            // Catalogue titles no source has: one that can be asked for, one already asked for.
            when (id) {
                MISSING -> d.copy(id = id, title = "Far Meridian", requestable = true, mediaQuality = null)
                REQUESTED -> d.copy(id = id, title = "Far Meridian", requestable = true, requestState = "sent", requestProgress = TileRequestProgress("downloading", 42), mediaQuality = null)
                else -> d
            }
        }
    }
    const val MISSING = "tmdb:movie:900"
    const val REQUESTED = "tmdb:movie:901"

    val groups = listOf("News", "Sport", "Movies", "Kids", "Music").mapIndexed { i, n -> ChannelGroup("g$i", "src", n, 6, false) }
    private val channelNames = listOf("Harbour One", "Northline News", "Field Sport", "Cinema Nine", "Little Lantern", "Tempo Music", "Atlas Docs", "Riverside", "Summit Sport 2", "Kitchen Table", "Night Owl", "Coastline")
    private val shows = listOf("Morning Report", "The Long Match", "Harbour Lights", "Wild Coasts", "Evening Edition", "Studio Kitchen", "The Quiz Hour", "Night Drive", "Midweek Cinema", "Weather Watch", "Paper Planes", "Open Road")

    fun channel(n: Int, now: Long = System.currentTimeMillis()) = Channel(
        id = "ch:$n", sourceId = "src", number = 100 + n, name = channelNames[(n - 1) % channelNames.size] + if (n > channelNames.size) " ${n / channelNames.size + 1}" else "",
        logo = null, group = groups[(n - 1) % groups.size].name,
        now = programmes(n, now).firstOrNull { epochOf(it.start) <= now && epochOf(it.stop) > now },
    )

    /** A game feed's guide: one programme for the whole window it is open, begun hours before [now]. */
    fun gameFeed(n: Int, now: Long) = Programme(
        id = "feed:$n", channelId = "ch:$n", start = Instant.ofEpochMilli(now - 4 * 3_600_000L).toString(), stop = Instant.ofEpochMilli(now + 8 * 3_600_000L).toString(),
        title = "Game feed $n: Harbour at Summit", category = "Sport", description = "One programme for as long as the feed is open.",
    )

    /** A channel's day: programmes of 30, 60 or 90 minutes from an hour before [now]; every 7th channel has no guide. */
    fun programmes(n: Int, now: Long): List<Programme> {
        if (n % 7 == 0) return emptyList()
        val out = ArrayList<Programme>()
        var t = now - Math.floorMod(now, SLOT_MS) - 3_600_000L + (n % 3) * 15 * 60_000L - 30 * 60_000L
        var i = 0
        while (t < now + 14 * 3_600_000L) {
            val len = listOf(30, 60, 90, 30, 60)[(n + i) % 5] * 60_000L
            out += Programme(
                id = "p:$n:$i", channelId = "ch:$n", start = Instant.ofEpochMilli(t).toString(), stop = Instant.ofEpochMilli(t + len).toString(),
                title = shows[(n + i) % shows.size], category = listOf("News", "Sport", "Drama", "Documentary")[(n + i) % 4],
                description = "A fictional programme for the guide's tests: its people, its place and what happens in it, in two lines or so.",
                icon = "art://backdrop/${(n + i) % 40}",
            )
            t += len; i++
        }
        return out
    }
}

/** The guide preview's player and resolve, faked: what was asked for and what plays. */
class FakePreview : LivePreviewBackend {
    val resolves = mutableListOf<Pair<String, String?>>()
    var playing: String? = null
    var plays = 0
    var stops = 0
    var disposed = false
    var refuse: Exception? = null
    var handoff = false
    var onError: (() -> Unit)? = null
    override suspend fun resolve(channelId: String, replaces: String?): PlaybackDescriptor {
        resolves += channelId to replaces
        refuse?.let { throw it }
        return PlaybackDescriptor(channelId, if (handoff) PlaybackMode.HANDOFF else PlaybackMode.HLS, url = if (handoff) null else "https://hub.example/live/$channelId.m3u8", live = true)
    }
    override fun play(d: PlaybackDescriptor, onError: () -> Unit) { playing = d.id; plays++; this.onError = onError }
    override fun stop() { playing = null; stops++; onError = null }
    override fun dispose() { stop(); disposed = true }
    @Composable override fun Surface(modifier: Modifier) {}
}

class FakeSource : BrowseSource, ListsSource {
    val titleCalls = mutableListOf<String>()
    /** What Home reads: a test swaps it to stand for another person. */
    var homeResponse = Fixtures.home
    var homeCalls = 0
    override suspend fun home(): HomeResponse { homeCalls++; return homeResponse }
    var feed = ForYouFeed(movies = Fixtures.recentRow)
    override suspend fun forYou() = feed
    override suspend fun popular() = listOf("Popular movies" to Fixtures.recentRow)
    /** What a title page reads: a test swaps it to stand for another person, or for odd data from the server. */
    var detailOf: (String) -> TitleDetail = Fixtures::detail
    var similarOf: (String) -> List<Tile> = { Fixtures.recentRow.take(6) }
    override suspend fun title(id: String): TitleDetail { titleCalls += id; return detailOf(id) }
    override suspend fun similar(id: String) = similarOf(id)
    /** Full plots by title id (none by default, so the other pages keep their layout). */
    override suspend fun person(id: String?, name: String) = PersonPage(
        name, null, "Acting", "1984-03-02", "Porto", "$name is an actor known for quiet, physical performances in independent drama.",
        Fixtures.recentRow.map { PersonCredit(it.id, it.title, "movie", it.year, it.poster, roles = listOf("Lead")) },
    )
    override suspend fun library(section: String, page: Int) = BrowsePage((Fixtures.recentRow + Fixtures.continueRow).map { it.copy(id = it.id + ":p$page") }, page, 60, hasMore = page < 2)

    // Search.
    val recent = mutableListOf("harbour", "cinder lake")
    val searches = mutableListOf<Pair<String, Boolean>>()
    private val catalogue = Fixtures.continueRow + Fixtures.recentRow + Fixtures.showsRow
    override suspend fun search(q: String, discover: Boolean): SearchResponse {
        searches += q to discover
        val now = System.currentTimeMillis()
        val titles = catalogue.filter { it.title.contains(q, ignoreCase = true) }
        val channels = (1..12).map { Fixtures.channel(it, now) }.filter { it.name.contains(q, ignoreCase = true) }
        return SearchResponse(results = titles, channels = channels, actors = if (discover) listOf(SearchMatch("person:1", "Ada Moreno"), SearchMatch("person:2", "Ravi Lund")).filter { q.length < 4 || it.name.contains(q, true) || titles.isNotEmpty() } else emptyList())
    }
    override suspend fun popularSearches() = Fixtures.recentRow
    override suspend fun recentSearches(): List<String> = recent.toList()
    override suspend fun saveRecentSearches(terms: List<String>) { recent.clear(); recent += terms }

    // Live TV.
    var channelCount = 30
    /** Channels (by number) whose guide is one programme that began hours ago, as a sports feed's is. */
    var gameFeeds = emptySet<Int>()
    override suspend fun channelGroups() = Fixtures.groups
    override suspend fun channels(filter: LiveFilter, offset: Int, limit: Int, hasEpg: Boolean?): ChannelList {
        val now = System.currentTimeMillis()
        val all = (1..channelCount).map { n -> Fixtures.channel(n, now).let { if (n in gameFeeds) it.copy(now = Fixtures.gameFeed(n, now)) else it } }
            .filter { filter.group == null || it.group == filter.group }
            .filter { !filter.favorites || it.number % 4 == 1 }
            .filter { hasEpg != true || it.now != null }
        return ChannelList(channels = all.drop(offset).take(limit), total = all.size, offset = offset, limit = limit)
    }
    override suspend fun epg(ids: List<String>, fromMs: Long, toMs: Long): Map<String, List<Programme>> {
        val now = System.currentTimeMillis()
        return ids.associateWith { id -> id.removePrefix("ch:").toInt().let { n -> if (n in gameFeeds) listOf(Fixtures.gameFeed(n, now)) else Fixtures.programmes(n, now) } }
    }
    var recordable = true
    val recorded = mutableListOf<String>()
    override suspend fun canRecord() = recordable
    override suspend fun record(p: Programme): String? { recorded += p.id; return "scheduled" }

    val lists = FakeLists()

    // Home's extras, For You's groups, My List, Requests.
    override suspend fun notices() = lists.notices.filter { it.readAt == null }
    override suspend fun readNotice(id: String) { lists.read += id; lists.notices.removeAll { it.id == id } }
    override suspend fun publicRooms() = lists.rooms
    override suspend fun setContinueHidden(id: String, hidden: Boolean) {
        lists.hidden += id to hidden
        val cw = Fixtures.continueRow.filter { t -> lists.hidden.lastOrNull { it.first == t.id }?.second != true }
        homeResponse = homeResponse.copy(rows = homeResponse.rows.map { if (it.id == "continue_watching") it.copy(tiles = cw) else it })
    }
    override suspend fun createTogether(): TogetherPicks { lists.calls += "create"; return (lists.group ?: TogetherPicks("K7Q2PZ", 1)).also { lists.group = it } }
    override suspend fun joinTogether(code: String): TogetherPicks {
        lists.joined += code
        if (code != "AB12CD") throw com.streamhub.tv.core.data.api.ApiException(404, null, "not found")
        return TogetherPicks(code, 2, tiles = Fixtures.recentRow.take(4)).also { lists.group = it }
    }
    override suspend fun together(code: String) = lists.group ?: throw com.streamhub.tv.core.data.api.ApiException(404, null, "gone")
    override suspend fun leaveTogether(code: String) { lists.left++; lists.group = null }
    override suspend fun savedTogether() = lists.saved
    override suspend fun saveTogether(code: String?) { lists.saved = code }
    override suspend fun favorites() = lists.favorites
    override suspend fun watchlist() = lists.watchlist
    override suspend fun history() = lists.history
    override suspend fun requests(all: Boolean) = com.streamhub.tv.core.data.repo.RequestList(if (all) lists.everyone else lists.mine, lists.canApprove)
    override suspend fun request(titleId: String, seasons: List<Int>?): MediaRequest { lists.calls += "request:$titleId"; return MediaRequest("new", titleId = titleId, title = titleId, state = "pending_approval") }
    override suspend fun refreshRequest(id: String): MediaRequest { lists.calls += "refresh:$id"; return (lists.mine + lists.everyone).first { it.id == id } }
    override suspend fun approve(id: String): MediaRequest { lists.calls += "approve:$id"; return (lists.everyone.first { it.id == id }).copy(state = "sent") }
    override suspend fun decline(id: String, note: String?): MediaRequest { lists.calls += "decline:$id:${note.orEmpty()}"; return lists.everyone.first { it.id == id }.copy(state = "declined") }

    // Libraries.
    private val libraryTitles = listOf("Arrowhead", "Blue Hour", "Cinder Lake", "Copper Sky", "Driftwood", "Echo Valley", "Fernhill", "Glasshouse", "Halfway Home", "Ironwood",
        "Juniper", "Kestrel", "Lantern Keeper", "Low Tide", "Morning Static", "Northbound", "Orchard Road", "Paper Comets", "Quiet Harbour", "Riverside", "Salt and Ember",
        "Tidewater", "Umber", "Vantage", "Wild Orchard", "Yellowfield", "Zephyr")
    var libraryTotal = 150
    val pageCalls = mutableListOf<Triple<String, LibraryQuery, Int>>()
    val jumpCalls = mutableListOf<LibraryQuery>()
    val shelfCalls = mutableListOf<LibraryQuery>()
    fun libraryTile(i: Int) = Tile(
        "lib:movie:${100 + i}", MediaKind.MOVIE, "${libraryTitles[i % libraryTitles.size]}${if (i >= libraryTitles.size) " ${i / libraryTitles.size + 1}" else ""}",
        year = 1990 + i % 35, poster = "art://poster/${i % 40}", backdrop = "art://backdrop/${i % 40}",
        sources = listOf(SourceBadge("plex-1", SourceType.PLEX, "Plex", playableInApp = true)),
    )
    override suspend fun libraryPage(section: String, query: LibraryQuery, page: Int): BrowsePage {
        pageCalls += Triple(section, query, page)
        val from = (page - 1) * 60
        return BrowsePage((from until minOf(libraryTotal, from + 60)).map(::libraryTile), page, libraryTotal, hasMore = from + 60 < libraryTotal, pageSize = 60)
    }
    override suspend fun libraryJumps(section: String, query: LibraryQuery): BrowseJumps {
        jumpCalls += query
        val letters = listOf("#") + ('A'..'Z').map { it.toString() }
        return BrowseJumps(query.sort, 60, letters.mapIndexed { i, l -> BrowseJump(l, i * libraryTotal / letters.size) })
    }
    override suspend fun libraryShelves(section: String, query: LibraryQuery): List<Shelf> {
        shelfCalls += query
        return listOf(Shelf("New Releases", 48, (0..11).map(::libraryTile), "/browse/movies?category=New%20Releases"), Shelf("Drama", 31, (12..23).map(::libraryTile), "/browse/movies?category=Drama"))
    }
    override suspend fun libraryGenres(section: String, query: LibraryQuery) = listOf(CatalogFacet("drama", 64), CatalogFacet("comedy", 41), CatalogFacet("thriller", 22), CatalogFacet("documentary", 12), CatalogFacet("animation", 9), CatalogFacet("western", 3))
    override suspend fun libraryCategories(section: String, query: LibraryQuery) = listOf(CatalogFacet("New Releases", 48), CatalogFacet("Award Winners", 17), CatalogFacet("4K", 25))
    var catalogLanguages = listOf(LanguageCount("eng", "English", 120), LanguageCount("fra", "French", 20), LanguageCount("spa", "Spanish", 10))
    override suspend fun libraryLanguages(section: String, sourceId: String?, adult: Boolean) = catalogLanguages
    override suspend fun librarySources() = listOf("plex-1" to "Living Room Plex", "jf-1" to "Basement Jellyfin")
    var languages = listOf<String>()
    override suspend fun profileLanguages() = languages
    var profile: String? = "p1"
    override suspend fun profileId() = profile
    /** Profile prefs, by profile and key, as the hub keeps them. */
    val prefs = mutableMapOf<String, MutableMap<String, JsonElement>>()
    val prefWrites = mutableListOf<Pair<String, JsonElement>>()
    override suspend fun preference(key: String): JsonElement? = prefs[profile]?.get(key)
    override suspend fun savePreference(key: String, value: JsonElement) { prefWrites += key to value; prefs.getOrPut(profile ?: "") { mutableMapOf() }[key] = value }
    val discoverCalls = mutableListOf<Pair<NativeDiscoveryFilters, Int>>()
    override suspend fun discoverPage(section: String, filters: NativeDiscoveryFilters, page: Int): DiscoveryPage {
        discoverCalls += filters to page
        return DiscoveryPage((0 until 20).map { libraryTile(page * 20 + it).copy(id = "tmdb:movie:${page * 20 + it}") }, page, 20, 400, hasMore = page < 20)
    }

    // A card's menu.
    val media = mutableMapOf<String, MediaState>()
    val cardCalls = mutableListOf<String>()
    override suspend fun mediaState(id: String) = media[id] ?: MediaState(id)
    override suspend fun setSaved(id: String, saved: Boolean) { cardCalls += "saved:$id:$saved"; media[id] = mediaState(id).copy(saved = saved) }
    override suspend fun rate(id: String, vote: String?) { cardCalls += "rate:$id:$vote"; media[id] = mediaState(id).copy(vote = vote) }
    override suspend fun removeFromLibrary(id: String) { cardCalls += "remove:$id" }
    override suspend fun restoreToLibrary(id: String) { cardCalls += "restore:$id" }
}


/** Home's extras, For You's groups, My List and Requests, in memory: what was asked for is kept for the tests. */
class FakeLists {
    var notices = mutableListOf<Notice>()
    val read = mutableListOf<String>()
    var rooms = listOf<Room>()
    val hidden = mutableListOf<Pair<String, Boolean>>()
    var group: TogetherPicks? = null
    var saved: String? = null
    val joined = mutableListOf<String>()
    var left = 0
    var favorites = Fixtures.recentRow.take(5)
    var watchlist = Fixtures.showsRow.take(3)
    var history = Fixtures.continueRow
    var mine = listOf<MediaRequest>()
    var everyone = listOf<MediaRequest>()
    var canApprove = false
    val calls = mutableListOf<String>()
}

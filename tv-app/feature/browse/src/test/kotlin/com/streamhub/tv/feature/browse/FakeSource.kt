package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.model.BrowsePage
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
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.core.data.model.TitleRating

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
            Row("continue", "Continue Watching", RowLayout.POSTER, continueRow),
            Row("recent-movies", "Recently Added in Movies", RowLayout.POSTER, recentRow),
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
        )
    }
}

class FakeSource : BrowseSource {
    val titleCalls = mutableListOf<String>()
    override suspend fun home() = Fixtures.home
    override suspend fun forYou() = ForYouFeed(movies = Fixtures.recentRow)
    override suspend fun popular() = listOf("Popular movies" to Fixtures.recentRow)
    override suspend fun title(id: String): TitleDetail { titleCalls += id; return Fixtures.detail(id) }
    override suspend fun similar(id: String) = Fixtures.recentRow.take(6)
    override suspend fun person(id: String?, name: String) = PersonPage(
        name, null, "Acting", "1984-03-02", "Porto", "$name is an actor known for quiet, physical performances in independent drama.",
        Fixtures.recentRow.map { PersonCredit(it.id, it.title, "movie", it.year, it.poster, roles = listOf("Lead")) },
    )
    override suspend fun library(section: String, page: Int) = BrowsePage((Fixtures.recentRow + Fixtures.continueRow).map { it.copy(id = it.id + ":p$page") }, page, 60, hasMore = page < 2)
}

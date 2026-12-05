package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.SourceBadge
import com.streamhub.tv.core.data.model.SourceType
import com.streamhub.tv.core.data.model.Tile

/** Fictional titles for the post-play screen's tests and screenshots. */
object PostPlayFixtures {
    private val names = listOf(
        "The Lighthouse Keeper" to 2022, "Paper Harbour" to 2019, "North of Quiet" to 2023, "Saltwater Hymns" to 2021,
        "A Winter in Lisbon" to 2020, "The Orchard Line" to 2024, "Glass Meridian" to 2018, "Low Tide Choir" to 2022,
    )

    fun tile(i: Int) = Tile(
        id = "lib:demo:film:$i", kind = MediaKind.MOVIE, title = names[i - 1].first, year = names[i - 1].second,
        subtitle = if (i % 2 == 0) "Drama" else "Mystery", rating = 6.4 + i * 0.2, backdrop = "art://c$i.jpg",
        sources = listOf(SourceBadge("plex", SourceType.PLEX, "Plex", playableInApp = true)),
    )

    val tiles = (1..8).map(::tile)

    fun model(
        upNext: Boolean = true, secondsLeft: Int? = null, ended: Boolean = false, more: Int = 7, loading: Boolean = false,
        countdownPlays: Boolean = upNext,
    ) = PostPlayModel(
        title = "The Long Way Round",
        subtitle = "2024 · 1 h 52 min",
        poster = null,
        upNext = if (upNext) tiles.first() else null,
        more = if (upNext) tiles.drop(1).take(more) else tiles.take(more),
        secondsLeft = secondsLeft,
        progress = secondsLeft?.let { 1f - it / 10f } ?: 0f,
        countdownPlays = countdownPlays,
        loading = loading,
        ended = ended,
    )
}

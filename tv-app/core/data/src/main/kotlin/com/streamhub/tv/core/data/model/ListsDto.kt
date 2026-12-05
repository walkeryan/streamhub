package com.streamhub.tv.core.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/* For You extras, the public rooms of Home and the card actions' state (contracts/openapi.yaml). */

/** GET /for-you `coming_up`: an episode of a followed series that airs soon. */
@Serializable
data class UpcomingEpisode(
    val show: Tile,
    val season: Int? = null,
    val episode: Int? = null,
    val title: String = "",
    @SerialName("air_date") val airDate: String = "",
)

/** POST /for-you/together, POST /for-you/together/{code}/join, GET /for-you/together/{code}: a group's shared picks. */
@Serializable
data class TogetherPicks(
    val code: String,
    @SerialName("member_count") val memberCount: Int = 1,
    @SerialName("expires_at") val expiresAt: String = "",
    val tiles: List<Tile> = emptyList(),
)

/** POST /for-you/together: optional filters; sent empty, as the web app does. */
@Serializable
data class TogetherFilters(
    @SerialName("max_minutes") val maxMinutes: Int? = null,
    val language: String? = null,
)

/** GET /for-you/feedback: this profile's thumb for a title and whether it is on My List (the watchlist). */
@Serializable
data class TitleFeedback(val id: String = "", val vote: String? = null, val saved: Boolean = false)

/** PUT /for-you/feedback: a thumb ("up", "down") or null to take it back. */
@Serializable
data class RecommendationRating(val id: String, val vote: String?)

/** GET /rooms: the public rooms this profile could join now. */
@Serializable
data class RoomList(val rooms: List<Room> = emptyList())

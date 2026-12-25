package com.streamhub.tv.core.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable data class CatalogFacet(val name: String, val count: Int = 0)
/** [category] is the provider's own grouping (a shelf on Movies/Shows); it combines with [genre]. */
@Serializable data class NativeBrowseFilters(val source: String? = null, val genre: String? = null, val language: String? = null, val sort: String = "added", val category: String? = null)

/**
 * Query for GET /browse/{section}. Absent values are left out so the server applies its own defaults
 * (profile languages, "added" order); a blank search is not a search.
 */
fun browseParameters(
    sourceId: String? = null, genre: String? = null, sort: String? = null, page: Int? = 1,
    language: String? = null, category: String? = null, q: String? = null,
    /** asc | desc; null is the sort's natural direction (the server's default). */
    order: String? = null,
    /** Adult titles too: honoured only for a session that holds watch.adult and is unlocked. */
    includeAdult: Boolean = false,
): Map<String, String> = buildMap {
    sourceId?.let { put("source_id", it) }
    genre?.let { put("genre", it) }
    sort?.let { put("sort", it) }
    order?.takeIf { it == "asc" || it == "desc" }?.let { put("order", it) }
    // Null: the same listing without paging (GET /browse/{section}/jumps).
    page?.let { put("page", it.coerceAtLeast(1).toString()) }
    category?.let { put("category", it) }
    language?.let { put("language", it) }
    q?.trim()?.take(200)?.takeIf { it.isNotEmpty() }?.let { put("q", it) }
    if (includeAdult) put("include_adult", "true")
}

/** Query for the facet lists (/browse/{section}/categories and /genres): the scope their counts are taken in. */
fun browseFacetParameters(sourceId: String? = null, language: String? = null, category: String? = null, q: String? = null, includeAdult: Boolean = false): Map<String, String> = buildMap {
    sourceId?.let { put("source_id", it) }
    language?.let { put("language", it) }
    category?.let { put("category", it) }
    q?.trim()?.take(200)?.takeIf { it.isNotEmpty() }?.let { put("q", it) }
    if (includeAdult) put("include_adult", "true")
}

/** GET /browse/{section}/jumps: where each letter, year, rating or month starts in the listing. */
@Serializable data class BrowseJump(val label: String, val offset: Int)
@Serializable data class BrowseJumps(val sort: String = "added", @SerialName("page_size") val pageSize: Int = BrowsePage.DEFAULT_PAGE_SIZE, val jumps: List<BrowseJump> = emptyList())

/** GET /browse/{section}/shelves: a library's shelves (provider categories), each with its first titles. */
@Serializable data class Shelf(val name: String, val count: Int = 0, val items: List<Tile> = emptyList(), @SerialName("browse_path") val browsePath: String? = null)
@Serializable data class ShelfList(val shelves: List<Shelf> = emptyList())

/** GET /for-you/feedback: this profile's thumbs (up | down | null) and My List state of a title. */
@Serializable data class MediaState(val id: String = "", val vote: String? = null, val saved: Boolean = false)
/** PUT /for-you/feedback: [vote] null (left out) clears the thumbs. */
@Serializable data class MediaRating(val id: String, val vote: String? = null)
/** The body of PUT /for-you/feedback with `vote` always present (JSON null clears it); the client leaves nulls out otherwise. */
fun mediaRatingBody(id: String, vote: String?): kotlinx.serialization.json.JsonObject = kotlinx.serialization.json.buildJsonObject {
    put("id", kotlinx.serialization.json.JsonPrimitive(id))
    put("vote", vote?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: kotlinx.serialization.json.JsonNull)
}
@Serializable data class AdultUnlock(val pin: String)
/** [status] "live" asks for live games alone and "replay" for the replays; [replays] false leaves every replay out of the answer and its counts. */
@Serializable data class NativeSportsFilters(val language: String? = null, val sport: String? = null, val date: String? = null, val status: String = "all", val query: String = "", val replays: Boolean = true)
@Serializable data class SportsListing(
    val id: String, val sport: String, val title: String,
    @SerialName("channel_id") val channelId: String,
    @SerialName("channel_name") val channelName: String,
    @SerialName("source_name") val sourceName: String,
    val start: String, val stop: String,
)
@Serializable data class SportsCoverage(
    @SerialName("eligible_channels") val eligibleChannels: Int = 0,
    @SerialName("channels_with_current_schedule") val scheduledChannels: Int = 0,
)
@Serializable data class SportsPage(
    val items: List<SportsListing> = emptyList(), val total: Int = 0,
    val sports: List<CatalogFacet> = emptyList(), val coverage: SportsCoverage = SportsCoverage(),
)

@Serializable data class LiveFilters(val languages: Set<String>? = null, val group: String? = null, val country: String = "US", val favorites: Boolean = false)

@Serializable data class SportsFeed(
    @SerialName("programme_id") val programmeId: String,
    @SerialName("channel_id") val channelId: String,
    @SerialName("channel_name") val channelName: String,
    @SerialName("source_id") val sourceId: String,
    @SerialName("source_name") val sourceName: String,
    val language: String? = null,
    @SerialName("language_verified") val languageVerified: Boolean = false,
    @SerialName("channel_number") val channelNumber: Int? = null,
    /** 4K | UHD | FHD | HD | SD, as the provider's channel name advertises; null when it names none. */
    val quality: String? = null,
    /** The guide's start of this feed's block when the kickoff falls inside it: what a recording of it is asked for with. */
    @SerialName("programme_start") val programmeStart: String? = null,
)

/** A side of a [SportsMatchup], as the public scoreboard knows it. */
@Serializable data class MatchupTeam(
    val name: String,
    @SerialName("short_name") val shortName: String = name,
    /** #rrggbb */
    val color: String? = null,
    @SerialName("alt_color") val altColor: String? = null,
    val rank: Int? = null,
    val record: String? = null,
    @SerialName("conference_record") val conferenceRecord: String? = null,
)
@Serializable data class MatchupScore(val away: Int, val home: Int)
@Serializable data class WinProbability(val away: Double, val home: Double, val live: Boolean = false)

/** A dated football game with both sides known: teams, clock, score, odds and generated art. Null fields are unknown. */
@Serializable data class SportsMatchup(
    val away: MatchupTeam,
    val home: MatchupTeam,
    @SerialName("status_detail") val statusDetail: String? = null,
    val score: MatchupScore? = null,
    @SerialName("win_probability") val winProbability: WinProbability? = null,
    @SerialName("art_url") val artUrl: String? = null,
)

/** SportsEvent.kind and .status values, as text: one this build does not know still decodes. */
object SportsKinds {
    const val EVENT = "event"
    /** A game channel: an event slot whose name carries no date. It claims no time; its status is unscheduled. */
    const val CHANNEL = "channel"
    const val UNSCHEDULED = "unscheduled"
}

@Serializable data class SportsEvent(
    val id: String, val title: String, val sport: String,
    val start: String, val stop: String, val status: String,
    val replay: Boolean = false,
    @SerialName("live_evidence") val liveEvidence: Boolean = false,
    @SerialName("grouping_evidence") val groupingEvidence: String? = null,
    val feeds: List<SportsFeed> = emptyList(),
    val kind: String = SportsKinds.EVENT,
    /** Network or league label of an event slot; null for a guide programme. */
    val league: String? = null,
    /** With [away]: the two sides when the title spells out a matchup. Null otherwise: nothing is guessed. */
    val home: String? = null,
    val away: String? = null,
    val matchup: SportsMatchup? = null,
)

/** GET /sports/channels: an always-on sports network. [now] is null without real guide data. */
@Serializable data class SportsChannel(
    @SerialName("channel_id") val channelId: String,
    @SerialName("channel_name") val channelName: String,
    @SerialName("channel_number") val channelNumber: Int = 0,
    val logo: String? = null,
    val group: String = "",
    val quality: String? = null,
    val language: String? = null,
    @SerialName("source_id") val sourceId: String = "",
    val now: Programme? = null,
)
@Serializable data class SportsChannelsPage(
    val channels: List<SportsChannel> = emptyList(), val total: Int = 0,
    val limit: Int = 40, val offset: Int = 0, val truncated: Boolean = false,
)

/**
 * Query for GET /sports/events as the Sports screen asks it: everything that is not over
 * (`status=active`: live, upcoming and game channels) for [days] calendar days from [date] in the
 * viewer's own [timezone]. The screen is of live sport: its lists and counts ask with `replays=false`,
 * and its Replays row asks for those alone (`status=replay`).
 */
fun sportsEventParameters(filters: NativeSportsFilters, date: String, days: Int, timezone: String, offset: Int, limit: Int = 100): Map<String, String> = buildMap {
    filters.language?.let { put("language", it) }
    filters.sport?.let { put("sport", it) }
    filters.query.trim().take(200).takeIf { it.isNotEmpty() }?.let { put("q", it) }
    put("date", date)
    put("timezone", timezone)
    put("days", days.coerceIn(1, 7).toString())
    // Live now asks for live games alone ([NativeSportsFilters.status] "live"): a busy afternoon has more live listings than a page.
    put("status", if (filters.status == "live" || filters.status == "replay") filters.status else "active")
    if (!filters.replays) put("replays", "false")
    put("offset", offset.coerceAtLeast(0).toString()); put("limit", limit.coerceIn(1, 100).toString())
}
@Serializable data class SportsEventCoverage(
    @SerialName("eligible_channels") val eligibleChannels: Int = 0,
    @SerialName("channels_with_sports_schedule") val scheduledChannels: Int = 0,
)
@Serializable data class SportsEventsPage(
    @SerialName("as_of") val asOf: String? = null,
    val date: String? = null, val timezone: String = "America/New_York",
    val events: List<SportsEvent> = emptyList(), val total: Int = 0,
    val sports: List<CatalogFacet> = emptyList(),
    val coverage: SportsEventCoverage = SportsEventCoverage(), val truncated: Boolean = false,
)

@Serializable data class SportsRecording(
    @SerialName("title_id") val titleId: String,
    val title: String,
    @SerialName("source_id") val sourceId: String,
    @SerialName("source_name") val sourceName: String,
    val sport: String,
    @SerialName("originally_available_at") val originallyAvailableAt: String? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    @SerialName("audio_languages") val audioLanguages: List<String> = emptyList(),
    @SerialName("audio_verified") val audioVerified: Boolean = false,
    @SerialName("language_hint") val languageHint: String? = null,
    val kind: String = "library_video", val live: Boolean = false,
)
@Serializable data class SportsRecordingsPage(
    val items: List<SportsRecording> = emptyList(), val total: Int = 0,
    val limit: Int = 40, val offset: Int = 0, val truncated: Boolean = false,
)
/** Guide date/status are deliberately absent: library videos are not event feeds. */
fun sportsRecordingParameters(filters: NativeSportsFilters, offset: Int, limit: Int = 40): Map<String,String> = buildMap {
    filters.language?.let { put("language",it) }
    filters.sport?.let { put("sport",it) }
    filters.query.trim().take(200).takeIf { it.isNotEmpty() }?.let { put("q",it) }
    put("offset",offset.coerceAtLeast(0).toString()); put("limit",limit.coerceIn(1,100).toString())
}

package com.streamhub.tv.googletv

import com.streamhub.tv.core.data.auth.normalizeServerUrl
import com.streamhub.tv.core.data.model.HomeResponse
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.shell.validId

/**
 * Continue Watching on the TV's own home screen: the Watch Next row of Google TV (Play Next on older
 * Android TV launchers). What this file decides is pure and unit-tested; [WatchNextPublisher] writes it
 * into the system's TV provider.
 */
enum class WatchNextKind {
    /** Left partway: the launcher shows the position and offers to carry on. */
    Continue,
    /** The next episode of a series being watched, not started yet. */
    Next,
}

/** What the launcher shows for one entry of Continue Watching. */
data class WatchNextEntry(
    /** The hub id: the program's internal provider id, and what its link plays. */
    val id: String,
    val kind: WatchNextKind,
    val mediaKind: MediaKind,
    /** The film's or the series' name. */
    val title: String,
    /** An episode's own name, without the "S2 · E4" the launcher draws from the numbers. */
    val episodeTitle: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    /** An absolute http(s) address the launcher can load by itself. */
    val art: String? = null,
    /** [art] is 16:9 (a still or backdrop); otherwise a 2:3 poster. */
    val wideArt: Boolean = false,
    val durationMs: Long? = null,
    /** Only for [WatchNextKind.Continue], and only when [durationMs] is known. */
    val positionMs: Long? = null,
    /** The launcher orders the row by this, newest first. */
    val engagedAtMs: Long,
) {
    /** Opening the entry plays it from where this person left off (see [DeepLink.Play]). */
    val link: String get() = deepLink(id, play = true)
}

/** The row Home calls Continue Watching (`continue_watching`; "continue" on servers before it had an id). */
fun continueWatchingRow(home: HomeResponse): List<Tile> =
    home.rows.firstOrNull { it.id == "continue_watching" }?.tiles
        ?: home.rows.firstOrNull { it.id == "continue" }?.tiles
        ?: emptyList()

/**
 * Continue Watching as Watch Next entries, in the row's order (newest activity first), at most [limit].
 *
 * A tile watched partway is [WatchNextKind.Continue]. An episode with no progress is the next one of a
 * series (Continue Watching offers it once the one before was finished) and is [WatchNextKind.Next].
 * Channels and titles watched to the end are left out. Positions come from the title's detail when it
 * has been read ([details], by id: `resume_position_ms`, `runtime_min`), else from the tile
 * (`progress_pct` of `runtime_min`); without a length there is no position either. An episode's
 * subtitle as Home writes it, `S2 · E4 · Thunder`, gives its numbers and name.
 */
fun watchNextEntries(
    home: HomeResponse,
    serverUrl: String?,
    nowMs: Long,
    details: Map<String, TitleDetail> = emptyMap(),
    limit: Int = MAX_WATCH_NEXT,
): List<WatchNextEntry> =
    continueWatchingRow(home).asSequence()
        .filter { validId(it.id) && it.kind != MediaKind.CHANNEL && it.kind != MediaKind.SEASON && (it.progressPct ?: 0.0) < 100.0 }
        .distinctBy { it.id }
        .take(limit)
        .mapIndexed { index, tile -> watchNextEntry(tile, details[tile.id], serverUrl, nowMs - index * ENGAGEMENT_STEP_MS) }
        .toList()

/** The tiles of [home] whose position is worth reading from their detail: started, but the tile has no length. */
fun needsDetail(home: HomeResponse, limit: Int = MAX_WATCH_NEXT): List<String> =
    watchNextEntries(home, null, 0, limit = limit).filter { it.kind == WatchNextKind.Continue && it.durationMs == null }.map { it.id }

internal fun watchNextEntry(tile: Tile, detail: TitleDetail?, serverUrl: String?, engagedAtMs: Long): WatchNextEntry {
    val pct = tile.progressPct?.takeIf { it > 0.0 }
    val isEpisode = tile.kind == MediaKind.EPISODE
    val kind = if (isEpisode && pct == null && (detail?.resumePositionMs ?: 0) <= 0) WatchNextKind.Next else WatchNextKind.Continue
    val code = tile.subtitle?.let(::episodeCode)
    val durationMs = (detail?.runtimeMin ?: tile.runtimeMin)?.takeIf { it > 0 }?.let { it * 60_000L }
    val positionMs = if (kind != WatchNextKind.Continue || durationMs == null) null else {
        val resume = detail?.resumePositionMs?.takeIf { it > 0 }
        (resume ?: pct?.let { (durationMs * it / 100.0).toLong() })?.coerceIn(0, durationMs)
    }
    val wide = absoluteArt(tile.backdrop, serverUrl)
    return WatchNextEntry(
        id = tile.id,
        kind = kind,
        mediaKind = tile.kind,
        title = tile.title,
        episodeTitle = if (isEpisode) code?.name ?: tile.subtitle?.takeIf { code == null } else null,
        season = if (isEpisode) tile.seasonNumber ?: code?.season else null,
        episode = if (isEpisode) tile.episodeNumber ?: code?.episode else null,
        art = wide ?: absoluteArt(tile.poster, serverUrl),
        wideArt = wide != null,
        durationMs = durationMs,
        positionMs = positionMs,
        engagedAtMs = engagedAtMs,
    )
}

/** `S2 · E4 · Thunder` (or `S2 · E4` for an episode with only a number): its numbers and name. */
internal data class EpisodeCode(val season: Int, val episode: Int, val name: String?)

private val EPISODE_CODE = Regex("""^S(\d{1,4})\s*·\s*E(\d{1,5})(?:\s*·\s*(.+))?$""")

internal fun episodeCode(subtitle: String): EpisodeCode? {
    val m = EPISODE_CODE.matchEntire(subtitle.trim()) ?: return null
    return EpisodeCode(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].trim().ifEmpty { null })
}

/** [url] as the launcher can load it: an http(s) address, a path on the hub made absolute, nothing else. */
internal fun absoluteArt(url: String?, serverUrl: String?): String? {
    val u = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return when {
        u.startsWith("https://", ignoreCase = true) || u.startsWith("http://", ignoreCase = true) -> u
        u.startsWith("/") && !u.startsWith("//") && serverUrl != null -> normalizeServerUrl(serverUrl) + u
        else -> null
    }
}

/** A program of this app in the Watch Next row, as last written: its provider row and whether the person removed it. */
data class PublishedProgram(val programId: Long, val dismissed: Boolean = false)

/** What to change in the Watch Next row so that it shows what Continue Watching holds. */
data class WatchNextPlan(
    val insert: List<WatchNextEntry> = emptyList(),
    /** Program id to what it shows now. */
    val update: List<Pair<Long, WatchNextEntry>> = emptyList(),
    /** Program ids of entries that left Continue Watching. */
    val remove: List<Long> = emptyList(),
    /** Entries the person took off the row themselves; left as they are until they leave Continue Watching. */
    val keep: Map<String, Long> = emptyMap(),
)

/**
 * From what this app has in the row ([published], by hub id) to [wanted]: new entries are inserted,
 * those still there are updated (their position, their art), and those that left Continue Watching are
 * removed. An entry the person removed from the row is not put back while it stays in Continue
 * Watching; once it leaves, its row goes too.
 */
fun watchNextPlan(published: Map<String, PublishedProgram>, wanted: List<WatchNextEntry>): WatchNextPlan {
    val wantedIds = wanted.mapTo(HashSet()) { it.id }
    val insert = ArrayList<WatchNextEntry>()
    val update = ArrayList<Pair<Long, WatchNextEntry>>()
    val keep = LinkedHashMap<String, Long>()
    for (entry in wanted) {
        val there = published[entry.id]
        when {
            there == null -> insert += entry
            there.dismissed -> keep[entry.id] = there.programId
            else -> update += there.programId to entry
        }
    }
    val remove = published.filterKeys { it !in wantedIds }.values.map { it.programId }
    return WatchNextPlan(insert, update, remove, keep)
}

/**
 * Whose Continue Watching the row shows: the server and the person. Null when nobody is signed in on
 * this TV; a change (another person, sign-out, another server) clears the row before anything new.
 */
fun watchNextOwner(serverUrl: String?, profileId: String?, signedIn: Boolean): String? =
    if (!signedIn || serverUrl.isNullOrBlank() || profileId.isNullOrBlank()) null else "${normalizeServerUrl(serverUrl)}|$profileId"

/** Google's guidance: a few entries per app, not a whole history. */
const val MAX_WATCH_NEXT = 10
/** Spacing of the engagement times that keep the row's order. */
internal const val ENGAGEMENT_STEP_MS = 1_000L

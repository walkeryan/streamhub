package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackThumbnails
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/*
 * The small pure pieces of the revamped player: what its title block says, the profile preferences it
 * reads, and the address of a scrub thumbnail. Unit-tested.
 */

/** The profile preference (in `/profiles/{id}/prefs`) that lets the next episode start by itself. */
const val AUTOPLAY_NEXT_PREF = "autoplay_next"

/** `autoplay_next` as stored: anything but an explicit `false` (missing, null, garbage) means on. */
fun autoplayNextPref(value: JsonElement?): Boolean = (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: true

/** The profile preference that makes Back shrink a playing title into the mini player instead of closing it. */
const val BACK_MINIMISES_PREF = "back_minimises"

/** `back_minimises` as stored: only an explicit `true` turns it on (missing = Back closes the player). */
fun backMinimisesPref(value: JsonElement?): Boolean = (value as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: false

/** "S2 · E1" for an episode that knows its numbers; null otherwise. */
fun episodeCode(d: PlaybackDescriptor): String? {
    val s = d.seasonNumber ?: return null
    val e = d.episodeNumber ?: return null
    return "S$s · E$e"
}

/**
 * The player's title block: a small line above the big title. An episode reads
 * "Show · Season 2 · Episode 1" over the episode's name; anything else keeps its own title and subtitle.
 */
fun titleBlock(d: PlaybackDescriptor): Pair<String?, String> {
    val show = d.show?.title?.takeIf { it.isNotBlank() }
    if (show != null) {
        val kicker = listOfNotNull(show, d.seasonNumber?.let { "Season $it" }, d.episodeNumber?.let { "Episode $it" }).joinToString(" · ")
        return kicker to d.title.ifBlank { show }
    }
    return d.subtitle?.takeIf { it.isNotBlank() } to d.title
}

/**
 * The frame nearest [positionMs]: the position rounded down to the thumbnail interval (so every
 * press within one interval asks for one image, which the image cache then keeps), appended as
 * `ms=` to the grant URL. A relative URL is taken against [serverUrl]. Null when there is nothing usable.
 */
fun thumbnailUrl(t: PlaybackThumbnails?, positionMs: Long, serverUrl: String?): String? {
    if (t == null || t.url.isBlank() || t.intervalMs <= 0) return null
    val base = when {
        t.url.startsWith("http://") || t.url.startsWith("https://") -> t.url
        t.url.startsWith("/") && serverUrl != null -> serverUrl.trimEnd('/') + t.url
        else -> return null
    }
    val at = (positionMs.coerceAtLeast(0) / t.intervalMs) * t.intervalMs
    return base + (if ('?' in base) "&" else "?") + "ms=" + at
}

/** A track's label as the control row shows it: "English · 5.1 · EAC3" reads "English 5.1". */
fun shortTrackLabel(label: String): String = label.split(" · ").take(2).joinToString(" ").ifBlank { label }

/** `1:02:03` / `4:05`. */
fun clock(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/**
 * The settings drawer's heading for [d]: a film's name; an episode as "Show · S2 E1", which says
 * which one without the episode's own name (that is on the controls).
 */
internal fun drawerTitle(d: PlaybackDescriptor): String {
    val show = d.show?.title?.takeIf { it.isNotBlank() } ?: return d.title
    val se = listOfNotNull(d.seasonNumber?.let { "S$it" }, d.episodeNumber?.let { "E$it" }).joinToString(" ")
    return if (se.isEmpty()) show else "$show · $se"
}

/** A picture's size class as people say it: 4K, 1080p, 720p, SD. A scope film (3840×1600) is still 4K. */
internal fun resolutionLabel(width: Int?, height: Int?): String? {
    val w = width ?: 0
    val h = height ?: 0
    return when {
        w >= 3200 || h >= 2000 -> "4K"
        w >= 1700 || h >= 1000 -> "1080p"
        w >= 1200 || h >= 700 -> "720p"
        w > 0 || h > 0 -> "SD"
        else -> null
    }
}

/** Channels as a speaker layout: 2 → Stereo, 6 → 5.1, 8 → 7.1. */
internal fun channelsLabel(channels: Int?): String? = when (channels) {
    null, 0 -> null
    1 -> "Mono"
    2 -> "Stereo"
    6 -> "5.1"
    8 -> "7.1"
    else -> "$channels ch"
}

/**
 * The drawer's line under the heading: where the stream comes from and what it is, from the
 * server's probe ("Plex · 4K HDR · 5.1"). What the probe doesn't know is left out; null when it
 * knows nothing.
 */
internal fun drawerFacts(d: PlaybackDescriptor, sourceName: String? = null): String? {
    val info = d.mediaInfo
    val video = info?.video
    val picture = listOfNotNull(
        resolutionLabel(video?.width, video?.height),
        when (video?.dynamicRange) { "hdr10" -> "HDR"; "hlg" -> "HLG"; else -> null },
    ).joinToString(" ").ifEmpty { null }
    return listOfNotNull(sourceName ?: info?.sourceName, picture, channelsLabel(info?.audio?.channels))
        .joinToString(" · ").ifEmpty { null }
}

/**
 * The Source page's rows: StreamHub's own copies first (the one on screen ticked), then the
 * streaming apps. A copy is told from another of the same source by its provider label, and by its
 * quality when the title's sources name one. [current] is the variant being played. [sources] are
 * the title's own (TitleDetail.sources): the apps among them are offered when the household's plan
 * covers them (never a store's rent or buy page).
 */
internal fun sourceChoices(options: com.streamhub.tv.core.data.model.PlaybackOptions?, sources: List<com.streamhub.tv.core.data.model.SourceBadge>, current: String?): List<SourceChoice> {
    val own = options?.options.orEmpty()
    val qualities = sources.filter { it.playableInApp && !it.quality.isNullOrBlank() }.associate { it.sourceId to it.quality!! }
    val offers = sources.filter { !it.playableInApp && it.kind in OTHER_APP_KINDS }
    val playing = current?.takeIf { v -> own.any { it.variantId == v } } ?: options?.automaticVariantId
    val here = own.map { o ->
        val detail = listOfNotNull(qualities[o.sourceId], o.providerLabel.takeIf { it.isNotBlank() && !it.equals(o.sourceName, true) })
            .distinct().joinToString(" · ").ifEmpty { null }
        SourceChoice(o.variantId, o.sourceName, detail, otherApp = false, current = o.variantId == playing, sourceId = o.sourceId)
    }
    val apps = offers.distinctBy { it.sourceId }.map { b ->
        val detail = when (b.kind) { "flatrate" -> "Included with your plan"; "free" -> "Free"; "ads" -> "Free with ads"; else -> null }
        SourceChoice(b.sourceId, b.name, detail, otherApp = true)
    }
    return here + apps
}

/** Hand-off sources the Source page offers: streaming apps, not a store's rent or buy page. */
internal val OTHER_APP_KINDS = setOf("flatrate", "free", "ads")

/** Under the player's title: "1 hour 26 minutes" (a film's length; nothing for a live channel). */
fun titleMeta(d: PlaybackDescriptor, durationMs: Long): String? {
    if (d.live || durationMs <= 0) return null
    val minutes = (durationMs / 60_000).toInt()
    val h = minutes / 60
    val m = minutes % 60
    fun unit(n: Int, word: String) = "$n $word" + if (n == 1) "" else "s"
    return when {
        h == 0 -> unit(m, "minute")
        m == 0 -> unit(h, "hour")
        else -> unit(h, "hour") + " " + unit(m, "minute")
    }
}

/** The tags after it: "HDR" for an HDR10 or HLG picture, "4K" from 2160 lines (what the file is, not the delivery). */
fun pictureBadges(d: PlaybackDescriptor): List<String> {
    val v = d.mediaInfo?.video ?: return emptyList()
    return listOfNotNull(
        "HDR".takeIf { v.dynamicRange == "hdr10" || v.dynamicRange == "hlg" },
        "4K".takeIf { (v.height ?: 0) >= 2000 || (v.width ?: 0) >= 3800 },
    )
}

/** "5:31 PM" (or "17:31", as the locale writes the time). */
fun timeOfDay(epochMs: Long): String = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(epochMs))

/** A chapter's own picture as a URL the TV can load: absolute as is, a hub path against [serverUrl]. */
fun chapterImage(thumb: String?, serverUrl: String?): String? = when {
    thumb.isNullOrBlank() -> null
    thumb.startsWith("http://") || thumb.startsWith("https://") -> thumb
    thumb.startsWith("/") && serverUrl != null -> serverUrl.trimEnd('/') + thumb
    else -> null
}

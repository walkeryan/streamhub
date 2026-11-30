package com.streamhub.tv.feature.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.Programme
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.core.ui.components.DialogText
import com.streamhub.tv.core.ui.components.DialogTitle
import com.streamhub.tv.core.ui.components.GlassPanel
import com.streamhub.tv.core.ui.components.GroupLabel
import com.streamhub.tv.core.ui.components.sizedImage
import com.streamhub.tv.core.ui.theme.glass
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/*
 * "About this title": a small card over the playing picture that says what is on, without stopping
 * it. The player shows at once what it already has (title, box art, the episode's place) and fills
 * in the rest when the title's details arrive (GET /titles/{id}, the web title page's source). The
 * model is built by pure functions, unit-tested; the card only draws it.
 */

/** The details fetched for the card, kept for the playback of the title [key] names. */
data class AboutDetails(
    val key: String,
    /** The title itself: a film, or the episode. */
    val title: TitleDetail? = null,
    /** An episode's show: cast, genres and box art are the show's. */
    val show: TitleDetail? = null,
    val loading: Boolean = false,
)

/** Where the card was opened from: Back or OK on it goes back there, with focus on what opened it. */
enum class AboutOpener { Menu, Controls }

/** Which row takes focus when the settings drawer comes up: its usual first row, or "About this title" after its card closed. */
enum class MenuFocus { First, About }

/** What the card shows. Everything but [title] may be missing, and is then left out, not dashed. */
internal data class AboutModel(
    val title: String,
    /** Box art, or a channel's logo. */
    val art: String? = null,
    /** A logo is shown whole on a plain tile; box art fills its frame. */
    val artIsLogo: Boolean = false,
    /** "S2 E4 · Episode title" for an episode; the programme on now for a channel. */
    val line: String? = null,
    /** Year, age rating and runtime; for a channel the programme's times. */
    val facts: List<String> = emptyList(),
    val genres: String? = null,
    /** The first few cast names. */
    val cast: String? = null,
    val overview: String? = null,
    /** The details are on their way: the card says so where they will be. */
    val loading: Boolean = false,
)

internal object AboutCards {
    const val MAX_CAST = 4
    const val MAX_GENRES = 3
    private val HHMM = DateTimeFormatter.ofPattern("HH:mm")

    /** The card of what [s] is playing; null before anything is. */
    fun of(s: PlayerScreenState, nowMs: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): AboutModel? {
        val d = s.descriptor ?: return null
        if (d.id.startsWith("ch:") || d.live) {
            val channel = s.channels.getOrNull(s.index)?.takeIf { it.id == d.id }
            // Behind live (a rewind, the provider's archive) the guide's "now" is not what is on screen.
            val atLiveEdge = s.live && !s.bufferTimeshift && d.archiveStart == null
            return channel(d, channel, channel?.takeIf { atLiveEdge }?.let { programmeOn(it, nowMs) }, zone)
        }
        val details = s.about?.takeIf { it.key == (d.variantId ?: d.id) }
        return title(d, details?.title, details?.show, loading = details?.loading == true)
    }

    /** A film or an episode: what the descriptor knows, with [detail] (and an episode's [show]) filled in when they have arrived. */
    fun title(d: PlaybackDescriptor, detail: TitleDetail?, show: TitleDetail?, loading: Boolean = false): AboutModel {
        val showTitle = (d.show?.title ?: show?.title)?.takeIf { it.isNotBlank() }
        val line = if (showTitle != null) {
            val mark = listOfNotNull(d.seasonNumber?.let { "S$it" }, d.episodeNumber?.let { "E$it" }).joinToString(" ")
            listOf(mark, d.title.takeIf { it != showTitle }.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
        } else d.subtitle.orEmpty()
        val year = detail?.year ?: show?.year
        val minutes = detail?.runtimeMin?.takeIf { it > 0 } ?: d.durationMs?.takeIf { it >= 60_000 }?.let { (it / 60_000).toInt() }
        val genres = (detail?.genres?.takeIf { it.isNotEmpty() } ?: show?.genres).orEmpty().filter { it.isNotBlank() }
        val cast = (detail?.cast?.takeIf { it.isNotEmpty() } ?: show?.cast).orEmpty().map { it.name.trim() }.filter { it.isNotEmpty() }
        return AboutModel(
            title = showTitle ?: d.title.ifBlank { detail?.title.orEmpty() },
            // An episode's own image is a still; the box art is its show's.
            art = (if (showTitle != null) show?.poster ?: d.poster ?: detail?.poster else detail?.poster ?: d.poster)?.takeIf { it.isNotBlank() },
            // A film's subtitle is often only its year, which the facts say already.
            line = line.takeIf { it.isNotBlank() && it != year?.toString() },
            facts = listOfNotNull(
                year?.toString(),
                (detail?.contentRating ?: show?.contentRating)?.trim()?.takeIf { it.isNotEmpty() },
                minutes?.let { "$it min" },
            ),
            genres = genres.take(MAX_GENRES).joinToString(", ").takeIf { it.isNotEmpty() },
            cast = cast.take(MAX_CAST).joinToString(", ").takeIf { it.isNotEmpty() },
            overview = (detail?.overview?.takeIf { it.isNotBlank() } ?: show?.overview)?.trim()?.takeIf { it.isNotEmpty() },
            loading = loading,
        )
    }

    /** A live channel: the channel, and [programme] when the guide the player already holds says what is on. Nothing is fetched. */
    fun channel(d: PlaybackDescriptor, channel: Channel?, programme: Programme?, zone: ZoneId = ZoneId.systemDefault()): AboutModel {
        val times = programme?.let { p -> instant(p.start)?.let { from -> instant(p.stop)?.let { to -> "${HHMM.format(from.atZone(zone))}–${HHMM.format(to.atZone(zone))}" } } }
        return AboutModel(
            title = listOfNotNull(channel?.number?.toString(), channel?.name ?: d.title.ifBlank { "This channel" }).joinToString("  "),
            art = (channel?.logo ?: d.poster)?.takeIf { it.isNotBlank() },
            artIsLogo = true,
            line = (programme?.title ?: d.subtitle)?.takeIf { it.isNotBlank() },
            facts = listOfNotNull(times),
            genres = programme?.category?.takeIf { it.isNotBlank() },
            overview = programme?.description?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    /**
     * The programme of [channel] that is on at [nowMs], from the guide slice the channel list came
     * with: its "now", or its "next" once that has started. Null when neither covers the moment (the
     * list is older than both), so a programme that ended is never passed off as what is on.
     */
    fun programmeOn(channel: Channel, nowMs: Long): Programme? = listOfNotNull(channel.now, channel.next).firstOrNull { p ->
        val from = instant(p.start)?.toEpochMilli() ?: return@firstOrNull false
        val to = instant(p.stop)?.toEpochMilli() ?: return@firstOrNull false
        nowMs in from until to
    }

    private fun instant(iso: String): Instant? = runCatching { OffsetDateTime.parse(iso).toInstant() }.getOrNull()
}

/**
 * The card, in the drawer's glass: box art on the left, then the title, the episode or programme
 * line, the facts, genres, cast and a few lines of the overview. It holds no focus: OK or Back on
 * the player closes it (see PlayerKeyMap), and it goes by itself after a while.
 */
@Composable
internal fun AboutCard(m: AboutModel, modifier: Modifier = Modifier) {
    val g = glass
    val heading = if (m.artIsLogo) "On now" else "About this title"
    GlassPanel(
        modifier.width(520.dp).semantics { contentDescription = heading },
        shape = RoundedCornerShape(20.dp),
        padding = PaddingValues(18.dp),
        verticalArrangement = Arrangement.Top,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            if (m.art != null) {
                // Box art keeps its 2:3; a channel's logo sits whole on a square tile.
                Box(Modifier.width(110.dp).aspectRatio(if (m.artIsLogo) 1f else 2f / 3f).clip(RoundedCornerShape(10.dp)).background(g.fillBottom), contentAlignment = Alignment.Center) {
                    AsyncImage(
                        sizedImage(m.art, 110.dp, if (m.artIsLogo) 110.dp else 165.dp), contentDescription = null,
                        contentScale = if (m.artIsLogo) ContentScale.Fit else ContentScale.Crop,
                        modifier = Modifier.fillMaxSize().padding(if (m.artIsLogo) 12.dp else 0.dp),
                    )
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    GroupLabel(heading)
                    Spacer(Modifier.weight(1f))
                    Text("OK or Back to close", color = g.dim, fontSize = 12.sp, maxLines = 1)
                }
                DialogTitle(m.title, maxLines = 2)
                m.line?.let { DialogText(it, color = g.text, maxLines = 1, fontSize = 16.sp) }
                if (m.facts.isNotEmpty()) DialogText(m.facts.joinToString(" · "), maxLines = 1, fontSize = 15.sp)
                m.genres?.let { DialogText(it, maxLines = 1, fontSize = 15.sp) }
                m.cast?.let { DialogText("With $it", maxLines = 1, fontSize = 15.sp) }
                m.overview?.let { DialogText(it, color = g.text, maxLines = 3, fontSize = 15.sp, modifier = Modifier.padding(top = 4.dp)) }
                if (m.loading) DialogText("Loading details…", color = g.dim, maxLines = 1, fontSize = 14.sp)
            }
        }
    }
}

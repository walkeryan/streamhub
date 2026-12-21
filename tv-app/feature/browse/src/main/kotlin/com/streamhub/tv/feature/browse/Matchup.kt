package com.streamhub.tv.feature.browse

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import com.streamhub.tv.core.data.model.MatchupTeam
import com.streamhub.tv.core.data.model.SportsEvent
import com.streamhub.tv.core.data.model.SportsMatchup
import kotlin.math.roundToInt

private fun hash(text: String): Int = text.fold(7L) { h, c -> (h * 31 + c.code) and 0xFFFFFFFFL }.toInt() and Int.MAX_VALUE

/** "#rrggbb" as a colour; null when it is not one. */
internal fun parseHex(hex: String?): Color? {
    val h = hex?.trim()?.removePrefix("#") ?: return null
    if (h.length != 6) return null
    return h.toLongOrNull(16)?.let { Color(0xFF000000 or it) }
}

/** A team's colour; one the scoreboard does not know gets a steady one made from its name. */
internal fun colorOf(team: MatchupTeam): Color = parseHex(team.color) ?: Color.hsl((hash(team.name) % 360).toFloat(), 0.55f, 0.38f)

/** The two sides' colours, away then home. Two teams in one colour: home wears its alternate. */
internal fun sideColors(m: SportsMatchup): Pair<Color, Color> {
    val away = colorOf(m.away)
    val home = colorOf(m.home)
    val alt = parseHex(m.home.altColor)
    return away to (if (away == home && alt != null) alt else home)
}

/** A sport's steady tint, for a game whose sides are not known. */
internal fun sportTint(sport: String): Color = Color.hsl((hash(sport) % 360).toFloat(), 0.45f, 0.26f)

/**
 * A football game's card, as the web app's MatchupCard: the two colours split on the diagonal under
 * the generated art, the teams (rank, short name, records), the score (VS. before kickoff), the clock
 * and the win probability. A replay gives nothing away: no clock, score or odds. [top] is the badges
 * and channel line along the top.
 */
@Composable
internal fun MatchupCard(event: SportsEvent, m: SportsMatchup, modifier: Modifier = Modifier, top: @Composable RowScope.() -> Unit = {}) {
    val (away, home) = sideColors(m)
    val detail = if (event.replay) null else m.statusDetail
    val score = if (event.replay) null else m.score
    val odds = if (event.replay) null else m.winProbability
    val clock = if (score != null && detail != null) listOf(detail) else listOfNotNull(clockTime(epochOf(event.start)), detail)
    Box(modifier.fillMaxSize().testTag("matchup")) {
        MatchupArt(m, away, home, Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.35f), 0.45f to Color.Black.copy(alpha = 0.15f), 1f to Color.Black.copy(alpha = 0.7f))))
        Column(Modifier.fillMaxSize().padding(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp), content = top)
            Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
                Side(m.away, away, Modifier.weight(1f), "away")
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 4.dp)) {
                    if (score != null) Text("${score.away}–${score.home}", style = Look.Heading.copy(fontSize = 17.sp), modifier = Modifier.testTag("matchup:score"))
                    else Text("VS.", style = Look.Caption.copy(fontWeight = FontWeight.ExtraBold, fontSize = 12.sp))
                    if (clock.isNotEmpty()) Text(clock.joinToString(" · "), style = Look.Small.copy(color = Color.White, fontSize = 9.sp), maxLines = 1, modifier = Modifier.testTag("matchup:clock"))
                }
                Side(m.home, home, Modifier.weight(1f), "home")
            }
            odds?.let { o ->
                Text(if (o.live) "Win probability" else "Pregame win probability", style = Look.Small.copy(color = Color.White.copy(alpha = 0.8f), fontSize = 8.sp))
                val a = (o.away / 100.0).coerceIn(0.0, 1.0).toFloat()
                Box(Modifier.fillMaxWidth().height(11.dp).clip(RoundedCornerShape(6.dp)).background(home).testTag("matchup:odds")) {
                    if (a > 0f) Box(Modifier.fillMaxHeight().fillMaxWidth(a).background(away))
                    Text("${o.away.roundToInt()}%", style = Look.Small.copy(color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold), modifier = Modifier.align(Alignment.CenterStart).padding(start = 5.dp))
                    Text("${o.home.roundToInt()}%", style = Look.Small.copy(color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold), modifier = Modifier.align(Alignment.CenterEnd).padding(end = 5.dp))
                }
            }
        }
    }
}

/** The art over the two colours split on the diagonal; the colours alone until (or unless) it loads. */
@Composable
internal fun MatchupArt(m: SportsMatchup, away: Color, home: Color, modifier: Modifier) {
    var failed by remember(m.artUrl) { mutableStateOf(false) }
    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            drawRect(home)
            val p = Path().apply { moveTo(0f, 0f); lineTo(size.width * 0.62f, 0f); lineTo(size.width * 0.38f, size.height); lineTo(0f, size.height); close() }
            drawPath(p, away)
        }
        if (m.artUrl != null && !failed) AsyncImage(
            m.artUrl, null, Modifier.fillMaxSize().testTag("matchup:art"), contentScale = ContentScale.Crop,
            onState = { if (it is AsyncImagePainter.State.Error) failed = true },
        )
    }
}

@Composable
private fun Side(team: MatchupTeam, color: Color, modifier: Modifier, side: String) {
    Column(modifier.testTag("matchup:$side"), horizontalAlignment = Alignment.CenterHorizontally) {
        team.rank?.let { Text("#$it", style = Look.Small.copy(color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold), modifier = Modifier.clip(RoundedCornerShape(3.dp)).background(color).padding(horizontal = 4.dp)) }
        Text(team.shortName, style = Look.Heading.copy(fontSize = 15.sp, lineHeight = 17.sp), maxLines = 1, overflow = Look.Ellipsis, textAlign = TextAlign.Center)
        val records = listOfNotNull(team.record, team.conferenceRecord).joinToString(" · ")
        if (records.isNotEmpty()) Text(records, style = Look.Small.copy(color = Color.White.copy(alpha = 0.85f), fontSize = 8.sp), maxLines = 1)
    }
}

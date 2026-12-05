package com.streamhub.tv.feature.browse

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TitleDetail
import kotlinx.coroutines.delay
import java.util.Date

/** The page colour while no artwork colour is known. */
internal val NeutralTint = Color(0xFF1F2430)

/**
 * The page behind a hero or title page: the artwork's colour over the whole screen, the backdrop in
 * the top-right fading into it to the left and below. Art and colour crossfade when [art] changes.
 */
@Composable
internal fun PageArt(
    art: String?,
    modifier: Modifier = Modifier,
    artWidth: Float = 0.68f,
    artHeight: Float = 0.74f,
    /** Drawn over the art, under the same fades (the guide's live preview). */
    picture: (@Composable () -> Unit)? = null,
) {
    val context = LocalContext.current
    val tint by produceState(ArtTint.cached(art) ?: NeutralTint, art) {
        ArtTint.of(context, art)?.let { value = it }
    }
    val colour by animateColorAsState(tint, tween(520), label = "tint")
    Box(modifier.fillMaxSize().background(colour).testTag("page-art")) {
        Crossfade(art, Modifier.align(Alignment.TopEnd).fillMaxWidth(artWidth).fillMaxHeight(artHeight), animationSpec = tween(420), label = "art") { url ->
            if (url != null) Box(Modifier.fillMaxSize()) {
                AsyncImage(sized(url, 660.dp, 372.dp, fade = false), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
            }
        }
        if (picture != null) Box(Modifier.align(Alignment.TopEnd).fillMaxWidth(artWidth).fillMaxHeight(artHeight)) { picture() }
        // Fades: into the page colour to the left and below; a little darker under the type.
        Box(Modifier.align(Alignment.TopEnd).fillMaxWidth(artWidth).fillMaxHeight(artHeight).background(Brush.horizontalGradient(0f to colour, 0.42f to colour.copy(alpha = 0.55f), 0.7f to Color.Transparent)))
        Box(Modifier.align(Alignment.TopEnd).fillMaxWidth(artWidth).fillMaxHeight(artHeight).background(Brush.verticalGradient(0.45f to Color.Transparent, 1f to colour)))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0.35f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.32f))))
    }
}

/** "2019 · 1h 33m · Romance, Comedy" and the content rating as a chip. */
@Composable
internal fun InfoLine(year: Int?, runtimeMin: Int?, genres: List<String>, rating: String?, modifier: Modifier = Modifier, extra: List<String> = emptyList()) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        listOfNotNull(year?.toString(), runtimeMin?.takeIf { it > 0 }?.let(::runtime), genres.take(2).joinToString(", ").ifBlank { null }).plus(extra).forEach {
            Text(it, style = Look.Info, maxLines = 1)
        }
        rating?.let { Chip(it) }
    }
}

internal fun runtime(min: Int): String = if (min >= 60) "${min / 60}h ${min % 60}m".replace(" 0m", "") else "${min}m"

/** A title's name: its logo art when it has one (shown in white), else the name set large and bold. */
@Composable
internal fun TitleMark(title: String, logo: String?, modifier: Modifier = Modifier, maxHeight: androidx.compose.ui.unit.Dp = 86.dp, maxWidth: androidx.compose.ui.unit.Dp = 330.dp) {
    var failed by remember(logo) { mutableStateOf(false) }
    Box(modifier.heightIn(max = maxHeight).widthIn(max = maxWidth).testTag("title-mark")) {
        if (logo != null && !failed) {
            AsyncImage(
                sized(logo, maxWidth, maxHeight), title,
                Modifier.height(maxHeight).fillMaxWidth(), contentScale = ContentScale.Fit, alignment = Alignment.BottomStart,
                onState = { if (it is AsyncImagePainter.State.Error) failed = true },
            )
        } else {
            // One line, as a logo would be: a long name steps down in size rather than wrapping or cutting off.
            BasicText(
                title.uppercase(), style = Look.Hero, maxLines = 1, overflow = Look.Ellipsis,
                autoSize = TextAutoSize.StepBased(minFontSize = 22.sp, maxFontSize = Look.Hero.fontSize, stepSize = 2.sp),
            )
        }
    }
}

/**
 * Home's hero: the focused title's name (logo or bold), its info line, synopsis and cast. Fixed height,
 * so rows never move when the hero changes; text swaps without a layout pass of the rows.
 */
@Composable
internal fun HeroText(tile: Tile?, detail: TitleDetail?, modifier: Modifier = Modifier) {
    Column(modifier.padding(start = Look.ContentStart + 6.dp).widthIn(max = 470.dp).testTag("hero")) {
        if (tile == null) return@Column
        if (tile.kind == MediaKind.CHANNEL) {
            Text(tile.nowPlaying?.title ?: tile.title, style = Look.Hero.copy(fontSize = Look.Hero.fontSize * 0.8f), maxLines = 2, overflow = Look.Ellipsis)
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.clip(CircleShape).background(Color(0xFFE5322D)).padding(horizontal = 6.dp, vertical = 1.dp)) { Text("LIVE", style = Look.Small.copy(color = Color.White)) }
                Text(tile.title, style = Look.Info)
            }
            tile.nowPlaying?.description?.let { Text(it, style = Look.Synopsis, maxLines = 3, overflow = Look.Ellipsis, modifier = Modifier.padding(top = 8.dp)) }
            return@Column
        }
        TitleMark(detail?.title ?: tile.title, detail?.logo ?: tile.logo)
        InfoLine(
            detail?.year ?: tile.year, detail?.runtimeMin ?: tile.runtimeMin, detail?.genres.orEmpty(), detail?.contentRating,
            Modifier.padding(top = 10.dp),
        )
        val synopsis = detail?.overview ?: tile.subtitle
        Text(synopsis.orEmpty(), style = Look.Synopsis, maxLines = 3, overflow = Look.Ellipsis, modifier = Modifier.padding(top = 8.dp).heightIn(min = 54.dp))
        val cast = detail?.cast?.take(4)?.joinToString(", ") { it.name }
        Text(cast.orEmpty(), style = Look.Cast, maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.padding(top = 4.dp))
    }
}

/** The top-right clock, as a small pill. */
@Composable
internal fun BoxScope.Clock() {
    val context = LocalContext.current
    val time by produceState("") {
        val format = android.text.format.DateFormat.getTimeFormat(context)
        while (true) { value = format.format(Date()); delay(15_000) }
    }
    Text(time, style = Look.Clock, modifier = Modifier.align(Alignment.TopEnd).padding(top = 22.dp, end = 34.dp).clip(CircleShape).background(Color(0x47000000)).padding(horizontal = 9.dp, vertical = 3.dp))
}

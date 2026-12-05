package com.streamhub.tv.feature.player

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.ui.components.GlassIcons
import com.streamhub.tv.core.ui.theme.Tokens

/*
 * The post-play screen, in the style of Plex's player (the reference photo): near-black, white type in
 * Inter, cards with a white outline when focused, pill buttons that turn white with dark ink when
 * focused. 960×540 dp canvas (1920×1080 px):
 *
 *   ┌──────────────────────────────────────────────────────────────┐
 *   │  ┌───────────────────┐   UP NEXT · plays in 8 s  (ring)      │
 *   │  │  the picture      │   Next title (large)                  │
 *   │  │  (credits roll)   │   2023 · meta                         │
 *   │  └───────────────────┘   [▶ Play now] [↺ Replay] [Back to title]
 *   │  Title you watched · S1 · E8                                  │
 *   │  More like this                                               │
 *   │  [card] [card] [card] [card] [card] …                         │
 *   └──────────────────────────────────────────────────────────────┘
 */

/** Where the picture sits on the post-play screen (the player shrinks its video surface into this). */
object PostPlayLayout {
    val PictureX = Tokens.Canvas.SafeMarginX
    val PictureY = 40.dp
    val PictureWidth = 448.dp
    val PictureHeight = 252.dp
    val Background = Color(0xFF0C0C0D)
    const val ANIM_MS = 380
}

/**
 * The video surface's place for the post-play screen's progress [t] (0 full screen → 1 in its corner)
 * on a canvas [full] wide and high: (x, y, width, height).
 */
internal fun pictureRect(t: Float, fullWidth: Dp, fullHeight: Dp): List<Dp> = listOf(
    lerp(0.dp, PostPlayLayout.PictureX, t),
    lerp(0.dp, PostPlayLayout.PictureY, t),
    lerp(fullWidth, PostPlayLayout.PictureWidth, t),
    lerp(fullHeight, PostPlayLayout.PictureHeight, t),
)

/**
 * Lays out [picture] (the player's video surface) full screen, or in the post-play screen's corner
 * when [postPlay]; the move is animated. With nothing else on screen it is the plain picture.
 */
@Composable
fun PostPlayPicture(postPlay: Boolean, modifier: Modifier = Modifier, picture: @Composable (Modifier) -> Unit) {
    val t by animateFloatAsState(if (postPlay) 1f else 0f, tween(PostPlayLayout.ANIM_MS), label = "postPlayPicture")
    BoxWithConstraints(modifier.fillMaxSize()) {
        val (x, y, w, h) = pictureRect(t, maxWidth, maxHeight)
        if (t > 0f) Box(Modifier.fillMaxSize().background(PostPlayLayout.Background.copy(alpha = t)))
        // Always the same call in the same place: the surface is moved, never rebuilt.
        picture(Modifier.offset(x, y).size(w, h))
    }
}

/**
 * The screen around the picture. Focus starts on Play now (an Up next title), else the first card,
 * else Back to title. Every press that moves focus reports [onInteract] (the countdown stops); Back
 * is the player's (see PlayerScreen).
 */
@Composable
fun PostPlayScreen(
    model: PostPlayModel,
    onPlay: (Tile) -> Unit,
    onReplay: () -> Unit,
    onBackToTitle: () -> Unit,
    onInteract: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val first = remember { FocusRequester() }
    val firstIsCard = model.upNext == null && model.more.isNotEmpty()
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    Box(
        modifier
            .fillMaxSize()
            // A press that moves focus means somebody is choosing: the countdown stops. (Not focus itself:
            // the screen gives Play now focus as it opens, and that must not stop it.)
            .onPreviewKeyEvent { e ->
                if (e.type == KeyEventType.KeyDown && PostPlayKeys.movesFocus(e.nativeKeyEvent.keyCode)) onInteract()
                false
            }
            .focusGroup()
            .testTag("post-play"),
    ) {
        // Beside the picture: what comes next, and the actions.
        Column(
            Modifier
                .padding(start = PostPlayLayout.PictureX + PostPlayLayout.PictureWidth + 36.dp, top = PostPlayLayout.PictureY, end = Tokens.Canvas.SafeMarginX)
                .height(PostPlayLayout.PictureHeight),
            verticalArrangement = Arrangement.Bottom,
        ) {
            val next = model.upNext
            if (next != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("UP NEXT", color = PlayerPalette.Muted, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
                    model.secondsLeft?.let { CountdownRing(it, model.progress) }
                    model.secondsLeft?.let { Text("Plays in $it s", color = PlayerPalette.Muted, fontSize = 13.sp) }
                }
                Text(next.title, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 34.sp, modifier = Modifier.padding(top = 6.dp))
                cardMeta(next)?.let { Text(it, color = PlayerPalette.Times, fontSize = 15.sp, maxLines = 1, modifier = Modifier.padding(top = 4.dp)) }
            } else {
                Text(if (model.ended) "FINISHED" else "CREDITS", color = PlayerPalette.Muted, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
                Text(model.title, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 34.sp, modifier = Modifier.padding(top = 6.dp))
                model.subtitle?.let { Text(it, color = PlayerPalette.Times, fontSize = 15.sp, maxLines = 1, modifier = Modifier.padding(top = 4.dp)) }
                model.secondsLeft?.let { Text("Back to the title in $it s", color = PlayerPalette.Muted, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp).testTag("post-play-countdown")) }
            }
            Row(Modifier.padding(top = 22.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (next != null) PostPlayPill(GlassIcons.Play, "Play now", { onPlay(next) }, Modifier.focusRequester(first))
                PostPlayPill(GlassIcons.Retry, "Replay", onReplay)
                PostPlayPill(null, "Back to title", onBackToTitle, if (next == null && !firstIsCard) Modifier.focusRequester(first) else Modifier)
            }
        }
        // Under the picture: what was playing, then More like this.
        Column(Modifier.padding(top = PostPlayLayout.PictureY + PostPlayLayout.PictureHeight + 14.dp)) {
            Row(Modifier.padding(horizontal = Tokens.Canvas.SafeMarginX), verticalAlignment = Alignment.CenterVertically) {
                Text(model.title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (model.upNext != null) model.subtitle?.let { Text("  ·  $it", color = PlayerPalette.Muted, fontSize = 14.sp, maxLines = 1) }
            }
            when {
                model.more.isNotEmpty() -> {
                    Text("More like this", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = Tokens.Canvas.SafeMarginX, top = 18.dp, bottom = 10.dp))
                    LazyRow(
                        Modifier.focusRestorer().testTag("post-play-more"),
                        contentPadding = PaddingValues(horizontal = Tokens.Canvas.SafeMarginX),
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        itemsIndexed(model.more, key = { _, t -> t.id }) { i, tile ->
                            PostPlayCard(tile, { onPlay(tile) }, if (i == 0 && firstIsCard) Modifier.focusRequester(first) else Modifier)
                        }
                    }
                }
                model.loading -> Text("Finding more like this…", color = PlayerPalette.Muted, fontSize = 14.sp, modifier = Modifier.padding(start = Tokens.Canvas.SafeMarginX, top = 18.dp))
            }
        }
    }
}

private fun cardMeta(t: Tile): String? = listOfNotNull(t.year?.toString(), t.subtitle?.takeIf { it.isNotBlank() }, t.rating?.takeIf { it > 0 }?.let { "★ %.1f".format(it) }).joinToString(" · ").ifBlank { null }

/** A recommendation: its backdrop (else poster) at 16:9, white-outlined and lifted while focused, its name under it. */
@Composable
internal fun PostPlayCard(tile: Tile, onClick: () -> Unit, modifier: Modifier = Modifier, onFocus: () -> Unit = {}) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    LaunchedEffect(focused) { if (focused) onFocus() }
    val scale by animateFloatAsState(if (focused) 1.05f else 1f, tween(Tokens.Focus.DURATION_MS), label = "postCard")
    Column(modifier.width(188.dp)) {
        Box(
            Modifier
                .scale(scale)
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF1D1E22))
                .border(if (focused) 3.dp else 0.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(8.dp))
                .clickable(interactionSource = source, indication = null, onClick = onClick)
                .semantics { contentDescription = listOfNotNull(tile.title, tile.year?.toString()).joinToString(", ") }
                .testTag("post-play-card"),
        ) {
            (tile.backdrop ?: tile.poster)?.let { AsyncImage(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
                ?: Text(tile.title, color = PlayerPalette.Muted, fontSize = 14.sp, modifier = Modifier.align(Alignment.Center).padding(8.dp))
        }
        Text(tile.title, color = if (focused) Color.White else PlayerPalette.Times, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp))
        tile.year?.let { Text(it.toString(), color = PlayerPalette.Muted, fontSize = 12.sp) }
    }
}

/** Plex's pill: translucent dark at rest, white with dark ink when focused. */
@Composable
internal fun PostPlayPill(icon: ImageVector?, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, onFocus: () -> Unit = {}) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    LaunchedEffect(focused) { if (focused) onFocus() }
    val scale by animateFloatAsState(if (focused) 1.06f else 1f, tween(Tokens.Focus.DURATION_MS), label = "postPill")
    val ink = if (focused) PlayerPalette.Ink else Color.White
    Row(
        modifier
            .scale(scale)
            .height(42.dp)
            .clip(CircleShape)
            .background(if (focused) Color.White else Color(0xFF26272B))
            .border(1.dp, if (focused) Color.Transparent else Color.White.copy(alpha = 0.14f), CircleShape)
            .clickable(interactionSource = source, indication = null, onClick = onClick)
            .semantics { contentDescription = label }
            .padding(horizontal = 17.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        icon?.let { Image(it, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(ink)) }
        Text(label, color = ink, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun CountdownRing(seconds: Int, progress: Float) {
    val ring by animateFloatAsState(progress, tween(260, easing = LinearEasing), label = "postRing")
    Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val w = 2.dp.toPx()
            drawArc(Color.White.copy(alpha = 0.22f), 0f, 360f, false, style = Stroke(w))
            drawArc(Color.White, -90f, 360f * (1f - ring), false, style = Stroke(w, cap = StrokeCap.Round))
        }
        Text(seconds.toString(), color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

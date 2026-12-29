package com.streamhub.tv.feature.browse

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.ui.focus.PivotScroll

/**
 * Which item of a screen had focus last, so focus comes back to it after the menu closes, a title page
 * is left, or the player ends. Each focusable registers its requester while it is composed.
 */
@Stable
class FocusMemory {
    private val requesters = HashMap<String, FocusRequester>()
    var last: String? by mutableStateOf(null)
        internal set

    internal fun register(key: String, r: FocusRequester) { requesters[key] = r }
    internal fun unregister(key: String, r: FocusRequester) { if (requesters[key] === r) requesters.remove(key) }

    /** Focus back on the last item; false when it is no longer on screen. */
    fun restore(): Boolean = last?.let { requesters[it] }?.let { runCatching { it.requestFocus() }.isSuccess } ?: false
    fun request(key: String): Boolean = requesters[key]?.let { runCatching { it.requestFocus() }.isSuccess } ?: false
}

@Composable
internal fun Modifier.remembered(memory: FocusMemory?, key: String): Modifier {
    if (memory == null) return this
    val r = remember(key) { FocusRequester() }
    DisposableEffect(memory, key, r) { memory.register(key, r); onDispose { memory.unregister(key, r) } }
    return this.focusRequester(r).onFocusChanged { if (it.isFocused) memory.last = key }
}

/**
 * A lazy list stops the whole app when two of its items have the same key. The hub can send the same
 * title, season or cast name twice, so every list keyed by what the hub sent keeps only the first of each.
 */
internal fun <T> List<T>.uniqueBy(key: (T) -> Any?): List<T> {
    val seen = HashSet<Any?>()
    return if (all { seen.add(key(it)) }) this else distinctBy(key)
}

/** A row of a screen: its title and the cards, scrolling so the focused card stays at the row's start. */
@Composable
internal fun CardRow(
    title: String,
    rowKey: String,
    allTiles: List<Tile>,
    layout: CardLayout,
    memory: FocusMemory?,
    onFocus: (Tile) -> Unit,
    onOpen: (Tile) -> Unit,
    modifier: Modifier = Modifier,
    /** Hold OK or Menu on a card: its menu (see [CardMenu]). Null: no menu. */
    onMenu: ((Tile) -> Unit)? = null,
    /** A count after the title ("New Releases  120"). */
    count: Int? = null,
    /** A last card that lists the whole row ("See all"). */
    onSeeAll: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val d = LocalDensity.current
    val tiles = remember(allTiles) { allTiles.uniqueBy { it.id } }
    val (w, h) = layout.size()
    val wpx = with(d) { w.roundToPx() }
    val hpx = with(d) { h.roundToPx() }
    Column(modifier.fillMaxWidth().testTag("row:$rowKey")) {
        Row(Modifier.padding(start = Look.ContentStart, bottom = 8.dp), verticalAlignment = Alignment.Bottom) {
            Text(title, style = Look.RowTitle, maxLines = 1, overflow = Look.Ellipsis)
            count?.let { Text(String.format(java.util.Locale.getDefault(), "%,d", it), style = Look.Small, modifier = Modifier.padding(start = 8.dp, bottom = 1.dp)) }
        }
        val state = rememberLazyListState()
        PivotScroll(Look.ContentStart) {
            LazyRow(
                state = state,
                contentPadding = PaddingValues(start = Look.ContentStart, end = 48.dp),
                horizontalArrangement = Arrangement.spacedBy(Look.CardGap),
                modifier = Modifier.focusRestorer(),
            ) {
                itemsIndexed(tiles, key = { _, t -> t.id }, contentType = { _, _ -> layout }) { i, t ->
                    val card = Modifier.remembered(memory, "$rowKey/${t.id}")
                    val focus: (Tile) -> Unit = { tile ->
                        onFocus(tile)
                        // The next few cards' art, so a run of presses along the row never waits on the network.
                        prefetch(context, tiles.subList(i + 1, minOf(tiles.size, i + 5)).map { layout.art(it) }, wpx, hpx)
                    }
                    when (layout) {
                        CardLayout.Poster -> PosterCard(t, onOpen, focus, card, onMenu = onMenu)
                        CardLayout.Landscape -> LandscapeCard(t, onOpen, focus, card, onMenu = onMenu)
                    }
                }
                if (onSeeAll != null) item("see-all", contentType = "see-all") {
                    val (sw, sh) = layout.size()
                    SeeAllCard(count, onSeeAll, Modifier.remembered(memory, "$rowKey/see-all"), sw, sh)
                }
            }
        }
    }
}

enum class CardLayout {
    Poster, Landscape;

    fun size(): Pair<Dp, Dp> = if (this == Poster) Look.PosterW to Look.PosterH else Look.LandW to Look.LandH
    fun art(t: Tile): String? = if (this == Poster) t.poster ?: t.backdrop else t.backdrop ?: t.poster
}

/** Focus look of a card: a white ring and a slight lift, drawn in the layer (no relayout). */
@Composable
private fun Modifier.cardFocus(focused: Boolean): Modifier {
    val scale by animateFloatAsState(if (focused) 1.05f else 1f, tween(140), label = "card")
    return this
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .border(if (focused) 2.5.dp else 0.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(Look.CardRadius + 2.dp))
        .padding(if (focused) 3.dp else 0.dp)
}

@Composable
internal fun PosterCard(
    tile: Tile, onOpen: (Tile) -> Unit, onFocus: (Tile) -> Unit, modifier: Modifier = Modifier,
    width: Dp = Look.PosterW, height: Dp = Look.PosterH,
    /** Title and year under the poster (library grids, as the reference's). */
    captioned: Boolean = false,
    onMenu: ((Tile) -> Unit)? = null,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Column(modifier.width(width).onFocusChanged { if (it.isFocused) onFocus(tile) }.menuKeys(tile, onOpen, onMenu).clickable(source, null) { onOpen(tile) }.semantics { contentDescription = tile.title }.testTag("card:${tile.id}")) {
        Box(Modifier.size(width, height).cardFocus(focused).clip(RoundedCornerShape(Look.CardRadius)).background(Color(0xFF22252C))) {
            val art = tile.poster ?: tile.backdrop
            if (art != null) AsyncImage(sized(art, width, height), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(tile.title, style = Look.Caption, textAlign = TextAlign.Center, modifier = Modifier.align(Alignment.Center).padding(10.dp))
            Progress(tile.progressPct, Modifier.align(Alignment.BottomCenter))
        }
        if (captioned) {
            Text(tile.title, style = Look.Caption, maxLines = 1, overflow = Look.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            tile.year?.let { Text(it.toString(), style = Look.Small, maxLines = 1, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) }
        } else if (tile.kind == MediaKind.EPISODE || tile.subtitle != null && tile.progressPct != null) {
            Text(tile.title, style = Look.Caption, maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.padding(top = 6.dp))
            tile.subtitle?.let { Text(it, style = Look.Small, maxLines = 1, overflow = Look.Ellipsis) }
        }
    }
}

@Composable
internal fun LandscapeCard(tile: Tile, onOpen: (Tile) -> Unit, onFocus: (Tile) -> Unit, modifier: Modifier = Modifier, width: Dp = Look.LandW, height: Dp = Look.LandH, onMenu: ((Tile) -> Unit)? = null) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Column(modifier.width(width).onFocusChanged { if (it.isFocused) onFocus(tile) }.menuKeys(tile, onOpen, onMenu).clickable(source, null) { onOpen(tile) }.semantics { contentDescription = tile.title }.testTag("card:${tile.id}")) {
        Box(Modifier.size(width, height).cardFocus(focused).clip(RoundedCornerShape(Look.CardRadius)).background(Color(0xFF22252C))) {
            val art = tile.backdrop ?: tile.poster ?: tile.nowPlaying?.icon
            if (art != null) AsyncImage(sized(art, width, height), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            if (tile.kind == MediaKind.CHANNEL) {
                Text("LIVE", style = Look.Small.copy(color = Color.White, fontSize = 9.sp), modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).clip(RoundedCornerShape(3.dp)).background(Color(0xFFE5322D)).padding(horizontal = 5.dp, vertical = 1.dp))
            }
            Progress(tile.progressPct, Modifier.align(Alignment.BottomCenter))
        }
        Text(tile.title, style = Look.Caption, maxLines = 1, overflow = Look.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
        (tile.nowPlaying?.title ?: tile.subtitle)?.let { Text(it, style = Look.Small, maxLines = 1, overflow = Look.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) }
    }
}

@Composable
private fun Modifier.menuKeys(tile: Tile, onOpen: (Tile) -> Unit, onMenu: ((Tile) -> Unit)?): Modifier =
    if (onMenu == null) this else cardMenuKeys(onMenu = { onMenu(tile) }, onClick = { onOpen(tile) })

/** The last card of a row that has more than it shows: "See all", with the row's count. */
@Composable
internal fun SeeAllCard(count: Int?, onClick: () -> Unit, modifier: Modifier = Modifier, width: Dp = Look.PosterW, height: Dp = Look.PosterH) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Box(
        modifier.size(width, height).cardFocus(focused).clip(RoundedCornerShape(Look.CardRadius)).background(Color(0x2EFFFFFF))
            .clickable(source, null, onClick = onClick).semantics { contentDescription = "See all" }.testTag("see-all"),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Image(Icons.ChevronRight, null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(Color.White))
            Text("See all", style = Look.Caption, modifier = Modifier.padding(top = 6.dp))
            count?.let { Text(String.format(java.util.Locale.getDefault(), "%,d titles", it), style = Look.Small) }
        }
    }
}

/** Watched so far: a thin bar along the card's bottom (Continue Watching). */
@Composable
internal fun Progress(pct: Double?, modifier: Modifier = Modifier) {
    val p = pct?.toFloat()?.let { if (it > 1f) it / 100f else it }?.coerceIn(0f, 1f) ?: return
    if (p <= 0f) return
    Box(
        modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 7.dp).height(3.dp).clip(RoundedCornerShape(2.dp)).drawWithContent {
            drawRect(Color(0x80000000))
            drawRect(Look.Progress, Offset.Zero, Size(size.width * p, size.height))
        },
    )
}

/** A person of a cast: a round photo, the name and the part. */
@Composable
internal fun PersonCircle(name: String, role: String?, photo: String?, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Column(modifier.width(112.dp).clickable(source, null, onClick = onOpen).semantics { contentDescription = name }.testTag("person:$name"), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(100.dp).border(if (focused) 2.5.dp else 0.dp, if (focused) Color.White else Color.Transparent, CircleShape).padding(if (focused) 4.dp else 0.dp).clip(CircleShape).background(Color(0xFF3A3E47)), contentAlignment = Alignment.Center) {
            if (photo != null) AsyncImage(sized(photo, 100.dp, 100.dp), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(name.split(' ').mapNotNull { it.firstOrNull()?.uppercase() }.take(2).joinToString(""), style = Look.Heading)
        }
        Text(name, style = Look.Caption, maxLines = 1, overflow = Look.Ellipsis, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp))
        role?.let { Text(it, style = Look.Small, maxLines = 1, overflow = Look.Ellipsis, textAlign = TextAlign.Center) }
    }
}

/**
 * A round button that widens into a white pill with its name while focused (the title page's actions,
 * the same control as the player's). [ring] draws a progress ring round the icon (Resume).
 */
@Composable
internal fun RoundButton(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, alwaysLabel: Boolean = false, ring: Float? = null) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val open = focused || alwaysLabel
    Row(
        modifier
            .height(36.dp)
            .widthIn(min = 36.dp)
            .clip(CircleShape)
            .background(if (focused) Color.White else Look.Round)
            .border(1.dp, if (focused) Color.Transparent else Color.White.copy(alpha = 0.12f), CircleShape)
            .clickable(source, null, onClick = onClick)
            .semantics { contentDescription = label }
            .testTag("action:$label")
            .padding(start = if (open) 10.dp else 0.dp, end = if (open) 14.dp else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        val ink = if (focused) Look.Ink else Color.White
        Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
            if (ring != null) {
                Box(Modifier.fillMaxSize().drawWithContent {
                    val stroke = 2.dp.toPx()
                    drawArc(ink.copy(alpha = 0.3f), 0f, 360f, false, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
                    drawArc(ink, -90f, 360f * ring.coerceIn(0f, 1f), false, style = androidx.compose.ui.graphics.drawscope.Stroke(stroke))
                })
                Image(icon, null, Modifier.size(10.dp), colorFilter = ColorFilter.tint(ink))
            } else Image(icon, null, Modifier.size(17.dp), colorFilter = ColorFilter.tint(ink))
        }
        if (open) Text(label, style = Look.Caption.copy(color = ink, fontSize = 13.sp), maxLines = 1, modifier = Modifier.padding(start = 7.dp))
    }
}

/** A white-outlined chip of an info line ("PG-13", "4K", "Dolby Atmos"). */
@Composable
internal fun Chip(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = Look.Info.copy(color = Look.Text, fontSize = 10.sp), maxLines = 1,
        modifier = modifier.border(1.dp, Look.ChipLine, RoundedCornerShape(4.dp)).padding(horizontal = 5.dp, vertical = 1.dp).heightIn(min = 12.dp),
    )
}

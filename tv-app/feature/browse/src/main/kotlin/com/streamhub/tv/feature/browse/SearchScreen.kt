package com.streamhub.tv.feature.browse

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.SearchProgramme
import com.streamhub.tv.core.data.model.Tile
import kotlinx.coroutines.flow.StateFlow
import java.time.Instant

/** What the microphone heard, from the shell's voice search (Android's speech recogniser). */
@Immutable
sealed interface VoiceInput {
    data object Idle : VoiceInput
    data object Listening : VoiceInput
    data class Heard(val text: String) : VoiceInput
    /** The final words; [seq] tells two identical answers apart. */
    data class Final(val text: String, val seq: Int) : VoiceInput
    data class Failed(val reason: String) : VoiceInput
}

private val KEYS = "abcdefghijklmnopqrstuvwxyz1234567890".toList()

/** What a press on a result leads to. */
internal class SearchOpen(
    val title: (Tile) -> Unit,
    val person: (id: String, name: String) -> Unit,
    val channel: (channelId: String) -> Unit,
)

/**
 * Search on a TV, as the reference lays it out: on the left the query, a grid of letters and digits,
 * space / delete / clear, the microphone, and recent searches; on the right "You can search titles,
 * people, genres and more…" and Popular Searches until a query is asked, then the results in rows
 * (Live TV broadcasts and channels, Movies, TV Shows, People). Titles and people open their native
 * pages; channels and what is on now play.
 */
@Composable
fun SearchScreen(
    vm: SearchViewModel,
    memory: FocusMemory,
    voice: StateFlow<VoiceInput>,
    onVoice: ((Boolean) -> Unit)?,
    onTitle: (Tile) -> Unit,
    onPerson: (String, String) -> Unit,
    onChannel: (String) -> Unit,
    active: Boolean = true,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val heard by voice.collectAsStateWithLifecycle()
    // Voice reaches this screen only while it is in front: a final hearing newer than the screen is the query.
    var seen by remember { mutableStateOf((heard as? VoiceInput.Final)?.seq ?: -1) }
    LaunchedEffect(heard) {
        val h = heard
        if (h is VoiceInput.Final && h.seq != seen) { seen = h.seq; vm.type(h.text) }
    }
    val open = remember(vm) {
        SearchOpen(
            title = { vm.remember(); onTitle(it) },
            person = { id, name -> vm.remember(); onPerson(id, name) },
            channel = { vm.remember(); onChannel(it) },
        )
    }
    SearchContent(
        state, memory, open,
        listening = heard is VoiceInput.Listening || heard is VoiceInput.Heard,
        heard = (heard as? VoiceInput.Heard)?.text,
        onKey = vm::key, onSpace = vm::space, onDelete = vm::delete, onClear = vm::clear,
        onMic = onVoice?.let { start -> { start(!(heard is VoiceInput.Listening || heard is VoiceInput.Heard)) } },
        onRecent = vm::type, onForget = vm::forget, onClearRecent = vm::clearRecent,
        active = active,
    )
}

@Composable
internal fun SearchContent(
    state: SearchState,
    memory: FocusMemory,
    open: SearchOpen,
    listening: Boolean = false,
    heard: String? = null,
    onKey: (Char) -> Unit = {},
    onSpace: () -> Unit = {},
    onDelete: () -> Unit = {},
    onClear: () -> Unit = {},
    onMic: (() -> Unit)? = null,
    onRecent: (String) -> Unit = {},
    onForget: (String) -> Unit = {},
    onClearRecent: () -> Unit = {},
    active: Boolean = true,
) {
    Box(Modifier.fillMaxSize().background(SearchLook.Page).testTag("search")) {
        // The keyboard's column sits on a slightly lighter panel, as the reference's does.
        Box(Modifier.width(SearchLook.RightStart - 26.dp).fillMaxHeight().background(SearchLook.Panel))
        Clock()
        Row(Modifier.fillMaxSize()) {
            Column(Modifier.padding(start = SearchLook.LeftStart, top = 24.dp).width(SearchLook.KeyboardWidth)) {
                QueryLine(state.text, listening, heard, onMic, memory)
                Spacer(Modifier.height(10.dp))
                Keyboard(memory, onKey, onSpace, onDelete, onClear)
                Recents(state.recent, memory, onRecent, onForget, onClearRecent)
            }
            Spacer(Modifier.width(SearchLook.RightStart - SearchLook.LeftStart - SearchLook.KeyboardWidth))
            Box(Modifier.weight(1f).fillMaxHeight().testTag("search:right")) {
                val results = state.results
                when {
                    !state.asked -> Popular(state.popular, memory, open)
                    results == null && state.error != null -> Text(state.error, style = Look.Body, modifier = Modifier.padding(top = 24.dp))
                    results == null -> Text("Searching…", style = Look.Body, modifier = Modifier.padding(top = 24.dp).testTag("search:loading"))
                    results.empty && !state.loading && !state.discovering -> Column(Modifier.padding(top = 24.dp).testTag("search:none")) {
                        Text("No results for “${state.query}”", style = Look.Heading)
                        Text("Check the spelling, or try fewer words. Channels are also found by number.", style = Look.Body, modifier = Modifier.padding(top = 6.dp))
                    }
                    else -> Results(results, stale = results.q != state.query, discovering = state.discovering, memory = memory, open = open)
                }
            }
        }
    }
    // First focus: the last key or result focused, else the keyboard's "a".
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        withFrameNanos { }
        if (!memory.restore()) memory.request("key:a")
    }
}

internal object SearchLook {
    val Page = Brush.verticalGradient(listOf(Color(0xFF222428), Color(0xFF141518)))
    val Panel = Brush.horizontalGradient(0.6f to Color(0x10FFFFFF), 1f to Color(0x00FFFFFF))
    val Key = Color(0x36FFFFFF)
    val LeftStart = 64.dp
    val KeyboardWidth = 210.dp
    val RightStart = 337.dp
    val KeyW = 31.6.dp
    val KeyH = 30.dp
    val KeyGap = 4.dp
}

@Composable
private fun QueryLine(text: String, listening: Boolean, heard: String?, onMic: (() -> Unit)?, memory: FocusMemory) {
    Row(Modifier.fillMaxWidth().height(30.dp).testTag("search:query"), verticalAlignment = Alignment.CenterVertically) {
        val shown = heard ?: text
        Box(Modifier.weight(1f)) {
            if (shown.isEmpty()) Text(if (listening) "Listening…" else "Search", style = Look.Caption.copy(fontSize = 13.sp, color = Look.Muted))
            else Row(verticalAlignment = Alignment.CenterVertically) {
                Text(shown, style = Look.Caption.copy(fontSize = 15.sp), maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.weight(1f, fill = false).testTag("search:text"))
                Caret()
            }
        }
        if (onMic != null) {
            val source = remember { MutableInteractionSource() }
            val focused by source.collectIsFocusedAsState()
            Box(
                Modifier.remembered(memory, "key:mic").size(28.dp).clip(CircleShape)
                    .background(if (listening) Color(0xFFE5322D) else if (focused) Color.White else Color(0x24FFFFFF))
                    .clickable(source, null, onClick = onMic)
                    .semantics { contentDescription = if (listening) "Stop voice search" else "Speak a search" }
                    .testTag("key:mic"),
                contentAlignment = Alignment.Center,
            ) { Image(Icons.Mic, null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(if (focused && !listening) Look.Ink else Color.White)) }
        }
    }
}

@Composable
private fun Caret() {
    val blink by rememberInfiniteTransition(label = "caret").animateFloat(1f, 0f, infiniteRepeatable(tween(500, delayMillis = 500), RepeatMode.Reverse), label = "caret")
    Box(Modifier.padding(start = 2.dp).size(2.dp, 16.dp).alpha(blink).background(Look.Accent))
}

@Composable
private fun Keyboard(memory: FocusMemory, onKey: (Char) -> Unit, onSpace: () -> Unit, onDelete: () -> Unit, onClear: () -> Unit) {
    Column(Modifier.testTag("keyboard").focusRestorer(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        KEYS.chunked(6).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(SearchLook.KeyGap)) {
                row.forEach { c -> Key("key:$c", c.uppercase(), memory, SearchLook.KeyW) { onKey(c) } }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(SearchLook.KeyGap)) {
            val wide = SearchLook.KeyW * 2 + SearchLook.KeyGap
            Key("key:space", "Space", memory, wide, Icons.Space, onSpace)
            Key("key:delete", "Delete", memory, wide, Icons.Backspace, onDelete)
            Key("key:clear", "Clear", memory, wide, Icons.Close, onClear)
        }
    }
}

@Composable
private fun Key(tag: String, label: String, memory: FocusMemory, width: Dp, icon: ImageVector? = null, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val ink = if (focused) Look.Ink else Color.White
    Box(
        Modifier.remembered(memory, tag).size(width, SearchLook.KeyH).clip(RoundedCornerShape(4.dp))
            .background(if (focused) Color.White else SearchLook.Key)
            .clickable(source, null, onClick = onClick)
            .semantics { contentDescription = label }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) Image(icon, null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(ink))
        else Text(label.lowercase(), style = Look.Caption.copy(fontSize = 13.sp, color = ink))
    }
}

@Composable
private fun Recents(recent: List<String>, memory: FocusMemory, onRecent: (String) -> Unit, onForget: (String) -> Unit, onClear: () -> Unit) {
    if (recent.isEmpty()) return
    Column(Modifier.padding(top = 18.dp).testTag("recents")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Recent searches", style = Look.MenuHead.copy(fontSize = 10.sp), modifier = Modifier.weight(1f))
            SmallPill("Clear", Modifier.remembered(memory, "recent:clear").testTag("recent:clear"), onClear)
        }
        recent.take(6).forEach { term ->
            Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                val source = remember { MutableInteractionSource() }
                val focused by source.collectIsFocusedAsState()
                val ink = if (focused) Look.Ink else Color.White
                Row(
                    Modifier.weight(1f).remembered(memory, "recent:$term").height(30.dp).clip(CircleShape)
                        .background(if (focused) Color.White else Color.Transparent)
                        .clickable(source, null) { onRecent(term) }
                        .semantics { contentDescription = "Search $term" }
                        .testTag("recent:$term").padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Image(Icons.History, null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(ink))
                    Text(term, style = Look.Caption.copy(fontSize = 13.sp, color = ink), maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.padding(start = 10.dp))
                }
                val fs = remember { MutableInteractionSource() }
                val ff by fs.collectIsFocusedAsState()
                Box(
                    Modifier.remembered(memory, "forget:$term").size(26.dp).clip(CircleShape).background(if (ff) Color.White else Color.Transparent)
                        .clickable(fs, null) { onForget(term) }.semantics { contentDescription = "Remove $term from recent searches" }.testTag("forget:$term"),
                    contentAlignment = Alignment.Center,
                ) { Image(Icons.Close, null, Modifier.size(12.dp), colorFilter = ColorFilter.tint(if (ff) Look.Ink else Look.Dim)) }
            }
        }
    }
}

@Composable
internal fun SmallPill(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Text(
        label, style = Look.Small.copy(color = if (focused) Look.Ink else Color.White, fontSize = 10.sp),
        modifier = modifier.clip(CircleShape).background(if (focused) Color.White else Color(0x24FFFFFF))
            .clickable(source, null, onClick = onClick).semantics { contentDescription = label }.padding(horizontal = 9.dp, vertical = 3.dp),
    )
}

@Composable
private fun Popular(tiles: List<Tile>, memory: FocusMemory, open: SearchOpen) {
    val shown = remember(tiles) { tiles.uniqueBy { it.id } }
    Column(Modifier.fillMaxSize().testTag("search:popular")) {
        Text("You can search titles, people, genres and more…", style = Look.Caption.copy(fontSize = 14.sp, color = Color(0xE6FFFFFF)), modifier = Modifier.padding(top = 22.dp))
        Text("Popular Searches", style = Look.RowTitle, modifier = Modifier.padding(top = 20.dp, bottom = 10.dp))
        LazyVerticalGrid(
            GridCells.Fixed(4),
            contentPadding = PaddingValues(end = 40.dp, bottom = 60.dp, top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(22.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.focusRestorer(),
        ) {
            items(shown, key = { it.id }) { t ->
                PosterCard(t, open.title, onFocus = {}, Modifier.remembered(memory, "popular/${t.id}"), width = 119.dp, height = 172.dp, captioned = true)
            }
        }
    }
}

@Composable
private fun Results(r: SearchResults, stale: Boolean, discovering: Boolean, memory: FocusMemory, open: SearchOpen) {
    var note by remember(r.q) { mutableStateOf<String?>(null) }
    LazyColumn(
        Modifier.fillMaxSize().alpha(if (stale) 0.55f else 1f).testTag("search:results"),
        contentPadding = PaddingValues(top = 22.dp, bottom = 80.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        note?.let { n -> item("note") { Text(n, style = Look.Body.copy(color = Look.Text)) } }
        if (r.broadcasts.isNotEmpty()) item("broadcasts") {
            ResultRow("On TV", "broadcasts", r.broadcasts, { it.id }) { p ->
                val now = System.currentTimeMillis()
                val live = isOn(p.start, p.stop, now)
                BroadcastCard(p, live, Modifier.remembered(memory, "broadcasts/${p.id}")) {
                    if (live) open.channel(p.channelId) else note = "${p.title} starts ${dayAndTime(p.start, now)} on ${p.channelNumber} ${p.channelName}."
                }
            }
        }
        if (r.channels.isNotEmpty()) item("channels") {
            ResultRow("Channels", "channels", r.channels, { it.id }) { c ->
                LandscapeCard(c.asTile(), { open.channel(c.id) }, {}, Modifier.remembered(memory, "channels/${c.id}"), width = 190.dp, height = 107.dp)
            }
        }
        if (r.movies.isNotEmpty()) item("movies") {
            ResultRow("Movies", "movies", r.movies, { it.id }) { t -> PosterCard(t, open.title, {}, Modifier.remembered(memory, "movies/${t.id}"), captioned = true) }
        }
        if (r.shows.isNotEmpty()) item("shows") {
            ResultRow("TV Shows", "shows", r.shows, { it.id }) { t -> PosterCard(t, open.title, {}, Modifier.remembered(memory, "shows/${t.id}"), captioned = true) }
        }
        if (r.people.isNotEmpty()) item("people") {
            ResultRow("People", "people", r.people, { it.id }) { m -> PersonCircle(m.name, null, null, { open.person(m.id, m.name) }, Modifier.remembered(memory, "people/${m.id}")) }
        }
        if (discovering) item("discovering") { Text("Looking for more matches…", style = Look.Small) }
    }
}

@Composable
private fun <T> ResultRow(title: String, key: String, items: List<T>, id: (T) -> String, card: @Composable (T) -> Unit) {
    val shown = remember(items) { items.uniqueBy(id) }
    Column(Modifier.fillMaxWidth().testTag("results:$key")) {
        Text(title, style = Look.RowTitle, modifier = Modifier.padding(bottom = 8.dp))
        LazyRow(
            contentPadding = PaddingValues(end = 48.dp, top = 2.dp, bottom = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(Look.CardGap),
            modifier = Modifier.focusRestorer(),
        ) { items(shown, key = id) { card(it) } }
    }
}

/** A broadcast found by search: where it is on, and "On now" or when it starts. */
@Composable
private fun BroadcastCard(p: SearchProgramme, live: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Row(
        modifier.size(250.dp, 56.dp).clip(RoundedCornerShape(6.dp))
            .background(if (focused) Color.White else Color(0x1FFFFFFF))
            .clickable(source, null, onClick = onClick)
            .semantics { contentDescription = "${p.title}, channel ${p.channelNumber} ${p.channelName}" }
            .testTag("broadcast:${p.id}").padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChannelLogo(p.channelName, p.channelLogo, Modifier.size(40.dp, 30.dp), ink = if (focused) Look.Ink else Color.White)
        Column(Modifier.padding(start = 10.dp)) {
            val ink = if (focused) Look.Ink else Color.White
            Text(p.title, style = Look.Caption.copy(color = ink, fontSize = 12.sp), maxLines = 1, overflow = Look.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (live) LiveBadge(Modifier.padding(end = 6.dp))
                Text(if (live) "${p.channelNumber} ${p.channelName}" else "${dayAndTime(p.start, System.currentTimeMillis())} · ${p.channelNumber} ${p.channelName}",
                    style = Look.Small.copy(color = if (focused) Look.Ink.copy(alpha = 0.7f) else Look.Dim), maxLines = 1, overflow = Look.Ellipsis)
            }
        }
    }
}

/** A channel's logo, or its name in a box when it has none ([ink]: dark on a focused, white row). */
@Composable
internal fun ChannelLogo(name: String, logo: String?, modifier: Modifier = Modifier, ink: Color = Color.White) {
    Box(modifier, contentAlignment = Alignment.Center) {
        if (logo != null) AsyncImage(sized(logo, 64.dp, 40.dp), name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        else Text(name, style = Look.Small.copy(color = ink, fontSize = 9.sp), maxLines = 2, textAlign = TextAlign.Center, overflow = Look.Ellipsis)
    }
}

@Composable
internal fun LiveBadge(modifier: Modifier = Modifier) {
    Text("LIVE", style = Look.Small.copy(color = Color.White, fontSize = 8.sp), modifier = modifier.clip(RoundedCornerShape(3.dp)).background(Color(0xFFE5322D)).padding(horizontal = 4.dp, vertical = 0.dp))
}

/** A channel as a card: its logo, what it shows now. */
internal fun Channel.asTile() = Tile(id, MediaKind.CHANNEL, name, subtitle = now?.title, poster = now?.icon ?: logo, nowPlaying = now)

internal fun epochOf(iso: String): Long = runCatching { Instant.parse(iso).toEpochMilli() }
    .recoverCatching { java.time.OffsetDateTime.parse(iso).toInstant().toEpochMilli() }.getOrDefault(0L)

internal fun isOn(start: String, stop: String, now: Long) = epochOf(start) <= now && epochOf(stop) > now

/** "Today 8:30 PM", "Tomorrow 9:00 AM", "Sat 7:00 PM": the viewer's own clock. */
internal fun dayAndTime(iso: String, now: Long): String {
    val zone = java.time.ZoneId.systemDefault()
    val t = Instant.ofEpochMilli(epochOf(iso)).atZone(zone)
    val days = java.time.temporal.ChronoUnit.DAYS.between(Instant.ofEpochMilli(now).atZone(zone).toLocalDate(), t.toLocalDate())
    val day = when (days) { 0L -> "Today"; 1L -> "Tomorrow"; else -> t.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault()) }
    return "$day ${clockTime(t.toInstant().toEpochMilli())}"
}

internal fun clockTime(ms: Long): String =
    java.time.format.DateTimeFormatter.ofLocalizedTime(java.time.format.FormatStyle.SHORT).format(Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))

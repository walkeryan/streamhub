package com.streamhub.tv.feature.browse

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.MediaQuality
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.core.data.model.TitleRating
import com.streamhub.tv.core.data.model.TitleRecap
import com.streamhub.tv.core.data.model.RequestPhases
import com.streamhub.tv.core.data.model.RequestStates
import com.streamhub.tv.core.data.repo.isOpenRequest
import com.streamhub.tv.core.data.repo.requestOf
import com.streamhub.tv.core.data.repo.requestStatus
import java.util.Locale

/**
 * A title page: logo, info line, scores, synopsis and credits over the title's art and colour; the
 * round actions (Resume with its progress ring, Play from the start, My List, More); format chips;
 * seasons and episodes for a series; Cast & Crew (to a person page); More Like This. Play hands the
 * title to the native player exactly as the web app's bridge does ([BrowseActions.play]).
 */
@Composable
fun TitleScreen(
    vm: TitleViewModel,
    id: String,
    seed: Tile?,
    memory: FocusMemory,
    actions: BrowseActions,
    onOpen: (Tile) -> Unit,
    onPerson: (id: String?, name: String) -> Unit,
    onTitle: (String) -> Unit,
    refreshKey: Int = 0,
    active: Boolean = true,
) {
    LaunchedEffect(id) { vm.load(id, seed) }
    var lastRefresh by remember { mutableIntStateOf(refreshKey) }
    LaunchedEffect(refreshKey) { if (refreshKey != lastRefresh) { lastRefresh = refreshKey; vm.reload() } }
    val state by vm.state.collectAsStateWithLifecycle()
    TitleContent(state, memory, actions, onOpen, onPerson, onTitle, onSeason = vm::chooseSeason, active = active)
}

/** What Play does for this page: a film or episode plays itself; a series plays the episode to watch next. */
internal data class PlayTarget(val id: String, val label: String, val progress: Float?)

internal fun playTarget(d: TitleDetail, episodes: List<Tile>): PlayTarget? {
    fun pct(p: Double?) = p?.toFloat()?.let { if (it > 1f) it / 100f else it }
    if (d.kind == MediaKind.SHOW || d.kind == MediaKind.SERIES || d.kind == MediaKind.SEASON) {
        val next = episodes.firstOrNull { (pct(it.progressPct) ?: 0f) in 0.01f..0.95f }
            ?: episodes.firstOrNull { (pct(it.progressPct) ?: 0f) < 0.01f } ?: episodes.firstOrNull() ?: return null
        val p = pct(next.progressPct)?.takeIf { it in 0.01f..0.95f }
        val code = listOfNotNull(next.seasonNumber?.let { "S$it" }, next.episodeNumber?.let { "E$it" }).joinToString(" ")
        return PlayTarget(next.id, "${if (p != null) "Resume" else "Play"} ${code.ifBlank { next.title }}".trim(), p)
    }
    // A catalogue title no source has: there is nothing to play, so the page offers Request instead.
    if (d.id.startsWith("tmdb:") && d.sources.none { it.playableInApp }) return null
    val p = pct(d.progressPct)?.takeIf { it in 0.01f..0.97f } ?: d.runtimeMin?.takeIf { d.resumePositionMs > 0 }?.let { (d.resumePositionMs / 60_000f / it).coerceIn(0.01f, 0.97f) }
    return PlayTarget(d.id, if (p != null) "Resume" else "Play", p)
}

internal fun requestLabel(state: String?): String =
    if (state == RequestStates.DECLINED || state == RequestStates.FAILED) "Request again" else "Request"

/** What a title with nothing to play says under its buttons: how its request is doing, else that no source has it. */
internal fun unavailableNote(d: TitleDetail): String? {
    if (d.kind == MediaKind.CHANNEL) return null
    val request = requestOf(d.asTile())?.let(::requestStatus)
    return when {
        request != null && request.phase == RequestPhases.AVAILABLE -> "Available. It appears here after the next library sync."
        request != null -> "Request: ${request.label}"
        d.sources.any { it.playableInApp } -> null
        else -> "Not available from your sources."
    }
}

internal fun scoreLabel(r: TitleRating): String? {
    val value = if (r.max == 100.0 || r.source.startsWith("rt_")) "${r.value.toInt()}%" else String.format(Locale.US, "%.1f", r.value)
    val name = when (r.source) { "rt_critics" -> "Critics"; "rt_audience" -> "Audience"; "imdb" -> "IMDb"; "metacritic" -> "Metacritic"; "letterboxd" -> "Letterboxd"; "trakt" -> "Trakt"; "tmdb" -> "TMDB"; else -> return null }
    return "$name $value"
}

internal fun formatChips(q: MediaQuality?): List<String> {
    q ?: return emptyList()
    return listOfNotNull(
        when (q.resolution) { "4k" -> "4K"; "1080p" -> "HD 1080p"; "720p" -> "HD 720p"; "sd" -> "SD"; else -> null },
        when (q.dynamicRange) { "dolby_vision" -> "Dolby Vision"; "hdr10_plus" -> "HDR10+"; "hdr10" -> "HDR10"; "hlg" -> "HLG"; else -> null },
        when (q.audioChannels) { null -> null; 1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "${q.audioChannels} ch" },
        if (q.atmos == true) "Dolby Atmos" else null,
    )
}

internal fun creditLine(d: TitleDetail): String? {
    fun names(job: String) = d.crew.filter { it.job.equals(job, true) }.map { it.name }.distinct()
    names("Director").takeIf { it.isNotEmpty() }?.let { return "Directed by ${it.take(2).joinToString(", ")}" }
    names("Creator").takeIf { it.isNotEmpty() }?.let { return "Created by ${it.take(2).joinToString(", ")}" }
    return null
}

@Composable
internal fun TitleContent(
    state: TitleState,
    memory: FocusMemory,
    actions: BrowseActions,
    onOpen: (Tile) -> Unit,
    onPerson: (id: String?, name: String) -> Unit,
    onTitle: (String) -> Unit,
    onSeason: (Int) -> Unit,
    active: Boolean = true,
    moreOpenInitially: Boolean = false,
) {
    val d = state.detail
    val seed = state.seed
    var more by remember { mutableStateOf(moreOpenInitially) }
    var favorite by remember(d?.id) { mutableStateOf(d?.isFavorite ?: seed?.isFavorite ?: false) }
    val playFocus = remember { FocusRequester() }
    val target = d?.let { playTarget(it, state.episodes) }

    Box(Modifier.fillMaxSize().testTag("title")) {
        PageArt(d?.backdrop ?: seed?.backdrop ?: d?.parent?.show?.backdrop, artWidth = 0.7f, artHeight = 0.82f)
        Clock()
        LazyColumn(contentPadding = PaddingValues(bottom = 80.dp), verticalArrangement = Arrangement.spacedBy(20.dp), modifier = Modifier.fillMaxSize()) {
            item("header") {
                Column(Modifier.padding(start = Look.ContentStart + 6.dp, top = 40.dp).widthIn(max = 500.dp)) {
                    d?.parent?.show?.let { Text(it.title.uppercase(), style = Look.Info.copy(color = Look.Text, letterSpacing = 1.sp), modifier = Modifier.padding(bottom = 4.dp)) }
                    TitleMark(d?.title ?: seed?.title.orEmpty(), d?.logo ?: seed?.logo, maxHeight = 100.dp, maxWidth = 360.dp)
                    val episodeCode = if (d?.kind == MediaKind.EPISODE) listOfNotNull(d.seasonNumber?.let { "Season $it" }, d.episodeNumber?.let { "Episode $it" }).joinToString(" · ").ifBlank { null } else null
                    InfoLine(d?.year ?: seed?.year, d?.runtimeMin, d?.genres.orEmpty(), d?.contentRating, Modifier.padding(top = 12.dp), extra = listOfNotNull(episodeCode))
                    val scores = d?.ratings.orEmpty().mapNotNull(::scoreLabel)
                    if (scores.isNotEmpty()) Row(Modifier.padding(top = 8.dp).testTag("ratings"), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        scores.forEach { Text(it, style = Look.Info.copy(color = Look.Text)) }
                    }
                    Text(d?.overview ?: seed?.subtitle.orEmpty(), style = Look.Synopsis, maxLines = 4, overflow = Look.Ellipsis, modifier = Modifier.padding(top = 10.dp))
                    d?.let(::creditLine)?.let { Text(it, style = Look.Cast, modifier = Modifier.padding(top = 6.dp)) }
                    if (d != null && d.cast.isNotEmpty() && creditLine(d) == null) Text(d.cast.take(4).joinToString(", ") { it.name }, style = Look.Cast, maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                    state.error?.let { Text(it, style = Look.Body, modifier = Modifier.padding(top = 8.dp)) }

                    Row(Modifier.padding(top = 16.dp).focusRestorer().testTag("actions"), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (target != null) RoundButton(Icons.Play, target.label, { actions.play(target.id, null) }, Modifier.focusRequester(playFocus).remembered(memory, "play"), alwaysLabel = true, ring = target.progress)
                        else if (d != null && d.requestable && !isOpenRequest(d.requestState)) RoundButton(Icons.Plus, requestLabel(d.requestState), { actions.openWeb("/title/${android.net.Uri.encode(d.id)}") }, Modifier.focusRequester(playFocus).remembered(memory, "request").testTag("title-request"), alwaysLabel = true)
                        if (target?.progress != null) RoundButton(Icons.Restart, "Play from the start", { actions.play(target.id, 0) }, Modifier.remembered(memory, "restart"))
                        if (d != null) RoundButton(if (favorite) Icons.Check else Icons.Bookmark, if (favorite) "On My List" else "Add to My List", {
                            favorite = !favorite; actions.toggleFavorite(d.asTile(), favorite)
                        }, (if (target == null && !(d.requestable && !isOpenRequest(d.requestState))) Modifier.focusRequester(playFocus) else Modifier).remembered(memory, "favorite"))
                        if (d != null) RoundButton(Icons.More, "More", { more = true }, Modifier.remembered(memory, "more"))
                    }
                    if (d != null && target == null) unavailableNote(d)?.let { Text(it, style = Look.Info.copy(color = Look.Text), modifier = Modifier.padding(top = 12.dp).testTag("title-unavailable")) }
                    val chips = formatChips(d?.mediaQuality)
                    if (chips.isNotEmpty()) Row(Modifier.padding(top = 12.dp).testTag("formats"), horizontalArrangement = Arrangement.spacedBy(6.dp)) { chips.forEach { Chip(it) } }
                }
            }
            if (d != null && d.seasons.size > 1) item("seasons") {
                LazyRow(contentPadding = PaddingValues(start = Look.ContentStart), horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.focusRestorer().testTag("seasons")) {
                    itemsIndexed(d.seasons, key = { _, s -> s.id }) { i, s -> Pill(s.title, i == state.seasonIndex, { onSeason(i) }, Modifier.remembered(memory, "season/${s.id}")) }
                }
            }
            if (state.episodes.isNotEmpty() && d?.kind != MediaKind.EPISODE) item("episodes") {
                CardRow(d?.seasons?.getOrNull(state.seasonIndex)?.title ?: "Episodes", "episodes", state.episodes.map { e ->
                    e.copy(subtitle = listOfNotNull(listOfNotNull(e.seasonNumber?.let { "S$it" }, e.episodeNumber?.let { "E$it" }).joinToString(" ").ifBlank { null }, e.runtimeMin?.let(::runtime)).joinToString(" · ").ifBlank { e.subtitle })
                }, CardLayout.Landscape, memory, onFocus = {}, onOpen = { actions.play(it.id, null) })
            }
            val recap = state.recap
            if (d != null && hasRecap(d.kind) && recapWorthShowing(recap, d.overview)) item("recap") { FullPlot(recap!!, memory) }
            if (d != null && d.cast.isNotEmpty()) item("cast") {
                Column {
                    Text("Cast & Crew", style = Look.RowTitle, modifier = Modifier.padding(start = Look.ContentStart, bottom = 8.dp))
                    LazyRow(contentPadding = PaddingValues(start = Look.ContentStart, end = 48.dp), horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.focusRestorer().testTag("cast")) {
                        items(d.cast, key = { it.name + (it.character ?: "") }) { c ->
                            PersonCircle(c.name, c.character, c.photo, { onPerson(c.id, c.name) }, Modifier.remembered(memory, "cast/${c.name}"))
                        }
                    }
                }
            }
            if (state.similar.isNotEmpty()) item("similar") {
                CardRow("More Like This", "similar", state.similar, CardLayout.Poster, memory, onFocus = {}, onOpen = onOpen)
            }
        }

        AnimatedVisibility(more, Modifier.align(Alignment.CenterEnd), enter = fadeIn(tween(120)) + slideInHorizontally(tween(180)) { it / 4 }, exit = fadeOut(tween(100)) + slideOutHorizontally(tween(140)) { it / 4 }) {
            if (d != null) MoreActions(d, target, favorite, onClose = { more = false; runCatching { memory.request("more") } }, onChoose = { action ->
                more = false
                when (action) {
                    MoreAction.FromStart -> target?.let { actions.play(it.id, 0) }
                    MoreAction.MyList -> { favorite = !favorite; actions.toggleFavorite(d.asTile(), favorite) }
                    MoreAction.GoToShow -> d.parent?.show?.let { onTitle(it.id) }
                    MoreAction.WatchTogether, MoreAction.Request, MoreAction.FullPage -> actions.openWeb("/title/${android.net.Uri.encode(d.id)}")
                }
            })
        }
    }

    BackHandler(enabled = more) { more = false; memory.request("more") }
    LaunchedEffect(d != null, active) {
        if (!active || d == null || more) return@LaunchedEffect
        withFrameNanos { }
        if (!memory.restore()) runCatching { playFocus.requestFocus() }
    }
}

/** A film or an episode has a full plot of its own; a series or a season does not. */
internal fun hasRecap(kind: MediaKind): Boolean = kind == MediaKind.MOVIE || kind == MediaKind.VOD || kind == MediaKind.EPISODE

/** Whether the recap adds anything over the synopsis the page already shows. */
internal fun recapWorthShowing(recap: TitleRecap?, overview: String?): Boolean {
    if (recap == null || !recap.available || recap.paragraphs.isEmpty()) return false
    fun flat(s: String) = s.replace(Regex("\\s+"), " ").trim()
    return flat(recap.paragraphs.joinToString(" ")) != flat(overview.orEmpty())
}

/** "From Wikipedia · Article · CC BY-SA 4.0": the credit Wikipedia text is shown with (the TV opens no links). */
internal fun recapCredit(recap: TitleRecap): String? {
    val label = recap.sourceLabel ?: return null
    return listOfNotNull(if (recap.source == "wikipedia") "From Wikipedia" else "From $label", recap.sourceTitle, recap.license).joinToString(" · ")
}

/**
 * Full plot: the film's or episode's whole story, spoilers included, behind a button so nobody reads it by
 * accident; nothing of it is composed until the button is pressed. Each paragraph is a stop for the remote,
 * so Down reads on through a long plot and the page scrolls with it; Up goes back to the button.
 */
@Composable
internal fun FullPlot(recap: TitleRecap, memory: FocusMemory) {
    var open by rememberSaveable(recap.id) { mutableStateOf(false) }
    Column(Modifier.padding(start = Look.ContentStart, end = 80.dp).testTag("recap")) {
        Row(verticalAlignment = Alignment.Bottom) {
            Text("Full plot", style = Look.RowTitle)
            if (!open) Text("Contains spoilers", style = Look.Small, modifier = Modifier.padding(start = 10.dp, bottom = 1.dp))
        }
        RevealButton(open, { open = !open }, Modifier.padding(top = 10.dp).remembered(memory, "recap"))
        if (open) Column(Modifier.padding(top = 14.dp).widthIn(max = 640.dp).testTag("recap:body"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            recap.paragraphs.forEachIndexed { i, text -> PlotParagraph(text, Modifier.testTag("recap:p$i")) }
            recapCredit(recap)?.let { Text(it, style = Look.Small, modifier = Modifier.padding(start = 15.dp, top = 2.dp).testTag("recap:credit")) }
        }
    }
}

@Composable
private fun RevealButton(open: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val ink = if (focused) Look.Ink else Color.White
    val label = if (open) "Hide full plot" else "Show full plot (spoilers)"
    Row(
        modifier.clip(CircleShape).background(if (focused) Color.White else Color(0x52000000))
            .border(1.dp, if (focused) Color.Transparent else Color(0x38FFFFFF), CircleShape)
            .clickable(source, null, onClick = onClick)
            .semantics { contentDescription = label; stateDescription = if (open) "Shown" else "Hidden" }
            .testTag("recap:toggle").padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Image(if (open) Icons.ChevronUp else Icons.Eye, null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(ink))
        Text(label, style = Look.Tab.copy(color = ink, fontSize = 13.sp))
    }
}

/** One paragraph of the plot: focusable so the remote can read down a long one; a white bar marks it. */
@Composable
private fun PlotParagraph(text: String, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Text(
        text,
        style = Look.Body.copy(color = if (focused) Color.White else Look.Muted, fontSize = 14.sp, lineHeight = 21.sp),
        modifier = modifier.focusable(interactionSource = source)
            .drawBehind { if (focused) drawRect(Color.White, size = Size(3.dp.toPx(), size.height)) }
            .padding(start = 15.dp),
    )
}

enum class MoreAction { FromStart, MyList, GoToShow, WatchTogether, Request, FullPage }

/** ⋯ More: a near-black panel at the right edge with the title's other actions. Back or Left closes it. */
@Composable
private fun MoreActions(d: TitleDetail, target: PlayTarget?, favorite: Boolean, onClose: () -> Unit, onChoose: (MoreAction) -> Unit) {
    val first = remember { FocusRequester() }
    Column(
        Modifier.fillMaxHeight().width(300.dp).background(Look.Panel).padding(horizontal = 18.dp, vertical = 34.dp).testTag("more-actions")
            .onPreviewKeyEvent { e -> if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionLeft) { onClose(); true } else false },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("More Actions", style = Look.Heading, modifier = Modifier.padding(start = 10.dp, bottom = 12.dp))
        val items = buildList {
            if (target != null) add(Triple(MoreAction.FromStart, Icons.Restart, "Play from the beginning"))
            add(Triple(MoreAction.MyList, if (favorite) Icons.Check else Icons.Bookmark, if (favorite) "Remove from My List" else "Add to My List"))
            if (d.parent?.show != null) add(Triple(MoreAction.GoToShow, Icons.Tv, "Go to ${d.parent!!.show!!.title}"))
            if (target != null) add(Triple(MoreAction.WatchTogether, Icons.People, "Watch together"))
            if (d.requestable && target != null && !isOpenRequest(d.requestState)) add(Triple(MoreAction.Request, Icons.Plus, "Request missing seasons"))
            add(Triple(MoreAction.FullPage, Icons.Info, "Sources, audio and requests"))
        }
        items.forEachIndexed { i, (action, icon, label) ->
            PanelItem(icon, label, { onChoose(action) }, if (i == 0) Modifier.focusRequester(first) else Modifier)
        }
    }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
}

@Composable
internal fun PanelItem(icon: ImageVector, label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val ink = if (focused) Look.Ink else Color.White
    Row(
        modifier.fillMaxWidth().height(38.dp).clip(RoundedCornerShape(10.dp)).background(if (focused) Color.White else Color.Transparent)
            .clickable(source, null, onClick = onClick).semantics { contentDescription = label }.testTag("panel:$label").padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Image(icon, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(ink))
        Text(label, style = Look.Menu.copy(color = ink, fontSize = 13.sp), maxLines = 1, overflow = Look.Ellipsis)
    }
}

@Composable
internal fun Pill(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Text(
        label, style = Look.Tab.copy(color = if (focused) Look.Ink else Color.White),
        modifier = modifier.clip(CircleShape).background(if (focused) Color.White else if (selected) Color(0x33FFFFFF) else Color.Transparent)
            .border(1.dp, if (selected && !focused) Color.White.copy(alpha = 0.8f) else Color.Transparent, CircleShape)
            .clickable(source, null, onClick = onClick).testTag("pill:$label").padding(horizontal = 12.dp, vertical = 5.dp),
    )
}

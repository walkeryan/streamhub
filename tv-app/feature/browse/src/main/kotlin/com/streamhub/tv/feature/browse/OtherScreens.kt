package com.streamhub.tv.feature.browse

import android.util.Log
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.metrics.performance.JankStats
import androidx.metrics.performance.PerformanceMetricsState
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.PersonCredit
import com.streamhub.tv.core.data.model.Tile

internal fun PersonCredit.asTile() = Tile(id, if (kind == "tv") MediaKind.SHOW else MediaKind.MOVIE, title, subtitle = roles.firstOrNull(), year = year, poster = poster, backdrop = backdrop)

/** A person of a cast: photo, name, what they are known for, born; their films and series below. */
@Composable
fun PersonScreen(vm: PersonViewModel, id: String?, name: String, memory: FocusMemory, onOpen: (String) -> Unit, active: Boolean = true) {
    LaunchedEffect(id, name) { vm.load(id, name) }
    val state by vm.state.collectAsStateWithLifecycle()
    PersonContent(state, name, memory, onOpen, active)
}

@Composable
internal fun PersonContent(state: PersonState, name: String, memory: FocusMemory, onOpen: (String) -> Unit, active: Boolean = true) {
    val p = state.page
    val credits = p?.credits.orEmpty().map { it.asTile() }
    Box(Modifier.fillMaxSize().background(Brush2.page).testTag("person")) {
        Clock()
        LazyColumn(contentPadding = PaddingValues(top = 40.dp, bottom = 80.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
            item("head") {
                Row(Modifier.padding(start = Look.ContentStart + 6.dp), horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                    Box(Modifier.size(150.dp, 200.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF2A2E37))) {
                        p?.photo?.let { AsyncImage(sized(it, 150.dp, 200.dp), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                    }
                    Column(Modifier.widthIn(max = 520.dp)) {
                        Text(p?.name ?: name, style = Look.Heading.copy(fontSize = Look.Heading.fontSize * 1.3f))
                        p?.department?.let { Text(if (it == "Acting") "Actor" else it, style = Look.Info, modifier = Modifier.padding(top = 2.dp)) }
                        listOfNotNull(p?.birthday?.let { "Born $it" }, p?.birthplace).joinToString(" · ").takeIf { it.isNotBlank() }?.let {
                            Text(it, style = Look.Info, modifier = Modifier.padding(top = 10.dp))
                        }
                        p?.biography?.takeIf { it.isNotBlank() }?.let { Text(it, style = Look.Body, maxLines = 5, overflow = Look.Ellipsis, modifier = Modifier.padding(top = 10.dp)) }
                        state.error?.let { Text(it, style = Look.Body, modifier = Modifier.padding(top = 10.dp)) }
                    }
                }
            }
            if (credits.isNotEmpty()) item("credits") {
                CardRow("Movies & Shows", "credits", credits, CardLayout.Poster, memory, onFocus = {}, onOpen = { onOpen(it.id) })
            }
        }
    }
    LaunchedEffect(credits.isNotEmpty(), active) {
        if (!active || credits.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        if (!memory.restore()) memory.request("credits/${credits.first().id}")
    }
}

/** A library (Movies, TV Shows): every title, a grid of posters, a page loaded at a time as focus nears the end. */
@Composable
fun LibraryScreen(vm: LibraryViewModel, section: String, label: String, memory: FocusMemory, onOpen: (Tile) -> Unit, active: Boolean = true) {
    LaunchedEffect(section) { vm.load(section) }
    val state by vm.state.collectAsStateWithLifecycle()
    LibraryContent(state, label, memory, onOpen, onNearEnd = vm::more, active = active)
}

@Composable
internal fun LibraryContent(state: LibraryState, label: String, memory: FocusMemory, onOpen: (Tile) -> Unit, onNearEnd: () -> Unit, active: Boolean = true) {
    Box(Modifier.fillMaxSize().background(Brush2.page).testTag("library")) {
        Clock()
        Column {
            Text(label, style = Look.Heading, modifier = Modifier.padding(start = Look.ContentStart, top = 20.dp, bottom = 12.dp))
            state.error?.takeIf { state.tiles.isEmpty() }?.let { Text(it, style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart)) }
            LazyVerticalGrid(
                GridCells.Adaptive(Look.PosterW + 4.dp),
                contentPadding = PaddingValues(start = Look.ContentStart, end = 40.dp, bottom = 60.dp, top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
                modifier = Modifier.testTag("grid"),
            ) {
                itemsIndexed(state.tiles, key = { _, t -> t.id }) { i, t ->
                    PosterCard(t, onOpen, onFocus = { if (i >= state.tiles.size - 18) onNearEnd() }, Modifier.remembered(memory, "grid/${t.id}"), captioned = true)
                }
            }
        }
    }
    LaunchedEffect(state.tiles.isNotEmpty(), active) {
        if (!active || state.tiles.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        if (!memory.restore()) memory.request("grid/${state.tiles.first().id}")
    }
}

internal object Brush2 {
    val page = androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color(0xFF1B1E26), Look.Page))
}

/**
 * Frame timing while native browsing shows: JankStats (androidx.metrics) reports every frame with the
 * screen as its state; janky frames are counted in [BrowsePerf] and logged (tag `StreamHubJank`), so a
 * run on a TV with `adb logcat -s StreamHubJank` shows how smooth each screen is.
 */
@Composable
internal fun JankStatsHook(screen: String) {
    val view = LocalView.current
    DisposableEffect(view) {
        val stats = runCatching {
            JankStats.createAndTrack(view.rootView.let { (it.context as? android.app.Activity)?.window ?: return@runCatching null }) { frame ->
                BrowsePerf.record(frame.frameDurationUiNanos, frame.isJank, frame.states.firstOrNull { it.key == "screen" }?.value)
            }
        }.getOrNull()
        onDispose { stats?.isTrackingEnabled = false }
    }
    DisposableEffect(view, screen) {
        val holder = runCatching { PerformanceMetricsState.getHolderForHierarchy(view as View) }.getOrNull()
        holder?.state?.putState("screen", screen)
        onDispose { holder?.state?.removeState("screen") }
    }
}

/** Frame counts of native browsing since start, by screen. */
object BrowsePerf {
    data class Counts(var frames: Long = 0, var janky: Long = 0, var worstNanos: Long = 0)
    private val byScreen = HashMap<String, Counts>()

    @Synchronized fun record(nanos: Long, jank: Boolean, screen: String?) {
        val c = byScreen.getOrPut(screen ?: "?") { Counts() }
        c.frames++; if (jank) c.janky++; if (nanos > c.worstNanos) c.worstNanos = nanos
        if (jank) Log.d("StreamHubJank", "jank on ${screen ?: "?"}: ${nanos / 1_000_000} ms (${c.janky}/${c.frames})")
    }

    @Synchronized fun snapshot(): Map<String, Counts> = byScreen.mapValues { it.value.copy() }
}

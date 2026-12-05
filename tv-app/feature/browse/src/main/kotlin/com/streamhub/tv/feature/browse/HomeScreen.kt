package com.streamhub.tv.feature.browse

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.ui.focus.PivotScroll
import kotlinx.coroutines.launch

/**
 * Home: the section pills, the hero for the focused title over its artwork and colour, and the hub's
 * rows below (Continue Watching first). The hero follows focus once it rests (see [HomeViewModel.focus]);
 * art and colour crossfade. Rows scroll a row at a time; the focused card keeps the row's start.
 */
@Composable
fun HomeScreen(
    vm: HomeViewModel,
    memory: FocusMemory,
    tab: HomeTab,
    onTab: (HomeTab) -> Unit,
    onOpen: (Tile) -> Unit,
    refreshKey: Int = 0,
    active: Boolean = true,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(tab) { if (state.tab != tab) vm.select(tab) }
    var lastRefresh by remember { mutableIntStateOf(refreshKey) }
    LaunchedEffect(refreshKey) { if (refreshKey != lastRefresh) { lastRefresh = refreshKey; vm.refresh() } }
    HomeContent(state, vm, memory, onTab = { onTab(it); vm.select(it) }, onOpen = onOpen, active = active)
}

@Composable
internal fun HomeContent(
    state: HomeState,
    vm: HomeViewModel?,
    memory: FocusMemory,
    onTab: (HomeTab) -> Unit,
    onOpen: (Tile) -> Unit,
    active: Boolean = true,
    heroOverride: HeroState? = null,
) {
    val heroState = heroOverride ?: vm?.hero?.collectAsStateWithLifecycle()?.value ?: HeroState()
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var focusedRow by remember { mutableIntStateOf(0) }

    Box(Modifier.fillMaxSize().testTag("home")) {
        PageArt(heroState.tile?.let { it.backdrop ?: it.poster })
        Clock()
        Column(Modifier.fillMaxSize()) {
            Tabs(state.tab, onTab, Modifier.padding(start = Look.ContentStart, top = 16.dp))
            HeroText(heroState.tile, heroState.detail, Modifier.padding(top = 14.dp).height(198.dp))
            when {
                state.rows.isEmpty() && state.error != null -> Text(state.error, style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart, top = 12.dp))
                state.rows.isEmpty() && !state.loading -> Text("Nothing here yet.", style = Look.Body, modifier = Modifier.padding(start = Look.ContentStart, top = 12.dp))
                else -> PivotScroll(28.dp) {
                    LazyColumn(state = listState, contentPadding = PaddingValues(top = 6.dp, bottom = 120.dp), verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth().weight(1f).testTag("rows")) {
                        itemsIndexed(state.rows, key = { _, r -> r.id }, contentType = { _, r -> r.layout }) { i, row ->
                            CardRow(row.title, row.id, row.tiles, row.layout, memory, onFocus = { focusedRow = i; vm?.focus(it) }, onOpen = onOpen)
                        }
                    }
                }
            }
        }
    }

    // Back from a lower row goes to the first row (as the reference does) before it leaves Home.
    BackHandler(enabled = active && focusedRow > 0) {
        scope.launch {
            listState.scrollToItem(0)
            withFrameNanos { }
            state.rows.firstOrNull()?.let { r -> r.tiles.firstOrNull()?.let { memory.request("${r.id}/${it.id}") } }
            focusedRow = 0
        }
    }
    // First focus: the last card focused, else the first card of the first row.
    LaunchedEffect(state.rows.isNotEmpty(), active) {
        if (!active || state.rows.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        if (!memory.restore()) state.rows.first().tiles.firstOrNull()?.let { memory.request("${state.rows.first().id}/${it.id}") }
    }
}

@Composable
private fun Tabs(current: HomeTab, onTab: (HomeTab) -> Unit, modifier: Modifier = Modifier) {
    // The tabs sit together in a faint dark pill, as the reference's do.
    Row(modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.22f)).padding(3.dp).testTag("tabs"), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        HomeTab.entries.forEach { t ->
            val source = remember { MutableInteractionSource() }
            val focused by source.collectIsFocusedAsState()
            Text(
                t.label,
                style = Look.Tab.copy(color = if (focused) Look.Ink else Color.White),
                modifier = Modifier.clip(CircleShape)
                    .background(if (focused) Color.White else Color.Transparent)
                    .border(1.2.dp, if (t == current && !focused) Color.White.copy(alpha = 0.85f) else Color.Transparent, CircleShape)
                    .clickable(source, null) { onTab(t) }
                    .semantics { contentDescription = "Tab ${t.label}" }
                    .testTag("tab:${t.name}")
                    .padding(horizontal = 11.dp, vertical = 4.dp),
            )
        }
    }
}


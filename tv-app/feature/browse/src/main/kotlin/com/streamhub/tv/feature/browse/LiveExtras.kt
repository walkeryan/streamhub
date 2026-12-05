package com.streamhub.tv.feature.browse

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.LanguageNames
import com.streamhub.tv.core.data.model.Programme
import com.streamhub.tv.core.ui.components.ShTextField

/** What Live TV's Options panel changes; the view model answers. */
internal class LiveOptionActions(
    val onScheduledOnly: (Boolean) -> Unit = {},
    val onLanguage: (String) -> Unit = {},
    val onCountry: (String) -> Unit = {},
    val onSource: (String) -> Unit = {},
    val onLineup: () -> Unit = {},
    val onClear: () -> Unit = {},
)

/** What the channel lineup editor's rows do. */
internal class LineupActions(
    val onSearch: (String) -> Unit = {},
    val onTab: (Boolean) -> Unit = {},
    val onSelect: (String?) -> Unit = {},
    val onAct: (String) -> Unit = {},
    val onPage: (Int) -> Unit = {},
    val onAskReset: (Boolean) -> Unit = {},
    val onReset: () -> Unit = {},
    val onClose: () -> Unit = {},
) {
    fun copyWith(onClose: () -> Unit) = LineupActions(onSearch, onTab, onSelect, onAct, onPage, onAskReset, onReset, onClose)
}

/**
 * Beside the pills: Now (the guide back to the current half hour), Search and Options, then how many
 * channels are listed and what Options changed from the usual. A search in force shows as a chip that
 * clears it.
 */
@Composable
internal fun LiveToolbar(
    state: LiveState,
    modifier: Modifier,
    onNow: (() -> Unit)?,
    onSearch: () -> Unit,
    onOptions: () -> Unit,
    onClearSearch: () -> Unit,
    searchFocus: FocusRequester,
    optionsFocus: FocusRequester,
) {
    Row(modifier.testTag("live:toolbar"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onNow != null) GlassChip("Now", onNow, Modifier.testTag("live:now"), description = "Back to now")
        GlassChip("Search", onSearch, Modifier.focusRequester(searchFocus).testTag("live:search"), icon = Icons.Search, selected = state.query.isNotBlank())
        GlassChip("Options", onOptions, Modifier.focusRequester(optionsFocus).testTag("live:options"), icon = Icons.Settings, selected = state.options.notes(state.view).isNotEmpty())
        if (state.query.isNotBlank()) GlassChip("“${state.query}”", onClearSearch, Modifier.testTag("live:clear-search"), trailing = Icons.Close, selected = true, description = "Clear search ${state.query}")
        val facts = listOfNotNull(state.total?.let { "$it channel${if (it == 1) "" else "s"}" }) + state.options.notes(state.view)
        if (facts.isNotEmpty()) Text(facts.joinToString(" · "), style = Look.Small, maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.testTag("live:facts"))
    }
}

/**
 * Live TV's Options, as the web app's options sheet: which channels the guide lists, the language,
 * region and source (each only where there is a choice), and the channel lineup editor.
 */
@Composable
internal fun LiveOptionsDrawer(state: LiveState, a: LiveOptionActions, onLineup: () -> Unit, onClose: () -> Unit) {
    val o = state.options
    val first = remember { FocusRequester() }
    var firstUsed = false
    fun firstOnce(): Modifier = if (firstUsed) Modifier else { firstUsed = true; Modifier.focusRequester(first) }
    SideDrawer("Options", onClose, first, tag = "live-options", subtitle = "Saved to this profile on every device") {
        o.error?.let { DrawerNote(it, Danger) }
        if (state.view == LiveView.Guide) {
            DrawerSection("Guide lists")
            DrawerChoice("Channels with schedules", o.scheduledOnly, { a.onScheduledOnly(true) }, firstOnce().testTag("options:scheduled"))
            DrawerChoice("All channels", !o.scheduledOnly, { a.onScheduledOnly(false) }, Modifier.testTag("options:all-channels"))
        }
        if (o.languageOffered) {
            DrawerSection("Language")
            if (o.mine.isNotEmpty()) DrawerChoice("My languages", o.saved.language == "mine", { a.onLanguage("mine") }, firstOnce().testTag("options:lang:mine"),
                detail = o.mine.joinToString(", ") { LanguageNames.of(it) }.take(28))
            DrawerChoice("All languages", o.saved.language == "all" || o.saved.language.isBlank(), { a.onLanguage("all") }, firstOnce().testTag("options:lang:all"))
            o.languages.forEach { l ->
                DrawerChoice(LanguageNames.of(l.code).ifBlank { l.name }, o.saved.language == l.code, { a.onLanguage(l.code) }, Modifier.testTag("options:lang:${l.code}"),
                    detail = l.count.takeIf { it > 0 }?.toString())
            }
        }
        if (o.regionOffered) {
            DrawerSection("Region")
            listOf("US" to "United States", "all" to "All regions", "und" to "Unknown region").forEach { (code, label) ->
                DrawerChoice(label, o.saved.country == code, { a.onCountry(code) }, firstOnce().testTag("options:region:$code"))
            }
        }
        if (o.sourceOffered) {
            DrawerSection("Source")
            DrawerChoice("All sources", o.saved.source.isBlank(), { a.onSource("") }, firstOnce().testTag("options:source:all"))
            o.sources.forEach { s -> DrawerChoice(s.name, o.saved.source == s.id, { a.onSource(s.id) }, Modifier.testTag("options:source:${s.id}")) }
        }
        DrawerDivider()
        DrawerAction("My channel lineup", onLineup, firstOnce().testTag("options:lineup"), chevron = true)
        DrawerNote("Reorder channels or hide the ones this profile never watches.")
        if (o.notes(state.view).isNotEmpty() || state.filter != LiveFilter()) DrawerAction("Reset filters", a.onClear, Modifier.testTag("options:clear"))
        DrawerAction("Done", onClose, Modifier.testTag("options:done"))
    }
}

/** Channel search: a name or a number, over every channel of the scope (the guide lists the matches). */
@Composable
internal fun LiveSearchDrawer(query: String, onSearch: (String) -> Unit, onClose: () -> Unit) {
    val first = remember { FocusRequester() }
    var text by remember { mutableStateOf(query) }
    SideDrawer("Search channels", onClose, first, tag = "live-search", leftCloses = false, subtitle = "A channel's name or number") {
        ShTextField(
            text, { text = it.take(80); onSearch(text) }, "Channel", Modifier.fillMaxWidth().padding(horizontal = 6.dp).focusRequester(first).testTag("search:field"),
            placeholder = "Name or number", imeAction = ImeAction.Search, onImeAction = onClose,
        )
        if (text.isNotEmpty()) DrawerAction("Clear", { text = ""; onSearch("") }, Modifier.testTag("search:clear"))
        DrawerAction("Done", onClose, Modifier.testTag("search:done"))
    }
}

/**
 * "My channel lineup": this profile's order and hidden channels, a page at a time. OK on a channel
 * selects it and opens its moves beneath it; Hidden lists what can be shown again.
 */
@Composable
internal fun LineupDrawer(s: LineupModel.State, a: LineupActions) {
    val first = remember { FocusRequester() }
    val selectedRow = remember { FocusRequester() }
    var wasBusy by remember { mutableStateOf(false) }
    SideDrawer("My channel lineup", a.onClose, first, tag = "lineup", width = 380.dp, leftCloses = false, focusKey = s.hidden to s.page,
        subtitle = "Changes apply to this profile's guide on every device") {
        ShTextField(s.term, a.onSearch, "Find", Modifier.fillMaxWidth().padding(horizontal = 6.dp).testTag("lineup:find"),
            placeholder = "Name or number", imeAction = ImeAction.Done)
        DrawerChoice("Visible", !s.hidden, { a.onTab(false) }, Modifier.focusRequester(first).testTag("lineup:visible"))
        DrawerChoice("Hidden", s.hidden, { a.onTab(true) }, Modifier.testTag("lineup:hidden"))
        s.error?.let { DrawerNote(it, Danger, Modifier.testTag("lineup:error")) }
        DrawerDivider()
        if (s.loading && s.rows.isEmpty()) DrawerNote("Loading…")
        else if (s.rows.isEmpty()) DrawerNote(if (s.hidden) "No hidden channels." else "No channels match.", modifier = Modifier.testTag("lineup:empty"))
        s.rows.forEachIndexed { i, c ->
            val chosen = s.selected == c.id
            DrawerChoice("${c.number}  ${c.name}", chosen, { a.onSelect(c.id) }, (if (chosen) Modifier.focusRequester(selectedRow) else Modifier).testTag("lineup:row:${c.id}"),
                enabled = !s.busy)
            if (chosen) {
                if (s.hidden) DrawerAction("Show this channel", { a.onAct("show") }, Modifier.padding(start = 18.dp).testTag("lineup:show"), enabled = !s.busy)
                else {
                    val atTop = s.page == 0 && i == 0
                    DrawerAction("Move to top", { a.onAct("top") }, Modifier.padding(start = 18.dp).testTag("lineup:top"), enabled = !s.busy && !atTop)
                    DrawerAction("Move up", { a.onAct("up") }, Modifier.padding(start = 18.dp).testTag("lineup:up"), enabled = !s.busy && !atTop)
                    DrawerAction("Move down", { a.onAct("down") }, Modifier.padding(start = 18.dp).testTag("lineup:down"), enabled = !s.busy)
                    DrawerAction("Hide this channel", { a.onAct("hide") }, Modifier.padding(start = 18.dp).testTag("lineup:hide"), enabled = !s.busy, danger = true)
                }
            }
        }
        if (s.pages > 1) {
            DrawerDivider()
            if (s.page > 0) DrawerAction("Previous page", { a.onPage(-1) }, Modifier.testTag("lineup:prev"))
            if (s.page < s.pages - 1) DrawerAction("Next page", { a.onPage(1) }, Modifier.testTag("lineup:next"), detail = "Page ${s.page + 1} of ${s.pages}")
        }
        DrawerDivider()
        DrawerAction("Restore default lineup", { a.onAskReset(true) }, Modifier.testTag("lineup:reset"), danger = true, enabled = !s.busy)
        DrawerAction("Done", a.onClose, Modifier.testTag("lineup:done"))
    }
    // A move keeps the channel selected; a hide or show takes it off the page: focus goes back to the top.
    LaunchedEffect(s.busy) {
        if (wasBusy && !s.busy) { if (s.selected != null) selectedRow.requestFocusSafely() else first.requestFocusSafely() }
        wasBusy = s.busy
    }
}

/**
 * What can be done with a programme (OK on one ahead or aired, OK held or Menu on anything): watch it
 * live, start it over or resume it, watch an aired one from the start (catch-up), record it, open the
 * Record panel, and add or remove the channel from Favorites.
 */
@Composable
internal fun ProgrammeDetails(
    channel: Channel,
    cell: GuideCell?,
    now: Long,
    canRecord: Boolean,
    recording: String?,
    favorite: Boolean,
    entries: List<EntryChoice>,
    onWatch: () -> Unit,
    onEntry: (EntryChoice) -> Unit,
    onCatchup: (Programme) -> Unit,
    onRecord: () -> Unit,
    onMore: (Programme) -> Unit,
    onFavorite: () -> Unit,
    onClose: () -> Unit,
) {
    val first = remember { FocusRequester() }
    val p = cell?.programme
    val onNow = cell == null || cell.onAt(now)
    val aired = cell != null && cell.stop <= now
    val ahead = cell != null && cell.start > now
    val facts = listOfNotNull(
        cell?.let { "${dayAndTime(it.programme.start, now)} – ${clockTime(it.stop)}" },
        "${channel.number} ${channel.name}",
        p?.category,
    ).joinToString(" · ")
    val catchup = aired && p?.catchupAvailable == true
    val recordable = canRecord && p != null && !aired
    // The first row is the likeliest: watch what is on, record what is ahead, watch an aired one from its start.
    val firstRow = when {
        onNow -> "watch"
        catchup -> "catchup"
        recordable && recording == null -> "record"
        recordable -> "more"
        else -> "favorite"
    }
    fun f(row: String): Modifier = if (row == firstRow) Modifier.focusRequester(first) else Modifier
    SideDrawer(p?.title ?: channel.name, onClose, first, tag = "programme-details", subtitle = facts, width = 360.dp, focusKey = recording) {
        recording?.let { DrawerNote(recordingLabel(it), Danger, Modifier.testTag("details:recording")) }
        p?.description?.let { DrawerNote(it.take(320) + if (it.length > 320) "…" else "") }
        if (onNow) {
            DrawerAction("Watch live", onWatch, f("watch").testTag("details:watch"))
            entries.forEach { e -> DrawerAction(e.label, { onEntry(e) }, Modifier.testTag(if (e.start) "details:start-over" else "details:resume")) }
        }
        if (catchup) DrawerAction("Watch from the start", { onCatchup(p!!) }, f("catchup").testTag("details:catchup"))
        else if (aired) DrawerNote("Catch-up is not available for this programme.")
        if (recordable && recording == null && ahead) DrawerAction("Record", onRecord, f("record").testTag("details:record"))
        if (recordable) DrawerAction("Recording options", { onMore(p!!) }, f("more").testTag("details:more"), chevron = true)
        DrawerAction(if (favorite) "Remove from Favorites" else "Add to Favorites", onFavorite, f("favorite").testTag("details:favorite"))
        DrawerAction("Close", onClose, Modifier.testTag("details:close"))
    }
}

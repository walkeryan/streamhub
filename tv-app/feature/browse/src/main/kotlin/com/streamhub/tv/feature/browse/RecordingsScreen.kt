package com.streamhub.tv.feature.browse

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusRestorer
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.Recording
import com.streamhub.tv.core.data.model.RecordingRule
import com.streamhub.tv.core.data.model.RecordingStates
import com.streamhub.tv.core.data.repo.recordingStateLabel
import com.streamhub.tv.core.data.repo.teamsLabel
import com.streamhub.tv.core.ui.components.ShTextField

@Composable
fun RecordingsScreen(
    vm: RecordingsViewModel,
    memory: FocusMemory,
    actions: BrowseActions,
    onGuide: () -> Unit,
    refreshKey: Int = 0,
    active: Boolean = true,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    var lastRefresh by remember { mutableIntStateOf(refreshKey) }
    LaunchedEffect(refreshKey) { if (refreshKey != lastRefresh) { lastRefresh = refreshKey; vm.refresh() } }
    RecordingsContent(
        state, memory, active,
        RecordingsActions(
            onTab = vm::tab, onPlay = { r -> actions.play("rec:${r.id}", null) }, onCancel = vm::cancel, onAskDelete = vm::askDelete, onConfirmDelete = vm::confirmDelete,
            onReview = vm::review, onAiring = vm::chooseAiring, onKeepTime = vm::keepOriginalTime, onPriority = vm::setPriority, onProtect = vm::toggleProtected,
            onToggleRule = vm::toggleRule, onEdit = vm::edit, onDraft = vm::draft, onSaveRule = vm::saveRule, onAskDeleteRule = vm::askDeleteRule,
            onConfirmDeleteRule = vm::confirmDeleteRule, onRetry = { vm.refresh(quiet = false) }, onGuide = onGuide,
        ),
    )
}

/** What the Recordings screen's rows and panels do. */
internal class RecordingsActions(
    val onTab: (RecordingsTab) -> Unit = {},
    val onPlay: (Recording) -> Unit = {},
    val onCancel: (Recording) -> Unit = {},
    val onAskDelete: (Recording?) -> Unit = {},
    val onConfirmDelete: () -> Unit = {},
    val onReview: (Recording?) -> Unit = {},
    val onAiring: (com.streamhub.tv.core.data.model.DvrAiring) -> Unit = {},
    val onKeepTime: () -> Unit = {},
    val onPriority: (Int) -> Unit = {},
    val onProtect: () -> Unit = {},
    val onToggleRule: (RecordingRule) -> Unit = {},
    val onEdit: (RecordingRule?) -> Unit = {},
    val onDraft: (RuleDraft) -> Unit = {},
    val onSaveRule: () -> Unit = {},
    val onAskDeleteRule: (RecordingRule?) -> Unit = {},
    val onConfirmDeleteRule: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onGuide: () -> Unit = {},
)

/** A row's "More" panel: the recording or rule it is for. */
private sealed interface RowMenu {
    data class Of(val r: Recording) : RowMenu
    data class Rule(val rule: RecordingRule) : RowMenu
}

/**
 * Recordings: Upcoming (stop, cancel, the recording plan), Recorded (play, and behind More delete or
 * manage) and Rules (on or off, and behind More edit or delete), as the web app's screen. Deleting
 * always asks. With nothing to list, Open the guide is where to start.
 */
@Composable
internal fun RecordingsContent(
    state: RecordingsState,
    memory: FocusMemory,
    active: Boolean = true,
    a: RecordingsActions = RecordingsActions(),
    /** Tests and screenshots: a row's More panel open from the start (by recording or rule id). */
    startMenu: String? = null,
) {
    var menu by remember {
        mutableStateOf<RowMenu?>(startMenu?.let { id -> state.recordings.firstOrNull { it.id == id }?.let(RowMenu::Of) ?: state.rules?.firstOrNull { it.id == id }?.let(RowMenu::Rule) })
    }
    val tabbed = state.enabled && state.error == null
    val drawerOpen = menu != null || state.review != null || state.editing != null || state.deleting != null || state.deletingRule != null
    var contentFocused by remember { mutableStateOf(false) }
    val restore = rememberRestore(memory)
    Box(Modifier.fillMaxSize().background(Look.Page).onFocusChanged { contentFocused = it.hasFocus }.testTag("recordings")) {
        PageArt(null, artWidth = 0.5f, artHeight = 0.5f)
        Row(Modifier.padding(start = Look.ContentStart + 6.dp, top = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("Recordings", style = Look.Heading.copy(fontSize = 22.sp))
            if (tabbed) Row(Modifier.focusRestorer().testTag("rec:tabs"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RecordingsTab.entries.forEach { t ->
                    val count = when (t) { RecordingsTab.Upcoming -> state.upcoming.size; RecordingsTab.Recorded -> state.recorded.size; RecordingsTab.Rules -> state.rules?.size }
                    GlassChip(t.label + (count?.takeIf { it > 0 }?.let { " · $it" } ?: ""), { a.onTab(t) }, Modifier.remembered(memory, "rec:tab:${t.name}").testTag("rec:tab:${t.name}"),
                        selected = state.tab == t, description = t.label)
                }
            }
        }
        Box(Modifier.fillMaxSize().padding(top = 62.dp)) {
            when {
                state.loading && state.recordings.isEmpty() -> Message("Loading recordings…", null)
                state.error != null -> Message("Recordings could not be loaded", state.error) { GlassChip("Retry", a.onRetry, Modifier.remembered(memory, "rec:retry")) }
                !state.enabled -> Message(
                    "Recording is not set up on this server",
                    "Nothing can be recorded until the server has a folder to record into. Set RECORDINGS_DIR to a writable folder on the library disk and restart the server; Record then appears on the guide.",
                ) { GlassChip("Open the guide", a.onGuide, Modifier.remembered(memory, "rec:guide"), icon = Icons.Live) }
                else -> when (state.tab) {
                    RecordingsTab.Upcoming -> if (state.upcoming.isEmpty()) Message("Nothing is set to record", "Choose a programme on the guide, then Record: that programme, every new episode, or every game of a team.") {
                        GlassChip("Open the guide", a.onGuide, Modifier.remembered(memory, "rec:guide"), icon = Icons.Live)
                    } else RecordingList(state.upcoming, memory) { r -> UpcomingRow(r, state.mayChange, memory, a) }
                    RecordingsTab.Recorded -> if (state.recorded.isEmpty()) Message("No recordings yet", "Finished recordings are listed here, newest first.")
                    else RecordingList(state.recorded, memory) { r -> RecordedRow(r, state.mayChange, memory, a, onMore = { menu = RowMenu.Of(r) }) }
                    RecordingsTab.Rules -> when {
                        state.rulesError != null -> Message("Rules could not be loaded", state.rulesError) { GlassChip("Retry", a.onRetry, Modifier.remembered(memory, "rec:retry")) }
                        state.rules == null -> Message("Loading rules…", null)
                        state.rules.isEmpty() -> Message("No recording rules", "A rule records every new episode of a series, every game of a team, or every programme with a word in its title. Make one from a programme on the guide.") {
                            GlassChip("Open the guide", a.onGuide, Modifier.remembered(memory, "rec:guide"), icon = Icons.Live)
                        }
                        else -> LazyColumn(Modifier.fillMaxSize().testTag("rec:list"), contentPadding = PaddingValues(start = Look.ContentStart, end = 60.dp, bottom = 60.dp, top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(state.rules, key = { it.id }) { rule -> RuleRow(rule, state.mayChange, memory, a, onMore = { menu = RowMenu.Rule(rule) }) }
                        }
                    }
                }
            }
        }

        // ---- panels ----
        when (val m = menu) {
            is RowMenu.Of -> {
                val first = remember { FocusRequester() }
                val close = { menu = null; restore(); Unit }
                SideDrawer(m.r.title, close, first, tag = "rec:menu") {
                    DrawerAction(if (m.r.state == RecordingStates.DONE) "Delete" else "Remove", { menu = null; a.onAskDelete(m.r) }, Modifier.focusRequester(first).testTag("rec:delete"), danger = true)
                    if (m.r.hasFile == true) DrawerAction("Manage recording", { menu = null; a.onReview(m.r) }, Modifier.testTag("rec:manage"))
                    DrawerAction("Close", close, Modifier.testTag("rec:menu:close"))
                }
            }
            is RowMenu.Rule -> {
                val first = remember { FocusRequester() }
                val close = { menu = null; restore(); Unit }
                SideDrawer(m.rule.match, close, first, tag = "rule:menu") {
                    DrawerAction("Edit", { menu = null; a.onEdit(m.rule) }, Modifier.focusRequester(first).testTag("rule:edit"))
                    DrawerAction("Delete", { menu = null; a.onAskDeleteRule(m.rule) }, Modifier.testTag("rule:delete"), danger = true)
                    DrawerAction("Close", close, Modifier.testTag("rule:menu:close"))
                }
            }
            null -> {}
        }
        state.review?.let { r -> DvrReview(r, state, a, onClose = { a.onReview(null); restore() }) }
        state.editing?.let { rule -> RuleEditor(rule, state, a, onClose = { a.onEdit(null); restore() }) }
        state.deleting?.let { r ->
            val done = r.state == RecordingStates.DONE
            ConfirmDialog(
                "${if (done) "Delete" else "Remove"} ${r.title}?",
                if (done) "The recording and its file are deleted from the server. This cannot be undone." else "It is taken off this list. Nothing was recorded.",
                if (done) "Delete recording" else "Remove", onConfirm = a.onConfirmDelete, onDismiss = { a.onAskDelete(null); restore() }, dismiss = "Keep", tag = "rec:delete-confirm",
            )
        }
        state.deletingRule?.let { rule ->
            ConfirmDialog(
                "Delete the rule for ${rule.match}?", "Deleting a rule also removes the upcoming recordings it scheduled. Recordings that are already finished stay.",
                "Delete rule", onConfirm = a.onConfirmDeleteRule, onDismiss = { a.onAskDeleteRule(null); restore() }, dismiss = "Keep rule", tag = "rule:delete-confirm",
            )
        }
        Toast(state.toast)
    }
    // First focus, and again when a cancelled or deleted row took the focused button with it: the tab.
    LaunchedEffect(active, drawerOpen, state.tab, state.loading, state.recordings.size, state.rules?.size) {
        if (!active || drawerOpen || state.loading) return@LaunchedEffect
        withFrameNanos { }
        if (contentFocused && !state.loading) return@LaunchedEffect
        if (!memory.restore()) {
            if (!memory.request("rec:tab:${state.tab.name}") && !memory.request("rec:guide")) memory.request("rec:retry")
        }
    }
}

@Composable
private fun Message(title: String, body: String?, action: (@Composable () -> Unit)? = null) {
    Column(Modifier.padding(start = Look.ContentStart, top = 30.dp).widthIn(max = 560.dp).testTag("rec:message"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, style = Look.Heading)
        body?.let { Text(it, style = Look.Body) }
        action?.invoke()
    }
}

@Composable
private fun RecordingList(list: List<Recording>, memory: FocusMemory, row: @Composable (Recording) -> Unit) {
    LazyColumn(Modifier.fillMaxSize().testTag("rec:list"), contentPadding = PaddingValues(start = Look.ContentStart, end = 60.dp, bottom = 60.dp, top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(list, key = { it.id }) { r -> row(r) }
    }
}

/** "Today", "Tomorrow", "Yesterday" or "Sat, Dec 6". */
internal fun recordingDay(iso: String, now: Long = System.currentTimeMillis()): String {
    val zone = java.time.ZoneId.systemDefault()
    val d = java.time.Instant.ofEpochMilli(epochOf(iso)).atZone(zone).toLocalDate()
    val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return when (java.time.temporal.ChronoUnit.DAYS.between(today, d)) {
        0L -> "Today"; 1L -> "Tomorrow"; -1L -> "Yesterday"
        else -> "${d.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault())}, ${d.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault())} ${d.dayOfMonth}"
    }
}

/** "Today · 8:00 PM to 9:00 PM". */
internal fun recordingWhen(r: Recording): String = "${recordingDay(r.startsAt)} · ${clockTime(epochOf(r.startsAt))} to ${clockTime(epochOf(r.endsAt))}"

@Composable
private fun RowCard(icon: ImageVector, iconTint: Color, title: String, badges: List<String>, line: String, reason: String?, tag: String, actions: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0x1FFFFFFF)).padding(horizontal = 14.dp, vertical = 10.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(30.dp).clip(RoundedCornerShape(15.dp)).background(Color(0x26FFFFFF)), contentAlignment = Alignment.Center) {
            Image(icon, null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(iconTint))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, style = Look.Caption.copy(fontSize = 14.sp), maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                badges.forEach { b -> Text(b, style = Look.Small.copy(color = Color.White, fontSize = 9.sp), modifier = Modifier.clip(RoundedCornerShape(3.dp)).background(Color(0x33FFFFFF)).padding(horizontal = 5.dp, vertical = 1.dp)) }
            }
            Text(line, style = Look.Small, maxLines = 1, overflow = Look.Ellipsis)
            reason?.let { Text(it, style = Look.Small.copy(color = Look.Muted), maxLines = 2, overflow = Look.Ellipsis, modifier = Modifier.testTag("$tag:reason")) }
        }
        Row(Modifier.focusRestorer(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { actions() }
    }
}

@Composable
private fun UpcomingRow(r: Recording, mayChange: Boolean, memory: FocusMemory, a: RecordingsActions) {
    val recording = r.state == RecordingStates.RECORDING
    RowCard(
        Icons.Record, if (recording) Color(0xFFE5322D) else Look.Muted, r.title,
        listOfNotNull("Guide changed".takeIf { r.guideReview }, "Recovery airing".takeIf { r.replacementFor != null }, recordingStateLabel(r.state)),
        listOfNotNull(r.subtitle, episodeLabel(r.season, r.episode), teamsLabel(r.teams), r.channelName, recordingWhen(r), "From a rule".takeIf { r.ruleId != null }, r.error.takeIf { r.state == RecordingStates.SCHEDULED }).joinToString(" · "),
        null, "rec:row:${r.id}",
    ) {
        if (mayChange) {
            if (r.state == RecordingStates.SCHEDULED) GlassChip(if (r.guideReview) "Review airing" else "Recording plan", { a.onReview(r) }, Modifier.remembered(memory, "rec:${r.id}:plan").testTag("rec:${r.id}:plan"))
            GlassChip(if (recording) "Stop recording" else "Cancel", { a.onCancel(r) }, Modifier.remembered(memory, "rec:${r.id}:cancel").testTag("rec:${r.id}:cancel"), icon = Icons.Close)
        }
    }
}

@Composable
private fun RecordedRow(r: Recording, mayChange: Boolean, memory: FocusMemory, a: RecordingsActions, onMore: () -> Unit) {
    val done = r.state == RecordingStates.DONE
    RowCard(
        if (done) Icons.Play else Icons.Info, if (done) Look.Accent else Danger, r.title,
        listOfNotNull("Protected".takeIf { r.protected }, "Full rerun available".takeIf { r.recoveredAt != null }, recordingStateLabel(r.state).takeIf { !done }),
        listOfNotNull(r.subtitle, episodeLabel(r.season, r.episode), teamsLabel(r.teams), r.channelName, recordingWhen(r), recordingSize(r.sizeBytes)).joinToString(" · "),
        if (done) null else r.error ?: if (r.state == RecordingStates.MISSED) "No connection was free when it started." else "The recording did not finish.",
        "rec:row:${r.id}",
    ) {
        if (playable(r)) GlassChip(if (r.state == RecordingStates.FAILED) "Play partial" else "Play", { a.onPlay(r) }, Modifier.remembered(memory, "rec:${r.id}:play").testTag("rec:${r.id}:play"), icon = Icons.Play)
        if (mayChange) GlassChip("More", onMore, Modifier.remembered(memory, "rec:${r.id}:more").testTag("rec:${r.id}:more"), icon = Icons.More, description = "More actions: ${r.title}")
    }
}

@Composable
private fun RuleRow(rule: RecordingRule, mayChange: Boolean, memory: FocusMemory, a: RecordingsActions, onMore: () -> Unit) {
    RowCard(
        Icons.List, if (rule.enabled) Look.Accent else Look.Dim, rule.match, emptyList(),
        listOfNotNull(ruleKindLabel(rule.kind), rule.channelName ?: "Any channel", if (rule.newOnly) "New only" else "Repeats too", rule.keep?.let { "Keeps the last $it" } ?: "Keeps all", "Off".takeIf { !rule.enabled }).joinToString(" · "),
        null, "rule:row:${rule.id}",
    ) {
        if (mayChange) {
            GlassChip(if (rule.enabled) "On" else "Off", { a.onToggleRule(rule) }, Modifier.remembered(memory, "rule:${rule.id}:on").testTag("rule:${rule.id}:on"),
                selected = rule.enabled, description = "${if (rule.enabled) "On" else "Off"}: ${rule.match}")
            GlassChip("More", onMore, Modifier.remembered(memory, "rule:${rule.id}:more").testTag("rule:${rule.id}:more"), icon = Icons.More, description = "More actions: ${rule.match}")
        }
    }
}

/** "Fri 8:00 PM". */
private fun stampOf(iso: String): String {
    val t = java.time.Instant.ofEpochMilli(epochOf(iso)).atZone(java.time.ZoneId.systemDefault())
    return "${t.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault())} ${clockTime(epochOf(iso))}"
}

/**
 * The recording plan of a scheduled recording, or Manage recording of a finished one (the web app's
 * DvrReview): space, a changed guide or a tuner conflict and the airings to choose between, the
 * priority, and keep protection. Every change is saved as it is made.
 */
@Composable
private fun DvrReview(r: Recording, state: RecordingsState, a: RecordingsActions, onClose: () -> Unit) {
    val first = remember { FocusRequester() }
    val plan = state.plan
    val conflict = (plan?.conflictCount ?: 0) > 0
    SideDrawer(r.title, onClose, first, tag = "rec:review", width = 360.dp, subtitle = listOfNotNull(r.channelName, recordingWhen(r)).joinToString(" · ")) {
        if (r.state == RecordingStates.FAILED && r.hasFile == true) {
            val from = r.capturedFrom; val until = r.capturedUntil
            DrawerNote(if (from != null && until != null) "Partial recording available from ${clockTime(epochOf(from))} to ${clockTime(epochOf(until))}." else "A partial recording is available.")
            if (from != null && until != null) {
                val missed = (maxOf(0, epochOf(from) - epochOf(r.startsAt)) + maxOf(0, epochOf(r.endsAt) - epochOf(until)) + 59_999) / 60_000
                DrawerNote("$missed programme minutes missed.")
            }
        }
        r.capturedFrom?.takeIf { r.recoveredAt != null }?.let { DrawerNote("Full rerun captured ${stampOf(it)}.") }
        state.planError?.let { DrawerNote(it, Danger) }
        if (plan == null && state.planError == null) DrawerNote("Loading the plan…")
        plan?.let { spaceLines(it).forEach { line -> DrawerNote(line) } }
        if (r.guideReview) DrawerNote("The guide changed. Choose an airing or keep the original time before recording starts.", modifier = Modifier.testTag("rec:review:guide"))
        if (conflict) DrawerNote("Tuner conflict · ${plan?.sourceName ?: "This source"} supports ${plan?.connectionLimit ?: "a limited number of"} connections.", modifier = Modifier.testTag("rec:review:conflict"))
        if (r.guideReview || conflict) plan?.alternates?.forEach { alt ->
            DrawerAction("${stampOf(alt.start)} · ${alt.channelName} · ${alt.title}", { a.onAiring(alt) }, Modifier.testTag("rec:review:air:${alt.programmeId}"), enabled = !state.busy)
        }
        if (r.guideReview) DrawerAction("Keep original time", a.onKeepTime, Modifier.testTag("rec:review:keep-time"), enabled = !state.busy)
        if (r.state == RecordingStates.SCHEDULED) {
            DrawerSection("Priority")
            PriorityChoices(r.priority ?: 0) { if (!state.busy) a.onPriority(it) }
        }
        state.panelError?.let { DrawerNote(it, Danger) }
        DrawerDivider()
        if (r.hasFile == true) DrawerToggle("Protect from automatic deletion", r.protected, a.onProtect, Modifier.testTag("rec:review:protect"), enabled = !state.busy)
        DrawerAction("Close", onClose, Modifier.focusRequester(first).testTag("rec:review:close"))
    }
}

/** A rule's editor (the web app's): what it matches, new episodes only, its window and how many it keeps. */
@Composable
private fun RuleEditor(rule: RecordingRule, state: RecordingsState, a: RecordingsActions, onClose: () -> Unit) {
    val first = remember { FocusRequester() }
    val d = state.draft
    val sport = rule.kind == "team" || state.nextForRule?.isSport == true
    SideDrawer("${ruleKindLabel(rule.kind)} rule", onClose, first, tag = "rule:editor", width = 360.dp, leftCloses = false) {
        ShTextField(
            d.match, { a.onDraft(d.copy(match = it)) },
            when (rule.kind) { "series" -> "Series title"; "team" -> "Team"; else -> "Title contains" },
            Modifier.fillMaxWidth().padding(horizontal = 6.dp).focusRequester(first).testTag("rule:editor:match"),
            imeAction = ImeAction.Done, onImeAction = a.onSaveRule,
        )
        DrawerToggle("New only (skip repeats)", d.newOnly, { a.onDraft(d.copy(newOnly = !d.newOnly)) }, Modifier.testTag("rule:editor:new"))
        DrawerSection("Recording window")
        DrawerAction("Minutes before", { a.onDraft(d.copy(padBefore = nextPad(d.padBefore))) }, Modifier.testTag("rule:editor:pad-before"), detail = padLabel(d.padBefore, 2))
        DrawerAction("Minutes after", { a.onDraft(d.copy(padAfter = nextPad(d.padAfter))) }, Modifier.testTag("rule:editor:pad-after"), detail = padLabel(d.padAfter, if (sport) 60 else 5))
        state.nextForRule?.let { n ->
            val (from, to) = captureWindow(epochOf(n.startsAt), epochOf(n.endsAt), n.isSport, d.padBefore, d.padAfter)
            DrawerNote("The next match, ${recordingDay(n.startsAt)}, would record ${clockTime(from)} to ${clockTime(to)}.")
        }
        DrawerSection("Keep")
        KEEP_CHOICES.forEach { n -> DrawerChoice(n?.let { "Last $it" } ?: "All", d.keep == n, { a.onDraft(d.copy(keep = n)) }, Modifier.testTag("rule:editor:keep:${n ?: "all"}")) }
        DrawerNote("Changing what a rule matches removes the upcoming recordings it scheduled and schedules the new matches.")
        state.panelError?.let { DrawerNote(it, Danger, Modifier.testTag("rule:editor:error")) }
        DrawerDivider()
        DrawerAction("Save", a.onSaveRule, Modifier.testTag("rule:editor:save"), enabled = d.match.isNotBlank() && !state.busy)
        DrawerAction("Cancel", onClose, Modifier.testTag("rule:editor:cancel"))
    }
}

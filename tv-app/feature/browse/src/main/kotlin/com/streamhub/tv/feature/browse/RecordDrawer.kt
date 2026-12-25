package com.streamhub.tv.feature.browse

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.streamhub.tv.core.data.model.DvrAiring
import com.streamhub.tv.core.data.model.RecordingStates
import com.streamhub.tv.core.data.repo.recordingStateLabel
import com.streamhub.tv.core.ui.components.ShTextField

/** What the Record panel's buttons do; the screen's recorder answers them. */
internal class RecordActions(
    val onOnce: (DvrAiring?) -> Unit = {},
    val onCancel: () -> Unit = {},
    val onSeries: () -> Unit = {},
    val onTeam: (String) -> Unit = {},
    val onKeyword: (String) -> Unit = {},
    val onPriority: (Int) -> Unit = {},
    val onPadBefore: () -> Unit = {},
    val onPadAfter: () -> Unit = {},
    val onClose: () -> Unit = {},
) {
    fun copyWith(onClose: () -> Unit) = RecordActions(onOnce, onCancel, onSeries, onTeam, onKeyword, onPriority, onPadBefore, onPadAfter, onClose)
}

/** "Fri 8:00 PM" for an airing. */
private fun stamp(iso: String): String {
    val t = java.time.Instant.ofEpochMilli(epochOf(iso)).atZone(java.time.ZoneId.systemDefault())
    return "${t.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault())} ${clockTime(epochOf(iso))}"
}

/**
 * Record, as a side panel: this programme (with its tuner conflicts, another airing and a priority),
 * every new episode, every game of a team, or (advanced) every title with a word in it, and the window
 * those rules record. Opened on a guide programme or a sports event ([RecordTarget.game]). [watch] adds
 * what can be watched first (Join live, Start over, Resume) for a programme that is on. [onNow] says
 * whether it is, where the target's own start does not: a game to come whose guide block has begun.
 */
@Composable
internal fun RecordDrawer(
    ui: RecordUi,
    a: RecordActions,
    canRecord: Boolean,
    now: Long = System.currentTimeMillis(),
    onNow: Boolean? = null,
    watch: (@Composable ColumnScope.(FocusRequester?) -> Unit)? = null,
) {
    val t = ui.target ?: return
    val first = remember(t) { FocusRequester() }
    var details by rememberSaveable(t.programmeId) { mutableStateOf(false) }
    var window by rememberSaveable(t.programmeId) { mutableStateOf(false) }
    var advanced by rememberSaveable(t.programmeId) { mutableStateOf(false) }
    var team by rememberSaveable(t.programmeId) { mutableStateOf("") }
    var keyword by rememberSaveable(t.programmeId) { mutableStateOf("") }
    val start = epochOf(t.start)
    val stop = epochOf(t.stop)
    val state = ui.existing?.state ?: t.recordingState
    val facts = listOfNotNull(
        t.channelName.takeIf { it.isNotBlank() },
        if (stop > start) "${dayAndTime(t.start, now)} – ${clockTime(stop)}" else dayAndTime(t.start, now),
        t.category,
        recordingStateLabel(state),
    ).joinToString(" · ")
    val busy = ui.busy
    val conflict = ui.plan?.let(::conflictLine)
    // The first row: what is on is watched first; else stop or record.
    val watchFirst = watch != null && (onNow ?: (start <= now && stop > now))
    SideDrawer(t.title, a.onClose, first, subtitle = facts, tag = "record", width = 360.dp, leftCloses = false) {
        ui.error?.let { DrawerNote(it, Danger, Modifier.testTag("record:error")) }
        if (watch != null) watch(if (watchFirst) first else null)
        if (!canRecord) {
            DrawerNote("Recording is not available to this profile.")
        } else if (ui.active) {
            val recording = state == RecordingStates.RECORDING
            DrawerAction(
                if (recording) "Stop recording" else if (t.game) "Do not record this game" else "Do not record this programme",
                a.onCancel, (if (!watchFirst) Modifier.focusRequester(first) else Modifier).testTag("record:cancel"),
                enabled = !busy && ui.existing != null, danger = true,
            )
        } else {
            ui.planError?.let { DrawerNote(it, Danger) }
            conflict?.let {
                DrawerNote(it, modifier = Modifier.testTag("record:conflict"))
                PriorityChoices(ui.priority, a.onPriority)
                ui.plan?.alternates?.forEach { alt ->
                    DrawerAction("Record ${stamp(alt.start)} on ${alt.channelName}", { a.onOnce(alt) }, Modifier.testTag("record:alt:${alt.programmeId}"), enabled = !busy)
                }
            }
            DrawerAction(
                if (conflict != null) "Keep this airing" else if (t.game) "Record this game" else "Record this programme",
                { a.onOnce(null) }, (if (!watchFirst) Modifier.focusRequester(first) else Modifier).testTag("record:once"),
                enabled = !busy && ui.planError == null && !ui.planLoading,
                detail = if (ui.planLoading) "Checking…" else null,
            )
            ui.plan?.let { plan ->
                DrawerToggle("Recording details", details, { details = !details }, Modifier.testTag("record:details"))
                if (details) {
                    spaceLines(plan).forEach { DrawerNote(it) }
                    if (conflict == null) PriorityChoices(ui.priority, a.onPriority)
                }
            }
        }
        if (canRecord) {
            DrawerDivider()
            if (!t.game) {
                DrawerAction("Record every new episode", a.onSeries, Modifier.testTag("record:series"), enabled = !busy,
                    detail = null)
                DrawerNote("${seriesTitle(t.title)} on ${t.channelName}, repeats skipped")
            }
            if (t.isSport || t.game) {
                DrawerSection("Record every game for")
                if (t.teams.isNotEmpty()) {
                    t.teams.forEachIndexed { i, name ->
                        DrawerAction(if (t.game) "Record every $name game" else name, { a.onTeam(name) }, Modifier.testTag("record:team:$i"), enabled = !busy)
                    }
                } else {
                    ShTextField(team, { team = it.take(TEAM_MAX) }, "Team", Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("record:team-field"),
                        placeholder = "Team name", imeAction = ImeAction.Done, onImeAction = { a.onTeam(team) })
                    DrawerAction("Record games", { a.onTeam(team) }, Modifier.testTag("record:team-go"), enabled = !busy && team.isNotBlank())
                }
            }
            DrawerToggle("Rule recording window", window, { window = !window }, Modifier.testTag("record:window"))
            if (window) {
                DrawerAction("Minutes before", a.onPadBefore, Modifier.testTag("record:pad-before"), detail = padLabel(ui.padBefore, 2))
                DrawerAction("Minutes after", a.onPadAfter, Modifier.testTag("record:pad-after"), detail = padLabel(ui.padAfter, if (t.isSport || t.game) 60 else 5))
                if (stop > start) {
                    val (from, to) = captureWindow(start, stop, t.isSport || t.game, ui.padBefore, ui.padAfter)
                    DrawerNote("A rule captures ${dayAndTime(java.time.Instant.ofEpochMilli(from).toString(), now)} to ${clockTime(to)}.")
                }
            }
            if (!t.game) {
                DrawerToggle("Keyword (advanced)", advanced, { advanced = !advanced }, Modifier.testTag("record:advanced"))
                if (advanced) {
                    DrawerNote("Record every programme, on any channel, whose title contains")
                    ShTextField(keyword, { keyword = it.take(TEAM_MAX) }, "Keyword", Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("record:keyword-field"),
                        placeholder = "A word or phrase", imeAction = ImeAction.Done, onImeAction = { a.onKeyword(keyword) })
                    DrawerAction("Record matches", { a.onKeyword(keyword) }, Modifier.testTag("record:keyword-go"), enabled = !busy && keyword.isNotBlank())
                }
            }
        }
        DrawerDivider()
        DrawerAction("Close", a.onClose, Modifier.testTag("record:close").then(if (!canRecord && !watchFirst) Modifier.focusRequester(first) else Modifier))
    }
}

private const val TEAM_MAX = 80

/** Low / Normal / High: which capture gets a tuner first when they overlap. */
@Composable
internal fun PriorityChoices(value: Int, onChoose: (Int) -> Unit) {
    listOf("Low priority" to -1, "Normal priority" to 0, "High priority" to 1).forEach { (label, v) ->
        DrawerChoice(label, value == v, { onChoose(v) }, Modifier.testTag("priority:$v"))
    }
}

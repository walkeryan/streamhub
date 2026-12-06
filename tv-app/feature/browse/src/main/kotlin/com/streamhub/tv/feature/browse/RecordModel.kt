package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.DvrAiring
import com.streamhub.tv.core.data.model.LiveProgrammeEntry
import com.streamhub.tv.core.data.model.Programme
import com.streamhub.tv.core.data.model.RecordRequest
import com.streamhub.tv.core.data.model.Recording
import com.streamhub.tv.core.data.model.RecordingPlan
import com.streamhub.tv.core.data.model.RecordingRuleCreate
import com.streamhub.tv.core.data.model.RecordingStates
import com.streamhub.tv.core.data.repo.cleanTeams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What a Record panel is opened on: a guide programme, or one feed of a sports event. */
data class RecordTarget(
    val programmeId: String,
    val channelId: String,
    val channelName: String,
    val title: String,
    val start: String,
    val stop: String,
    val category: String? = null,
    val isSport: Boolean = false,
    /** The two sides, in title order, as the server read them; empty: none named. */
    val teams: List<String> = emptyList(),
    /** The programme's recording state as the guide had it. */
    val recordingState: String? = null,
    val catchupAvailable: Boolean = false,
    /** A sports event: "Record this game" and team rules only (no series or keyword rules). */
    val game: Boolean = false,
) {
    fun request(priority: Int, conflicts: Int?) = RecordRequest(programmeId, channelId.takeIf(String::isNotBlank), start.takeIf(String::isNotBlank), priority.takeIf { it != 0 }, conflicts)
}

fun Programme.asRecordTarget(channelName: String) = RecordTarget(id, channelId, channelName, title, start, stop, category, isSport, cleanTeams(teams), recordingState, catchupAvailable)

/** The series a guide entry belongs to: its title without the guide's own markers ("(Live)", "(New)", "(Repeat)"). */
fun seriesTitle(title: String): String = title.replace(Regex("\\s*\\((?:live|new|repeat)\\)\\s*$", RegexOption.IGNORE_CASE), "").trim()

/** The household's recording of a guide entry: same channel, same listed start (programme ids do not survive a guide refresh). */
fun recordingOf(recordings: List<Recording>, channelId: String, start: String): Recording? {
    val at = epochOf(start)
    return recordings.firstOrNull { it.channelId == channelId && it.state != RecordingStates.CANCELLED && epochOf(it.startsAt) == at }
}

/** Before / after minutes a rule's window offers on the remote; null is automatic. */
val PAD_CHOICES: List<Int?> = listOf(null, 0, 2, 5, 10, 15, 30, 60, 120)

/** The next of [PAD_CHOICES] after [current]. */
fun nextPad(current: Int?): Int? = PAD_CHOICES[(PAD_CHOICES.indexOf(current).coerceAtLeast(0) + 1) % PAD_CHOICES.size]

/** "Auto · 5" or "10 min". */
fun padLabel(minutes: Int?, auto: Int): String = if (minutes == null) "Auto · $auto min" else "$minutes min"

/** How a rule with this window captures [t] (start and stop as epoch ms): before 2 min, after 5 (60 for sport) unless set. */
fun captureWindow(start: Long, stop: Long, sport: Boolean, beforeMin: Int?, afterMin: Int?): Pair<Long, Long> =
    (start - (beforeMin ?: 2) * 60_000L) to (stop + (afterMin ?: if (sport) 60 else 5) * 60_000L)

/** Storage facts of a plan, as lines; empty when it says nothing about space. */
fun spaceLines(plan: RecordingPlan): List<String> = buildList {
    plan.freeBytes?.let { add("${gib(it)} free · ${gib(plan.reserveBytes)} kept in reserve") }
    plan.estimatedBytes?.let { est ->
        val tight = plan.freeBytes != null && est + plan.reserveBytes > plan.freeBytes!!
        add("Estimated capture · ${gib(est)}${if (tight) " · may exceed available space" else ""}")
    }
    if (plan.evictions.isNotEmpty()) add("When this capture finishes, the keep limit would remove ${plan.evictions.joinToString(", ")}.")
}

/** The conflict a plan reports, in words; null when there is none. */
fun conflictLine(plan: RecordingPlan): String? {
    if (plan.conflictCount <= 0) return null
    val limit = plan.connectionLimit
    val supports = if (limit != null) " supports $limit simultaneous ${if (limit == 1) "connection" else "connections"}" else " is busy"
    val overlaps = if (plan.overlappingTitles.isNotEmpty()) " Overlaps ${plan.overlappingTitles.joinToString(", ")}." else ""
    return "Tuner conflict · ${plan.sourceName ?: "This source"}$supports. A lower-priority capture may start late.$overlaps"
}

internal fun gib(bytes: Long): String {
    val v = bytes / (1024.0 * 1024 * 1024)
    return "${if (v >= 10) "%.0f".format(v) else "%.1f".format(v)} GiB"
}

/** "1.2 GB" / "340 MB"; null without a size. */
fun recordingSize(bytes: Long?): String? {
    if (bytes == null || bytes <= 0) return null
    return if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "${maxOf(1, (bytes / 1e6).toInt())} MB"
}

/** "S2 · E5" / "Episode 5"; null without them. */
fun episodeLabel(season: Int?, episode: Int?): String? = when {
    season != null && episode != null -> "S$season · E$episode"
    episode != null -> "Episode $episode"
    else -> null
}

/** Start over / Resume of a programme on now, as the web app's LiveAlternatives offers them. */
data class EntryChoice(val label: String, val start: Boolean, val request: com.streamhub.tv.core.data.model.PlaybackRequest, val positionMs: Long?)

fun entryChoices(entry: LiveProgrammeEntry?, channelId: String, programmeStart: String): List<EntryChoice> {
    if (entry == null) return emptyList()
    val out = ArrayList<EntryChoice>()
    for (start in listOf(true, false)) {
        val buffer = if (start) entry.bufferStart else entry.bufferResume
        val at = entry.bufferResume?.let { clockTime(epochOf(it)) } ?: durationLabel(entry.recordingResumeMs ?: 0)
        val label = if (start) "Start over · ${clockTime(epochOf(programmeStart))}" else "Resume · $at"
        when {
            buffer != null -> out += EntryChoice(label, start, com.streamhub.tv.core.data.model.PlaybackRequest(channelId, bufferAt = buffer), null)
            entry.recordingId != null && (start || entry.recordingResumeMs != null) ->
                out += EntryChoice(label, start, com.streamhub.tv.core.data.model.PlaybackRequest("rec:${entry.recordingId}"), if (start) 0L else entry.recordingResumeMs)
        }
    }
    return out
}

internal fun durationLabel(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** The Record panel's state. */
data class RecordUi(
    val target: RecordTarget? = null,
    /** The recording of this programme, when there is one (to stop or cancel it). */
    val existing: Recording? = null,
    val plan: RecordingPlan? = null,
    val planError: String? = null,
    val planLoading: Boolean = false,
    val priority: Int = 0,
    val padBefore: Int? = null,
    val padAfter: Int? = null,
    val busy: Boolean = false,
    val error: String? = null,
    /** Start over / Resume, for a programme on now. */
    val entries: List<EntryChoice> = emptyList(),
) {
    val active: Boolean get() = (existing?.state ?: target?.recordingState).let { it == RecordingStates.SCHEDULED || it == RecordingStates.RECORDING }
}

/**
 * The Record panel of the guide and of Sports, as the web app's RecordDialog and DvrSchedule do it:
 * the conflicts and space of recording this airing (POST /recordings/preview), another airing, a
 * priority; every new episode, every game of a team, a keyword; the window those rules record.
 * [onDone] says what happened (for a toast) and which programme's state changed (null for a rule).
 */
class Recorder(
    private val source: LiveTvSource,
    private val scope: CoroutineScope,
    private val onDone: (message: String, target: RecordTarget, state: String?) -> Unit,
) {
    private val _state = MutableStateFlow(RecordUi())
    val state: StateFlow<RecordUi> = _state.asStateFlow()
    private var job: Job? = null

    fun open(target: RecordTarget, withEntries: Boolean = false) {
        job?.cancel()
        _state.value = RecordUi(target, planLoading = target.recordingState !in ACTIVE)
        job = scope.launch {
            val existing = runCatching { source.recordings().recordings }.getOrDefault(emptyList()).let { recordingOf(it, target.channelId, target.start) }
            _state.update { if (it.target == target) it.copy(existing = existing) else it }
            if (withEntries) {
                val entries = entryChoices(runCatching { source.entry(target.channelId, target.start) }.getOrNull(), target.channelId, target.start)
                _state.update { if (it.target == target) it.copy(entries = entries) else it }
            }
            if (_state.value.active) { _state.update { it.copy(planLoading = false) }; return@launch }
            loadPlan(target)
        }
    }

    private suspend fun loadPlan(target: RecordTarget) {
        try {
            val plan = source.previewRecording(target.request(0, null))
            _state.update { if (it.target == target) it.copy(plan = plan, planLoading = false, planError = null) else it }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { _state.update { if (it.target == target) it.copy(planLoading = false, planError = ApiErrors.describe(e).body) else it } }
    }

    fun close() { job?.cancel(); _state.value = RecordUi() }
    fun setPriority(p: Int) = _state.update { it.copy(priority = p.coerceIn(-1, 1)) }
    fun cyclePadBefore() = _state.update { it.copy(padBefore = nextPad(it.padBefore)) }
    fun cyclePadAfter() = _state.update { it.copy(padAfter = nextPad(it.padAfter)) }

    /** This airing, or (from a conflict) [airing] instead: what was shown is confirmed. */
    fun recordOnce(airing: DvrAiring? = null) {
        val s = _state.value
        val t = s.target ?: return
        val req = if (airing != null) RecordRequest(airing.programmeId, airing.channelId, airing.start, s.priority.takeIf { it != 0 }, 0)
            else t.request(s.priority, s.plan?.conflictCount ?: 0)
        act { _ ->
            val r = source.schedule(req)
            val text = if (r.state == RecordingStates.RECORDING) "Recording ${r.title.ifBlank { t.title }} now." else "${r.title.ifBlank { t.title }} will be recorded at ${clockTime(epochOf(r.startsAt.ifBlank { t.start }))}."
            Triple(text, if (airing == null) r.state else null, true)
        }
    }

    /** Stop the recording under way, or take this programme off the schedule. */
    fun cancel() {
        val s = _state.value
        val r = s.existing ?: return
        act { _ ->
            source.deleteRecording(r.id)
            Triple(if (r.state == RecordingStates.RECORDING) "Stopped recording ${r.title}." else "${r.title} will not be recorded.", "", true)
        }
    }

    fun recordSeries() {
        val t = _state.value.target ?: return
        val name = seriesTitle(t.title)
        rule("series", name, t.channelId, newOnly = true, said = "Every new episode of $name will be recorded.")
    }

    fun recordTeam(team: String) {
        val name = team.trim()
        if (name.isEmpty()) { _state.update { it.copy(error = "Type the team to follow first.") }; return }
        rule("team", name.take(80), null, newOnly = false, said = "Every game for $name will be recorded.")
    }

    fun recordKeyword(word: String) {
        val text = word.trim()
        if (text.isEmpty()) { _state.update { it.copy(error = "Type a word or phrase first.") }; return }
        rule("keyword", text.take(80), null, newOnly = false, said = "Programmes with “$text” in the title will be recorded.")
    }

    private fun rule(kind: String, match: String, channelId: String?, newOnly: Boolean, said: String) {
        val s = _state.value
        act { _ ->
            source.createRule(RecordingRuleCreate(kind, match, channelId, newOnly, null, s.padBefore?.times(60), s.padAfter?.times(60)))
            Triple(said, null, false)
        }
    }

    /** One action at a time; the panel closes when it worked and says why when it did not. */
    private fun act(block: suspend (RecordUi) -> Triple<String, String?, Boolean>) {
        val s = _state.value
        val t = s.target ?: return
        if (s.busy) return
        _state.update { it.copy(busy = true, error = null) }
        scope.launch {
            try {
                val (text, newState, programme) = block(s)
                _state.value = RecordUi()
                onDone(text, t, if (programme) newState else null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                _state.update { it.copy(busy = false, error = ApiErrors.describe(e).body) }
                if (!_state.value.active) loadPlan(t)
            }
        }
    }

    private companion object { val ACTIVE = setOf(RecordingStates.SCHEDULED, RecordingStates.RECORDING) }
}

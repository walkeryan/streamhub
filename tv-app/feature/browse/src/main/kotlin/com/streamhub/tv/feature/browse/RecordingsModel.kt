package com.streamhub.tv.feature.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.model.DvrAiring
import com.streamhub.tv.core.data.model.Recording
import com.streamhub.tv.core.data.model.RecordingChange
import com.streamhub.tv.core.data.model.RecordingPlan
import com.streamhub.tv.core.data.model.RecordingRule
import com.streamhub.tv.core.data.model.RecordingStates
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject

enum class RecordingsTab(val label: String) { Upcoming("Upcoming"), Recorded("Recorded"), Rules("Rules") }

/** A rule being edited: what it matches, new episodes only, its window (minutes; null automatic) and how many it keeps. */
data class RuleDraft(val match: String = "", val newOnly: Boolean = false, val padBefore: Int? = null, val padAfter: Int? = null, val keep: Int? = null)

/** The web app's labels for a rule's kind. */
fun ruleKindLabel(kind: String): String = when (kind) { "series" -> "Every new episode"; "team" -> "Every game"; "keyword" -> "Keyword"; else -> kind.replaceFirstChar(Char::uppercase) }

/** How many recordings a rule may keep: all, or the last few. */
val KEEP_CHOICES: List<Int?> = listOf(null, 3, 5, 10, 20)

data class RecordingsState(
    val loading: Boolean = true,
    val error: String? = null,
    /** The server records (it has a recordings folder). */
    val enabled: Boolean = false,
    /** This profile may schedule, cancel and delete. */
    val mayChange: Boolean = true,
    val recordings: List<Recording> = emptyList(),
    val rules: List<RecordingRule>? = null,
    val rulesError: String? = null,
    val tab: RecordingsTab = RecordingsTab.Upcoming,
    /** Asking before deleting a recording or a rule. */
    val deleting: Recording? = null,
    val deletingRule: RecordingRule? = null,
    /** The recording plan (or Manage recording) panel. */
    val review: Recording? = null,
    val plan: RecordingPlan? = null,
    val planError: String? = null,
    val editing: RecordingRule? = null,
    val draft: RuleDraft = RuleDraft(),
    val busy: Boolean = false,
    val panelError: String? = null,
    val toast: String? = null,
) {
    val upcoming: List<Recording> get() = recordings.filter { it.state == RecordingStates.SCHEDULED || it.state == RecordingStates.RECORDING }
    /** Newest first. */
    val recorded: List<Recording> get() = recordings.filter { it.state == RecordingStates.DONE || it.state == RecordingStates.FAILED || it.state == RecordingStates.MISSED }.reversed()
    /** The next recording a rule being edited has scheduled: its window's example. */
    val nextForRule: Recording? get() = editing?.let { e -> recordings.firstOrNull { it.ruleId == e.id && it.state == RecordingStates.SCHEDULED } }
}

/** A recording that `rec:<id>` would play: done, or failed with what it captured. */
fun playable(r: Recording): Boolean = r.hasFile ?: (r.state == RecordingStates.DONE)

/** Recordings, as the web app's screen: Upcoming (cancel, stop, recording plan), Recorded (play, delete, manage) and Rules (on/off, edit, delete). */
@HiltViewModel
class RecordingsViewModel @Inject constructor(private val live: LiveTvSource) : ViewModel() {
    private val _state = MutableStateFlow(RecordingsState())
    val state: StateFlow<RecordingsState> = _state.asStateFlow()
    private var toastJob: Job? = null
    private var planJob: Job? = null

    init { refresh(quiet = false) }

    fun refresh(quiet: Boolean = true) {
        if (!quiet) _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            try {
                val r = live.recordings()
                _state.update { it.copy(loading = false, error = null, enabled = r.enabled, mayChange = r.canSchedule != false, recordings = r.recordings) }
                if (r.enabled) loadRules()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(loading = false, error = ApiErrors.describe(e).body) } }
        }
    }

    private suspend fun loadRules() {
        try { val r = live.rules(); _state.update { it.copy(rules = r.rules, rulesError = null) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { _state.update { it.copy(rulesError = ApiErrors.describe(e).body) } }
    }

    fun tab(t: RecordingsTab) = _state.update { it.copy(tab = t) }

    fun say(message: String) {
        _state.update { it.copy(toast = message) }
        toastJob?.cancel()
        toastJob = viewModelScope.launch { delay(3_500); _state.update { it.copy(toast = null) } }
    }

    /** One change at a time: on success the list comes again and [done] is said; on failure the reason. */
    private fun act(done: (Any?) -> String?, block: suspend () -> Any?) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, panelError = null) }
        viewModelScope.launch {
            try {
                val result = block()
                _state.update { it.copy(busy = false) }
                done(result)?.let(::say)
                refresh()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val why = ApiErrors.describe(e).body
                _state.update { it.copy(busy = false, panelError = why) }
                say(why)
            }
        }
    }

    // ---- Upcoming / Recorded ----
    fun cancel(r: Recording) = act({ if (r.state == RecordingStates.RECORDING) "Stopped recording ${r.title}." else "${r.title} will not be recorded." }) { live.deleteRecording(r.id) }
    fun askDelete(r: Recording?) = _state.update { it.copy(deleting = r) }
    fun confirmDelete() {
        val r = _state.value.deleting ?: return
        _state.update { it.copy(deleting = null) }
        act({ "Deleted ${r.title}." }) { live.deleteRecording(r.id) }
    }

    fun review(r: Recording?) {
        planJob?.cancel()
        _state.update { it.copy(review = r, plan = null, planError = null, panelError = null) }
        if (r == null) return
        planJob = viewModelScope.launch {
            try { val p = live.recordingPlan(r.id); _state.update { if (it.review?.id == r.id) it.copy(plan = p) else it } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { if (it.review?.id == r.id) it.copy(planError = ApiErrors.describe(e).body) else it } }
        }
    }

    private fun change(c: RecordingChange) {
        val r = _state.value.review ?: return
        act({ _state.update { it.copy(review = null, plan = null) }; "Recording updated." }) { live.changeRecording(r.id, c) }
    }
    fun chooseAiring(a: DvrAiring) = change(RecordingChange(airing = a))
    fun keepOriginalTime() = change(RecordingChange(keepOriginalTime = true))
    fun setPriority(p: Int) { if (_state.value.review?.priority ?: 0 != p) change(RecordingChange(priority = p)) }
    fun toggleProtected() { val r = _state.value.review ?: return; change(RecordingChange(protected = !r.protected)) }

    // ---- Rules ----
    fun toggleRule(rule: RecordingRule) = act({ r -> if ((r as? RecordingRule)?.enabled ?: !rule.enabled) "Rule on: matching programmes are being scheduled." else "Rule off. Its upcoming recordings were removed." }) {
        live.patchRule(rule.id, buildJsonObject { put("enabled", !rule.enabled) })
    }
    fun edit(rule: RecordingRule?) = _state.update {
        it.copy(editing = rule, panelError = null, draft = rule?.let { r -> RuleDraft(r.match, r.newOnly, r.padBeforeS?.div(60), r.padAfterS?.div(60), r.keep) } ?: RuleDraft())
    }
    fun draft(d: RuleDraft) = _state.update { it.copy(draft = d.copy(match = d.match.take(80))) }
    fun saveRule() {
        val s = _state.value
        val rule = s.editing ?: return
        val d = s.draft
        if (d.match.isBlank()) { _state.update { it.copy(panelError = "Type what the rule matches first.") }; return }
        act({ _state.update { it.copy(editing = null) }; "Rule saved." }) {
            live.patchRule(rule.id, buildJsonObject {
                put("match", d.match.trim()); put("new_only", d.newOnly)
                put("keep", d.keep?.let(::JsonPrimitive) ?: JsonNull)
                put("pad_before_s", d.padBefore?.let { JsonPrimitive(it * 60) } ?: JsonNull)
                put("pad_after_s", d.padAfter?.let { JsonPrimitive(it * 60) } ?: JsonNull)
            })
        }
    }
    fun askDeleteRule(rule: RecordingRule?) = _state.update { it.copy(deletingRule = rule) }
    fun confirmDeleteRule() {
        val rule = _state.value.deletingRule ?: return
        _state.update { it.copy(deletingRule = null) }
        act({ "Rule deleted." }) { live.deleteRule(rule.id) }
    }
}

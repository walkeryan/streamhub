package com.streamhub.tv.core.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/* Recordings and recording rules (GET/POST/DELETE /recordings, /recording-rules). */

/** RecordingState values, as text: a state this build does not know still decodes and is shown as it is. */
object RecordingStates {
    const val SCHEDULED = "scheduled"
    const val RECORDING = "recording"
    const val DONE = "done"
    const val FAILED = "failed"
    const val MISSED = "missed"
    const val CANCELLED = "cancelled"
}

/** One programme to record: a snapshot of the guide entry taken when it was scheduled. */
@Serializable
data class Recording(
    val id: String,
    @SerialName("profile_id") val profileId: String = "",
    @SerialName("profile_name") val profileName: String? = null,
    /** The rule that scheduled it; null when scheduled by hand. */
    @SerialName("rule_id") val ruleId: String? = null,
    @SerialName("channel_id") val channelId: String = "",
    @SerialName("channel_name") val channelName: String? = null,
    val title: String = "",
    val subtitle: String? = null,
    val season: Int? = null,
    val episode: Int? = null,
    @SerialName("is_sport") val isSport: Boolean = false,
    /** As Programme.teams, from the recorded programme's title. */
    val teams: List<String> = emptyList(),
    @SerialName("starts_at") val startsAt: String = "",
    @SerialName("ends_at") val endsAt: String = "",
    val state: String = RecordingStates.SCHEDULED,
    /** Why it failed or was missed. */
    val error: String? = null,
    /** What the capture wrote. Not whether it can be played: see [hasFile]. */
    @SerialName("size_bytes") val sizeBytes: Long? = null,
    /**
     * There is a file that `rec:<id>` would play now: the recording is done, or failed and kept what it
     * had captured, and that file is still on the server. Null only from a server that does not say.
     */
    @SerialName("has_file") val hasFile: Boolean? = null,
    /** Capture starts this long before [startsAt] and runs this long after [endsAt]. */
    @SerialName("pad_before_s") val padBeforeS: Int? = null,
    @SerialName("pad_after_s") val padAfterS: Int? = null,
    /** -1 low, 0 normal, 1 high: who wins a tuner when captures overlap. */
    val priority: Int? = null,
    /** Kept when a rule's keep limit would delete it. */
    val protected: Boolean = false,
    /** The guide changed under a scheduled recording: an airing has to be chosen, or the original time kept. */
    @SerialName("guide_review") val guideReview: Boolean = false,
    @SerialName("captured_from") val capturedFrom: String? = null,
    @SerialName("captured_until") val capturedUntil: String? = null,
    /** This is a later airing scheduled to recover another recording. */
    @SerialName("replacement_for") val replacementFor: String? = null,
    /** A full rerun was captured after this one failed. */
    @SerialName("recovered_at") val recoveredAt: String? = null,
)

@Serializable
data class RecordingRule(
    val id: String,
    @SerialName("profile_id") val profileId: String = "",
    @SerialName("profile_name") val profileName: String? = null,
    /** series = same title; team = a sports listing naming the team; keyword = title contains the text. */
    val kind: String = "",
    val match: String = "",
    /** null = any channel. */
    @SerialName("channel_id") val channelId: String? = null,
    @SerialName("channel_name") val channelName: String? = null,
    @SerialName("new_only") val newOnly: Boolean = false,
    val keep: Int? = null,
    val enabled: Boolean = true,
    /** Null: automatic (2 minutes before; 5 after, 60 for sport). */
    @SerialName("pad_before_s") val padBeforeS: Int? = null,
    @SerialName("pad_after_s") val padAfterS: Int? = null,
)

/** GET /recordings. `enabled` is false, and the list empty, until the server has a recordings directory. */
@Serializable
data class RecordingsResponse(
    val enabled: Boolean = false,
    /** The current profile may schedule, cancel and delete; absent on servers that do not say. */
    @SerialName("can_schedule") val canSchedule: Boolean? = null,
    val recordings: List<Recording> = emptyList(),
)

@Serializable
data class RecordingRulesResponse(
    val enabled: Boolean = false,
    @SerialName("can_schedule") val canSchedule: Boolean? = null,
    val rules: List<RecordingRule> = emptyList(),
)

/**
 * POST /recordings. Programme ids change whenever the guide is refreshed, so the channel and start
 * shown on the guide go with the id and the server finds the programme by those if the id is stale.
 */
@Serializable
data class RecordRequest(
    @SerialName("programme_id") val programmeId: String,
    @SerialName("channel_id") val channelId: String? = null,
    val start: String? = null,
    /** -1 low, 0 normal, 1 high; left out: normal. */
    val priority: Int? = null,
    /** The conflicts the viewer was shown and chose to record over (POST /recordings/preview's conflict_count). */
    @SerialName("confirmed_conflicts") val confirmedConflicts: Int? = null,
)

@Serializable
data class RecordingRuleCreate(
    val kind: String,
    val match: String,
    @SerialName("channel_id") val channelId: String? = null,
    @SerialName("new_only") val newOnly: Boolean = false,
    val keep: Int? = null,
    @SerialName("pad_before_s") val padBeforeS: Int? = null,
    @SerialName("pad_after_s") val padAfterS: Int? = null,
)

/** PATCH /recording-rules/{id}: fields left out are kept. */
@Serializable
data class RecordingRulePatch(val enabled: Boolean? = null)

/** A later or other airing of a programme (POST /recordings/preview, GET /recordings/{id}/plan). */
@Serializable
data class DvrAiring(
    @SerialName("programme_id") val programmeId: String,
    val title: String = "",
    @SerialName("channel_id") val channelId: String,
    @SerialName("channel_name") val channelName: String = "",
    val start: String,
    val stop: String = "",
)

/** Tuner conflicts, other airings and space, before a recording is scheduled or for one that is. */
@Serializable
data class RecordingPlan(
    @SerialName("source_name") val sourceName: String? = null,
    @SerialName("overlapping_titles") val overlappingTitles: List<String> = emptyList(),
    @SerialName("conflict_count") val conflictCount: Int = 0,
    @SerialName("connection_limit") val connectionLimit: Int? = null,
    val alternates: List<DvrAiring> = emptyList(),
    val evictions: List<String> = emptyList(),
    @SerialName("free_bytes") val freeBytes: Long? = null,
    @SerialName("reserve_bytes") val reserveBytes: Long = 0,
    @SerialName("estimated_bytes") val estimatedBytes: Long? = null,
)

/** PATCH /recordings/{id}: one change at a time; fields left out are kept. */
@Serializable
data class RecordingChange(
    val priority: Int? = null,
    val protected: Boolean? = null,
    @SerialName("keep_original_time") val keepOriginalTime: Boolean? = null,
    val airing: DvrAiring? = null,
)

/** GET /channels/entry: where a programme on now can be started from besides live (a buffer, or a recording of it). */
@Serializable
data class LiveProgrammeEntry(
    @SerialName("recording_id") val recordingId: String? = null,
    @SerialName("recording_resume_ms") val recordingResumeMs: Long? = null,
    @SerialName("buffer_start") val bufferStart: String? = null,
    @SerialName("buffer_resume") val bufferResume: String? = null,
)

/** POST /channels/lineup: one channel moved, hidden or shown in this profile's guide. */
@Serializable
data class LineupChange(@SerialName("channel_id") val channelId: String, val action: String)

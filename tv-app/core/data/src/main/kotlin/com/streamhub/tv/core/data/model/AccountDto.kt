package com.streamhub.tv.core.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/*
 * What the native Settings screens read (contracts/openapi.yaml): the signed-in person's devices,
 * the server's settings, its background work and stream recovery. Every field is defaulted, so a
 * server that leaves one out (an older one, or a person who may not see it) still decodes.
 */

/** GET /auth/sessions: one device signed in as this person. */
@Serializable
data class AuthSession(
    val sid: String = "",
    @SerialName("user_id") val userId: String = "",
    /** browser | tv | api */
    val kind: String = "browser",
    val label: String? = null,
    @SerialName("user_agent") val userAgent: String? = null,
    val ip: String? = null,
    @SerialName("shared_device") val sharedDevice: Boolean = false,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("last_seen_at") val lastSeenAt: String? = null,
    /** The device asking: this TV. */
    val current: Boolean = false,
)

/**
 * GET /settings. Fields a person may not see are absent (null): `home_public_address` is null for
 * anyone who does not manage the server, which is how the web hides Home network from them.
 */
@Serializable
data class ServerSettings(
    @SerialName("tmdb_api_key_set") val tmdbApiKeySet: Boolean? = null,
    @SerialName("mdblist_api_key_set") val mdblistApiKeySet: Boolean? = null,
    @SerialName("request_manager_configured") val requestManagerConfigured: Boolean? = null,
    @SerialName("epg_refresh_hours") val epgRefreshHours: Int? = null,
    @SerialName("transcode_hw") val transcodeHw: String? = null,
    @SerialName("proxy_mode") val proxyMode: String? = null,
    @SerialName("home_public_address") val homePublicAddress: Boolean? = null,
    @SerialName("home_public_address_seen") val homePublicAddressSeen: String? = null,
    @SerialName("home_shelves") val homeShelves: List<String>? = null,
    @SerialName("home_shelves_unknown") val homeShelvesUnknown: List<String>? = null,
    @SerialName("scrub_previews") val scrubPreviews: Boolean? = null,
    @SerialName("intro_detection") val introDetection: Boolean? = null,
)

/** GET /settings/request_manager. The API key is write-only. */
@Serializable
data class RequestManagerInfo(val url: String? = null, @SerialName("api_key_set") val apiKeySet: Boolean = false)

/** POST /settings/request_manager/test */
@Serializable
data class RequestManagerTest(val ok: Boolean = false, val message: String = "")

@Serializable
data class MediaAnalysisKind(val enabled: Boolean = true, val states: Map<String, Int> = emptyMap())

@Serializable
data class MediaAnalysisRunning(val kind: String = "", val title: String = "", @SerialName("started_at") val startedAt: String? = null)

@Serializable
data class MediaAnalysisFailure(val kind: String = "", val error: String? = null, val at: String? = null, val title: String? = null)

/** GET /settings/media_analysis: scrub previews and intro detection, how far each has got. */
@Serializable
data class MediaAnalysisStatus(
    val available: Boolean = true,
    val fingerprint: String = "",
    val previews: MediaAnalysisKind = MediaAnalysisKind(),
    val intro: MediaAnalysisKind = MediaAnalysisKind(),
    val running: MediaAnalysisRunning? = null,
    @SerialName("cache_bytes") val cacheBytes: Long = 0,
    @SerialName("cache_max_bytes") val cacheMaxBytes: Long = 0,
    @SerialName("recent_failures") val recentFailures: List<MediaAnalysisFailure> = emptyList(),
)

/** GET /playback/recovery, and what POST …/stop and …/resume answer. */
@Serializable
data class PlaybackRecoveryStatus(
    val paused: Boolean = false,
    @SerialName("active_sessions") val activeSessions: Int = 0,
    val stopped: Int = 0,
    val failed: Int = 0,
    @SerialName("cleanup_failed") val cleanupFailed: Int = 0,
)

@Serializable
data class Shelf(val name: String = "")

/** GET /browse/{section}/shelves (only the names are read here). */
@Serializable
data class ShelfNames(val shelves: List<Shelf> = emptyList())

/** GET /profiles/{id}/content-policy */
@Serializable
data class ContentPolicy(
    @SerialName("profile_id") val profileId: String = "",
    val restricted: Boolean = false,
    @SerialName("allowed_movie_codes") val allowedMovieCodes: List<String> = emptyList(),
    @SerialName("allowed_tv_codes") val allowedTvCodes: List<String> = emptyList(),
    @SerialName("feature_enabled") val featureEnabled: Boolean = false,
)

/** The parts of GET /auth/me the Profile section shows: how this person signs in. */
@Serializable
data class MeAccount(
    val user: MeAccountUser = MeAccountUser(),
    @SerialName("shared_device") val sharedDevice: Boolean = false,
)

@Serializable
data class MeAccountUser(
    val id: String = "",
    val email: String? = null,
    val username: String? = null,
    @SerialName("plex_username") val plexUsername: String? = null,
    @SerialName("sign_in_methods") val signInMethods: List<String> = emptyList(),
)

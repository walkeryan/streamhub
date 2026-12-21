package com.streamhub.tv.core.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/*
 * What Settings → Users reads (contracts/openapi.yaml: User, UserListItem, UserDetail, Role, Invite,
 * AuditEntry). One class serves the list and one person's page: the list's answer simply leaves the
 * detail fields out. Every field has a default so an older hub's shorter answer still decodes.
 */

/** A stream someone is playing now (NowPlaying). */
@Serializable
data class NowPlaying(
    val id: String = "",
    val title: String? = null,
    val kind: String? = null,
    val since: String? = null,
)

/** A role's or a person's limits. Null numbers and ratings are no limit. */
@Serializable
data class AccessLimits(
    @SerialName("max_streams") val maxStreams: Int? = null,
    @SerialName("rating_ceiling_movie") val ratingCeilingMovie: String? = null,
    @SerialName("rating_ceiling_tv") val ratingCeilingTv: String? = null,
    @SerialName("allow_unrated") val allowUnrated: Boolean = true,
    val iptv: Boolean = true,
    @SerialName("max_iptv_streams") val maxIptvStreams: Int? = null,
)

/** One row of a person's recent history (UserDetail.history). */
@Serializable
data class UserHistoryEntry(
    @SerialName("ref_id") val refId: String = "",
    val title: String? = null,
    val kind: String? = null,
    @SerialName("position_ms") val positionMs: Long = 0,
    @SerialName("duration_ms") val durationMs: Long? = null,
    val completed: Boolean = false,
    @SerialName("updated_at") val updatedAt: String? = null,
)

/** A user: GET /users answers the list fields, GET /users/{id} all of them. */
@Serializable
data class AdminUser(
    val id: String = "",
    /** google | plex | password | managed: how they came to be. */
    val kind: String = "managed",
    @SerialName("display_name") val displayName: String = "",
    val email: String? = null,
    val picture: String? = null,
    val avatar: String? = null,
    /** pending | active | suspended */
    val status: String = "active",
    @SerialName("role_id") val roleId: String? = null,
    @SerialName("role_name") val roleName: String? = null,
    @SerialName("profile_id") val profileId: String? = null,
    @SerialName("has_pin") val hasPin: Boolean = false,
    @SerialName("pin_kind") val pinKind: String? = null,
    @SerialName("pin_arrows") val pinArrows: Int? = null,
    @SerialName("on_shared_devices") val onSharedDevices: Boolean = false,
    @SerialName("plex_account_linked") val plexAccountLinked: Boolean = false,
    val username: String? = null,
    @SerialName("plex_username") val plexUsername: String? = null,
    @SerialName("sign_in_methods") val signInMethods: List<String> = emptyList(),
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("last_seen_at") val lastSeenAt: String? = null,
    @SerialName("now_playing") val nowPlaying: List<NowPlaying> = emptyList(),
    // ---- One person's page only ----
    val grants: List<String> = emptyList(),
    val denials: List<String> = emptyList(),
    /** The limits set on this person over their role's: a key present is overridden (its value may be null). */
    @SerialName("limit_overrides") val limitOverrides: JsonObject = JsonObject(emptyMap()),
    @SerialName("on_shared_devices_override") val onSharedDevicesOverride: Boolean? = null,
    /** The effective set: the role's, with the grants added and the denials taken away. */
    val permissions: List<String> = emptyList(),
    val limits: AccessLimits = AccessLimits(),
    val sessions: List<AuthSession> = emptyList(),
    val history: List<UserHistoryEntry> = emptyList(),
)

@Serializable
data class AdminRole(
    val id: String = "",
    val name: String = "",
    val builtin: Boolean = false,
    /** False for the Owner role. */
    val editable: Boolean = true,
    val permissions: List<String> = emptyList(),
    val limits: AccessLimits = AccessLimits(),
    @SerialName("on_shared_devices") val onSharedDevices: Boolean = true,
    @SerialName("user_count") val userCount: Int = 0,
)

/** An invite link; [url] is present only in the answer to its creation (InviteCreated), shown that once. */
@Serializable
data class AdminInvite(
    val id: String = "",
    @SerialName("role_id") val roleId: String = "",
    @SerialName("role_name") val roleName: String? = null,
    @SerialName("created_by_name") val createdByName: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    @SerialName("max_uses") val maxUses: Int = 1,
    val uses: Int = 0,
    /** open | used | expired | revoked */
    val state: String = "open",
    @SerialName("display_name") val displayName: String? = null,
    /** Set on a password setup link: the one user it is for. */
    @SerialName("user_id") val userId: String? = null,
    val url: String? = null,
)

/** POST /users/{id}/password-reset: a one-time link, shown once. */
@Serializable
data class SetupLink(val url: String = "", @SerialName("expires_at") val expiresAt: String? = null)

@Serializable
data class AuditEntry(
    val id: Long = 0,
    val at: String = "",
    val action: String = "",
    @SerialName("actor_user_id") val actorUserId: String? = null,
    @SerialName("actor_name") val actorName: String? = null,
    @SerialName("target_user_id") val targetUserId: String? = null,
    @SerialName("target_name") val targetName: String? = null,
    val detail: JsonObject = JsonObject(emptyMap()),
)

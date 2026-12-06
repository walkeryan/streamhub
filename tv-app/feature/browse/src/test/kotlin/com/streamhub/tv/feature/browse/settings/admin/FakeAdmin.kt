package com.streamhub.tv.feature.browse.settings.admin

import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.api.PollResult
import com.streamhub.tv.core.data.model.AccessLimits
import com.streamhub.tv.core.data.model.AdminInvite
import com.streamhub.tv.core.data.model.AdminRole
import com.streamhub.tv.core.data.model.AdminUser
import com.streamhub.tv.core.data.model.ApiError
import com.streamhub.tv.core.data.model.AuditEntry
import com.streamhub.tv.core.data.model.AuthSession
import com.streamhub.tv.core.data.model.NowPlaying
import com.streamhub.tv.core.data.model.PlexPin
import com.streamhub.tv.core.data.model.SetupLink
import com.streamhub.tv.core.data.model.Source
import com.streamhub.tv.core.data.model.SourceCreate
import com.streamhub.tv.core.data.model.SourceTestResult
import com.streamhub.tv.core.data.model.SourceType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Fictional household for the admin panes, and a record of every call made. */
object AdminSamples {
    val owner = AdminRole("owner", "Owner", builtin = true, editable = false, permissions = PERMISSION_GROUPS.flatMap { g -> g.items.map { it.id } }, userCount = 1)
    val family = AdminRole("family", "Family", builtin = true, permissions = listOf("watch.library", "watch.vod", "watch.live", "rooms.join", "requests.create"),
        limits = AccessLimits(maxStreams = 2, ratingCeilingMovie = "PG-13"), userCount = 2)
    val friend = AdminRole("friend", "Friend", builtin = true, permissions = listOf("watch.library", "requests.create"), limits = AccessLimits(maxStreams = 1, iptv = false), userCount = 1)
    val kids = AdminRole("kids", "Kids", permissions = listOf("watch.library"), limits = AccessLimits(maxStreams = 1, ratingCeilingMovie = "PG", ratingCeilingTv = "TV-Y7", allowUnrated = false), userCount = 0)
    val roles = listOf(owner, family, friend, kids)

    private const val NOW = "2026-12-05T12:00:00Z"
    val alex = AdminUser(id = "u1", kind = "google", displayName = "Alex Rivera", email = "alex@example.com", roleId = "owner", roleName = "Owner", profileId = "p1",
        signInMethods = listOf("google", "password"), lastSeenAt = NOW, username = "alex")
    val sam = AdminUser(id = "u2", kind = "password", displayName = "Sam Okafor", roleId = "family", roleName = "Family", profileId = "p2", hasPin = true, pinKind = "pin",
        signInMethods = listOf("password"), username = "sam", lastSeenAt = "2026-12-05T09:00:00Z",
        nowPlaying = listOf(NowPlaying("lib:movie:5", "The Glass Harbour", "movie")),
        grants = listOf("recordings.view"), denials = listOf("watch.live"),
        limitOverrides = JsonObject(mapOf("max_streams" to JsonPrimitive(3))),
        permissions = listOf("watch.library", "watch.vod", "rooms.join", "requests.create", "recordings.view"),
        limits = AccessLimits(maxStreams = 3, ratingCeilingMovie = "PG-13"),
        onSharedDevices = true,
        sessions = listOf(
            AuthSession("s1", "u2", "tv", "Living room TV", null, null, true, "2026-11-20T10:00:00Z", NOW),
            AuthSession("s2", "u2", "browser", null, "Mozilla/5.0 (Macintosh; Mac OS X)", null, false, "2026-11-01T10:00:00Z", "2026-12-04T20:00:00Z"),
        ))
    val mia = AdminUser(id = "u3", kind = "managed", displayName = "Mia", roleId = "kids", roleName = "Kids", profileId = "p3", hasPin = true, pinKind = "arrows", pinArrows = 5, lastSeenAt = "2026-12-03T18:00:00Z")
    val jordan = AdminUser(id = "u4", kind = "plex", displayName = "Jordan Lee", roleId = "friend", roleName = "Friend", status = "suspended", signInMethods = listOf("plex"), plexUsername = "jlee", lastSeenAt = "2026-11-10T10:00:00Z")
    val casey = AdminUser(id = "u5", kind = "google", displayName = "Casey Moreau", email = "casey@example.com", status = "pending", createdAt = "2026-12-05T11:40:00Z")
    val users = listOf(casey, alex, sam, mia, jordan)

    val invites = listOf(
        AdminInvite("i1", "friend", "Friend", "Alex Rivera", expiresAt = "2026-12-08T12:00:00Z", maxUses = 1, uses = 0, state = "open", displayName = "Robin"),
        AdminInvite("i2", "family", "Family", "Alex Rivera", expiresAt = "2026-12-12T12:00:00Z", maxUses = 5, uses = 2, state = "open"),
        AdminInvite("i3", "friend", "Friend", "Alex Rivera", expiresAt = "2026-11-30T12:00:00Z", maxUses = 1, uses = 1, state = "used"),
    )
    val audit = listOf(
        AuditEntry(5, "2026-12-05T11:58:00Z", "user.approve", "u1", "Alex Rivera", "u2", "Sam Okafor", JsonObject(mapOf("role_id" to JsonPrimitive("family")))),
        AuditEntry(4, "2026-12-05T10:00:00Z", "user.access_change", "u1", "Alex Rivera", "u2", "Sam Okafor"),
        AuditEntry(3, "2026-12-04T10:00:00Z", "invite.create", "u1", "Alex Rivera", detail = JsonObject(mapOf("role_id" to JsonPrimitive("friend")))),
        AuditEntry(2, "2026-12-01T10:00:00Z", "user.suspend", "u1", "Alex Rivera", "u4", "Jordan Lee"),
        AuditEntry(1, "2026-11-28T10:00:00Z", "session.revoke", "u1", "Alex Rivera", "u3", "Mia"),
    )

    val sources = listOf(
        Source("src1", SourceType.PLEX, "Home Plex", true, 1, status = "ok", lastSync = "2026-12-05T11:30:00Z", counts = mapOf("movies" to 812, "shows" to 94),
            configSummary = JsonObject(mapOf("server_url" to JsonPrimitive("http://192.168.1.20:32400/?X-Plex-Token=abc")))),
        Source("src2", SourceType.JELLYFIN, "Basement Jellyfin", true, 2, status = "syncing", lastSync = "2026-12-04T22:00:00Z", counts = mapOf("movies" to 230),
            configSummary = JsonObject(mapOf("server_url" to JsonPrimitive("http://bob:secret@10.0.0.5:8096")))),
        Source("src3", SourceType.XTREAM, "Provider One", false, 3, status = "error", counts = mapOf("channels" to 1200)),
        Source("svc1", SourceType.STREAMING_SERVICE, "Netflix", true, 9, status = "ok", serviceKey = "netflix"),
    )
}

class FakeAdmin : AdminSource {
    val calls = mutableListOf<String>()
    val bodies = mutableListOf<JsonObject>()
    var users = AdminSamples.users
    var roles = AdminSamples.roles
    var detail = AdminSamples.sam
    var pinFailure: ApiException? = null
    var sources = AdminSamples.sources
    var created: SourceCreate? = null
    var createFailure: ApiException? = null
    var polls = mutableListOf<PollResult<List<Source>>>()
    var accepted = true

    override suspend fun webUrl(path: String) = "http://hub.local$path"
    override suspend fun meId() = "u1"
    override suspend fun users() = users.also { calls += "users" }
    override suspend fun roles() = roles.also { calls += "roles" }
    override suspend fun user(userId: String) = detail.also { calls += "user:$userId" }
    override suspend fun approve(userId: String, roleId: String) = detail.also { calls += "approve:$userId:$roleId" }
    override suspend fun deny(userId: String) { calls += "deny:$userId" }
    override suspend fun patchUser(userId: String, body: JsonObject): AdminUser { calls += "patch:$userId"; bodies += body; return detail }
    override suspend fun setPin(userId: String, pin: String?, kind: String?, current: String?) {
        calls += "pin:$userId:$pin:$kind:$current"
        pinFailure?.let { if (current == null) throw it }
    }
    override suspend fun createInvite(body: JsonObject): AdminInvite { calls += "invite"; bodies += body; return AdminInvite("i9", "friend", url = "/invite/tok") }
    override suspend fun invites() = AdminSamples.invites.also { calls += "invites" }
    override suspend fun audit(userId: String?) = AdminSamples.audit.also { calls += "audit:$userId" }
    override suspend fun createRole(body: JsonObject): AdminRole { calls += "createRole"; bodies += body; return AdminRole("r9", "Teens") }
    override suspend fun patchRole(roleId: String, body: JsonObject): AdminRole { calls += "patchRole:$roleId"; bodies += body; return AdminRole(roleId, "Family") }

    override suspend fun sources() = sources.also { calls += "sources" }
    override suspend fun serviceRegistry() = emptyList<com.streamhub.tv.core.data.model.ServiceRegistryEntry>()
    override suspend fun syncSource(sourceId: String) { calls += "sync:$sourceId" }
    override suspend fun testSource(sourceId: String) = SourceTestResult(false, "Could not reach the server").also { calls += "test:$sourceId" }
    override suspend fun deleteSource(sourceId: String) { calls += "delete:$sourceId" }
    override suspend fun setSourceEnabled(sourceId: String, enabled: Boolean) { calls += "enabled:$sourceId:$enabled" }
    override suspend fun createSource(req: SourceCreate): Source {
        calls += "create:${req.type}"; created = req
        createFailure?.let { throw it }
        return Source("new", req.type, req.name, true, 5, status = "syncing")
    }
    override suspend fun startPlexPin() = PlexPin(77, "AB12", "https://plex.tv/link").also { calls += "plexPin" }
    override suspend fun pollPlexPin(pinId: Int): PollResult<List<Source>> { calls += "poll:$pinId"; return polls.removeFirstOrNull() ?: PollResult.Pending }
    override suspend fun disclaimerAccepted() = accepted

    companion object {
        fun refusal(status: Int, code: String, message: String) = ApiException(status, ApiError(code, message), message)
    }
}

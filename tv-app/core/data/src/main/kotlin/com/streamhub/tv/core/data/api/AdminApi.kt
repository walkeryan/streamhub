package com.streamhub.tv.core.data.api

import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.auth.normalizeServerUrl
import com.streamhub.tv.core.data.model.AdminInvite
import com.streamhub.tv.core.data.model.AdminRole
import com.streamhub.tv.core.data.model.AdminUser
import com.streamhub.tv.core.data.model.ApiError
import com.streamhub.tv.core.data.model.AuditEntry
import com.streamhub.tv.core.data.model.Disclaimer
import com.streamhub.tv.core.data.model.MeAccount
import com.streamhub.tv.core.data.model.PlexPin
import com.streamhub.tv.core.data.model.ServiceRegistryEntry
import com.streamhub.tv.core.data.model.SetupLink
import com.streamhub.tv.core.data.model.Source
import com.streamhub.tv.core.data.model.SourceCreate
import com.streamhub.tv.core.data.model.SourceTestResult
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The calls behind Settings → Users and Settings → Sources, made as the web app makes them
 * (web-app/src/api/people.ts and the sources hooks). Bodies that the web sends with explicit nulls
 * are built here as [JsonObject]s: the shared JSON settings drop nulls from data classes.
 */
@Singleton
class AdminApi @Inject constructor(
    private val client: HttpClient,
    private val session: SessionStore,
) {
    private suspend fun url(path: String): String =
        (session.current().apiBase ?: throw ApiException(0, null, "Server URL not set")) + path

    private fun id(v: String) = v.encodeURLPathPart()

    private suspend inline fun <reified T> HttpResponse.ok(): T {
        if (!status.isSuccess()) throw toError()
        return body()
    }

    private suspend fun HttpResponse.unit() { if (!status.isSuccess()) throw toError() }

    private suspend fun HttpResponse.toError(): ApiException {
        val text = runCatching { bodyAsText() }.getOrNull()
        val err = text?.let { runCatching { StreamHubJson.decodeFromString(ApiError.serializer(), it) }.getOrNull() }
        return ApiException(status.value, err, err?.message?.takeIf { it.isNotBlank() } ?: "HTTP ${status.value}", headers["Retry-After"]?.toIntOrNull())
    }

    private suspend inline fun <reified T> get(path: String, noinline block: HttpRequestBuilder.() -> Unit = {}): T =
        client.get(url(path), block).ok()

    /** A path the hub answers relative to itself ("/invite/<token>") as a full address to pass on. */
    suspend fun webUrl(path: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        val base = session.current().serverUrl?.let(::normalizeServerUrl) ?: return path
        return base + path
    }

    /** The signed-in user, for the "You" beside their own row. */
    suspend fun me(): MeAccount = get("/auth/me")

    // ---- People --------------------------------------------------------------------------------

    suspend fun users(): List<AdminUser> = get("/users")
    suspend fun user(userId: String): AdminUser = get("/users/${id(userId)}")
    suspend fun createUser(body: JsonObject): AdminUser = client.post(url("/users")) { setBody(body) }.ok()
    suspend fun patchUser(userId: String, body: JsonObject): AdminUser =
        client.patch(url("/users/${id(userId)}")) { setBody(body) }.ok()
    suspend fun approve(userId: String, roleId: String): AdminUser =
        client.post(url("/users/${id(userId)}/approve")) { setBody(JsonObject(mapOf("role_id" to JsonPrimitive(roleId)))) }.ok()
    suspend fun deny(userId: String) = client.post(url("/users/${id(userId)}/deny")).unit()
    suspend fun suspendUser(userId: String): AdminUser = client.post(url("/users/${id(userId)}/suspend")).ok()
    suspend fun reinstateUser(userId: String): AdminUser = client.post(url("/users/${id(userId)}/reinstate")).ok()
    suspend fun removeUser(userId: String) = client.delete(url("/users/${id(userId)}")).unit()
    /** PUT /users/{id}/pin with the body the web's `people.setPin` builds ([AccountApi.secretBody]). */
    suspend fun setPin(userId: String, pin: String?, kind: String?, current: String?) =
        client.put(url("/users/${id(userId)}/pin")) { setBody(AccountApi.secretBody(pin, kind, current)) }.unit()
    suspend fun resetPassword(userId: String): SetupLink = client.post(url("/users/${id(userId)}/password-reset")).ok()
    suspend fun unlinkMethod(userId: String, method: String): AdminUser =
        client.delete(url("/users/${id(userId)}/methods/${id(method)}")).ok()
    /** A person's name is their profile's: PATCH /profiles/{id}, as the web's useRenameProfile. */
    suspend fun renameProfile(profileId: String, name: String) =
        client.patch(url("/profiles/${id(profileId)}")) { setBody(JsonObject(mapOf("name" to JsonPrimitive(name)))) }.unit()

    suspend fun revokeSession(sid: String) = client.delete(url("/auth/sessions/${id(sid)}")).unit()
    suspend fun shareSession(sid: String, shared: Boolean) =
        client.patch(url("/auth/sessions/${id(sid)}")) { setBody(JsonObject(mapOf("shared_device" to JsonPrimitive(shared)))) }.unit()

    // ---- Roles, invites, activity --------------------------------------------------------------

    suspend fun roles(): List<AdminRole> = get("/roles")
    suspend fun createRole(body: JsonObject): AdminRole = client.post(url("/roles")) { setBody(body) }.ok()
    suspend fun patchRole(roleId: String, body: JsonObject): AdminRole = client.patch(url("/roles/${id(roleId)}")) { setBody(body) }.ok()
    suspend fun removeRole(roleId: String) = client.delete(url("/roles/${id(roleId)}")).unit()

    suspend fun invites(): List<AdminInvite> = get("/invites")
    suspend fun createInvite(body: JsonObject): AdminInvite = client.post(url("/invites")) { setBody(body) }.ok()
    suspend fun revokeInvite(inviteId: String) = client.delete(url("/invites/${id(inviteId)}")).unit()

    suspend fun audit(userId: String?): List<AuditEntry> = get("/audit") {
        userId?.let { parameter("user_id", it) }
        parameter("limit", 100)
    }

    // ---- Sources -------------------------------------------------------------------------------

    suspend fun sources(): List<Source> = get("/sources")
    /** 412 when the disclaimer has not been accepted and the source is Xtream or M3U. */
    suspend fun createSource(req: SourceCreate): Source = client.post(url("/sources")) { setBody(req) }.ok()
    /** PATCH /sources/{id} with only `enabled`: the hub's SourcePatch keeps everything else. */
    suspend fun setSourceEnabled(sourceId: String, enabled: Boolean) =
        client.patch(url("/sources/${id(sourceId)}")) { setBody(JsonObject(mapOf("enabled" to JsonPrimitive(enabled)))) }.unit()
    suspend fun deleteSource(sourceId: String) = client.delete(url("/sources/${id(sourceId)}")).unit()
    suspend fun syncSource(sourceId: String) = client.post(url("/sources/${id(sourceId)}/sync")).unit()
    suspend fun testSource(sourceId: String): SourceTestResult = client.post(url("/sources/${id(sourceId)}/test")).ok()
    suspend fun startPlexPin(): PlexPin = client.post(url("/sources/plex/pin")).ok()
    /** One poll of a Plex PIN: 428 is still waiting; 200 is linked (one source per server). */
    suspend fun pollPlexPin(pinId: Int): PollResult<List<Source>> {
        val r = client.get(url("/sources/plex/pin/$pinId"))
        return when {
            r.status == HttpStatusCode.PreconditionRequired -> PollResult.Pending
            r.status.isSuccess() -> PollResult.Done(runCatching { r.body<List<Source>>() }.getOrDefault(emptyList()))
            else -> throw r.toError()
        }
    }
    suspend fun serviceRegistry(): List<ServiceRegistryEntry> = get("/services/registry")
    suspend fun disclaimer(): Disclaimer = get("/disclaimer")
    /** The version of the notice this profile accepted, as the TV holds it. */
    suspend fun acceptedDisclaimer(): String? = session.current().profile?.disclaimerAcceptedVersion

    companion object {
        private fun strings(values: Collection<String>) = JsonArray(values.map(::JsonPrimitive))
        private fun orNull(v: String?): JsonElement = v?.let(::JsonPrimitive) ?: JsonNull
        private fun orNull(v: Int?): JsonElement = v?.let(::JsonPrimitive) ?: JsonNull

        /** PATCH /users/{id} for the permission overrides: both lists, sent whole. */
        fun overridesBody(grants: Collection<String>, denials: Collection<String>) =
            JsonObject(mapOf("grants" to strings(grants), "denials" to strings(denials)))

        /** POST /users: the secret and its kind only when there is one, as the web's `people.create`. */
        fun createUserBody(name: String, avatar: String?, roleId: String, pin: String?, kind: String?) = JsonObject(buildMap {
            put("name", JsonPrimitive(name))
            avatar?.let { put("avatar", JsonPrimitive(it)) }
            put("role_id", JsonPrimitive(roleId))
            if (!pin.isNullOrEmpty()) {
                put("pin", JsonPrimitive(pin))
                kind?.let {
                    put("kind", JsonPrimitive(it))
                    if (it == "arrows") put("arrows", JsonPrimitive(true))
                }
            } else put("pin", JsonNull)
        })

        /** A role's limits whole, nulls included: null lifts that limit. */
        fun limitsJson(maxStreams: Int?, movie: String?, tv: String?, allowUnrated: Boolean, iptv: Boolean, maxIptv: Int?) = JsonObject(mapOf(
            "max_streams" to orNull(maxStreams),
            "rating_ceiling_movie" to orNull(movie),
            "rating_ceiling_tv" to orNull(tv),
            "allow_unrated" to JsonPrimitive(allowUnrated),
            "iptv" to JsonPrimitive(iptv),
            "max_iptv_streams" to orNull(maxIptv),
        ))

        /** POST /roles, PATCH /roles/{id}: a built-in role keeps its name, so [name] is left out for one. */
        fun roleBody(name: String?, permissions: Collection<String>, limits: JsonObject, onSharedDevices: Boolean) = JsonObject(buildMap {
            name?.let { put("name", JsonPrimitive(it)) }
            put("permissions", strings(permissions))
            put("limits", limits)
            put("on_shared_devices", JsonPrimitive(onSharedDevices))
        })

        /** POST /invites; with [name] it is "Add person": once, under that name. */
        fun inviteBody(roleId: String, hours: Int, uses: Int, name: String? = null) = JsonObject(buildMap {
            put("role_id", JsonPrimitive(roleId))
            put("expires_in_hours", JsonPrimitive(hours))
            put("max_uses", JsonPrimitive(uses))
            name?.let { put("name", JsonPrimitive(it)) }
        })
    }
}

package com.streamhub.tv.core.data.api

import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.model.AuthConfig
import com.streamhub.tv.core.data.model.AuthSession
import com.streamhub.tv.core.data.model.ApiError
import com.streamhub.tv.core.data.model.ChannelGroup
import com.streamhub.tv.core.data.model.ContentPolicy
import com.streamhub.tv.core.data.model.Disclaimer
import com.streamhub.tv.core.data.model.HomeResponse
import com.streamhub.tv.core.data.model.LanguageCount
import com.streamhub.tv.core.data.model.MeAccount
import com.streamhub.tv.core.data.model.MediaAnalysisStatus
import com.streamhub.tv.core.data.model.PlaybackRecoveryStatus
import com.streamhub.tv.core.data.model.Profile
import com.streamhub.tv.core.data.model.RequestManagerInfo
import com.streamhub.tv.core.data.model.RequestManagerTest
import com.streamhub.tv.core.data.model.ServerSettings
import com.streamhub.tv.core.data.model.ServiceRegistryEntry
import com.streamhub.tv.core.data.model.ShelfNames
import com.streamhub.tv.core.data.model.Source
import com.streamhub.tv.core.data.model.SourceCreate
import com.streamhub.tv.core.data.model.TvAppRelease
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
import io.ktor.http.encodeURLPathPart
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The calls behind the native Settings screens, as the web app's Settings makes them
 * (web-app/src/screens/Settings.tsx and its sections). Kept apart from [StreamHubApi] so the
 * settings work does not crowd the catalogue's binding; the same client, session and errors.
 */
@Singleton
class AccountApi @Inject constructor(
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

    // ---- Who is signed in ----------------------------------------------------------------------

    suspend fun authConfig(): AuthConfig = get("/auth/config")
    suspend fun meAccount(): MeAccount = get("/auth/me")
    suspend fun profiles(): List<Profile> = get("/profiles")

    /** PATCH /profiles/{id} with only what changed: echoing the whole profile would overwrite a rename made elsewhere. */
    suspend fun patchProfile(profileId: String, patch: JsonObject) =
        client.patch(url("/profiles/${id(profileId)}")) { setBody(patch) }.unit()

    /**
     * PUT /profiles/{id}/pin: a new secret of [kind] ("pin", "arrows", "password"), or with [pin] null none.
     * An arrow pattern also says `arrows: true`, all a hub from before kinds understands. [current] is
     * one's own current secret when the hub asked for it (403 `current_pin_required`).
     */
    suspend fun setProfilePin(profileId: String, pin: String?, kind: String?, current: String? = null) =
        client.put(url("/profiles/${id(profileId)}/pin")) { setBody(secretBody(pin, kind, current)) }.unit()

    suspend fun prefs(profileId: String): JsonObject = get("/profiles/${id(profileId)}/prefs")
    /** One namespace of the profile's preferences; the server merges namespaces. */
    suspend fun patchPrefs(profileId: String, namespace: String, value: JsonElement, onlyMissing: Boolean = false): JsonObject =
        client.patch(url("/profiles/${id(profileId)}/prefs")) {
            parameter("only_missing", onlyMissing)
            setBody(JsonObject(mapOf(namespace to value)))
        }.ok()

    // ---- Sign-in methods -----------------------------------------------------------------------

    /** Sets a first password (with a username) or changes it (with the current one). */
    suspend fun setPassword(newPassword: String, currentPassword: String?, username: String?) =
        client.put(url("/auth/password")) {
            setBody(buildJsonObject {
                put("new_password", newPassword)
                currentPassword?.let { put("current_password", it) }
                username?.let { put("username", it) }
            })
        }.unit()

    suspend fun unlinkMethod(method: String) = client.delete(url("/auth/methods/${id(method)}")).unit()

    // ---- Devices -------------------------------------------------------------------------------

    suspend fun sessions(): List<AuthSession> = get("/auth/sessions")
    suspend fun renameSession(sid: String, label: String): AuthSession =
        client.patch(url("/auth/sessions/${id(sid)}")) { setBody(buildJsonObject { put("label", label) }) }.ok()
    suspend fun shareSession(sid: String, shared: Boolean): AuthSession =
        client.patch(url("/auth/sessions/${id(sid)}")) { setBody(buildJsonObject { put("shared_device", shared) }) }.ok()
    suspend fun revokeSession(sid: String) = client.delete(url("/auth/sessions/${id(sid)}")).unit()

    // ---- Catalogue the sections list -----------------------------------------------------------

    suspend fun home(): HomeResponse = get("/home")
    suspend fun channelLanguages(): List<LanguageCount> = get("/channels/languages")
    /** Every group of every language, the hidden ones included: Parental's list. */
    suspend fun allChannelGroups(): List<ChannelGroup> = get("/channels/groups") {
        parameter("language", "all"); parameter("include_hidden", true)
    }
    suspend fun hideChannelGroup(groupId: String, hidden: Boolean) =
        client.patch(url("/channels/groups/${id(groupId)}")) { setBody(buildJsonObject { put("hidden", hidden) }) }.unit()
    suspend fun shelves(section: String): ShelfNames = get("/browse/${id(section)}/shelves") {
        parameter("limit_rows", 40); parameter("limit_items", 1)
    }

    // ---- Server settings -----------------------------------------------------------------------

    suspend fun settings(): ServerSettings = get("/settings")
    suspend fun patchSettings(patch: JsonObject) = client.patch(url("/settings")) { setBody(patch) }.unit()
    suspend fun setTmdbKey(key: String) = client.put(url("/settings/tmdb_key")) { setBody(buildJsonObject { put("api_key", key) }) }.unit()
    suspend fun setMdblistKey(key: String) = client.put(url("/settings/mdblist_key")) { setBody(buildJsonObject { put("api_key", key) }) }.unit()
    suspend fun requestManager(): RequestManagerInfo = get("/settings/request_manager")
    /** [url] null removes the request manager. */
    suspend fun saveRequestManager(url: String?, apiKey: String?): RequestManagerInfo =
        client.put(url("/settings/request_manager")) {
            setBody(JsonObject(buildMap {
                put("url", url?.let(::JsonPrimitive) ?: JsonNull)
                apiKey?.let { put("api_key", JsonPrimitive(it)) }
            }))
        }.ok()
    suspend fun testRequestManager(): RequestManagerTest = client.post(url("/settings/request_manager/test")).ok()
    suspend fun mediaAnalysis(): MediaAnalysisStatus = get("/settings/media_analysis")
    suspend fun recovery(): PlaybackRecoveryStatus = get("/playback/recovery")
    suspend fun stopAllStreams(): PlaybackRecoveryStatus =
        client.post(url("/playback/recovery/stop")) { setBody(buildJsonObject { put("confirm", true) }) }.ok()
    suspend fun resumePlayback(): PlaybackRecoveryStatus =
        client.post(url("/playback/recovery/resume")) { setBody(buildJsonObject { put("confirm", true) }) }.ok()

    // ---- Parental ------------------------------------------------------------------------------

    suspend fun contentPolicy(profileId: String): ContentPolicy = get("/profiles/${id(profileId)}/content-policy")

    // ---- Streaming services (sources of type streaming_service) --------------------------------

    suspend fun sources(): List<Source> = get("/sources")
    suspend fun createSource(req: SourceCreate): Source = client.post(url("/sources")) { setBody(req) }.ok()
    suspend fun deleteSource(sourceId: String) = client.delete(url("/sources/${id(sourceId)}")).unit()
    suspend fun serviceRegistry(): List<ServiceRegistryEntry> = get("/services/registry")

    // ---- About ---------------------------------------------------------------------------------

    suspend fun disclaimer(): Disclaimer = get("/disclaimer")
    /** The published TV build, or null when this server publishes none (404). */
    suspend fun tvRelease(): TvAppRelease? {
        val r = client.get(url("/app/tv"))
        return if (r.status.value == 404) null else r.ok()
    }

    companion object {
        /** The body of a PUT …/pin: as the web's `withKind` builds it. */
        fun secretBody(pin: String?, kind: String?, current: String?): JsonObject = JsonObject(buildMap {
            put("pin", pin?.let(::JsonPrimitive) ?: JsonNull)
            if (pin != null && kind != null) {
                put("kind", JsonPrimitive(kind))
                if (kind == "arrows") put("arrows", JsonPrimitive(true))
            }
            current?.let { put("current_pin", JsonPrimitive(it)) }
        })
    }
}

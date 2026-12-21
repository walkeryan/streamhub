package com.streamhub.tv.feature.browse.settings

import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.model.AuthConfig
import com.streamhub.tv.core.data.model.AuthSession
import com.streamhub.tv.core.data.model.ChannelGroup
import com.streamhub.tv.core.data.model.ContentPolicy
import com.streamhub.tv.core.data.model.Disclaimer
import com.streamhub.tv.core.data.model.HomeResponse
import com.streamhub.tv.core.data.model.LanguageCount
import com.streamhub.tv.core.data.model.MeAccount
import com.streamhub.tv.core.data.model.MeAccountUser
import com.streamhub.tv.core.data.model.MediaAnalysisFailure
import com.streamhub.tv.core.data.model.MediaAnalysisKind
import com.streamhub.tv.core.data.model.MediaAnalysisRunning
import com.streamhub.tv.core.data.model.MediaAnalysisStatus
import com.streamhub.tv.core.data.model.PlaybackRecoveryStatus
import com.streamhub.tv.core.data.model.Profile
import com.streamhub.tv.core.data.model.RequestManagerInfo
import com.streamhub.tv.core.data.model.RequestManagerTest
import com.streamhub.tv.core.data.model.Row
import com.streamhub.tv.core.data.model.ServerSettings
import com.streamhub.tv.core.data.model.ServiceRegistryEntry
import com.streamhub.tv.core.data.model.Source
import com.streamhub.tv.core.data.model.SourceType
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Instant

/** A household in memory for the Settings view model and screenshots; it records what was sent. */
class FakeAccount : AccountSource {
    var profile = Profile("p1", "Alex", isAdmin = true, themeId = "midnight", languages = listOf("en"), hasPin = true, pinKind = "pin")
    var config = AuthConfig(googleEnabled = true, plexEnabled = true, passwordEnabled = true, contentPolicyEnabled = false)
    var me: MeAccount? = MeAccount(MeAccountUser("u1", email = "alex@example.test", username = "alex", signInMethods = listOf("google", "password")))
    var prefs = JsonObject(emptyMap())
    var failPrefs = false
    var settingsDoc = ServerSettings(
        tmdbApiKeySet = true, mdblistApiKeySet = false, requestManagerConfigured = true, epgRefreshHours = 12, transcodeHw = "vaapi", proxyMode = "auto",
        homePublicAddress = true, homePublicAddressSeen = "203.0.113.24", homeShelves = listOf("Trending", "movies:Award Winners", "Documentaries"),
        homeShelvesUnknown = listOf("Documentaries"), scrubPreviews = true, introDetection = true,
    )
    var services = mutableListOf(
        Source("s1", SourceType.PLEX, "Home Plex", true, 0, status = "ok"),
        Source("s2", SourceType.STREAMING_SERVICE, "Netflix", true, 1, status = "ok", serviceKey = "netflix"),
    )
    /** The next secret change answers 403 current_pin_required unless [current] is given. */
    var wantCurrent = false
    var recoveryCalls = 0

    val patches = mutableListOf<JsonObject>()
    val prefWrites = mutableListOf<Pair<String, JsonElement>>()
    val secrets = mutableListOf<Triple<String?, String?, String?>>()
    val settingsPatches = mutableListOf<JsonObject>()
    val added = mutableListOf<String>()
    val deleted = mutableListOf<String>()
    var saved: Profile? = null

    private val now = Instant.now()
    private fun ago(minutes: Long) = now.minusSeconds(minutes * 60).toString()

    override suspend fun currentProfile() = profile
    override suspend fun saveProfile(profile: Profile) { saved = profile; this.profile = profile }
    override suspend fun authConfig() = config
    override suspend fun meAccount() = me ?: throw ApiException(404, null, "Not found")
    override suspend fun profiles() = listOf(profile, Profile("p2", "Sam", kids = true), Profile("p3", "Robin", hasPin = true, pinKind = "arrows", pinArrows = 5))
    override suspend fun patchProfile(profileId: String, patch: JsonObject) { patches += patch }
    override suspend fun setProfilePin(profileId: String, pin: String?, kind: String?, current: String?) {
        if (wantCurrent && current == null) throw ApiException(403, com.streamhub.tv.core.data.model.ApiError("current_pin_required", "Enter the current PIN."), "Enter the current PIN.")
        secrets += Triple(pin, kind, current)
    }
    override suspend fun prefs(profileId: String) = if (failPrefs) throw ApiException(500, null, "boom") else prefs
    override suspend fun patchPref(profileId: String, namespace: String, value: JsonElement): JsonObject {
        if (failPrefs) throw ApiException(500, null, "boom")
        prefWrites += namespace to value
        prefs = JsonObject(prefs + (namespace to value))
        return prefs
    }
    override suspend fun setPassword(newPassword: String, currentPassword: String?, username: String?) {}
    override suspend fun unlinkMethod(method: String) {}

    override suspend fun sessions() = listOf(
        AuthSession("a", kind = "tv", label = "Living room TV", sharedDevice = true, createdAt = ago(60 * 24 * 20), lastSeenAt = ago(0), current = true),
        AuthSession("b", kind = "browser", userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_0)", createdAt = ago(60 * 24 * 3), lastSeenAt = ago(45)),
        AuthSession("c", kind = "api", userAgent = "StreamHub Android (Linux; Android 14)", createdAt = ago(60 * 24 * 60), lastSeenAt = ago(60 * 30)),
    )
    override suspend fun renameSession(sid: String, label: String) {}
    override suspend fun shareSession(sid: String, shared: Boolean) {}
    override suspend fun revokeSession(sid: String) {}

    override suspend fun home() = HomeResponse(rows = listOf(Row("continue", "Continue Watching"), Row("new", "New Releases"), Row("trending", "Trending Now"), Row("live", "On Now"), Row("mylist", "My List")))
    override suspend fun channelLanguages() = listOf(LanguageCount("en", "English", 1240), LanguageCount("es", "Spanish", 310), LanguageCount("fr", "fr", 96), LanguageCount("de", "German", 42))
    override suspend fun allChannelGroups() = listOf(
        ChannelGroup("g1", "s1", "News", 40, false, path = "News"),
        ChannelGroup("g2", "s1", "Sports", 80, true, path = "Sports"),
        ChannelGroup("g3", "s1", "Football", 22, false, parent = "Sports", path = "Sports / Football"),
        ChannelGroup("g4", "s1", "Kids", 18, false, path = "Kids"),
        ChannelGroup("g5", "s1", "Adult", 12, true, path = "Adult"),
    )
    override suspend fun hideChannelGroup(groupId: String, hidden: Boolean) {}
    override suspend fun shelves(section: String) = if (section == "movies") listOf("New Releases", "Trending", "Award Winners", "Classics", "Family Night") else listOf("New Releases", "Trending", "Award Winners", "Reality")

    override suspend fun settings() = settingsDoc
    override suspend fun patchSettings(patch: JsonObject) { settingsPatches += patch }
    override suspend fun setTmdbKey(key: String) {}
    override suspend fun setMdblistKey(key: String) {}
    override suspend fun requestManager() = RequestManagerInfo("http://requests.home.test:5055", true)
    override suspend fun saveRequestManager(url: String?, apiKey: String?) = RequestManagerInfo(url, apiKey != null)
    override suspend fun testRequestManager() = RequestManagerTest(true, "Connected to Jellyseerr 2.1.")
    override suspend fun mediaAnalysis() = MediaAnalysisStatus(
        fingerprint = "chromaprint",
        previews = MediaAnalysisKind(true, mapOf("done" to 812, "queued" to 40, "failed" to 3, "skipped" to 120)),
        intro = MediaAnalysisKind(true, mapOf("done" to 230, "queued" to 12, "fingerprinted" to 18, "failed" to 1)),
        running = MediaAnalysisRunning("previews", "The Quiet Harbour", ago(2)),
        cacheBytes = 3_400_000_000, cacheMaxBytes = 10_737_418_240,
        recentFailures = listOf(MediaAnalysisFailure("intro", "Audio stream could not be read", ago(90), "Northern Lights S2E4")),
    )
    override suspend fun recovery(): PlaybackRecoveryStatus { recoveryCalls++; return PlaybackRecoveryStatus(paused = false, activeSessions = 3) }
    override suspend fun stopAllStreams() = PlaybackRecoveryStatus(paused = true, activeSessions = 0, stopped = 3)
    override suspend fun resumePlayback() = PlaybackRecoveryStatus(paused = false)

    override suspend fun contentPolicy(profileId: String) = ContentPolicy(profileId, restricted = true, allowedMovieCodes = listOf("G", "PG"), allowedTvCodes = listOf("TV-Y", "TV-Y7", "TV-G"), featureEnabled = true)

    override suspend fun sources() = services.toList()
    override suspend fun addService(key: String, name: String) { added += key; services += Source("n$key", SourceType.STREAMING_SERVICE, name, true, 9, status = "ok", serviceKey = key) }
    override suspend fun deleteSource(sourceId: String) { deleted += sourceId; services.removeAll { it.id == sourceId } }
    override suspend fun serviceRegistry() = listOf(ServiceRegistryEntry("netflix", "Netflix"), ServiceRegistryEntry("disney", "Disney+"), ServiceRegistryEntry("max", "Max"))

    override suspend fun disclaimer() = Disclaimer("3", "StreamHub plays media from sources you add.\n\nYou are responsible for having the rights to what you watch.")
}

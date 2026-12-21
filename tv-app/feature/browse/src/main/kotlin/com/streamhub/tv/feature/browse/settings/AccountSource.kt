package com.streamhub.tv.feature.browse.settings

import com.streamhub.tv.core.data.api.AccountApi
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.model.AuthConfig
import com.streamhub.tv.core.data.model.AuthSession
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
import com.streamhub.tv.core.data.model.Source
import com.streamhub.tv.core.data.model.SourceCreate
import com.streamhub.tv.core.data.model.SourceType
import com.streamhub.tv.core.data.repo.MeRepository
import com.streamhub.tv.core.ui.theme.ThemeRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the native Settings sections read and change: the hub's calls (as the web app's Settings
 * makes them) and the TV's own copy of who is signed in. An interface so the view model is tested
 * against a fake; every call a fake leaves out fails, which the screen shows as it shows a server error.
 */
interface AccountSource {
    /** The signed-in profile as the TV holds it. */
    suspend fun currentProfile(): Profile? = null
    /** Keeps the TV's copy of the profile in step after a change made here. */
    suspend fun saveProfile(profile: Profile) {}
    /** Applies a theme on this TV at once (the web app does the same with setTheme). */
    suspend fun applyTheme(themeId: String) {}
    /** /auth/me was read again: what the person may do follows a change of their own account. */
    suspend fun refreshAccess() {}

    suspend fun authConfig(): AuthConfig = unfaked()
    suspend fun meAccount(): MeAccount = unfaked()
    suspend fun profiles(): List<Profile> = unfaked()
    suspend fun patchProfile(profileId: String, patch: JsonObject): Unit = unfaked()
    suspend fun setProfilePin(profileId: String, pin: String?, kind: String?, current: String?): Unit = unfaked()
    suspend fun prefs(profileId: String): JsonObject = unfaked()
    suspend fun patchPref(profileId: String, namespace: String, value: JsonElement): JsonObject = unfaked()
    suspend fun setPassword(newPassword: String, currentPassword: String?, username: String?): Unit = unfaked()
    suspend fun unlinkMethod(method: String): Unit = unfaked()

    suspend fun sessions(): List<AuthSession> = unfaked()
    suspend fun renameSession(sid: String, label: String): Unit = unfaked()
    suspend fun shareSession(sid: String, shared: Boolean): Unit = unfaked()
    suspend fun revokeSession(sid: String): Unit = unfaked()

    suspend fun home(): HomeResponse = unfaked()
    suspend fun channelLanguages(): List<LanguageCount> = unfaked()
    suspend fun allChannelGroups(): List<ChannelGroup> = unfaked()
    suspend fun hideChannelGroup(groupId: String, hidden: Boolean): Unit = unfaked()
    suspend fun shelves(section: String): List<String> = unfaked()

    suspend fun settings(): ServerSettings = unfaked()
    suspend fun patchSettings(patch: JsonObject): Unit = unfaked()
    suspend fun setTmdbKey(key: String): Unit = unfaked()
    suspend fun setMdblistKey(key: String): Unit = unfaked()
    suspend fun requestManager(): RequestManagerInfo = unfaked()
    suspend fun saveRequestManager(url: String?, apiKey: String?): RequestManagerInfo = unfaked()
    suspend fun testRequestManager(): RequestManagerTest = unfaked()
    suspend fun mediaAnalysis(): MediaAnalysisStatus = unfaked()
    suspend fun recovery(): PlaybackRecoveryStatus = unfaked()
    suspend fun stopAllStreams(): PlaybackRecoveryStatus = unfaked()
    suspend fun resumePlayback(): PlaybackRecoveryStatus = unfaked()

    suspend fun contentPolicy(profileId: String): ContentPolicy = unfaked()

    suspend fun sources(): List<Source> = unfaked()
    suspend fun addService(key: String, name: String): Unit = unfaked()
    suspend fun deleteSource(sourceId: String): Unit = unfaked()
    suspend fun serviceRegistry(): List<ServiceRegistryEntry> = unfaked()

    suspend fun disclaimer(): Disclaimer = unfaked()
}

private fun unfaked(): Nothing = throw UnsupportedOperationException("not available")

/** [AccountSource] over the hub ([AccountApi]) and the TV's session and theme. */
@Singleton
class AccountRepository @Inject constructor(
    private val api: AccountApi,
    private val sessions: SessionStore,
    private val themes: ThemeRepository,
    private val me: MeRepository,
) : AccountSource {
    override suspend fun currentProfile(): Profile? = sessions.current().profile
    override suspend fun saveProfile(profile: Profile) {
        // Only over the same person: a switch made meanwhile is not undone by a late answer.
        if (sessions.current().profile?.id == profile.id) sessions.updateProfile(profile)
    }
    override suspend fun applyTheme(themeId: String) = themes.select(themeId)
    override suspend fun refreshAccess() { me.refresh() }

    override suspend fun authConfig() = api.authConfig()
    override suspend fun meAccount() = api.meAccount()
    override suspend fun profiles() = api.profiles()
    override suspend fun patchProfile(profileId: String, patch: JsonObject) = api.patchProfile(profileId, patch)
    override suspend fun setProfilePin(profileId: String, pin: String?, kind: String?, current: String?) = api.setProfilePin(profileId, pin, kind, current)
    override suspend fun prefs(profileId: String) = api.prefs(profileId)
    override suspend fun patchPref(profileId: String, namespace: String, value: JsonElement) = api.patchPrefs(profileId, namespace, value)
    override suspend fun setPassword(newPassword: String, currentPassword: String?, username: String?) = api.setPassword(newPassword, currentPassword, username)
    override suspend fun unlinkMethod(method: String) = api.unlinkMethod(method)

    override suspend fun sessions() = api.sessions()
    override suspend fun renameSession(sid: String, label: String) { api.renameSession(sid, label) }
    override suspend fun shareSession(sid: String, shared: Boolean) { api.shareSession(sid, shared) }
    override suspend fun revokeSession(sid: String) = api.revokeSession(sid)

    override suspend fun home() = api.home()
    override suspend fun channelLanguages() = api.channelLanguages()
    override suspend fun allChannelGroups() = api.allChannelGroups()
    override suspend fun hideChannelGroup(groupId: String, hidden: Boolean) = api.hideChannelGroup(groupId, hidden)
    override suspend fun shelves(section: String) = api.shelves(section).shelves.map { it.name }

    override suspend fun settings() = api.settings()
    override suspend fun patchSettings(patch: JsonObject) = api.patchSettings(patch)
    override suspend fun setTmdbKey(key: String) = api.setTmdbKey(key)
    override suspend fun setMdblistKey(key: String) = api.setMdblistKey(key)
    override suspend fun requestManager() = api.requestManager()
    override suspend fun saveRequestManager(url: String?, apiKey: String?) = api.saveRequestManager(url, apiKey)
    override suspend fun testRequestManager() = api.testRequestManager()
    override suspend fun mediaAnalysis() = api.mediaAnalysis()
    override suspend fun recovery() = api.recovery()
    override suspend fun stopAllStreams() = api.stopAllStreams()
    override suspend fun resumePlayback() = api.resumePlayback()

    override suspend fun contentPolicy(profileId: String) = api.contentPolicy(profileId)

    override suspend fun sources() = api.sources()
    override suspend fun addService(key: String, name: String) {
        api.createSource(SourceCreate(type = SourceType.STREAMING_SERVICE, name = name, serviceKey = key, config = JsonObject(emptyMap())))
    }
    override suspend fun deleteSource(sourceId: String) = api.deleteSource(sourceId)
    override suspend fun serviceRegistry() = api.serviceRegistry()

    override suspend fun disclaimer() = api.disclaimer()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class SettingsModule {
    @Binds abstract fun account(repo: AccountRepository): AccountSource
}

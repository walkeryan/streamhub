package com.streamhub.tv.feature.browse.settings.admin

import com.streamhub.tv.core.data.api.AdminApi
import com.streamhub.tv.core.data.api.PollResult
import com.streamhub.tv.core.data.model.AdminInvite
import com.streamhub.tv.core.data.model.AdminRole
import com.streamhub.tv.core.data.model.AdminUser
import com.streamhub.tv.core.data.model.AuditEntry
import com.streamhub.tv.core.data.model.PlexPin
import com.streamhub.tv.core.data.model.ServiceRegistryEntry
import com.streamhub.tv.core.data.model.SetupLink
import com.streamhub.tv.core.data.model.Source
import com.streamhub.tv.core.data.model.SourceCreate
import com.streamhub.tv.core.data.model.SourceTestResult
import com.streamhub.tv.core.data.repo.MeRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.JsonObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What Users and Sources read and change on the hub. An interface so the view models are tested
 * against a fake; a call a fake leaves out fails, which the screen shows as a server error.
 */
interface AdminSource {
    /** A path the hub answers relative to itself, as the full address to pass on. */
    suspend fun webUrl(path: String): String = path
    /** The signed-in user's id, for "You". */
    suspend fun meId(): String? = null
    /** After a change to people: what this person may do is read again (the web's refreshMe). */
    suspend fun refreshAccess() {}

    suspend fun users(): List<AdminUser> = unfaked()
    suspend fun user(userId: String): AdminUser = unfaked()
    suspend fun createUser(body: JsonObject): AdminUser = unfaked()
    suspend fun patchUser(userId: String, body: JsonObject): AdminUser = unfaked()
    suspend fun approve(userId: String, roleId: String): AdminUser = unfaked()
    suspend fun deny(userId: String): Unit = unfaked()
    suspend fun suspendUser(userId: String): AdminUser = unfaked()
    suspend fun reinstateUser(userId: String): AdminUser = unfaked()
    suspend fun removeUser(userId: String): Unit = unfaked()
    suspend fun setPin(userId: String, pin: String?, kind: String?, current: String?): Unit = unfaked()
    suspend fun resetPassword(userId: String): SetupLink = unfaked()
    suspend fun unlinkMethod(userId: String, method: String): AdminUser = unfaked()
    suspend fun renameProfile(profileId: String, name: String): Unit = unfaked()
    suspend fun revokeSession(sid: String): Unit = unfaked()
    suspend fun shareSession(sid: String, shared: Boolean): Unit = unfaked()

    suspend fun roles(): List<AdminRole> = unfaked()
    suspend fun createRole(body: JsonObject): AdminRole = unfaked()
    suspend fun patchRole(roleId: String, body: JsonObject): AdminRole = unfaked()
    suspend fun removeRole(roleId: String): Unit = unfaked()
    suspend fun invites(): List<AdminInvite> = unfaked()
    suspend fun createInvite(body: JsonObject): AdminInvite = unfaked()
    suspend fun revokeInvite(inviteId: String): Unit = unfaked()
    suspend fun audit(userId: String?): List<AuditEntry> = unfaked()

    suspend fun sources(): List<Source> = unfaked()
    suspend fun createSource(req: SourceCreate): Source = unfaked()
    suspend fun setSourceEnabled(sourceId: String, enabled: Boolean): Unit = unfaked()
    suspend fun deleteSource(sourceId: String): Unit = unfaked()
    suspend fun syncSource(sourceId: String): Unit = unfaked()
    suspend fun testSource(sourceId: String): SourceTestResult = unfaked()
    suspend fun startPlexPin(): PlexPin = unfaked()
    suspend fun pollPlexPin(pinId: Int): PollResult<List<Source>> = unfaked()
    suspend fun serviceRegistry(): List<ServiceRegistryEntry> = unfaked()
    /** Whether this profile has accepted the current notice (Xtream and M3U need it); true when it cannot be told. */
    suspend fun disclaimerAccepted(): Boolean = true
}

private fun unfaked(): Nothing = throw UnsupportedOperationException("not available")

/** [AdminSource] over the hub ([AdminApi]). */
@Singleton
class AdminRepository @Inject constructor(
    private val api: AdminApi,
    private val me: MeRepository,
) : AdminSource {
    override suspend fun webUrl(path: String) = api.webUrl(path)
    override suspend fun meId() = runCatching { api.me().user.id.ifBlank { null } }.getOrNull()
    override suspend fun refreshAccess() { runCatching { me.refresh() } }

    override suspend fun users() = api.users()
    override suspend fun user(userId: String) = api.user(userId)
    override suspend fun createUser(body: JsonObject) = api.createUser(body)
    override suspend fun patchUser(userId: String, body: JsonObject) = api.patchUser(userId, body)
    override suspend fun approve(userId: String, roleId: String) = api.approve(userId, roleId)
    override suspend fun deny(userId: String) = api.deny(userId)
    override suspend fun suspendUser(userId: String) = api.suspendUser(userId)
    override suspend fun reinstateUser(userId: String) = api.reinstateUser(userId)
    override suspend fun removeUser(userId: String) = api.removeUser(userId)
    override suspend fun setPin(userId: String, pin: String?, kind: String?, current: String?) = api.setPin(userId, pin, kind, current)
    override suspend fun resetPassword(userId: String) = api.resetPassword(userId)
    override suspend fun unlinkMethod(userId: String, method: String) = api.unlinkMethod(userId, method)
    override suspend fun renameProfile(profileId: String, name: String) = api.renameProfile(profileId, name)
    override suspend fun revokeSession(sid: String) = api.revokeSession(sid)
    override suspend fun shareSession(sid: String, shared: Boolean) = api.shareSession(sid, shared)

    override suspend fun roles() = api.roles()
    override suspend fun createRole(body: JsonObject) = api.createRole(body)
    override suspend fun patchRole(roleId: String, body: JsonObject) = api.patchRole(roleId, body)
    override suspend fun removeRole(roleId: String) = api.removeRole(roleId)
    override suspend fun invites() = api.invites()
    override suspend fun createInvite(body: JsonObject) = api.createInvite(body)
    override suspend fun revokeInvite(inviteId: String) = api.revokeInvite(inviteId)
    override suspend fun audit(userId: String?) = api.audit(userId)

    override suspend fun sources() = api.sources()
    override suspend fun createSource(req: SourceCreate) = api.createSource(req)
    override suspend fun setSourceEnabled(sourceId: String, enabled: Boolean) = api.setSourceEnabled(sourceId, enabled)
    override suspend fun deleteSource(sourceId: String) = api.deleteSource(sourceId)
    override suspend fun syncSource(sourceId: String) = api.syncSource(sourceId)
    override suspend fun testSource(sourceId: String) = api.testSource(sourceId)
    override suspend fun startPlexPin() = api.startPlexPin()
    override suspend fun pollPlexPin(pinId: Int) = api.pollPlexPin(pinId)
    override suspend fun serviceRegistry() = api.serviceRegistry()
    override suspend fun disclaimerAccepted(): Boolean {
        val current = runCatching { api.disclaimer().version }.getOrNull() ?: return true
        return api.acceptedDisclaimer() == current
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AdminModule {
    @Binds abstract fun admin(repo: AdminRepository): AdminSource
}

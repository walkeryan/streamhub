package com.streamhub.tv.feature.browse.settings.admin

import com.streamhub.tv.core.data.model.AccessLimits
import com.streamhub.tv.core.data.model.AdminInvite
import com.streamhub.tv.core.data.model.AdminRole
import com.streamhub.tv.core.data.model.AdminUser
import com.streamhub.tv.core.data.model.Source
import kotlinx.serialization.json.JsonElement

/**
 * What the Users pane asks of its view model. An interface so the pane's content renders in tests
 * (screenshots) with a stand-in that does nothing.
 */
interface UsersActions {
    fun start() {}
    fun stop() {}
    fun retry() {}
    fun selectTab(tab: UsersTab) {}
    fun retryInvites() {}
    fun retryAudit() {}
    fun showAudit(userId: String?) {}
    fun openUser(id: String) {}
    fun retryDetail() {}
    fun closeUser() {}
    fun noticeShown() {}
    fun linkShown() {}
    fun approve(u: AdminUser, role: AdminRole) {}
    fun deny(u: AdminUser) {}
    fun addManaged(name: String, roleId: String, pin: String, kind: String, avatar: String = UsersViewModel.DEFAULT_AVATAR, ok: () -> Unit, fail: (String) -> Unit) {}
    fun addPerson(name: String, roleId: String, ok: () -> Unit, fail: (String) -> Unit) {}
    fun setRole(role: AdminRole) {}
    fun setPermission(permission: String, on: Boolean) {}
    fun setLimit(key: String, value: JsonElement) {}
    fun resetLimit(key: String) {}
    fun setShared(on: Boolean?) {}
    fun setPlexLinked(on: Boolean) {}
    fun rename(raw: String, ok: () -> Unit, fail: (String) -> Unit) {}
    fun setPin(pin: String?, kind: String?, current: String? = null, needCurrent: () -> Unit = {}, ok: () -> Unit = {}, fail: (String) -> Unit = {}) {}
    fun suspendUser() {}
    fun reinstateUser() {}
    fun removeUser(ok: () -> Unit = {}) {}
    fun resetPassword() {}
    fun unlink(method: String) {}
    fun revokeSession(sid: String, name: String) {}
    fun shareSession(sid: String, shared: Boolean) {}
    fun saveRole(role: AdminRole?, name: String, permissions: Collection<String>, limits: AccessLimits, shared: Boolean, ok: () -> Unit, fail: (String) -> Unit) {}
    fun deleteRole(role: AdminRole) {}
    fun createInvite(roleId: String, hours: Int, uses: Int) {}
    fun revokeInvite(invite: AdminInvite) {}
}

/** What the Sources pane asks of its view model (see [UsersActions]). */
interface SourcesActions {
    fun start() {}
    fun retry() {}
    fun stop() {}
    fun noticeShown() {}
    fun disclaimerShown() {}
    fun sync(s: Source) {}
    fun test(s: Source) {}
    fun setEnabled(s: Source, enabled: Boolean) {}
    fun remove(s: Source) {}
    fun toggleService(svc: ServiceChoice) {}
    fun openAdd(kind: AddKind, open: () -> Unit) { open() }
    fun add(kind: AddKind, values: Map<String, String>, ok: () -> Unit, errors: (Map<String, String>) -> Unit, fail: (String) -> Unit) {}
    fun startPlex() {}
    fun cancelPlex() {}
}

package com.streamhub.tv.feature.browse.settings.admin

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.AdminApi
import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.model.AccessLimits
import com.streamhub.tv.core.data.model.AdminInvite
import com.streamhub.tv.core.data.model.AdminRole
import com.streamhub.tv.core.data.model.AdminUser
import com.streamhub.tv.core.data.model.AuditEntry
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject

/** The web's tabs, as a row of buttons at the top of the pane. */
enum class UsersTab(val label: String) { People("People"), Roles("Roles"), Invites("Invites"), Activity("Activity") }

/** A notice for the screen's toast; [seq] makes the same words twice show twice. */
data class AdminNotice(val message: String, val error: Boolean, val seq: Long)

/** A link shown once (an invite, a setup link): a TV cannot copy, so it is shown as text and as a QR code. */
data class ShownLink(val title: String, val text: String, val url: String)

data class UsersState(
    val loading: Boolean = true,
    val error: String? = null,
    val users: List<AdminUser> = emptyList(),
    val roles: List<AdminRole> = emptyList(),
    val meId: String? = null,
    val tab: UsersTab = UsersTab.People,
    val invites: List<AdminInvite>? = null,
    val invitesError: String? = null,
    val audit: List<AuditEntry>? = null,
    val auditError: String? = null,
    /** Whose activity is shown; null is everyone. */
    val auditUser: String? = null,
    /** The person whose page is open over the list. */
    val openUserId: String? = null,
    val detail: AdminUser? = null,
    val detailError: String? = null,
    val busy: Boolean = false,
    val link: ShownLink? = null,
    val notice: AdminNotice? = null,
) {
    val pending: List<AdminUser> get() = users.filter { it.status == "pending" }
    val others: List<AdminUser> get() = users.filter { it.status != "pending" }
    /** Family is what the server gives a managed user it is told nothing about (the web's fallback). */
    val fallbackRole: AdminRole? get() = roles.firstOrNull { it.id == "family" } ?: roles.firstOrNull { it.editable } ?: roles.firstOrNull()
    /** The roles one may hand out in an invite or to a new person: never Owner. */
    val offered: List<AdminRole> get() = roles.filter { it.editable }
    fun roleName(id: String?): String = roles.firstOrNull { it.id == id }?.name ?: id.orEmpty()
}

/** The limit fields the contract takes, in the web's LIMIT_KEYS order. */
val LIMIT_KEYS = listOf("max_streams", "rating_ceiling_movie", "rating_ceiling_tv", "allow_unrated", "iptv", "max_iptv_streams")
const val NAME_MAX = 40

/** A name as the hub stores it: trimmed, inner runs of spaces made one. */
fun cleanName(raw: String) = raw.trim().replace(Regex("\\s+"), " ")
/** Why a typed name would be refused before asking, or null; a taken name is the hub's to say. */
fun nameProblem(raw: String): String? = when {
    cleanName(raw).isEmpty() -> "Enter a name."
    cleanName(raw).length > NAME_MAX -> "A name can be at most $NAME_MAX characters."
    else -> null
}

/**
 * Settings → Users: everyone who can use this StreamHub, what each may do, and who changed what.
 * Every change is the web's call with the web's body; after one, everything it can have touched is
 * read again (the web's usePeopleChange), the caller's own access included. The list is read again
 * every 20 seconds while the pane is shown, as the web's useUsers polls.
 */
@HiltViewModel
class UsersViewModel @Inject constructor(private val source: AdminSource) : ViewModel(), UsersActions {
    private val _state = MutableStateFlow(UsersState())
    val state: StateFlow<UsersState> = _state.asStateFlow()
    private var poll: Job? = null
    private var seq = 0L

    /** The pane is shown: read everything, then the people again every [POLL_MS]. */
    override fun start() {
        if (poll?.isActive == true) return
        poll = viewModelScope.launch {
            if (_state.value.meId == null) _state.update { it.copy(meId = source.meId()) }
            loadAll()
            while (isActive) {
                delay(POLL_MS)
                loadUsers(quiet = true)
            }
        }
    }

    /** The pane is gone: no more polling. */
    override fun stop() { poll?.cancel(); poll = null }

    override fun retry() { viewModelScope.launch { loadAll() } }

    private suspend fun loadAll() {
        _state.update { it.copy(loading = true, error = null) }
        try {
            val roles = source.roles()
            val users = source.users()
            _state.update { it.copy(loading = false, roles = roles, users = users) }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            _state.update { it.copy(loading = false, error = message(e)) }
        }
    }

    private suspend fun loadUsers(quiet: Boolean = false) {
        try { val users = source.users(); _state.update { it.copy(users = users, error = null) } }
        catch (e: CancellationException) { throw e } catch (e: Exception) { if (!quiet) _state.update { it.copy(error = message(e)) } }
    }

    private suspend fun loadRoles() {
        runCatching { source.roles() }.onSuccess { r -> _state.update { it.copy(roles = r) } }
    }

    private suspend fun loadInvites() {
        try { val i = source.invites(); _state.update { it.copy(invites = i, invitesError = null) } }
        catch (e: CancellationException) { throw e } catch (e: Exception) { _state.update { it.copy(invitesError = message(e)) } }
    }

    private suspend fun loadAudit() {
        try { val a = source.audit(_state.value.auditUser); _state.update { it.copy(audit = a, auditError = null) } }
        catch (e: CancellationException) { throw e } catch (e: Exception) { _state.update { it.copy(auditError = message(e)) } }
    }

    private suspend fun loadDetail() {
        val id = _state.value.openUserId ?: return
        try { val d = source.user(id); if (_state.value.openUserId == id) _state.update { it.copy(detail = d, detailError = null) } }
        catch (e: CancellationException) { throw e } catch (e: Exception) { if (_state.value.openUserId == id) _state.update { it.copy(detailError = message(e)) } }
    }

    override fun selectTab(tab: UsersTab) {
        _state.update { it.copy(tab = tab) }
        viewModelScope.launch {
            when (tab) {
                // Coming back to People shows who has joined meanwhile, without waiting for the next poll.
                UsersTab.People -> loadUsers()
                UsersTab.Roles -> loadRoles()
                UsersTab.Invites -> loadInvites()
                UsersTab.Activity -> loadAudit()
            }
        }
    }

    override fun retryInvites() { viewModelScope.launch { loadInvites() } }
    override fun retryAudit() { viewModelScope.launch { loadAudit() } }

    /** Whose activity to list (null: everyone); [userId] given from a person's page also moves to Activity. */
    override fun showAudit(userId: String?) {
        _state.update { it.copy(auditUser = userId, audit = null, tab = UsersTab.Activity, openUserId = null, detail = null) }
        viewModelScope.launch { loadAudit() }
    }

    override fun openUser(id: String) {
        _state.update { it.copy(openUserId = id, detail = null, detailError = null) }
        viewModelScope.launch { loadDetail() }
    }

    override fun retryDetail() { viewModelScope.launch { loadDetail() } }
    override fun closeUser() = _state.update { it.copy(openUserId = null, detail = null, detailError = null) }

    override fun noticeShown() = _state.update { it.copy(notice = null) }
    override fun linkShown() = _state.update { it.copy(link = null) }

    private fun notify(message: String, error: Boolean = false) = _state.update { it.copy(notice = AdminNotice(message, error, ++seq)) }

    /**
     * Runs one change, then re-reads what it can have touched. [ok] runs first, so a drawer closes at
     * once; [fail] gets the hub's words (by default the toast).
     */
    private fun <T> change(block: suspend () -> T, fail: (ApiException?, String) -> Unit = { _, m -> notify(m, true) }, ok: (T) -> Unit = {}) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try {
                val r = block()
                ok(r)
                _state.update { it.copy(busy = false) }
                refreshAfterChange()
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _state.update { it.copy(busy = false) }
                fail(e as? ApiException, message(e))
            }
        }
    }

    private suspend fun refreshAfterChange() {
        loadUsers(quiet = true)
        loadRoles()
        if (_state.value.invites != null) loadInvites()
        if (_state.value.audit != null) loadAudit()
        loadDetail()
        source.refreshAccess()
    }

    // ---- Approvals -----------------------------------------------------------------------------

    override fun approve(u: AdminUser, role: AdminRole) =
        change({ source.approve(u.id, role.id) }) { notify("${u.displayName} can now sign in as ${role.name}.") }

    override fun deny(u: AdminUser) = change({ source.deny(u.id) }) { notify("Declined ${u.displayName}.") }

    // ---- Adding people -------------------------------------------------------------------------

    /** A managed user, with an optional secret of [kind] checked as the web checks it before asking. */
    override fun addManaged(name: String, roleId: String, pin: String, kind: String, avatar: String, ok: () -> Unit, fail: (String) -> Unit) {
        val problem = when {
            name.isBlank() -> "Give them a name."
            pin.isNotEmpty() && kind == "pin" && !Regex("^\\d{4,8}$").matches(pin) -> "A PIN is 4 to 8 digits."
            pin.isNotEmpty() && kind == "password" && pin.length !in PASSWORD_MIN..PASSWORD_MAX -> "A password is $PASSWORD_MIN to $PASSWORD_MAX characters."
            else -> null
        }
        if (problem != null) { fail(problem); return }
        change({ source.createUser(AdminApi.createUserBody(name.trim(), avatar, roleId, pin.ifEmpty { null }, kind)) }, { _, m -> fail(m) }) { u ->
            notify("Added ${u.displayName.ifBlank { name.trim() }}.")
            ok()
        }
    }

    /** "Add person": an invite for one, under their name, good for three days; its link is shown once. */
    override fun addPerson(name: String, roleId: String, ok: () -> Unit, fail: (String) -> Unit) {
        if (name.isBlank()) { fail("Give them a name."); return }
        change({ source.createInvite(AdminApi.inviteBody(roleId, 72, 1, name.trim())) }, { _, m -> fail(m) }) { made ->
            val who = made.displayName ?: name.trim()
            viewModelScope.launch {
                _state.update { it.copy(link = ShownLink(
                    "Setup link for $who",
                    "Send this link to $who. It works once, for three days, and is shown only now. They open it and choose how to sign in: Google, Plex, or a username and password. They can start watching straight away as ${it.roleName(made.roleId)}.",
                    source.webUrl(made.url.orEmpty()),
                )) }
            }
            ok()
        }
    }

    // ---- One person ----------------------------------------------------------------------------

    private fun patch(body: JsonObject, done: String? = null) {
        val id = _state.value.openUserId ?: return
        change({ source.patchUser(id, body) }) { d ->
            if (_state.value.openUserId == id) _state.update { it.copy(detail = d) }
            done?.let { notify(it) }
        }
    }

    override fun setRole(role: AdminRole) {
        val u = _state.value.detail ?: return
        if (u.roleId != role.id) patch(JsonObject(mapOf("role_id" to JsonPrimitive(role.id))), "${u.displayName} is now ${role.name}.")
    }

    /** An override is whatever differs from the role: a grant adds a permission, a denial takes one away. */
    override fun setPermission(permission: String, on: Boolean) {
        val u = _state.value.detail ?: return
        val inherited = _state.value.roles.firstOrNull { it.id == u.roleId }?.permissions.orEmpty()
        val grants = u.grants.filter { it != permission }.toMutableList()
        val denials = u.denials.filter { it != permission }.toMutableList()
        if (on && permission !in inherited) grants += permission
        if (!on && permission in inherited) denials += permission
        patch(AdminApi.overridesBody(grants, denials))
    }

    /** The overrides as they stand: only the contract's fields, the ones present stay overridden. */
    private fun overrides(u: AdminUser): Map<String, JsonElement> = LIMIT_KEYS.filter { it in u.limitOverrides }.associateWith { u.limitOverrides.getValue(it) }

    /** One limit set on this person ([value] JsonNull lifts it); the other overrides are sent with it, whole. */
    override fun setLimit(key: String, value: JsonElement) {
        val u = _state.value.detail ?: return
        patch(JsonObject(mapOf("limits" to JsonObject(overrides(u) + (key to value)))))
    }

    /** Back to the role's value for one limit. */
    override fun resetLimit(key: String) {
        val u = _state.value.detail ?: return
        patch(JsonObject(mapOf("limits" to JsonObject(overrides(u) - key))))
    }

    /** Shown on shared devices; null follows the role again. */
    override fun setShared(on: Boolean?) = patch(JsonObject(mapOf("on_shared_devices" to (on?.let(::JsonPrimitive) ?: JsonNull))))

    override fun setPlexLinked(on: Boolean) {
        val u = _state.value.detail ?: return
        patch(JsonObject(mapOf("plex_account_linked" to JsonPrimitive(on))), if (on) "${u.displayName} is linked to the Plex account." else "Plex link removed.")
    }

    override fun rename(raw: String, ok: () -> Unit, fail: (String) -> Unit) {
        val u = _state.value.detail ?: return
        val profileId = u.profileId ?: return
        nameProblem(raw)?.let { fail(it); return }
        val name = cleanName(raw)
        if (name == u.displayName) { ok(); return }
        change({ source.renameProfile(profileId, name) }, { _, m -> fail(m) }) { notify("Renamed to $name."); ok() }
    }

    /**
     * A new secret (null removes it). When the hub wants the current one first (403
     * current_pin_required, only for one's own) [needCurrent] is called and the change is sent again
     * with it through [current].
     */
    override fun setPin(pin: String?, kind: String?, current: String?, needCurrent: () -> Unit, ok: () -> Unit, fail: (String) -> Unit) {
        val u = _state.value.detail ?: return
        val had = kindOf(u)
        change({ source.setPin(u.id, pin, kind, current) }, { e, m ->
            when {
                e?.error?.code == "current_pin_required" && had != null && current == null -> needCurrent()
                e?.error?.code == "pin_invalid" && current != null -> fail("That is not your current ${SECRET_NOUN[had] ?: "PIN"}.")
                else -> fail(m)
            }
        }) {
            notify(if (pin == null) "${u.displayName} no longer has a PIN." else "${u.displayName} now signs in with ${when (kind) { "password" -> "a password"; "arrows" -> "an arrow pattern"; else -> "a number PIN" }}.")
            ok()
        }
    }

    override fun suspendUser() {
        val u = _state.value.detail ?: return
        change({ source.suspendUser(u.id) }) { d -> _state.update { it.copy(detail = d) }; notify("${u.displayName} is suspended.") }
    }

    override fun reinstateUser() {
        val u = _state.value.detail ?: return
        change({ source.reinstateUser(u.id) }) { d -> _state.update { it.copy(detail = d) }; notify("${u.displayName} can sign in again.") }
    }

    override fun removeUser(ok: () -> Unit) {
        val u = _state.value.detail ?: return
        change({ source.removeUser(u.id) }) { notify("${u.displayName} was removed."); closeUser(); ok() }
    }

    /** The password stops working (if there is one) and a one-time setup link is made, shown once. */
    override fun resetPassword() {
        val u = _state.value.detail ?: return
        change({ source.resetPassword(u.id) }) { link ->
            viewModelScope.launch {
                _state.update { it.copy(link = ShownLink("Setup link for ${u.displayName}", "Send this link to ${u.displayName}. It works once, for three days, and is shown only now.", source.webUrl(link.url))) }
            }
        }
    }

    override fun unlink(method: String) {
        val u = _state.value.detail ?: return
        change({ source.unlinkMethod(u.id, method) }) { d -> _state.update { it.copy(detail = d) }; notify("${SIGN_IN[method] ?: method} sign-in removed from ${u.displayName}.") }
    }

    override fun revokeSession(sid: String, name: String) =
        change({ source.revokeSession(sid) }) { notify("$name was signed out.") }

    /** A 404 means the device was signed out since the page was read. */
    override fun shareSession(sid: String, shared: Boolean) =
        change({ source.shareSession(sid, shared) }, { e, m -> notify(if (e?.status == 404) DEVICE_GONE else m, true); if (e?.status == 404) viewModelScope.launch { loadDetail() } })

    // ---- Roles ---------------------------------------------------------------------------------

    /** Creates ([role] null) or saves a role; a built-in keeps its name, so none is sent for one. */
    override fun saveRole(role: AdminRole?, name: String, permissions: Collection<String>, limits: AccessLimits, shared: Boolean, ok: () -> Unit, fail: (String) -> Unit) {
        if (role?.builtin != true && name.isBlank()) { fail("Give the role a name."); return }
        val body = AdminApi.roleBody(
            if (role?.builtin == true) null else name.trim(), permissions,
            AdminApi.limitsJson(limits.maxStreams, limits.ratingCeilingMovie, limits.ratingCeilingTv, limits.allowUnrated, limits.iptv, limits.maxIptvStreams), shared,
        )
        change({ if (role == null) source.createRole(body) else source.patchRole(role.id, body) }, { _, m -> fail(m) }) { saved ->
            notify("${saved.name.ifBlank { name.trim() }} saved.")
            ok()
        }
    }

    override fun deleteRole(role: AdminRole) = change({ source.removeRole(role.id) }) { notify("${role.name} deleted.") }

    // ---- Invites -------------------------------------------------------------------------------

    override fun createInvite(roleId: String, hours: Int, uses: Int) =
        change({ source.createInvite(AdminApi.inviteBody(roleId, hours, uses)) }) { made ->
            viewModelScope.launch {
                _state.update { it.copy(link = ShownLink("Invite link", "Send this link to the person you are inviting. It is shown only now.", source.webUrl(made.url.orEmpty()))) }
            }
        }

    override fun revokeInvite(invite: AdminInvite) = change({ source.revokeInvite(invite.id) }) { notify("Invite revoked.") }

    override fun onCleared() { stop() }

    companion object {
        const val POLL_MS = 20_000L
        const val DEVICE_GONE = "That device is no longer signed in."
        /** The web's avatars (Avatar.tsx AVATARS); a managed user starts with the first. */
        val AVATARS = listOf("fox", "owl", "bear", "cat", "dog", "frog", "panda", "rabbit", "lion", "penguin", "whale", "turtle")
        const val DEFAULT_AVATAR = "fox"
        fun message(e: Throwable): String = e.message?.takeIf { it.isNotBlank() } ?: "Something went wrong."
    }
}

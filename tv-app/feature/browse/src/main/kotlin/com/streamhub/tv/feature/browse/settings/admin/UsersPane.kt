package com.streamhub.tv.feature.browse.settings.admin

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.streamhub.tv.core.data.model.AccessLimits
import com.streamhub.tv.core.data.model.AdminInvite
import com.streamhub.tv.core.data.model.AdminRole
import com.streamhub.tv.core.data.model.AdminUser
import com.streamhub.tv.core.data.model.AuthSession
import com.streamhub.tv.core.ui.components.ButtonStyle
import com.streamhub.tv.core.ui.components.ShButton
import com.streamhub.tv.feature.browse.PanelNote
import com.streamhub.tv.feature.browse.PanelRow
import com.streamhub.tv.feature.browse.PanelSection
import com.streamhub.tv.feature.browse.settings.ChoiceRow
import com.streamhub.tv.feature.browse.settings.ConfirmDialog
import com.streamhub.tv.feature.browse.settings.PickOption
import com.streamhub.tv.feature.browse.settings.PickerDrawer
import com.streamhub.tv.feature.browse.settings.SettingRow
import com.streamhub.tv.feature.browse.settings.SettingsButtons
import com.streamhub.tv.feature.browse.settings.SettingsEnv
import com.streamhub.tv.feature.browse.settings.SettingsGroup
import com.streamhub.tv.feature.browse.settings.SettingsNote
import com.streamhub.tv.feature.browse.settings.SettingsPill
import com.streamhub.tv.feature.browse.settings.SideDrawer
import com.streamhub.tv.feature.browse.settings.TextEntryBody
import com.streamhub.tv.feature.browse.settings.TextEntryDrawer

/** Which drawer or question of the Users pane is open; one at a time, as the Settings overlay draws them. */
sealed interface UsersDrawer {
    data class Pending(val user: AdminUser) : UsersDrawer
    data class Deny(val user: AdminUser) : UsersDrawer
    data object AddPerson : UsersDrawer
    data object AddManaged : UsersDrawer
    /** [role] null: a new one. */
    data class EditRole(val role: AdminRole?) : UsersDrawer
    data class DeleteRole(val role: AdminRole) : UsersDrawer
    data object InviteRole : UsersDrawer
    data object InviteExpiry : UsersDrawer
    data object InviteUses : UsersDrawer
    data class RevokeInvite(val invite: AdminInvite) : UsersDrawer
    data object AuditUser : UsersDrawer
    // One person's page.
    data object DetailRole : UsersDrawer
    data object Rename : UsersDrawer
    data class Limit(val key: String) : UsersDrawer
    data object SecretKind : UsersDrawer
    data object ArrowLength : UsersDrawer
    /** The new secret typed twice (dialogs of their own, over the pane). */
    data class SecretEntry(val kind: String, val length: Int = 0) : UsersDrawer
    /** The hub asked for one's own current secret before a change to it. */
    data class AskCurrent(val pin: String?, val kind: String?) : UsersDrawer
    data class Device(val session: AuthSession) : UsersDrawer
    data class Unlink(val method: String) : UsersDrawer
    data object Reset : UsersDrawer
    data object Suspend : UsersDrawer
    data object Remove : UsersDrawer
}

/** Settings → Users (users.manage): people, roles, invites and activity, as the web's Users screen. */
@Composable
fun UsersPane(env: SettingsEnv, vm: UsersViewModel = hiltViewModel()) {
    if (!env.access.can("users.manage")) {
        SettingsGroup("Users") { SettingsNote("Managing users needs the Manage users permission.") }
        return
    }
    val state by vm.state.collectAsStateWithLifecycle()
    // Read while shown, the people every 20 seconds; nothing once the pane is left.
    DisposableEffect(vm) { vm.start(); onDispose { vm.stop() } }
    LaunchedEffect(state.notice) { state.notice?.let { env.notify(it.message, it.error); vm.noticeShown() } }
    UsersContent(state, vm, env)
}

/** The pane without its view model: what screenshots render. [initialDrawer] opens one at once. */
@Composable
fun UsersContent(state: UsersState, actions: UsersActions, env: SettingsEnv, initialDrawer: UsersDrawer? = null) {
    var drawer by remember { mutableStateOf(initialDrawer) }
    val open: (UsersDrawer) -> Unit = { drawer = it }
    val close: (UsersDrawer) -> Unit = { d -> if (drawer == d) drawer = null }
    val userRows = remember { HashMap<String, FocusRequester>() }
    var lastOpened by remember { mutableStateOf<String?>(null) }
    var returnTo by remember { mutableIntStateOf(0) }

    if (state.openUserId != null) {
        // Back leaves the person's page for the list before it leaves the pane.
        BackHandler { actions.closeUser(); returnTo++ }
        UserDetailView(state, actions, drawer, open, close, onBack = { actions.closeUser(); returnTo++ })
    } else {
        TabButtons(state.tab, actions::selectTab)
        when {
            state.error != null && state.users.isEmpty() -> LoadFailed("Users", state.error, actions::retry)
            state.loading && state.users.isEmpty() -> SettingsGroup("Users") { SettingsNote("Loading…") }
            else -> when (state.tab) {
                UsersTab.People -> PeopleTab(state, open, rowFor = { id -> userRows.getOrPut(id) { FocusRequester() } }, openUser = { id -> lastOpened = id; actions.openUser(id) })
                UsersTab.Roles -> RolesTab(state, open)
                UsersTab.Invites -> InvitesTab(state, actions, open)
                UsersTab.Activity -> ActivityTab(state, actions, open, openUser = { id -> lastOpened = id; actions.selectTab(UsersTab.People); actions.openUser(id) })
            }
        }
    }
    // Leaving a person's page puts focus back on their row.
    LaunchedEffect(returnTo) {
        if (returnTo == 0) return@LaunchedEffect
        withFrameNanos { }; withFrameNanos { }
        lastOpened?.let { id -> runCatching { userRows[id]?.requestFocus() } }
    }

    state.link?.let { LinkDrawer(it, actions::linkShown) }
    if (state.link == null) UsersDrawers(state, actions, drawer, open, close, env)
}

/** The web's tabs as a row of buttons; the open one is the filled one. */
@Composable
private fun TabButtons(tab: UsersTab, select: (UsersTab) -> Unit) {
    SettingsButtons {
        UsersTab.entries.forEach { t -> ShButton(t.label, { select(t) }, style = if (t == tab) ButtonStyle.Primary else ButtonStyle.Secondary) }
    }
}

// ---- People --------------------------------------------------------------------------------------

@Composable
private fun PeopleTab(state: UsersState, open: (UsersDrawer) -> Unit, rowFor: (String) -> FocusRequester, openUser: (String) -> Unit) {
    val pending = state.pending
    if (pending.isNotEmpty()) {
        SettingsGroup("Waiting for approval", meta = "${pending.size}") {
            pending.forEach { u ->
                SettingRow(u.displayName, { open(UsersDrawer.Pending(u)) }, detail = listOfNotNull(u.email, "Asked ${ago(u.createdAt)}").joinToString(" · "),
                    memoryKey = "pending:${u.id}")
            }
        }
    }
    val others = state.others
    SettingsGroup("People", meta = "${others.size}") {
        SettingRow("Add person", { open(UsersDrawer.AddPerson) }, detail = "A setup link to send them")
        SettingRow("Add managed user", { open(UsersDrawer.AddManaged) }, detail = "For a child, on shared devices")
        others.forEach { u ->
            val watching = u.nowPlaying.takeIf { it.isNotEmpty() }?.let { n -> "Watching ${n.joinToString(", ") { it.title ?: "something" }}" }
            SettingRow(
                u.displayName, { openUser(u.id) }, Modifier.focusRequester(rowFor(u.id)),
                detail = watching ?: listOf(u.roleName ?: "No role", "Last seen ${ago(u.lastSeenAt)}").joinToString(" · "),
                memoryKey = "user:${u.id}",
                trailing = {
                    if (u.id == state.meId) SettingsPill("You", good = true)
                    if (u.status != "active") SettingsPill(STATUS[u.status] ?: u.status, warn = true)
                },
            )
        }
    }
}

// ---- Roles ---------------------------------------------------------------------------------------

@Composable
private fun RolesTab(state: UsersState, open: (UsersDrawer) -> Unit) {
    SettingsGroup("Roles", meta = "${state.roles.size}", note = "A role is a set of permissions and limits. Changing one reaches everyone who holds it on their next request.") {
        SettingRow("New role", { open(UsersDrawer.EditRole(null)) })
        state.roles.forEach { r ->
            SettingRow(
                r.name, { open(UsersDrawer.EditRole(r)) },
                detail = "${r.userCount} ${if (r.userCount == 1) "person" else "people"} · ${r.permissions.size} of $PERMISSION_COUNT",
                memoryKey = "role:${r.id}",
                trailing = { SettingsPill(if (r.builtin) "Built in" else "Custom") },
            )
        }
    }
}

// ---- Invites -------------------------------------------------------------------------------------

/** The web's choices for an invite: how long it lasts, how often it can be used. */
internal val EXPIRY = listOf(24 to "1 day", 72 to "3 days", 168 to "1 week", 720 to "30 days")
internal val USES = listOf(1, 2, 5, 10)
private val INVITE_STATE = mapOf("open" to "Open", "used" to "Used up", "expired" to "Expired", "revoked" to "Revoked")
private fun usesLabel(n: Int) = if (n == 1) "Once" else "$n times"

/** The new invite's choices, kept while the pane is open. */
private class InviteForm(role: String) {
    var role by mutableStateOf(role)
    var hours by mutableIntStateOf(72)
    var uses by mutableIntStateOf(1)
}

@Composable
private fun rememberInviteForm(state: UsersState): InviteForm {
    val offered = state.offered
    val form = remember { InviteForm("") }
    if (form.role.isEmpty() || offered.none { it.id == form.role }) form.role = offered.firstOrNull { it.id == "friend" }?.id ?: offered.firstOrNull()?.id.orEmpty()
    return form
}

@Composable
private fun InvitesTab(state: UsersState, actions: UsersActions, open: (UsersDrawer) -> Unit) {
    val form = rememberInviteForm(state)
    SettingsGroup("New invite link", note = "Whoever opens the link and signs in (with Google, with Plex, or by choosing a username and password) becomes a user at once, with the role you pick. No approval step.") {
        ChoiceRow("Role", state.roleName(form.role), { open(UsersDrawer.InviteRole) })
        ChoiceRow("Expires after", EXPIRY.firstOrNull { it.first == form.hours }?.second ?: "${form.hours} h", { open(UsersDrawer.InviteExpiry) })
        ChoiceRow("Can be used", usesLabel(form.uses), { open(UsersDrawer.InviteUses) })
        SettingRow("Create invite link", { actions.createInvite(form.role, form.hours, form.uses) }, enabled = !state.busy && form.role.isNotEmpty())
    }
    val invites = state.invites
    when {
        state.invitesError != null -> LoadFailed("Invites", state.invitesError, actions::retryInvites)
        invites == null -> SettingsGroup("Invites") { SettingsNote("Loading…") }
        invites.isEmpty() -> SettingsGroup("Invites") { SettingsNote("No invites yet. Invite links you make are listed here until they are used up or expire.") }
        else -> SettingsGroup("Invites", meta = "${invites.size}") {
            invites.forEach { i ->
                val role = i.roleName ?: i.roleId
                val expiry = "${if (isFuture(i.expiresAt)) "Expires" else "Expired"} ${dateTime(i.expiresAt)}"
                // A spent invite has nothing to press, but the remote still walks down the list.
                SettingRow(
                    i.displayName?.let { "$it · $role" } ?: role,
                    { if (i.state == "open") open(UsersDrawer.RevokeInvite(i)) },
                    detail = "Used ${i.uses} of ${i.maxUses} · $expiry",
                    memoryKey = "invite:${i.id}",
                    trailing = {
                        if (i.userId != null) SettingsPill("Password setup")
                        SettingsPill(INVITE_STATE[i.state] ?: i.state, good = i.state == "open")
                    },
                )
            }
        }
    }
}

// ---- Activity ------------------------------------------------------------------------------------

@Composable
private fun ActivityTab(state: UsersState, actions: UsersActions, open: (UsersDrawer) -> Unit, openUser: (String) -> Unit) {
    val about = state.users.firstOrNull { it.id == state.auditUser }?.displayName ?: "Everyone"
    SettingsGroup("Activity", note = "Who changed what about whom, newest first.") {
        ChoiceRow("About", about, { open(UsersDrawer.AuditUser) })
    }
    val log = state.audit
    when {
        state.auditError != null -> LoadFailed("Changes", state.auditError, actions::retryAudit)
        log == null -> SettingsGroup("Changes") { SettingsNote("Loading…") }
        log.isEmpty() -> SettingsGroup("Changes") {
            SettingsNote(if (state.auditUser != null) "Nothing recorded. No changes about or by this person yet." else "Nothing recorded. Changes to users, roles, invites and devices are listed here.")
        }
        else -> SettingsGroup("Changes", meta = "${log.size}") {
            log.forEach { e ->
                val person = e.targetUserId?.takeIf { id -> state.users.any { it.id == id && it.status != "pending" } }
                SettingRow(auditLine(e, state::roleName), { person?.let(openUser) }, detail = ago(e.at), memoryKey = "audit:${e.id}")
            }
        }
    }
}

// ---- Drawers -------------------------------------------------------------------------------------

@Composable
private fun UsersDrawers(state: UsersState, actions: UsersActions, drawer: UsersDrawer?, open: (UsersDrawer) -> Unit, close: (UsersDrawer) -> Unit, env: SettingsEnv) {
    val form = rememberInviteForm(state)
    when (val d = drawer) {
        null -> {}
        is UsersDrawer.Pending -> PendingDrawer(state, d.user, onApprove = { role -> close(d); actions.approve(d.user, role) }, onDeny = { open(UsersDrawer.Deny(d.user)) }, onDismiss = { close(d) })
        is UsersDrawer.Deny -> ConfirmDialog(
            "Deny ${d.user.displayName}?", "Their request is removed. They can ask again by signing in.", "Deny",
            onConfirm = { close(d); actions.deny(d.user) }, onDismiss = { close(d) }, danger = true, cancelLabel = "Keep waiting",
        )
        UsersDrawer.AddPerson -> AddPersonDrawer(state, actions) { close(d) }
        UsersDrawer.AddManaged -> AddManagedDrawer(state, actions) { close(d) }
        is UsersDrawer.EditRole -> RoleEditorDrawer(state, d.role, actions, onDelete = { r -> open(UsersDrawer.DeleteRole(r)) }) { close(d) }
        is UsersDrawer.DeleteRole -> ConfirmDialog(
            "Delete the ${d.role.name} role?", "Only a role nobody holds can be deleted.", "Delete role",
            onConfirm = { close(d); actions.deleteRole(d.role) }, onDismiss = { close(d) }, danger = true, cancelLabel = "Keep role",
        )
        UsersDrawer.InviteRole -> PickerDrawer("Role", state.offered.map { PickOption(it.id, it.name) }, setOf(form.role), { form.role = it }, { close(d) })
        UsersDrawer.InviteExpiry -> PickerDrawer("Expires after", EXPIRY.map { PickOption(it.first, it.second) }, setOf(form.hours), { form.hours = it }, { close(d) })
        UsersDrawer.InviteUses -> PickerDrawer("Can be used", USES.map { PickOption(it, usesLabel(it)) }, setOf(form.uses), { form.uses = it }, { close(d) })
        is UsersDrawer.RevokeInvite -> ConfirmDialog(
            "Revoke this invite?", "The link stops working at once. Anyone who already joined with it keeps their account.", "Revoke",
            onConfirm = { close(d); actions.revokeInvite(d.invite) }, onDismiss = { close(d) }, danger = true, cancelLabel = "Keep invite",
        )
        UsersDrawer.AuditUser -> PickerDrawer(
            "About", listOf(PickOption<String?>(null, "Everyone")) + state.users.map { PickOption<String?>(it.id, it.displayName) },
            setOf(state.auditUser), { actions.showAudit(it) }, { close(d) },
        )
        else -> UserDetailDrawers(state, actions, d, open, close, env)
    }
}

@Composable
private fun PendingDrawer(state: UsersState, u: AdminUser, onApprove: (AdminRole) -> Unit, onDeny: () -> Unit, onDismiss: () -> Unit) {
    val fallback = state.fallbackRole
    // The role the server would give first, then the others.
    val roles = listOfNotNull(fallback) + state.roles.filter { it.id != fallback?.id }
    SideDrawer(u.displayName, onDismiss, subtitle = listOfNotNull(u.email, "Asked ${ago(u.createdAt)}").joinToString(" · ")) { first ->
        PanelNote("They get the role's permissions and limits when you approve them. You can change it later.")
        PanelSection("Approve as")
        roles.forEachIndexed { i, r ->
            PanelRow("Approve as ${r.name}", { onApprove(r) }, if (i == 0) Modifier.focusRequester(first) else Modifier, enabled = !state.busy)
        }
        PanelSection("Or")
        PanelRow("Deny", onDeny, danger = true)
    }
}

@Composable
private fun AddPersonDrawer(state: UsersState, actions: UsersActions, onDismiss: () -> Unit) {
    val offered = state.offered
    var name by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(offered.firstOrNull { it.id == "friend" }?.id ?: offered.firstOrNull()?.id.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    fun submit() { error = null; actions.addPerson(name, role, ok = onDismiss, fail = { error = it }) }
    SideDrawer("Add a person", onDismiss, width = 380.dp, leftCloses = false) { first ->
        PanelNote("For someone who signs in for themselves, at home or away. You get a setup link to send them; nobody can register without one.")
        TextEntryBody(name, { name = it.take(64); error = null }, "Name", first, placeholder = "Name", onDone = ::submit)
        PanelSection("Role")
        offered.forEach { r -> PanelRow(r.name, { role = r.id }, checkable = true, checked = role == r.id) }
        error?.let { PanelError(it) }
        PanelRow(if (state.busy) "Creating…" else "Create setup link", ::submit, enabled = !state.busy && role.isNotEmpty())
        PanelRow("Cancel", onDismiss)
    }
}

@Composable
private fun AddManagedDrawer(state: UsersState, actions: UsersActions, onDismiss: () -> Unit) {
    val editable = state.offered
    var name by remember { mutableStateOf("") }
    var avatar by remember { mutableStateOf(UsersViewModel.DEFAULT_AVATAR) }
    var role by remember { mutableStateOf(state.fallbackRole?.id.orEmpty()) }
    var kind by remember { mutableStateOf("pin") }
    var pin by remember { mutableStateOf("") }
    var arrows by remember { mutableIntStateOf(4) }
    var drawing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val pinField = remember { FocusRequester() }
    fun chooseKind(k: String) { if (k != kind) { kind = k; pin = "" } }
    fun submit() { error = null; actions.addManaged(name, role, pin, kind, avatar, ok = onDismiss, fail = { error = it }) }
    SideDrawer("Add a managed user", onDismiss, width = 380.dp, leftCloses = false) { first ->
        PanelNote("For someone who does not sign in for themselves, a child for instance. They appear on shared household devices and nowhere else.")
        TextEntryBody(name, { name = it.take(64); error = null }, "Name", first, placeholder = "Name", onDone = ::submit)
        PanelRow("Picture", { avatar = cycle(UsersViewModel.AVATARS, avatar) }, detail = avatar.replaceFirstChar { it.uppercase() })
        PanelSection("Role")
        editable.forEach { r -> PanelRow(r.name, { role = r.id }, checkable = true, checked = role == r.id) }
        PanelSection("Sign in with (optional)")
        PanelRow("Number PIN", { chooseKind("pin") }, checkable = true, checked = kind == "pin")
        PanelRow("Password", { chooseKind("password") }, checkable = true, checked = kind == "password")
        PanelRow("Arrow pattern", { chooseKind("arrows") }, checkable = true, checked = kind == "arrows")
        when (kind) {
            "pin" -> TextEntryBody(pin, { v -> pin = v.filter(Char::isDigit).take(8) }, "PIN, optional", pinField, placeholder = "4 to 8 digits",
                password = true, keyboardType = KeyboardType.NumberPassword, onDone = ::submit)
            "password" -> TextEntryBody(pin, { v -> pin = v.take(PASSWORD_MAX) }, "Password, optional", pinField, placeholder = "$PASSWORD_MIN to $PASSWORD_MAX characters",
                password = true, keyboardType = KeyboardType.Password, onDone = ::submit)
            else -> {
                PanelRow("Pattern length", { arrows = cycle((4..8).toList(), arrows); pin = "" }, detail = "$arrows arrows")
                PanelRow(if (pin.isNotEmpty()) "Change pattern" else "Choose pattern", { drawing = true }, detail = if (pin.isNotEmpty()) "${pin.length} arrows chosen" else "No pattern yet")
            }
        }
        PanelNote("With one, nobody else on a shared device can switch to them.")
        error?.let { PanelError(it) }
        PanelRow(if (state.busy) "Adding…" else "Add user", ::submit, enabled = !state.busy)
        PanelRow("Cancel", onDismiss)
    }
    if (drawing) ChooseSecretDialog("arrows", name.trim().ifEmpty { "them" }, arrows, busy = false, serverError = null,
        onChosen = { pin = it; drawing = false }, onDismiss = { drawing = false })
}

/** A role's limits, edited on the role (not a person): each row steps to the next value on OK. */
@Composable
private fun RoleEditorDrawer(state: UsersState, role: AdminRole?, actions: UsersActions, onDelete: (AdminRole) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(role?.name.orEmpty()) }
    var permissions by remember { mutableStateOf(role?.permissions?.toSet() ?: NEW_ROLE_PERMISSIONS.toSet()) }
    var limits by remember { mutableStateOf(role?.limits ?: AccessLimits()) }
    var shared by remember { mutableStateOf(role?.onSharedDevices ?: true) }
    var error by remember { mutableStateOf<String?>(null) }
    val fixed = role != null && !role.editable
    val nameField = remember { FocusRequester() }
    fun submit() { error = null; actions.saveRole(role, name, permissions, limits, shared, ok = onDismiss, fail = { error = it }) }
    SideDrawer(role?.let { "${it.name} role" } ?: "New role", onDismiss, subtitle = role?.let { limitsSummary(it.limits) }, width = 380.dp, leftCloses = false) { first ->
        var firstUsed = false
        fun firstMod(): Modifier = if (!firstUsed) { firstUsed = true; Modifier.focusRequester(first) } else Modifier
        if (fixed) PanelNote("Owner always has every permission and no limits. It cannot be edited or removed, and there is always at least one.")
        else if (role?.builtin != true) {
            firstUsed = true
            TextEntryBody(name, { name = it.take(64); error = null }, "Role name", first, placeholder = "Role name")
        }
        PERMISSION_GROUPS.forEach { g ->
            PanelSection(g.title)
            g.items.forEach { p ->
                val on = p.id in permissions
                PanelRow(p.label, { permissions = if (on) permissions - p.id else permissions + p.id }, if (fixed) Modifier else firstMod(),
                    checkable = true, checked = on, enabled = !fixed)
            }
        }
        if (!fixed) {
            PanelSection("Limits")
            PanelRow("Streams at once", { limits = limits.copy(maxStreams = cycle(listOf<Int?>(null) + STREAM_CHOICES, limits.maxStreams)) }, detail = limits.maxStreams?.toString() ?: "No limit")
            PanelRow("Movies up to", { limits = limits.copy(ratingCeilingMovie = cycle(listOf<String?>(null) + MOVIE_RATINGS, limits.ratingCeilingMovie)) }, detail = limits.ratingCeilingMovie ?: "Any rating")
            PanelRow("TV up to", { limits = limits.copy(ratingCeilingTv = cycle(listOf<String?>(null) + TV_RATINGS, limits.ratingCeilingTv)) }, detail = limits.ratingCeilingTv ?: "Any rating")
            PanelRow("Titles without a rating", { limits = limits.copy(allowUnrated = !limits.allowUnrated) }, detail = if (limits.allowUnrated) "Shown" else "Hidden")
            PanelSection("Live TV (IPTV)")
            PanelRow("Live TV (IPTV)", { limits = limits.copy(iptv = !limits.iptv) }, checkable = true, checked = limits.iptv)
            PanelRow("Live TV streams at once", { limits = limits.copy(maxIptvStreams = cycle(listOf<Int?>(null) + (1..IPTV_MAX), limits.maxIptvStreams)) },
                detail = limits.maxIptvStreams?.let { "$it at once" } ?: "No cap", enabled = limits.iptv)
            PanelSection("Shared devices")
            PanelRow("Show on shared devices", { shared = !shared }, checkable = true, checked = shared)
            PanelNote("People with this role are offered on a household device's \"Who's watching?\"")
        }
        error?.let { PanelError(it) }
        if (!fixed) PanelRow(if (state.busy) "Saving…" else if (role != null) "Save role" else "Create role", ::submit, enabled = !state.busy)
        PanelRow(if (fixed) "Close" else "Cancel", onDismiss, if (fixed) firstMod() else Modifier)
        if (role != null && !role.builtin) PanelRow("Delete role", { onDelete(role) }, danger = true)
    }
}

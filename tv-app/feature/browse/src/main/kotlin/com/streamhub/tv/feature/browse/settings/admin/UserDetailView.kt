package com.streamhub.tv.feature.browse.settings.admin

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.streamhub.tv.core.data.model.AccessLimits
import com.streamhub.tv.core.data.model.AdminUser
import com.streamhub.tv.core.ui.components.ArrowPinDialog
import com.streamhub.tv.core.ui.components.PasswordPinDialog
import com.streamhub.tv.core.ui.components.PinPadDialog
import com.streamhub.tv.feature.browse.PanelNote
import com.streamhub.tv.feature.browse.PanelRow
import com.streamhub.tv.feature.browse.settings.ChoiceRow
import com.streamhub.tv.feature.browse.settings.ConfirmDialog
import com.streamhub.tv.feature.browse.settings.FocusOnShow
import com.streamhub.tv.feature.browse.settings.PickOption
import com.streamhub.tv.feature.browse.settings.PickerDrawer
import com.streamhub.tv.feature.browse.settings.SettingRow
import com.streamhub.tv.feature.browse.settings.SettingsEnv
import com.streamhub.tv.feature.browse.settings.SettingsGroup
import com.streamhub.tv.feature.browse.settings.SettingsLabel
import com.streamhub.tv.feature.browse.settings.SettingsNote
import com.streamhub.tv.feature.browse.settings.SettingsPill
import com.streamhub.tv.feature.browse.settings.SideDrawer
import com.streamhub.tv.feature.browse.settings.TextEntryDrawer
import com.streamhub.tv.feature.browse.settings.ToggleRow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/*
 * One person, as the web's UserDetail.tsx: shown in the pane in place of the list, with a Back row at
 * the top (and Back on the remote) to return to it. Every control saves at once; the hub decides what
 * is allowed (nobody edits their own access, the last owner stays one) and its refusal is shown as
 * worded.
 */

private const val OVERRIDDEN = "Overridden"
private const val FROM_ROLE = "From role"

/** A limit's value as the contract writes it. */
internal fun limitValue(l: AccessLimits, key: String): JsonElement = when (key) {
    "max_streams" -> l.maxStreams?.let(::JsonPrimitive) ?: JsonNull
    "rating_ceiling_movie" -> l.ratingCeilingMovie?.let(::JsonPrimitive) ?: JsonNull
    "rating_ceiling_tv" -> l.ratingCeilingTv?.let(::JsonPrimitive) ?: JsonNull
    "allow_unrated" -> JsonPrimitive(l.allowUnrated)
    "iptv" -> JsonPrimitive(l.iptv)
    else -> l.maxIptvStreams?.let(::JsonPrimitive) ?: JsonNull
}

internal val LIMIT_TITLE = mapOf(
    "max_streams" to "Streams at once", "rating_ceiling_movie" to "Movies up to", "rating_ceiling_tv" to "TV up to",
    "allow_unrated" to "Titles without a rating", "iptv" to "Live TV (IPTV)", "max_iptv_streams" to "Live TV streams at once",
)

/** A limit's value in words. */
internal fun limitText(key: String, v: JsonElement): String {
    val p = v as? JsonPrimitive
    return when (key) {
        "max_streams" -> if (v is JsonNull) "No limit" else p!!.content
        "rating_ceiling_movie", "rating_ceiling_tv" -> if (v is JsonNull) "Any rating" else p!!.content
        "allow_unrated" -> if (p?.content == "true") "Shown" else "Hidden"
        "iptv" -> if (p?.content == "false") "Off" else "On"
        else -> if (v is JsonNull) "No cap" else "${p!!.content} at once"
    }
}

/** The values a limit can take, the one in force included even if set elsewhere (say 5 streams). */
internal fun limitChoices(key: String, current: JsonElement): List<JsonElement> = when (key) {
    "max_streams" -> {
        val now = (current as? JsonPrimitive)?.content?.toIntOrNull()
        listOf<JsonElement>(JsonNull) + (STREAM_CHOICES + listOfNotNull(now)).distinct().sorted().map(::JsonPrimitive)
    }
    "rating_ceiling_movie" -> listOf<JsonElement>(JsonNull) + MOVIE_RATINGS.map(::JsonPrimitive)
    "rating_ceiling_tv" -> listOf<JsonElement>(JsonNull) + TV_RATINGS.map(::JsonPrimitive)
    "allow_unrated" -> listOf(JsonPrimitive(true), JsonPrimitive(false))
    else -> listOf<JsonElement>(JsonNull) + (1..IPTV_MAX).map(::JsonPrimitive)
}

@Composable
internal fun UserDetailView(state: UsersState, actions: UsersActions, drawer: UsersDrawer?, open: (UsersDrawer) -> Unit, close: (UsersDrawer) -> Unit, onBack: () -> Unit) {
    val back = remember { FocusRequester() }
    FocusOnShow(back, state.openUserId)
    val u = state.detail
    val listed = state.users.firstOrNull { it.id == state.openUserId }
    val name = u?.displayName ?: listed?.displayName ?: "User"
    SettingsGroup(name, meta = (u ?: listed)?.let { STATUS[it.status] ?: it.status }) {
        SettingRow("Back to Users", onBack, Modifier.focusRequester(back))
        if (u != null) {
            SettingsNote(listOfNotNull(u.email, signInSummary(u), "Last seen ${ago(u.lastSeenAt)}").joinToString(" · "))
            if (u.nowPlaying.isNotEmpty()) SettingsNote("Watching ${u.nowPlaying.joinToString(", ") { it.title ?: "something" }}")
            if (u.profileId != null) SettingRow("Rename", { open(UsersDrawer.Rename) }, detail = u.displayName, trailing = { if (u.id == state.meId) SettingsPill("You", good = true) })
        }
    }
    when {
        u == null && state.detailError != null -> LoadFailed("Could not load", state.detailError, actions::retryDetail)
        u == null -> SettingsGroup("Loading") { SettingsNote("Loading…") }
        else -> DetailGroups(state, u, actions, open)
    }
}

@Composable
private fun DetailGroups(state: UsersState, u: AdminUser, actions: UsersActions, open: (UsersDrawer) -> Unit) {
    val role = state.roles.firstOrNull { it.id == u.roleId }
    val inherited = role?.permissions.orEmpty()
    val overridden = { key: String -> key in u.limitOverrides }

    SettingsGroup("Role", note = "The role sets the starting permissions and limits. Anything changed below applies to ${u.displayName} only.") {
        ChoiceRow("Role", role?.name ?: u.roleName ?: "No role", { open(UsersDrawer.DetailRole) })
    }

    SettingsGroup("Permissions", meta = "${u.permissions.size} of $PERMISSION_COUNT") {
        SettingsNote("A switch that differs from the role is overridden; switch it back to follow the role again.")
        PERMISSION_GROUPS.forEach { g ->
            SettingsLabel(g.title)
            g.items.forEach { p ->
                val on = p.id in u.permissions
                val differs = (p.id in inherited) != on
                SettingRow(p.label, { actions.setPermission(p.id, !on) }, detail = if (differs) OVERRIDDEN else null, memoryKey = "perm:${p.id}",
                    trailing = { com.streamhub.tv.core.ui.components.OnOffPill(on) })
            }
        }
    }

    SettingsGroup("Limits") {
        listOf("max_streams", "rating_ceiling_movie", "rating_ceiling_tv", "allow_unrated").forEach { key ->
            ChoiceRow(LIMIT_TITLE.getValue(key), "${limitText(key, limitValue(u.limits, key))} · ${if (overridden(key)) OVERRIDDEN else FROM_ROLE}", { open(UsersDrawer.Limit(key)) })
        }
    }

    SettingsGroup("Live TV (IPTV)", note = "Separate from the role: switch IPTV off for ${u.displayName}, or cap how many of their streams use the IPTV provider's connections.") {
        val on = u.limits.iptv
        val cap = u.limits.maxIptvStreams
        ToggleRow("Live TV (IPTV)", on, { actions.setLimit("iptv", JsonPrimitive(it)) },
            hint = "${if (on) "Channels, the guide and on-demand titles from IPTV providers" else "Every stream from an IPTV provider is refused"} · ${if (overridden("iptv")) OVERRIDDEN else FROM_ROLE}")
        if (overridden("iptv")) SettingRow("Reset live TV to the role", { actions.resetLimit("iptv") })
        ChoiceRow("Live TV streams at once", "${limitText("max_iptv_streams", limitValue(u.limits, "max_iptv_streams"))} · ${if (overridden("max_iptv_streams")) OVERRIDDEN else FROM_ROLE}",
            { open(UsersDrawer.Limit("max_iptv_streams")) })
        val total = u.limits.maxStreams
        SettingsNote(buildString {
            append(when {
                !on -> "Live TV is off, so no IPTV stream plays whatever this says."
                cap == null -> "Live TV counts only towards ${total?.let { "the $it streams at once" } ?: "the overall stream limit"}."
                else -> "At most $cap of their streams can come from IPTV providers at once${total?.let { ", inside their $it streams overall" }.orEmpty()}."
            })
            role?.limits?.let { append(" Role default: ${if (!it.iptv) "off" else "on, ${it.maxIptvStreams?.let { n -> "$n at once" } ?: "no cap"}"}.") }
        })
    }

    SettingsGroup("Shared devices and sign-in") {
        val sharedOverridden = u.onSharedDevicesOverride != null
        ToggleRow("Show on shared devices", u.onSharedDevices, { actions.setShared(it) },
            hint = "Offered on \"Who's watching?\" on household TVs and browsers · ${if (sharedOverridden) OVERRIDDEN else FROM_ROLE}")
        if (sharedOverridden) SettingRow("Reset shared devices to the role", { actions.setShared(null) })
        val kind = kindOf(u)
        ChoiceRow(signsInWith(u), if (kind != null) "Change sign-in" else "Choose sign-in", { open(UsersDrawer.SecretKind) })
        SettingsNote(if (kind != null) "Asked for when a shared device switches to them on \"Who's watching?\"." else "Anyone on a shared device with less access cannot switch to them until they have one.")
        if (kind != null) SettingRow("Remove ${SECRET_NOUN[kind]}", {
            actions.setPin(null, null, needCurrent = { open(UsersDrawer.AskCurrent(null, null)) })
        })
        ToggleRow("Link to Plex account", u.plexAccountLinked, { actions.setPlexLinked(it) },
            hint = "Resume points sync both ways with the Plex account this server uses. One person only: linking them unlinks whoever was linked.")
    }

    if (u.status != "pending") {
        val methods = u.signInMethods
        SettingsGroup("Sign-in methods") {
            if (methods.isEmpty()) SettingsNote("No sign-in of their own: ${u.displayName} is entered on the household's shared devices.")
            METHODS.filter { it in methods }.forEach { m ->
                val who = when (m) { "google" -> u.email; "plex" -> u.plexUsername; else -> u.username } ?: "Linked"
                SettingRow(SIGN_IN.getValue(m), { open(UsersDrawer.Unlink(m)) }, detail = if (methods.size == 1) "$who · Their only way to sign in" else who,
                    enabled = methods.size > 1, memoryKey = "method:$m")
            }
            val hasPassword = "password" in methods
            SettingRow(if (hasPassword) "Reset password" else "Password setup link", { open(UsersDrawer.Reset) }, detail = if (hasPassword) "Signs them out everywhere" else "They choose a password", enabled = !state.busy)
        }
    }

    SettingsGroup("Devices and sessions", meta = u.sessions.size.takeIf { it > 0 }?.toString()) {
        if (u.sessions.isEmpty()) SettingsNote("Not signed in anywhere.")
        u.sessions.forEach { s ->
            SettingRow(deviceName(s.label, s.kind, s.userAgent), { open(UsersDrawer.Device(s)) },
                detail = listOf(DEVICE_KIND[s.kind] ?: s.kind, "Last seen ${ago(s.lastSeenAt)}").joinToString(" · "), memoryKey = "dev:${s.sid}",
                trailing = { if (s.sharedDevice) SettingsPill("Shared") })
        }
    }

    SettingsGroup("Account") {
        SettingRow("Activity", { actions.showAudit(u.id) }, detail = "Changes about ${u.displayName}")
        if (u.status == "suspended") SettingRow("Reinstate", { actions.reinstateUser() }, detail = "They can sign in again", enabled = !state.busy)
        else SettingRow("Suspend", { open(UsersDrawer.Suspend) }, detail = "Signs them out; keeps their history")
        SettingRow("Remove", { open(UsersDrawer.Remove) }, detail = "Cannot be undone")
    }
}

/** The person's drawers and questions; also the secret flow (pick a kind, enter it twice, prove the old one). */
@Composable
internal fun UserDetailDrawers(state: UsersState, actions: UsersActions, d: UsersDrawer, open: (UsersDrawer) -> Unit, close: (UsersDrawer) -> Unit, @Suppress("UNUSED_PARAMETER") env: SettingsEnv) {
    val u = state.detail ?: return
    when (d) {
        UsersDrawer.DetailRole -> PickerDrawer("Role for ${u.displayName}", state.roles.map { PickOption(it.id, it.name) }, setOfNotNull(u.roleId),
            { id -> state.roles.firstOrNull { it.id == id }?.let(actions::setRole) }, { close(d) })
        UsersDrawer.Rename -> {
            var error by remember { mutableStateOf<String?>(null) }
            TextEntryDrawer("Rename ${u.displayName}", "Name", u.displayName, { v -> actions.rename(v, ok = { close(d) }, fail = { error = it }) }, { close(d) },
                subtitle = "The name everyone in the household sees. How ${u.displayName} signs in does not change.", confirmLabel = "Save name",
                busy = state.busy, error = error, problem = ::nameProblem)
        }
        is UsersDrawer.Limit -> {
            val current = limitValue(u.limits, d.key)
            val choices = limitChoices(d.key, current)
            val options = choices.mapIndexed { i, v -> PickOption(i, limitText(d.key, v)) } +
                listOfNotNull(if (d.key in u.limitOverrides) PickOption(-1, "Reset to the role") else null)
            PickerDrawer(LIMIT_TITLE.getValue(d.key), options, setOf(choices.indexOf(current)),
                { i -> if (i < 0) actions.resetLimit(d.key) else actions.setLimit(d.key, choices[i]) }, { close(d) },
                subtitle = if (d.key in u.limitOverrides) "Set for ${u.displayName} only" else "From the role")
        }
        UsersDrawer.SecretKind -> {
            val now = kindOf(u)
            PickerDrawer(
                "How should ${u.displayName} sign in?",
                listOf(
                    PickOption("pin", "Number PIN${if (now == "pin") " (now)" else ""}", "4 to 8 digits"),
                    PickOption("password", "Password${if (now == "password") " (now)" else ""}", "$PASSWORD_MIN to $PASSWORD_MAX characters"),
                    PickOption("arrows", "Arrow pattern${if (now == "arrows") " (now)" else ""}", "4 to 8 arrows"),
                ),
                setOfNotNull(now ?: "pin"),
                { k -> open(if (k == "arrows") UsersDrawer.ArrowLength else UsersDrawer.SecretEntry(k)) }, { close(d) },
                subtitle = "It is asked for when a shared device switches to ${u.displayName}, and to show adult titles.",
            )
        }
        UsersDrawer.ArrowLength -> PickerDrawer("How many arrows?", (4..8).map { PickOption(it, "$it arrows") }, setOf(u.pinArrows ?: 4),
            { n -> open(UsersDrawer.SecretEntry("arrows", n)) }, { close(d) }, subtitle = "Then press the pattern twice. OK starts it again.")
        is UsersDrawer.SecretEntry -> {
            var error by remember { mutableStateOf<String?>(null) }
            ChooseSecretDialog(d.kind, u.displayName, d.length, state.busy, error, onChosen = { secret ->
                error = null
                actions.setPin(secret, d.kind, null, needCurrent = { open(UsersDrawer.AskCurrent(secret, d.kind)) }, ok = { close(d) }, fail = { error = it })
            }, onDismiss = { close(d) })
        }
        is UsersDrawer.AskCurrent -> {
            var error by remember { mutableStateOf<String?>(null) }
            var attempt by remember { mutableIntStateOf(0) }
            val kind = kindOf(u) ?: "pin"
            val submit: (String) -> Unit = { current -> actions.setPin(d.pin, d.kind, current, needCurrent = {}, ok = { close(d) }, fail = { error = it; attempt++ }) }
            val hint = if (kind == "arrows") "Press it to change or remove it." else "Enter it to change or remove it."
            when {
                kind == "password" -> PasswordPinDialog("Your current password", hint, error, 0, state.busy, submit, { close(d) }, attempt)
                kind == "arrows" && u.pinArrows != null -> ArrowPinDialog("Your current arrow pattern", hint, u.pinArrows ?: 4, error, 0, state.busy, submit, { close(d) }, attempt)
                else -> PinPadDialog("Your current PIN", hint, error, 0, state.busy, submit, { close(d) }, attempt)
            }
        }
        is UsersDrawer.Device -> {
            val s = u.sessions.firstOrNull { it.sid == d.session.sid } ?: d.session
            val name = deviceName(s.label, s.kind, s.userAgent)
            SideDrawer(name, { close(d) }, subtitle = listOf(DEVICE_KIND[s.kind] ?: s.kind, "Last seen ${ago(s.lastSeenAt)}", "Signed in ${ago(s.createdAt)}").joinToString(" · ")) { first ->
                PanelRow("Shared household device", { actions.shareSession(s.sid, !s.sharedDevice) }, Modifier.focusRequester(first), checkable = true, checked = s.sharedDevice)
                PanelNote("A shared device offers \"Who's watching?\" so anyone in the household can switch to themselves.")
                PanelRow("Sign out this device", { close(d); actions.revokeSession(s.sid, name) }, danger = true, enabled = !state.busy)
            }
        }
        is UsersDrawer.Unlink -> ConfirmDialog(
            "Remove ${SIGN_IN[d.method]} sign-in from ${u.displayName}?",
            "They can no longer sign in that way and are signed out everywhere. Their other sign-in methods keep working.", "Unlink",
            onConfirm = { close(d); actions.unlink(d.method) }, onDismiss = { close(d) }, danger = true, busy = state.busy,
        )
        UsersDrawer.Reset -> {
            val has = "password" in u.signInMethods
            ConfirmDialog(
                if (has) "Reset ${u.displayName}'s password?" else "Make a setup link for ${u.displayName}?",
                "${if (has) "Their password stops working at once and they are signed out on every device." else "They are signed out on every device."} You get a link, good once and for three days, where they choose a password. There is no e-mail: you pass the link on yourself.",
                if (has) "Reset and make link" else "Make link",
                onConfirm = { close(d); actions.resetPassword() }, onDismiss = { close(d) }, danger = has, busy = state.busy,
            )
        }
        UsersDrawer.Suspend -> ConfirmDialog(
            "Suspend ${u.displayName}?",
            "They are signed out everywhere and anything they are watching stops. Their history and settings are kept, and you can reinstate them at any time.", "Suspend",
            onConfirm = { close(d); actions.suspendUser() }, onDismiss = { close(d) }, danger = true, busy = state.busy,
        )
        UsersDrawer.Remove -> ConfirmDialog(
            "Remove ${u.displayName}?", "Their account, watch history, resume points, favorites and watchlist are deleted. This cannot be undone.", "Remove",
            onConfirm = { close(d); actions.removeUser {} }, onDismiss = { close(d) }, danger = true, cancelLabel = "Keep ${u.displayName}", busy = state.busy,
        )
        else -> {}
    }
}

/**
 * A new secret of [kind], entered twice: the keypad for a number PIN, the field for a password, the
 * dots for an arrow pattern of [length]. A password is checked for its length first; two entries
 * that differ start again. [serverError] is the hub's answer to the last save.
 */
@Composable
internal fun ChooseSecretDialog(kind: String, name: String, length: Int, busy: Boolean, serverError: String?, onChosen: (String) -> Unit, onDismiss: () -> Unit) {
    var first by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    // A refused save starts the entry over.
    LaunchedEffect(serverError) { if (serverError != null) { first = null; attempt++ } }
    val again = first != null
    val noun = SECRET_NOUN[kind] ?: "PIN"
    val title = if (again) "The same $noun again" else when (kind) { "password" -> "New password for $name"; "arrows" -> "Arrow pattern for $name"; else -> "New PIN for $name" }
    val hint = when {
        again -> "Once more, to be sure."
        kind == "password" -> "$PASSWORD_MIN to $PASSWORD_MAX characters. It is only for \"Who's watching?\" and adult titles, separate from any account password."
        kind == "arrows" -> "$length presses of the arrows on the remote. OK starts again."
        else -> "Four to eight digits."
    }
    val submit: (String) -> Unit = { v ->
        when {
            !again && kind == "password" && v.length !in PASSWORD_MIN..PASSWORD_MAX -> { error = "Use $PASSWORD_MIN to $PASSWORD_MAX characters."; attempt++ }
            !again -> { first = v; error = null; attempt++ }
            v != first -> { first = null; error = "Those two entries are not the same. Start again."; attempt++ }
            else -> onChosen(v)
        }
    }
    val shown = error ?: serverError
    when (kind) {
        "password" -> PasswordPinDialog(title, hint, shown, 0, busy, submit, onDismiss, attempt)
        "arrows" -> ArrowPinDialog(title, hint, length, shown, 0, busy, submit, onDismiss, attempt)
        else -> PinPadDialog(title, hint, shown, 0, busy, submit, onDismiss, attempt)
    }
}

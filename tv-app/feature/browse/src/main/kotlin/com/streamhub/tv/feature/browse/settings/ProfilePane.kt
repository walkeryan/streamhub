package com.streamhub.tv.feature.browse.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.Profile
import com.streamhub.tv.core.ui.components.ArrowPinDialog
import com.streamhub.tv.core.ui.components.ButtonStyle
import com.streamhub.tv.core.ui.components.PasswordPinDialog
import com.streamhub.tv.core.ui.components.PinPadDialog
import com.streamhub.tv.core.ui.components.ShButton
import com.streamhub.tv.core.ui.theme.LocalThemeTokens
import com.streamhub.tv.core.ui.theme.glass
import com.streamhub.tv.feature.browse.PanelNote
import com.streamhub.tv.feature.browse.PanelRow
import com.streamhub.tv.feature.browse.PanelSection
import kotlinx.coroutines.launch

/**
 * Settings → Profile, as the web's ProfilesTab and IdleSetting: who is signed in and switching, the
 * name, phone control, Users, sign-in methods, the owner PIN, the profile's own sign-in on shared
 * devices, and the idle timeout.
 */
@Composable
internal fun ProfilePane(state: SettingsState, vm: SettingsViewModel, env: SettingsEnv) {
    val me = state.profile ?: run { SettingsGroup("Profile") { SettingsNote("Loading…") }; return }
    val owner = env.access.can("system.manage")
    val policy = state.config?.contentPolicyEnabled == true
    WhoGroup(me, policy, env)
    NameGroup(me, state, vm)
    SettingsGroup("Phone control for this TV", note = "Allow a phone using this profile to request control of this TV. You approve each new connection.") {
        SettingsButtons {
            ShButton("Phone control", env.actions.openPhoneControl)
            ShButton("TV settings", { env.open(SettingsSection.ThisTv) })
        }
    }
    if (env.access.can("users.manage") && !me.contentRestricted && state.hasUsers) {
        SettingsGroup("Other people", note = "Who can use this StreamHub, what each of them may watch, their PINs and their devices are on the Users screen.") {
            SettingsButtons { ShButton("Open Users", { env.open(SettingsSection.Users) }, Modifier.testTag("settings:open-users")) }
        }
    }
    SignInMethodsGroup(state, vm, env)
    if (policy && owner && !me.contentRestricted) {
        SettingsGroup(
            "Owner PIN protection",
            note = (if (state.config?.ownerPinConfigured == true) "Owner PIN configured. Google sign-in still identifies the owner; the PIN authorizes protected actions."
            else "Owner PIN setup is required before enabling restricted profiles.") + " Setup and recovery require separate local VM approval.",
        ) {
            SettingsButtons { ShButton("Owner PIN setup or recovery", { env.actions.openWeb("/settings?tab=profiles") }) }
            SettingsNote("Opens in the full Settings on this TV, where local approval is requested.")
        }
    }
    if (!me.contentRestricted && (!policy || owner)) SecretGroup(me, vm, env)
    IdleGroup(state, vm)
}

@Composable
private fun WhoGroup(me: Profile, policy: Boolean, env: SettingsEnv) {
    SettingsGroup("Signed in as ${me.name}") {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            InitialFace(me.name, 52.dp)
            Spacer(Modifier.width(14.dp))
            Text("Theme, languages and the other settings here are saved for ${me.name} and nobody else.", color = glass.muted, fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.weight(1f))
        }
        SettingsButtons {
            // As the web's ProfileSwitch: with server content controls, a switch (and Sign out); without, signing out is the switch.
            if (policy) {
                ShButton("Switch profile", { env.actions.openSwitchProfile?.invoke() ?: env.actions.openWeb("/?who=1") }, Modifier.testTag("settings:switch-profile"))
                if (!me.contentRestricted) ShButton("Sign out", env.actions.signOut)
            } else {
                env.actions.openSwitchProfile?.let { ShButton("Switch profile", it, Modifier.testTag("settings:switch-profile")) }
                ShButton("Sign out to switch profile", env.actions.signOut)
            }
        }
    }
}

@Composable
private fun NameGroup(me: Profile, state: SettingsState, vm: SettingsViewModel) {
    var editing by remember { mutableStateOf(false) }
    SettingsGroup("Name", note = "Shown on Who's watching?, in the profile menu and to everyone in this household.") {
        ChoiceRow("Name", me.name, { vm.clearNameError(); editing = true }, Modifier.testTag("settings:name"))
    }
    // The drawer closes once the new name is the profile's.
    LaunchedEffect(me.name) { editing = false }
    if (editing) TextEntryDrawer(
        "Name", "Name", me.name, onSubmit = vm::rename, onDismiss = { editing = false },
        subtitle = "Up to $NAME_MAX characters.", busy = "name" in state.busy, error = state.nameError, problem = ::nameProblem,
    )
}

// ---- Sign-in methods ----------------------------------------------------------------------------

private val METHOD_ORDER = listOf("google", "plex", "password")

@Composable
private fun SignInMethodsGroup(state: SettingsState, vm: SettingsViewModel, env: SettingsEnv) {
    val account = state.account ?: return
    if (account.sharedDevice) return
    val user = account.user
    val held = user.signInMethods
    val c = state.config
    fun offered(m: String) = m in held || when (m) { "google" -> c?.googleEnabled == true; "plex" -> c?.plexEnabled == true; else -> c?.passwordEnabled == true }
    val shown = METHOD_ORDER.filter(::offered)
    if (shown.isEmpty()) return
    var removing by remember { mutableStateOf<String?>(null) }
    var password by remember { mutableStateOf(false) }
    val busy = "unlink" in state.busy
    SettingsGroup("Sign-in methods", note = "How you prove who you are from anywhere. Link more than one and any of them signs you in. The last one cannot be removed.") {
        shown.forEach { m ->
            val linked = m in held
            val only = linked && held.size == 1
            val name = SettingsViewModel.METHOD_NAME[m] ?: m
            val label = when (m) { "google" -> user.email; "plex" -> user.plexUsername; else -> user.username }
            val meta = if (linked) listOfNotNull(label, if (only) "Your only way to sign in" else null).joinToString(" · ").ifEmpty { "Linked" }
            else if (m == "password") "Choose a username and a password" else "Sign in with your $name account"
            Column(Modifier.testTag("settings:signin:$m")) {
                SettingRow(name, {
                    when {
                        m == "password" -> password = true
                        linked -> removing = m
                        // Linking runs that service's sign-in in a browser, which the TV cannot show.
                        else -> env.notify("Link $name from StreamHub on a phone or computer: Settings, Profile.", false)
                    }
                }, detail = if (linked) "Linked" else "Not linked", memoryKey = "signin:$m")
                SettingsNote(meta, Modifier.padding(start = 10.dp), maxLines = 1)
            }
        }
        val removable = shown.filter { it in held && held.size > 1 }
        if (removable.isNotEmpty()) SettingsButtons {
            removable.forEach { m -> ShButton("Remove ${SettingsViewModel.METHOD_NAME[m]} sign-in", { removing = m }, enabled = !busy, style = ButtonStyle.Secondary) }
        }
    }
    removing?.let { m ->
        if (m == "password" && m !in held) return@let
        ConfirmDialog(
            "Remove ${SettingsViewModel.METHOD_NAME[m]} sign-in?",
            "You will no longer be able to sign in that way. Your other sign-in methods keep working, and this device stays signed in.",
            "Remove", { vm.unlink(m); removing = null }, { removing = null }, danger = true, cancelLabel = "Keep it", busy = busy,
        )
    }
    if (password) PasswordDrawer("password" in held, user.username, vm, onClose = { password = false }) { changed ->
        password = false
        env.notify(if (changed) "Password changed. Your other devices were signed out." else "Password set. You can sign in with it from now on.", false)
    }
}

private val USERNAME = Regex("^[a-z0-9._-]{3,32}$")
const val PASSWORD_MIN = 10
fun usernameProblem(u: String): String? = if (USERNAME.matches(u.trim().lowercase())) null else "A username is 3 to 32 letters, digits, dots, dashes or underscores."
fun passwordProblem(username: String, password: String, again: String?): String? = when {
    password.length < PASSWORD_MIN -> "Use at least $PASSWORD_MIN characters."
    username.isNotEmpty() && password.lowercase().contains(username.lowercase()) -> "The password cannot contain the username."
    again != null && again != password -> "The two passwords are not the same."
    else -> null
}

/** Set a first password (with a username) or change it, as the web's PasswordDialog. */
@Composable
private fun PasswordDrawer(has: Boolean, username: String?, vm: SettingsViewModel, onClose: () -> Unit, onSaved: (changed: Boolean) -> Unit) {
    var name by remember { mutableStateOf(username ?: "") }
    var current by remember { mutableStateOf("") }
    var pw by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val clean = (username ?: name).trim().lowercase()
    fun submit() {
        if (busy) return
        val problem = (if (username == null) usernameProblem(clean) else null) ?: (if (has && current.isEmpty()) "Enter your current password." else null) ?: passwordProblem(clean, pw, again)
        if (problem != null) { error = problem; return }
        busy = true; error = null
        scope.launch {
            val refused = vm.savePassword(pw, if (has) current else null, if (username == null) clean else null)
            busy = false
            if (refused == null) onSaved(has) else error = refused
        }
    }
    SideDrawer(if (has) "Change password" else "Set a username and password", onClose, width = 400.dp, leftCloses = false) { first ->
        if (username != null) PanelNote("Your username is $username.")
        else TextEntryBody(name, { name = it; error = null }, "Username", first, placeholder = "Username")
        if (has) TextEntryBody(current, { current = it; error = null }, "Current password", if (username != null) first else remember { FocusRequester() }, password = true)
        val newField = if (username != null && !has) first else remember { FocusRequester() }
        TextEntryBody(pw, { pw = it; error = null }, "New password", newField, placeholder = "At least $PASSWORD_MIN characters", password = true)
        TextEntryBody(again, { again = it; error = null }, "New password again", remember { FocusRequester() }, placeholder = "The same password again", password = true, onDone = ::submit)
        PanelNote(if (has) "Changing it signs your other devices out." else "At least $PASSWORD_MIN characters, not containing the username.")
        error?.let { PanelNote(it, color = LocalThemeTokens.current.danger) }
        PanelRow(if (busy) "Saving…" else "Save password", ::submit, enabled = !busy)
        PanelRow("Cancel", onClose)
    }
}

// ---- The profile's own sign-in on shared devices ------------------------------------------------

/** Where choosing or changing the secret has got to. */
private sealed interface SecretStep {
    data object Kind : SecretStep
    data object ArrowLength : SecretStep
    data class Enter(val kind: String, val length: Int = 0, val first: String? = null) : SecretStep
    /** The hub asked for the current secret before taking [pin] (null: removing it). */
    data class Prove(val pin: String?, val kind: String?) : SecretStep
}

private val SECRET_CHOICES = listOf(
    Triple("pin", "Number PIN", "4 to 8 digits, on a keypad."),
    Triple("password", "Password", "$SECRET_PASSWORD_MIN to $SECRET_PASSWORD_MAX characters, typed. A TV shows its keyboard."),
    Triple("arrows", "Arrow pattern", "4 to 8 presses of the arrows on a remote or keyboard, with no OK."),
)
const val SECRET_PASSWORD_MIN = 6
const val SECRET_PASSWORD_MAX = 64

@Composable
private fun SecretGroup(me: Profile, vm: SettingsViewModel, env: SettingsEnv) {
    val kind = secretKind(me.pinKind, me.hasPin, me.pinArrows)
    val noun = secretNoun(me.pinKind, me.hasPin, me.pinArrows)
    var step by remember { mutableStateOf<SecretStep?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var locked by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var attempt by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    fun close() { step = null; error = null; busy = false; locked = 0 }
    fun done(pin: String?, k: String?) {
        close()
        env.notify(if (pin == null) "${me.name} no longer has a PIN." else "${me.name} now signs in with ${when (k) { "password" -> "a password"; "arrows" -> "an arrow pattern"; else -> "a number PIN" }}.", false)
    }
    fun send(pin: String?, k: String?, current: String? = null) {
        busy = true; error = null
        scope.launch {
            when (val r = vm.saveSecret(pin, k, current)) {
                SecretResult.Saved -> done(pin, k)
                SecretResult.CurrentRequired -> { busy = false; attempt++; step = if (kind != null) SecretStep.Prove(pin, k) else null.also { env.notify("Could not save. Try again.", true) } }
                is SecretResult.Refused -> {
                    busy = false; attempt++
                    if (step == null) env.notify(r.message, true) else { error = r.message; locked = r.lockedSeconds }
                }
            }
        }
    }
    LaunchedEffect(locked) { if (locked > 0) { kotlinx.coroutines.delay(1000); locked-- } }

    SettingsGroup("How ${me.name} signs in on shared devices",
        note = "One way of your choosing: a number PIN, a password or an arrow pattern. It is asked for to open this profile on \"Who's watching?\", and to show adult titles.") {
        SettingRow(signsInWith(me.pinKind, me.hasPin, me.pinArrows), { error = null; step = SecretStep.Kind }, Modifier.testTag("settings:secret"),
            detail = if (kind != null) "Change sign-in" else "Choose sign-in", memoryKey = "secret")
        SettingsNote(
            if (kind == null) "Anyone can open this profile. Choose a sign-in to lock it."
            else if (kind == "arrows") "Typed as a PIN anywhere else, the pattern is its digits: ↑ 2, ← 4, → 6, ↓ 8."
            else "Required to open this profile.",
            Modifier.padding(start = 10.dp),
        )
        if (kind != null) SettingsButtons { ShButton("Remove $noun", { send(null, null) }, style = ButtonStyle.Secondary) }
    }

    when (val s = step) {
        null -> Unit
        SecretStep.Kind -> SideDrawer("How should ${me.name} sign in?", ::close,
            subtitle = "Pick one. It is asked for when a shared device switches to ${me.name}, and to show adult titles.", width = 380.dp) { first ->
            SECRET_CHOICES.forEach { (k, name, detail) ->
                PanelRow(if (kind == k) "$name (now)" else name, {
                    step = if (k == "arrows") SecretStep.ArrowLength else SecretStep.Enter(k)
                }, if (k == (kind ?: "pin")) Modifier.focusRequester(first) else Modifier, checkable = true, checked = kind == k)
                PanelNote(detail, Modifier.padding(start = 24.dp))
            }
        }
        SecretStep.ArrowLength -> SideDrawer("Arrow pattern for ${me.name}", ::close, subtitle = "How many arrows? You press the pattern twice, with no OK.") { first ->
            PanelSection("Length")
            (4..8).forEach { n -> PanelRow("$n arrows", { step = SecretStep.Enter("arrows", n) }, if (n == 4) Modifier.focusRequester(first) else Modifier) }
        }
        is SecretStep.Enter -> {
            val again = s.first != null
            fun take(v: String) {
                if (!again) {
                    if (s.kind == "password" && (v.length < SECRET_PASSWORD_MIN || v.length > SECRET_PASSWORD_MAX)) { error = "Use $SECRET_PASSWORD_MIN to $SECRET_PASSWORD_MAX characters."; attempt++; return }
                    if (s.kind == "pin" && (v.length !in 4..8)) { error = "Four to eight digits."; attempt++; return }
                    error = null; attempt++; step = s.copy(first = v); return
                }
                if (v != s.first) { error = "Those two are not the same. Start again."; attempt++; step = s.copy(first = null); return }
                send(v, s.kind)
            }
            when (s.kind) {
                "pin" -> PinPadDialog(if (again) "Enter the PIN again" else "New PIN for ${me.name}", if (again) "The same four to eight digits." else "Four to eight digits.",
                    error, locked, busy, ::take, ::close, attempt)
                "password" -> PasswordPinDialog(if (again) "Password again" else "New password for ${me.name}",
                    if (again) "Once more." else "$SECRET_PASSWORD_MIN to $SECRET_PASSWORD_MAX characters. It is only for \"Who's watching?\" and adult titles, separate from any account password.",
                    error, locked, busy, ::take, ::close, attempt)
                else -> ArrowPinDialog(if (again) "Press the pattern again" else "Arrow pattern for ${me.name}", "Press ${s.length} arrows.", s.length, error, locked, busy, ::take, ::close, attempt)
            }
        }
        is SecretStep.Prove -> {
            val k = kind ?: "pin"
            val hint = if (k == "arrows") "Press it to change or remove it." else "Enter it to change or remove it."
            val prove: (String) -> Unit = { current -> send(s.pin, s.kind, current) }
            when {
                k == "arrows" && (me.pinArrows ?: 0) > 0 -> ArrowPinDialog("Your current arrow pattern", hint, me.pinArrows!!, error, locked, busy, prove, ::close, attempt)
                k == "password" -> PasswordPinDialog("Your current password", hint, error, locked, busy, prove, ::close, attempt)
                else -> PinPadDialog("Your current PIN", hint, error, locked, busy, prove, ::close, attempt)
            }
        }
    }
}

// ---- Idle timeout -------------------------------------------------------------------------------

@Composable
private fun IdleGroup(state: SettingsState, vm: SettingsViewModel) {
    val minutes = idleOf(state.prefs)
    val ready = state.prefs != null
    var picking by remember { mutableStateOf(false) }
    var custom by remember { mutableStateOf(false) }
    SettingsGroup("Idle timeout", note = "After inactivity, shared TVs return to Who's watching; personal devices sign out. Watching a title keeps the session open.") {
        ChoiceRow("Idle timeout", if (minutes == 0) "Off" else "$minutes min", { picking = true }, Modifier.testTag("settings:idle"), enabled = ready)
        SettingsNote(if (minutes > 0) "Times out after $minutes ${if (minutes == 1) "minute" else "minutes"} without activity." else "Off: this profile never times out.", Modifier.padding(start = 10.dp))
        state.prefsError?.let { SettingsNote(it, error = true); SettingsButtons { ShButton("Retry", { vm.loadPrefs() }) } }
    }
    if (picking) PickerDrawer(
        "Idle timeout",
        IDLE_PRESETS.map { PickOption(it, if (it == 0) "Off" else "$it min") } + PickOption(-1, "Custom…", if (minutes !in IDLE_PRESETS) "$minutes min" else null),
        setOf(if (minutes in IDLE_PRESETS) minutes else -1),
        onPick = { if (it < 0) custom = true else vm.setIdle(it) },
        onDismiss = { picking = false },
    )
    if (custom) TextEntryDrawer(
        "Custom timeout", "Custom idle timeout in minutes", "", { v -> vm.setIdle(v.trim().toInt()); custom = false }, { custom = false },
        placeholder = "1–1440 minutes", keyboardType = KeyboardType.Number, confirmLabel = "Set custom timeout",
        problem = { v -> v.trim().toIntOrNull()?.takeIf { it in 1..1440 }?.let { null } ?: "Enter a whole number of minutes from 1 to 1440." },
    )
}

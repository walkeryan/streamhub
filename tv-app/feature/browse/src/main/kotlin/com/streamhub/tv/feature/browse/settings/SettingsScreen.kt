package com.streamhub.tv.feature.browse.settings

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.streamhub.tv.core.ui.components.GroupLabel
import com.streamhub.tv.core.ui.focus.FocusSurface
import com.streamhub.tv.core.ui.theme.LocalThemeTokens
import com.streamhub.tv.core.ui.theme.glass
import com.streamhub.tv.feature.browse.BrowseAccess
import com.streamhub.tv.feature.browse.BrowseActions
import com.streamhub.tv.feature.browse.FocusMemory
import com.streamhub.tv.feature.browse.Look
import com.streamhub.tv.feature.browse.remembered
import com.streamhub.tv.feature.browse.settings.admin.SourcesPane
import com.streamhub.tv.feature.browse.settings.admin.UsersPane
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The sections of Settings, grouped as the web app groups them (Settings.tsx GROUPS), then the
 * administrator's Users and Sources, then what the web keeps beside the list (Controls and
 * shortcuts) and this TV's own settings.
 */
enum class SettingsSection(val key: String, val label: String, val group: String) {
    Profile("profiles", "Profile", "Account"),
    Devices("devices", "Devices", "Account"),
    Appearance("appearance", "Appearance", "Experience"),
    Languages("languages", "Languages", "Experience"),
    Rows("rows", "Home rows", "Experience"),
    Playback("playback", "Playback", "Experience"),
    Services("services", "Streaming services", "Experience"),
    Parental("parental", "Parental", "Family"),
    Analysis("analysis", "Previews & intros", "Advanced"),
    About("about", "About", "Advanced"),
    Users("users", "Users", "Manage"),
    Sources("sources", "Sources", "Manage"),
    Controls("controls", "Controls and shortcuts", "More"),
    ThisTv("tv", "This TV", "More"),
    ;

    companion object {
        fun of(key: String?): SettingsSection? = entries.firstOrNull { it.key == key }
    }
}

/**
 * Which sections this person sees, by the same rules the web app uses: Devices needs a server with
 * users (GET /auth/me), Streaming services and Sources `sources.manage`, Previews & intros
 * `system.manage`, Users `users.manage` on a profile that is not restricted.
 */
fun visibleSections(access: BrowseAccess, hasUsers: Boolean, restricted: Boolean): List<SettingsSection> = SettingsSection.entries.filter {
    when (it) {
        SettingsSection.Devices -> hasUsers
        SettingsSection.Services, SettingsSection.Sources -> access.can("sources.manage")
        SettingsSection.Analysis -> access.can("system.manage")
        SettingsSection.Users -> hasUsers && access.can("users.manage") && !restricted
        else -> true
    }
}

/** What a section's pane is given: who is looking, the shell's actions, and the screen's own services. */
@Immutable
class SettingsEnv(
    val access: BrowseAccess,
    val actions: BrowseActions,
    /** A short notice at the foot of the screen (the web app's toast); [error] in the danger colour. */
    val notify: (message: String, error: Boolean) -> Unit,
    /** Moves the list to another section (Profile's "Open Users"). */
    val open: (SettingsSection) -> Unit,
    /** Focus memory of the Settings screen, for [remembered] on a pane's rows. */
    val memory: FocusMemory? = null,
)

/** Settings, as the native screen of the profile menu's "Settings" (and Profile, Users, Sources, TV settings). */
@Composable
fun SettingsScreen(
    start: SettingsSection?,
    access: BrowseAccess,
    actions: BrowseActions,
    memory: FocusMemory,
    active: Boolean = true,
    vm: SettingsViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.start() }
    // A change made here to the profile (name, theme, languages, sign-in): the hidden web app reads it again on leaving.
    val version = rememberUpdatedState(state.profileVersion)
    val opened = remember { state.profileVersion }
    DisposableEffect(Unit) { onDispose { if (version.value != opened) actions.profileChanged() } }
    SettingsContent(state, vm, start, access, actions, memory, active)
}

@Composable
internal fun SettingsContent(
    state: SettingsState,
    vm: SettingsViewModel,
    start: SettingsSection?,
    access: BrowseAccess,
    actions: BrowseActions,
    memory: FocusMemory,
    active: Boolean = true,
    /** Tests: the Users and Sources panes, without Hilt. */
    adminPanes: (@Composable (SettingsSection, SettingsEnv) -> Unit)? = null,
) {
    val sections = visibleSections(access, state.hasUsers, state.profile?.contentRestricted == true)
    var selectedKey by rememberSaveable { mutableStateOf((start ?: SettingsSection.Profile).key) }
    val selected = sections.firstOrNull { it.key == selectedKey } ?: sections.first()
    val requesters = remember { HashMap<SettingsSection, FocusRequester>() }
    fun requester(s: SettingsSection) = requesters.getOrPut(s) { FocusRequester() }
    val paneFirst = remember { FocusRequester() }
    var paneFocused by remember { mutableStateOf(false) }
    var toast by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var toastSeq by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val overlay = remember { SettingsOverlayHost() }
    val env = remember(access, actions) {
        SettingsEnv(
            access, actions,
            notify = { m, e -> toast = m to e; toastSeq++ },
            open = { s -> selectedKey = s.key; scope.launch { withFrameNanos { }; runCatching { requester(s).requestFocus() } } },
            memory = memory,
        )
    }
    // The view model's own notices (a save that failed, a key that was saved) come through the same toast.
    LaunchedEffect(state.notice) { state.notice?.let { toast = it.message to it.error; toastSeq++; vm.noticeShown() } }
    LaunchedEffect(toastSeq) { if (toast != null) { delay(TOAST_MS); toast = null } }
    LaunchedEffect(selected) { vm.opened(selected) }
    // Back from the pane goes to the section list first; from the list it is the screen's Back.
    BackHandler(enabled = active && paneFocused && !overlay.showing) { runCatching { requester(selected).requestFocus() } }

    CompositionLocalProvider(LocalSettingsOverlay provides overlay, LocalSettingsMemory provides memory) {
    Box(Modifier.fillMaxSize().background(glass.backdrop).testTag("settings")) {
        Row(Modifier.fillMaxSize().padding(start = Look.ContentStart, top = 24.dp, end = 28.dp)) {
            // The list of sections, grouped.
            Column(Modifier.width(236.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(end = 18.dp, bottom = 24.dp).testTag("settings:sections")) {
                Text("Settings", color = glass.text, fontSize = 28.sp, fontWeight = FontWeight.ExtraBold, modifier = Modifier.padding(start = 12.dp, bottom = 10.dp))
                var group: String? = null
                sections.forEach { s ->
                    if (s.group != group) {
                        group = s.group
                        GroupLabel(s.group, Modifier.padding(start = 12.dp, top = 10.dp, bottom = 4.dp))
                    }
                    SectionItem(
                        s, s == selected,
                        // From the pane, Left reaches only the open section's name, never the one beside the row.
                        Modifier.focusProperties { canFocus = !paneFocused || s == selected }
                            .focusRequester(requester(s)).remembered(memory, "set:${s.key}")
                            .onFocusChanged { if (it.isFocused && s != selected) selectedKey = s.key },
                        onClick = { scope.launch { withFrameNanos { }; if (!runCatching { paneFirst.requestFocus() }.isSuccess) focusManager.moveFocus(FocusDirection.Right) } },
                    )
                }
            }
            // The open section.
            Column(
                Modifier.weight(1f).fillMaxHeight().onFocusChanged { paneFocused = it.hasFocus }.testTag("settings:pane"),
            ) {
                key(selected) {
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 48.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Text(selected.label, color = glass.text, fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 6.dp, top = 8.dp))
                        Box(Modifier.focusRequester(paneFirst).height(0.dp))
                        SectionPane(selected, state, vm, env, adminPanes)
                    }
                }
            }
        }
        AnimatedVisibility(toast != null, Modifier.align(Alignment.BottomEnd).padding(24.dp), enter = fadeIn(), exit = fadeOut()) {
            toast?.let { (m, e) -> Toast(m, e) }
        }
        SettingsOverlayLayer(overlay, memory)
    }
    }

    // First focus: the open section's name in the list (the web app's useRestoreFocus).
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        withFrameNanos { }
        if (!memory.restore()) runCatching { requester(selected).requestFocus() }
    }
}

@Composable
private fun SectionPane(s: SettingsSection, state: SettingsState, vm: SettingsViewModel, env: SettingsEnv, adminPanes: (@Composable (SettingsSection, SettingsEnv) -> Unit)?) {
    when (s) {
        SettingsSection.Profile -> ProfilePane(state, vm, env)
        SettingsSection.Devices -> DevicesPane(state, vm, env)
        SettingsSection.Appearance -> AppearancePane(state, vm, env)
        SettingsSection.Languages -> LanguagesPane(state, vm)
        SettingsSection.Rows -> RowsPane(state, vm, env)
        SettingsSection.Playback -> PlaybackPane(state, vm, env)
        SettingsSection.Services -> ServicesPane(state, vm)
        SettingsSection.Parental -> ParentalPane(state, vm, env)
        SettingsSection.Analysis -> AnalysisPane(state, vm)
        SettingsSection.About -> AboutPane(state)
        SettingsSection.Users, SettingsSection.Sources ->
            if (adminPanes != null) adminPanes(s, env)
            else if (s == SettingsSection.Users) UsersPane(env) else SourcesPane(env)
        SettingsSection.Controls -> ControlsPane()
        SettingsSection.ThisTv -> env.actions.thisTv?.invoke() ?: SettingsGroup("This TV") { SettingsNote("This TV's own settings open from the shell.") }
    }
}

/** A section's name in the list: a white pill on focus, a soft fill while it is the open one. */
@Composable
private fun SectionItem(s: SettingsSection, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val g = glass
    FocusSurface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().height(40.dp).testTag("settings:section:${s.key}"),
        shape = RoundedCornerShape(20.dp),
        containerColor = if (selected) Color.White.copy(alpha = 0.12f) else Color.Transparent,
        focusedContainerColor = Color.White,
        scaleOnFocus = false,
        glow = false,
        ringColor = Color.Transparent,
    ) { focused ->
        Row(Modifier.fillMaxSize().padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(s.label, color = if (focused) Look.Ink else g.text, fontSize = 15.sp, fontWeight = if (focused || selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (selected) Box(Modifier.size(6.dp).clip(RoundedCornerShape(3.dp)).background(if (focused) Look.Ink else LocalThemeTokens.current.accent))
        }
    }
}

@Composable
private fun Toast(message: String, error: Boolean) {
    val t = LocalThemeTokens.current
    Box(
        Modifier.clip(RoundedCornerShape(14.dp)).background(ToastInk).padding(PaddingValues(horizontal = 18.dp, vertical = 12.dp)).testTag("settings:toast"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(if (error) t.danger else t.success))
            Spacer(Modifier.width(10.dp))
            Text(message, color = glass.text, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(380.dp))
        }
    }
}

private const val TOAST_MS = 3_500L
private val ToastInk = Color(0xF20D0E12)

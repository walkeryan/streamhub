package com.streamhub.tv.feature.browse.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.AuthSession
import com.streamhub.tv.core.data.model.SourceType
import com.streamhub.tv.core.ui.components.ButtonStyle
import com.streamhub.tv.core.ui.components.ShButton
import com.streamhub.tv.core.ui.theme.LocalThemeTokens
import com.streamhub.tv.core.ui.theme.Tokens
import com.streamhub.tv.core.ui.theme.glass
import com.streamhub.tv.feature.browse.PanelNote
import com.streamhub.tv.feature.browse.PanelRow
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// ---- Devices ------------------------------------------------------------------------------------

val DEVICE_KINDS = mapOf("browser" to "Browser", "tv" to "TV", "api" to "App")

/** A name for a device that was never given one, from what its browser says it is (the web's deviceName). */
fun deviceLabel(label: String?, kind: String, agent: String?): String {
    label?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val a = agent.orEmpty()
    val system = when {
        "iPhone" in a -> "iPhone"; "iPad" in a -> "iPad"; "Android" in a -> "Android"
        "Mac OS X" in a || "Macintosh" in a -> "Mac"; "Windows" in a -> "Windows"; "Linux" in a -> "Linux"; else -> ""
    }
    val what = when (kind) { "tv" -> "TV"; "api" -> "App"; else -> "Browser" }
    return if (system.isNotEmpty()) "$what on $system" else what
}

/** "just now", "5 min ago", "3 h ago", "yesterday", "4 Dec" (the web's ago). */
fun agoText(iso: String?, now: Long = System.currentTimeMillis()): String {
    val t = iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return "never"
    val minutes = (now - t) / 60_000
    return when {
        minutes < 2 -> "just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 60 * 24 -> "${minutes / 60} h ago"
        minutes < 60 * 48 -> "yesterday"
        else -> DateTimeFormatter.ofPattern(if (minutes > 60 * 24 * 300) "d MMM yyyy" else "d MMM", Locale.getDefault()).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(t))
    }
}

@Composable
internal fun DevicesPane(state: SettingsState, vm: SettingsViewModel, env: SettingsEnv) {
    var open by remember { mutableStateOf<AuthSession?>(null) }
    var renaming by remember { mutableStateOf<AuthSession?>(null) }
    val manages = env.access.can("users.manage")
    val list = state.sessions
    SettingsGroup("Where you are signed in", meta = list?.size?.toString(), note = "Revoke signs a device out; it has to sign in again to be used.") {
        when {
            state.sessionsError != null && list == null -> { SettingsNote(state.sessionsError, error = true); SettingsButtons { ShButton("Retry", { vm.loadSessions() }) } }
            list == null -> SettingsNote("Loading…")
            else -> list.forEach { s ->
                val name = deviceLabel(s.label, s.kind, s.userAgent)
                SettingRow(name, { open = s }, Modifier.testTag("settings:device"), memoryKey = "dev:${s.sid}",
                    detail = listOf(DEVICE_KINDS[s.kind] ?: s.kind, "Last seen ${agoText(s.lastSeenAt)}").joinToString(" · "),
                    trailing = {
                        Row {
                            if (s.current) SettingsPill("This device", good = true)
                            if (s.sharedDevice) SettingsPill("Shared")
                        }
                    })
            }
        }
    }
    HomeNetworkGroup(state, vm)

    // A device's actions, in a drawer (the web's row buttons).
    open?.let { s ->
        val fresh = state.sessions?.firstOrNull { it.sid == s.sid } ?: s
        val name = deviceLabel(fresh.label, fresh.kind, fresh.userAgent)
        SideDrawer(name, { open = null },
            subtitle = listOf(DEVICE_KINDS[fresh.kind] ?: fresh.kind, "Last seen ${agoText(fresh.lastSeenAt)}", "Signed in ${agoText(fresh.createdAt)}").joinToString(" · ")) { first ->
            PanelRow("Rename", { renaming = fresh; open = null }, Modifier.focusRequester(first))
            if (manages) PanelRow("Shared household device", { vm.shareSession(fresh, !fresh.sharedDevice) }, checkable = true, checked = fresh.sharedDevice,
                detail = if (fresh.sharedDevice) "On" else "Off")
            PanelRow(if (fresh.current) "Sign out this TV" else "Sign out $name", {
                open = null
                vm.revokeSession(fresh, name) { current -> if (current) env.actions.signOut() }
            }, danger = true)
        }
    }
    renaming?.let { s ->
        val name = deviceLabel(s.label, s.kind, s.userAgent)
        TextEntryDrawer("Rename $name", "Device name", s.label.orEmpty(), { v -> vm.renameSession(s, v); renaming = null }, { renaming = null },
            placeholder = "Living room TV", confirmLabel = "Save name", problem = { if (it.trim().length > 64) "A device name can be at most 64 characters." else null })
    }
}

@Composable
private fun HomeNetworkGroup(state: SettingsState, vm: SettingsViewModel) {
    val on = state.settings?.homePublicAddress ?: return
    SettingsGroup("Home network",
        note = "Profiles kept to the home network work on devices at home. If your TVs open StreamHub by its web address rather than a home address, count your home's internet address as home too. Leave it off if your internet address is shared with neighbours.") {
        ToggleRow("Count our internet address as home", on, { vm.patchSetting("home_public_address", JsonPrimitive(it)) }, Modifier.testTag("settings:home-network"),
            enabled = "setting:home_public_address" !in state.busy)
        if (on) SettingsNote(state.settings.homePublicAddressSeen?.let { "Your internet address right now: $it" } ?: "Looking up your internet address…")
        else SettingsNote("Home addresses only.")
    }
}

// ---- Appearance ---------------------------------------------------------------------------------

private fun cap(s: String) = s.replaceFirstChar { it.uppercase() }

@Composable
internal fun AppearancePane(state: SettingsState, vm: SettingsViewModel, env: SettingsEnv) {
    val me = state.profile ?: return
    SettingsGroup("Theme", note = "Themes apply immediately and are saved to ${me.name}'s profile.") {
        Tokens.themes.values.forEach { t ->
            SettingRow(t.name, { vm.chooseTheme(t.id, t.name) }, Modifier.testTag("settings:theme:${t.id}"), memoryKey = "theme:${t.id}",
                checkable = true, checked = me.themeId == t.id,
                detail = if (t.dynamicAccent) "Accent follows the artwork in focus" else null,
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (me.themeId == t.id) SettingsPill("Active", good = true)
                        Box(Modifier.padding(start = 10.dp).height(18.dp).clip(RoundedCornerShape(5.dp)).background(t.bg).padding(horizontal = 4.dp, vertical = 4.dp)) {
                            Box(Modifier.height(10.dp).clip(RoundedCornerShape(3.dp)).background(t.accent).padding(horizontal = 9.dp))
                        }
                    }
                })
        }
    }
    var picking by remember { mutableStateOf<String?>(null) }
    val ready = state.prefs != null
    SettingsGroup("Reading size", note = "The size of text across StreamHub. It follows this profile to every device.") {
        ChoiceRow("Text size", cap(readingOf(state.prefs)), { picking = "reading" }, enabled = ready)
        Text("Preview programme descriptions, navigation labels and viewing details at this size.", color = glass.muted,
            fontSize = when (readingOf(state.prefs)) { "largest" -> 19.sp; "large" -> 16.5.sp; else -> 14.sp }, modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
    }
    SettingsGroup("Box art", note = "How large posters are drawn on shelves and in grids. It follows this profile to every device.") {
        ChoiceRow("Box art size", cap(posterOf(state.prefs)), { picking = "poster" }, enabled = ready)
    }
    val saved = captionsOf(state.prefs)
    var draft by remember { mutableStateOf<Captions?>(null) }
    val preview = draft ?: saved
    SettingsGroup("Captions", note = "How captions look in the player. Try a look on the sample, then save it to this profile.") {
        CaptionSample(preview)
        ChoiceRow("Caption size", cap(preview.size), { picking = "csize" }, enabled = ready)
        ChoiceRow("Caption color", cap(preview.color), { picking = "ccolor" }, enabled = ready)
        ChoiceRow("Caption background", cap(preview.background), { picking = "cbg" }, enabled = ready)
        SettingsButtons {
            ShButton(if ("pref:$PREF_CAPTIONS" in state.busy) "Saving…" else "Save caption appearance", { draft?.let { vm.setCaptions(it) }; draft = null },
                Modifier.testTag("settings:captions-save"), enabled = draft != null && draft != saved && ready, style = ButtonStyle.Primary)
        }
    }
    state.prefsError?.let { e -> SettingsGroup("Preferences") { SettingsNote(e, error = true); SettingsButtons { ShButton("Retry", { vm.loadPrefs() }) } } }

    fun opts(values: List<String>) = values.map { PickOption(it, cap(it)) }
    when (picking) {
        "reading" -> PickerDrawer("Text size", opts(READING_SIZES), setOf(readingOf(state.prefs)), vm::setReading, { picking = null })
        "poster" -> PickerDrawer("Box art size", opts(ART_SIZES), setOf(posterOf(state.prefs)), vm::setPoster, { picking = null })
        "csize" -> PickerDrawer("Caption size", opts(ART_SIZES), setOf(preview.size), { draft = preview.copy(size = it) }, { picking = null })
        "ccolor" -> PickerDrawer("Caption color", opts(CAPTION_COLORS), setOf(preview.color), { draft = preview.copy(color = it) }, { picking = null })
        "cbg" -> PickerDrawer("Caption background", opts(CAPTION_BACKGROUNDS), setOf(preview.background), { draft = preview.copy(background = it) }, { picking = null })
    }
}

/** The caption look on a still: a line of subtitle as the player would draw it. */
@Composable
private fun CaptionSample(c: Captions) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp).height(96.dp).clip(RoundedCornerShape(12.dp))
        .background(Color(0xFF2A3140)), contentAlignment = Alignment.BottomCenter) {
        val bg = when (c.background) { "solid" -> Color.Black; "dim" -> Color.Black.copy(alpha = 0.55f); else -> Color.Transparent }
        Text("Where were you last night?", color = if (c.color == "yellow") Color(0xFFFFE14D) else Color.White,
            fontSize = when (c.size) { "small" -> 15.sp; "large" -> 24.sp; else -> 19.sp }, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 12.dp).clip(RoundedCornerShape(4.dp)).background(bg).padding(horizontal = 8.dp, vertical = 2.dp))
    }
}

// ---- Languages ----------------------------------------------------------------------------------

fun languageLabel(code: String, name: String): String =
    if (name.isNotBlank() && name != code) name else Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH).ifBlank { code }

@Composable
internal fun LanguagesPane(state: SettingsState, vm: SettingsViewModel) {
    val me = state.profile ?: return
    SettingsGroup("Preferred languages",
        note = "Live TV, Guide, library browsing and Search default to these languages. Other languages remain available through All languages. Choose none to show every language.") {
        val langs = state.languages
        when {
            state.languagesError != null && langs == null -> { SettingsNote(state.languagesError, error = true); SettingsButtons { ShButton("Retry", { vm.loadLanguages() }) } }
            else -> {
                SettingRow("All languages", { vm.toggleLanguage(null) }, Modifier.testTag("settings:lang:all"), checkable = true, checked = me.languages.isEmpty(), memoryKey = "lang:all")
                if (langs == null) SettingsNote("Loading…")
                langs.orEmpty().forEach { l ->
                    SettingRow(languageLabel(l.code, l.name), { vm.toggleLanguage(l.code) }, memoryKey = "lang:${l.code}",
                        checkable = true, checked = l.code in me.languages, detail = "%,d".format(l.count))
                }
            }
        }
    }
}

// ---- Home rows ----------------------------------------------------------------------------------

@Composable
internal fun RowsPane(state: SettingsState, vm: SettingsViewModel, env: SettingsEnv) {
    if (env.access.can("system.manage")) HomeShelvesGroup(state, vm, env)
    val prefs = homeRowPrefsOf(state.prefs)
    val ready = state.prefs != null
    val rows = state.homeRows?.let { orderedRows(it, prefs) }
    SettingsGroup("Home rows", note = "Reorder or hide rows on every device that uses this profile.") {
        state.prefsError?.let { SettingsNote(it, error = true); SettingsButtons { ShButton("Retry", { vm.loadPrefs() }) } }
        if (rows == null) SettingsNote("Loading rows…")
        if (ready) rows.orEmpty().forEachIndexed { i, r ->
            val hidden = r.id in prefs.hidden
            ReorderRow(
                r.title, canUp = i > 0, canDown = i < rows!!.lastIndex,
                onUp = { movedRows(rows, prefs, r.id, -1)?.let(vm::setHomeRows) },
                onDown = { movedRows(rows, prefs, r.id, 1)?.let(vm::setHomeRows) },
                modifier = Modifier.testTag("settings:row"), dimmed = hidden,
            ) {
                RowPillButton(if (hidden) "Hidden" else "Shown", {
                    vm.setHomeRows(prefs.copy(hidden = if (hidden) prefs.hidden - r.id else prefs.hidden + r.id))
                }, pressed = hidden)
            }
        }
        SettingsButtons { ShButton("Reset to default", { vm.setHomeRows(HomeRowPrefs()) }, enabled = ready) }
    }
}

private val SIDES = listOf("movies" to "Movies", "shows" to "Shows")
private fun parseShelf(entry: String): Pair<String?, String> =
    Regex("^(movies|shows):(.+)$").find(entry)?.let { it.groupValues[1] to it.groupValues[2] } ?: (null to entry)

@Composable
private fun HomeShelvesGroup(state: SettingsState, vm: SettingsViewModel, env: SettingsEnv) {
    val settings = state.settings
    if (settings == null) {
        SettingsGroup("Shelves on Home, for everyone") {
            if (state.settingsError != null) { SettingsNote(state.settingsError, error = true); SettingsButtons { ShButton("Retry", { vm.loadSettings() }) } }
            else SettingsNote("Loading…")
        }
        return
    }
    val list = state.shelvesSaved ?: settings.homeShelves.orEmpty()
    val unknown = if (state.shelvesSaved != null) emptySet() else settings.homeShelvesUnknown.orEmpty().toSet()
    val names = SIDES.associate { (k, _) -> k to state.shelves[k].orEmpty() }
    fun onBoth(s: String) = s in names["movies"]!! && s in names["shows"]!!
    fun entryFor(side: String, s: String) = if (onBoth(s)) "$side:$s" else s
    fun offered(side: String) = names[side]!!.filter { it != "New Releases" && it !in list && "$side:$it" !in list }
    fun where(entry: String): String {
        val (side, s) = parseShelf(entry)
        if (side != null) return "${SIDES.first { it.first == side }.second} only"
        return when { onBoth(s) -> "Movies and shows"; s in names["movies"]!! -> "Movies"; s in names["shows"]!! -> "Shows"; else -> "" }
    }
    val full = list.size >= SHELVES_MAX
    fun add(entry: String) {
        val text = entry.trim()
        if (text.isEmpty() || full) return
        if (text in list) { env.notify("${parseShelf(text).second} is already on the list.", false); return }
        vm.saveShelves(list + text)
    }
    var clearing by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf<String?>(null) }
    var typing by remember { mutableStateOf(false) }

    SettingsGroup("Shelves on Home, for everyone", meta = if (list.isNotEmpty()) "${list.size} of $SHELVES_MAX" else null,
        note = "After New Releases, Home shows these shelves in this order. With none chosen, Home picks its own. The first $SHELVES_SHOWN are shown.") {
        if (list.isEmpty()) SettingsNote("Automatic. Home chooses its shelves.")
        list.forEachIndexed { i, entry ->
            val (_, shelf) = parseShelf(entry)
            val notes = listOfNotNull(where(entry).ifEmpty { null }, if (i >= SHELVES_SHOWN) "Not shown: Home shows the first $SHELVES_SHOWN" else null,
                if (entry in unknown) "No such shelf. Kept, and skipped until a source has it." else null).joinToString(" · ")
            ReorderRow("${i + 1}. $shelf", i > 0, i < list.lastIndex,
                onUp = { vm.saveShelves(list.toMutableList().also { it[i] = it[i - 1].also { _ -> it[i - 1] = it[i] } }) },
                onDown = { vm.saveShelves(list.toMutableList().also { it[i] = it[i + 1].also { _ -> it[i + 1] = it[i] } }) },
                modifier = Modifier.testTag("settings:shelf"), meta = notes.ifEmpty { null }, dimmed = entry in unknown,
            ) { RowPillButton("Remove", { vm.saveShelves(list.filterIndexed { at, _ -> at != i }) }) }
        }
        if (full) SettingsNote("The list holds at most $SHELVES_MAX shelves. Remove one to add another.")
        SettingsButtons {
            if (!full) SIDES.forEach { (k, label) -> if (offered(k).isNotEmpty()) ShButton("Add from $label", { adding = k }) }
            if (!full) ShButton("Add by name", { typing = true })
            ShButton("Automatic", { clearing = true }, enabled = list.isNotEmpty())
        }
    }
    adding?.let { side ->
        val label = SIDES.first { it.first == side }.second
        val choices = offered(side)
        SideDrawer("Add from $label", { adding = null }, subtitle = "Each shelf you choose goes to the end of the list.") { first ->
            if (choices.isEmpty()) PanelNote("Every shelf from $label is on the list.")
            choices.forEachIndexed { i, s -> PanelRow(s, { add(entryFor(side, s)) }, if (i == 0) Modifier.focusRequester(first) else Modifier) }
        }
    }
    if (typing) TextEntryDrawer("Add by name", "Shelf name", "", { v -> add(v); typing = false }, { typing = false },
        placeholder = "A shelf name, or movies:Name", confirmLabel = "Add shelf", problem = { if (it.trim().length > 200) "A shelf name can be at most 200 characters." else null })
    if (clearing) ConfirmDialog("Let Home choose its shelves?",
        "Your list of ${list.size} ${if (list.size == 1) "shelf" else "shelves"} is cleared, and Home goes back to picking shelves by itself.",
        "Automatic", { clearing = false; vm.saveShelves(emptyList(), "Home chooses its shelves again.") }, { clearing = false }, danger = true, cancelLabel = "Keep my list")
}

// ---- Playback -----------------------------------------------------------------------------------

@Composable
internal fun PlaybackPane(state: SettingsState, vm: SettingsViewModel, env: SettingsEnv) {
    val ready = state.prefs != null
    SettingsGroup("Player") {
        val autoplay = autoplayOf(state.prefs)
        ToggleRow("Autoplay next episode", autoplay, vm::setAutoplay, Modifier.testTag("settings:autoplay"), enabled = ready,
            hint = if (autoplay) "At the end of an episode the next one starts after a 10-second countdown." else "At the end of an episode, the next one waits for you to choose Play next.")
        val mini = backMinimisesOf(state.prefs)
        ToggleRow("Back shrinks to mini player", mini, vm::setBackMinimises, Modifier.testTag("settings:back-minimises"), enabled = ready,
            hint = if (mini) "Back keeps a playing film or episode going in the mini player while you browse." else "Back closes the player. The minimise button still shrinks it to the mini player.")
        state.prefsError?.let { SettingsNote(it, error = true); SettingsButtons { ShButton("Retry", { vm.loadPrefs() }) } }
    }
    ServerGroup(state, vm, env)
}

private val PROXY = listOf("auto", "always", "never")
private val EPG = listOf(6, 12, 24, 48)
private val HW = listOf("none", "vaapi", "nvenc", "qsv")

@Composable
private fun ServerGroup(state: SettingsState, vm: SettingsViewModel, env: SettingsEnv) {
    val data = state.settings
    var picking by remember { mutableStateOf<String?>(null) }
    var key by remember { mutableStateOf<String?>(null) }
    var reqmgr by remember { mutableStateOf(false) }
    SettingsGroup("Server") {
        if (data == null) {
            if (state.settingsError != null) { SettingsNote(state.settingsError, error = true); SettingsButtons { ShButton("Retry", { vm.loadSettings() }) } }
            else SettingsNote("Loading…")
            return@SettingsGroup
        }
        if (env.access.can("system.manage")) StreamRecoveryBlock(state, vm)
        ChoiceRow("Stream proxy", data.proxyMode ?: "auto", { picking = "proxy_mode" })
        ChoiceRow("Guide refresh", data.epgRefreshHours?.let { "Every $it h" } ?: "", { picking = "epg_refresh_hours" })
        ChoiceRow("Hardware transcoding", data.transcodeHw ?: "none", { picking = "transcode_hw" })
        ChoiceRow("TMDB API key", if (data.tmdbApiKeySet == true) "Saved" else "Not set", { key = "tmdb" })
        ChoiceRow("MDBList API key", if (data.mdblistApiKeySet == true) "Saved" else "Not set", { key = "mdblist" })
        SettingsNote("Rotten Tomatoes, IMDb and Metacritic scores on title pages. A free key from mdblist.com allows 1,000 lookups a day; each title is looked up once a week at most.", Modifier.padding(start = 10.dp))
        if (data.mdblistApiKeySet == true) SettingsButtons { ShButton("Remove MDBList key", { vm.saveMdblistKey("") }) }
        if (env.access.can("system.manage")) {
            val rm = state.requestManager
            ChoiceRow("Request manager", when { data.requestManagerConfigured == true -> "Connected"; rm?.url != null -> "API key missing"; else -> "Not set" }, { reqmgr = true },
                Modifier.testTag("settings:reqmgr"))
            SettingsNote("Approved requests are sent to a Seerr-compatible server (Overseerr, Jellyseerr or Seerr). StreamHub keeps the approval.", Modifier.padding(start = 10.dp))
            state.requestTest?.let { SettingsNote(it.message, error = !it.ok) }
        }
    }
    when (picking) {
        "proxy_mode" -> PickerDrawer("Stream proxy", PROXY.map { PickOption(it, it) }, setOfNotNull(data?.proxyMode), { vm.patchSetting("proxy_mode", JsonPrimitive(it)) }, { picking = null })
        "epg_refresh_hours" -> PickerDrawer("Guide refresh", EPG.map { PickOption(it, "Every $it h") }, setOfNotNull(data?.epgRefreshHours), { vm.patchSetting("epg_refresh_hours", JsonPrimitive(it)) }, { picking = null })
        "transcode_hw" -> PickerDrawer("Hardware transcoding", HW.map { PickOption(it, it) }, setOfNotNull(data?.transcodeHw), { vm.patchSetting("transcode_hw", JsonPrimitive(it)) }, { picking = null })
    }
    when (key) {
        "tmdb" -> TextEntryDrawer("TMDB API key", "TMDB API key", "", { vm.saveTmdbKey(it); key = null }, { key = null },
            subtitle = if (data?.tmdbApiKeySet == true) "A key is saved. Paste a key to replace it." else "Not set.", placeholder = "Paste a key to replace it", password = true, confirmLabel = "Save key")
        "mdblist" -> TextEntryDrawer("MDBList API key", "MDBList API key", "", { vm.saveMdblistKey(it); key = null }, { key = null },
            subtitle = if (data?.mdblistApiKeySet == true) "A key is saved. Paste a key to replace it." else "Not set.", placeholder = "Paste a key to replace it", password = true, confirmLabel = "Save key")
    }
    if (reqmgr) RequestManagerDrawer(state, vm) { reqmgr = false }
}

/** Where approved requests go: URL and write-only API key, Save, Test connection and Remove, as RequestManagerSettings. */
@Composable
private fun RequestManagerDrawer(state: SettingsState, vm: SettingsViewModel, onClose: () -> Unit) {
    val stored = state.requestManager
    var url by remember { mutableStateOf<String?>(null) }
    var apiKey by remember { mutableStateOf("") }
    val shownUrl = url ?: stored?.url.orEmpty()
    val busy = "reqmgr" in state.busy
    val configured = state.settings?.requestManagerConfigured == true
    SideDrawer("Request manager", onClose, subtitle = "Approved requests are sent to a Seerr-compatible server (Overseerr, Jellyseerr or Seerr).", width = 400.dp, leftCloses = false) { first ->
        TextEntryBody(shownUrl, { url = it }, "Request manager URL", first, placeholder = "http://requests.example.test:5055", keyboardType = KeyboardType.Uri)
        TextEntryBody(apiKey, { apiKey = it }, "Request manager API key", remember { FocusRequester() },
            placeholder = if (stored?.apiKeySet == true) "Saved. Paste a key to replace it" else "API key", password = true)
        state.requestTest?.let { PanelNote(it.message, color = if (it.ok) LocalThemeTokens.current.success else LocalThemeTokens.current.danger) }
        PanelRow(if (busy) "Working…" else "Save", { vm.saveRequestManager(shownUrl.trim(), apiKey.trim()); url = null; apiKey = "" },
            enabled = !busy && shownUrl.isNotBlank() && (url != null || apiKey.isNotBlank()))
        PanelRow("Test connection", vm::testRequestManager, enabled = !busy && configured)
        if (stored?.url != null) PanelRow("Remove request manager", { vm.saveRequestManager(null, null) }, enabled = !busy, danger = true)
        PanelRow("Close", onClose)
    }
}

@Composable
private fun StreamRecoveryBlock(state: SettingsState, vm: SettingsViewModel) {
    var action by remember { mutableStateOf<Boolean?>(null) } // true = stop, false = resume
    val r = state.recovery
    val busy = "recovery" in state.busy
    SettingsLabel("Stream recovery")
    SettingsNote("Stop Streamhub-owned media sessions/connections if playback gets stuck. This interrupts other Streamhub viewers and pauses new playback until an administrator resumes it.")
    SettingsNote("This cannot stop direct streams or sessions in external IPTV apps. One shared connection can serve several viewers.")
    SettingsNote(when {
        state.recoveryError -> "Session status unavailable."
        r != null -> "${r.activeSessions} Streamhub-owned media sessions/connections · ${if (r.paused) "New playback paused" else "New playback allowed"}"
        else -> "Checking sessions…"
    })
    state.recoveryFeedback?.let { SettingsNote(it.message, error = it.error) }
    SettingsButtons {
        ShButton("Refresh status", { vm.refreshRecoveryNow() }, enabled = !busy)
        ShButton("Stop all streams", { vm.refreshRecoveryNow(); action = true }, enabled = !busy, style = ButtonStyle.Danger)
        if (r?.paused == true) ShButton("Resume new playback", { vm.refreshRecoveryNow(); action = false }, enabled = !busy && r.activeSessions == 0)
    }
    action?.let { stop ->
        ConfirmDialog(
            if (stop) "Stop all streams?" else "Resume new playback?",
            if (stop) "This interrupts other Streamhub viewers. New playback will stay paused until an administrator chooses Resume new playback."
            else "Allow viewers to choose Play or Try again. Previously stopped stream URLs remain invalid. Older web players may need to reload first.",
            if (stop) "Confirm stop all streams" else "Confirm resume",
            { vm.recover(stop) { action = null } }, { if (!busy) action = null }, danger = stop, busy = busy,
            extra = "Direct streams and external IPTV apps are not controlled by Streamhub. " + (r?.let { "${it.activeSessions} Streamhub-owned media sessions/connections at the latest check. This count can change before confirmation." }
                ?: "Current session count could not be verified."),
        )
    }
}

// ---- Streaming services -------------------------------------------------------------------------

/** The Sources screen's services, in its order (web-app/src/screens/people … SERVICES). */
val SERVICES = listOf(
    "netflix" to "Netflix", "hulu" to "Hulu", "disney" to "Disney+", "prime" to "Prime Video", "max" to "Max", "appletv" to "Apple TV+",
    "peacock" to "Peacock", "paramount" to "Paramount+", "youtube" to "YouTube", "tubi" to "Tubi", "pluto" to "Pluto TV",
)

/** The hub's own list first, then the others the Sources screen offers, then any already on that neither names. */
fun serviceList(state: SettingsState): List<Pair<String, String>> {
    val on = state.services.orEmpty().filter { it.type == SourceType.STREAMING_SERVICE }
    val hub = state.registry.map { r -> r.key to (r.name.ifBlank { null } ?: SERVICES.firstOrNull { it.first == r.key }?.second ?: r.key) }
    val known = hub + SERVICES.filter { s -> hub.none { it.first == s.first } }
    return known + on.mapNotNull { s -> s.serviceKey?.takeIf { k -> known.none { it.first == k } }?.let { it to s.name } }
}

@Composable
internal fun ServicesPane(state: SettingsState, vm: SettingsViewModel) {
    SettingsGroup("Streaming services", note = "Select the streaming services you subscribe to. Titles they carry are marked “Open in app” in StreamHub and open in that service.") {
        val services = state.services
        when {
            state.servicesError != null && services == null -> { SettingsNote(state.servicesError, error = true); SettingsButtons { ShButton("Retry", { vm.loadServices() }) } }
            services == null -> SettingsNote("Loading…")
            else -> serviceList(state).forEach { (k, name) ->
                val checked = services.any { it.type == SourceType.STREAMING_SERVICE && it.serviceKey == k }
                SettingRow(name, { vm.toggleService(k, name) }, Modifier.testTag("settings:svc:$k"), memoryKey = "svc:$k",
                    checkable = true, checked = checked, enabled = "svc:$k" !in state.busy)
            }
        }
    }
}

package com.streamhub.tv.feature.browse.settings.admin

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.Source
import com.streamhub.tv.core.data.model.SourceType
import com.streamhub.tv.core.ui.components.QrTile
import com.streamhub.tv.feature.browse.PanelNote
import com.streamhub.tv.feature.browse.PanelRow
import com.streamhub.tv.feature.browse.PanelSection
import com.streamhub.tv.feature.browse.settings.ConfirmDialog
import com.streamhub.tv.feature.browse.settings.SettingRow
import com.streamhub.tv.feature.browse.settings.SettingsEnv
import com.streamhub.tv.feature.browse.settings.SettingsGroup
import com.streamhub.tv.feature.browse.settings.SettingsNote
import com.streamhub.tv.feature.browse.settings.SettingsPill
import com.streamhub.tv.feature.browse.settings.SideDrawer
import com.streamhub.tv.feature.browse.settings.TextEntryBody
import com.streamhub.tv.feature.browse.settings.ToggleRow
import kotlinx.serialization.json.JsonPrimitive

/** Which drawer or question of the Sources pane is open. */
sealed interface SourcesDrawer {
    data class Detail(val sourceId: String) : SourcesDrawer
    data class Remove(val source: Source) : SourcesDrawer
    data class Add(val kind: AddKind) : SourcesDrawer
    data object Plex : SourcesDrawer
}

/** Settings → Sources (sources.manage), as the web's Sources screen. */
@Composable
fun SourcesPane(env: SettingsEnv, vm: SourcesViewModel = hiltViewModel()) {
    if (!env.access.can("sources.manage")) {
        SettingsGroup("Sources") { SettingsNote("Managing sources needs the Manage sources permission.") }
        return
    }
    val state by vm.state.collectAsStateWithLifecycle()
    DisposableEffect(vm) { vm.start(); onDispose { vm.stop() } }
    LaunchedEffect(state.notice) { state.notice?.let { env.notify(it.message, it.error); vm.noticeShown() } }
    SourcesContent(state, vm, env)
}

private fun statusText(status: String) = when (status) { "ok" -> "Connected"; "syncing" -> "Syncing"; "unauthenticated" -> "Sign in again"; else -> "Error" }
private val TYPE_NAME = mapOf(SourceType.PLEX to "Plex", SourceType.JELLYFIN to "Jellyfin", SourceType.XTREAM to "Xtream Codes", SourceType.M3U to "M3U playlist", SourceType.STREAMING_SERVICE to "Streaming service")
private fun counts(s: Source) = s.counts.entries.joinToString(", ") { "${it.value} ${it.key}" }
private fun serverUrl(s: Source): String? = (s.configSummary?.get("server_url") as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::redactUrl)

/** The pane without its view model: what screenshots render. [initialDrawer] opens one at once. */
@Composable
fun SourcesContent(state: SourcesState, actions: SourcesActions, env: SettingsEnv, initialDrawer: SourcesDrawer? = null) {
    var drawer by remember { mutableStateOf(initialDrawer) }
    val close: (SourcesDrawer) -> Unit = { d -> if (drawer == d) drawer = null }
    val libs = state.libraries

    when {
        state.error != null && state.sources.isEmpty() -> LoadFailed("Connected", state.error, actions::retry)
        state.loading -> SettingsGroup("Connected") { SettingsNote("Loading…") }
        libs.isEmpty() -> SettingsGroup("Connected") { SettingsNote("No sources connected. Add Plex, Jellyfin, an IPTV provider or a playlist below. StreamHub only plays what you connect.") }
        else -> SettingsGroup("Connected", meta = "${libs.size}") {
            libs.forEach { s ->
                val synced = s.lastSync?.let { "Synced ${ago(it)}" }
                SettingRow(
                    s.name, { drawer = SourcesDrawer.Detail(s.id) },
                    detail = listOfNotNull(if (!s.enabled) "Off" else null, counts(s).takeIf { it.isNotEmpty() }, synced).joinToString(" · ").ifEmpty { TYPE_NAME[s.type] },
                    memoryKey = "src:${s.id}",
                    trailing = { SettingsPill(statusText(s.status), good = s.status == "ok", warn = s.status == "error" || s.status == "unauthenticated") },
                )
            }
        }
    }

    SettingsGroup("Add a source") {
        AddKind.entries.forEach { k ->
            SettingRow(k.label, { actions.openAdd(k) { drawer = if (k == AddKind.Plex) SourcesDrawer.Plex.also { actions.startPlex() } else SourcesDrawer.Add(k) } },
                detail = k.hint, memoryKey = "add:${k.name}")
        }
        // A TV has no files to choose: a playlist file is uploaded from the web app.
        SettingRow("Upload a playlist file", { env.actions.openWeb("/sources") }, detail = "Opens on the web")
    }

    val services = state.services
    SettingsGroup("Streaming services", meta = services.size.takeIf { it > 0 }?.let { "$it on" },
        note = "Turn on the services you subscribe to. Titles you can watch there are labelled “Open in app” and open the service for you.") {
        SERVICES.forEach { svc ->
            ToggleRow(svc.name, services.any { it.serviceKey == svc.key }, { actions.toggleService(svc) }, enabled = !state.busy)
        }
    }

    when (val d = drawer) {
        null -> {}
        is SourcesDrawer.Detail -> state.sources.firstOrNull { it.id == d.sourceId }?.let { s ->
            SourceDrawer(s, state, actions, onRemove = { drawer = SourcesDrawer.Remove(s) }, onDismiss = { close(d) })
        }
        is SourcesDrawer.Remove -> ConfirmDialog(
            "Remove this source?", "${d.source.name} and its synced library will be removed from StreamHub. Your files and accounts are not touched.", "Remove",
            onConfirm = { close(d); actions.remove(d.source) }, onDismiss = { close(d) }, danger = true, cancelLabel = "Keep source",
        )
        is SourcesDrawer.Add -> AddSourceDrawer(d.kind, state.busy, actions, onDismiss = { close(d) })
        SourcesDrawer.Plex -> PlexDrawer(state.plex, onDismiss = { actions.cancelPlex(); close(d) })
    }
    // Plex linked: the drawer has nothing more to show.
    LaunchedEffect(state.plex == null) { if (state.plex == null && drawer == SourcesDrawer.Plex && initialDrawer != SourcesDrawer.Plex) drawer = null }

    if (state.needsDisclaimer) ConfirmDialog(
        "Accept the notice first",
        "Xtream and M3U sources can only be added once the notice about IPTV providers has been accepted. It opens in the web app.",
        "Open on the web", onConfirm = { actions.disclaimerShown(); env.actions.openWeb("/sources") }, onDismiss = actions::disclaimerShown,
    )
}

@Composable
private fun SourceDrawer(s: Source, state: SourcesState, actions: SourcesActions, onRemove: () -> Unit, onDismiss: () -> Unit) {
    SideDrawer(s.name, onDismiss, subtitle = "${TYPE_NAME[s.type]} · ${statusText(s.status)}${if (!s.enabled) " · Off" else ""}") { first ->
        counts(s).takeIf { it.isNotEmpty() }?.let { PanelNote(it) }
        serverUrl(s)?.let { PanelNote(it) }
        PanelNote(s.lastSync?.let { "Last synced ${ago(it)}" } ?: "Not synced yet")
        PanelRow("Sync now", { actions.sync(s) }, Modifier.focusRequester(first))
        val test = state.tests[s.id]
        PanelRow("Test the connection", { actions.test(s) }, detail = if (state.busy) "Testing…" else test?.let { if (it.ok) "Works" else "Failed" }, enabled = !state.busy)
        test?.message?.takeIf { it.isNotBlank() }?.let { if (test.ok) PanelNote(it) else PanelError(it) }
        PanelRow("Use this source", { actions.setEnabled(s, !s.enabled) }, checkable = true, checked = s.enabled, enabled = !state.busy)
        PanelRow("Remove", onRemove, danger = true)
    }
}

/** The fields of each form (Sources.tsx SourceForm), with the web's placeholders. */
@Composable
private fun AddSourceDrawer(kind: AddKind, busy: Boolean, actions: SourcesActions, onDismiss: () -> Unit) {
    val values = remember { mutableStateMapOf("name" to "", "server_url" to "", "username" to "", "password" to "", "output" to "ts", "url" to "", "epg_url" to "", "refresh_hours" to "12") }
    val errors = remember { mutableStateMapOf<String, String>() }
    var formError by remember { mutableStateOf<String?>(null) }
    val fields = remember { HashMap<String, FocusRequester>() }
    fun submit() {
        formError = null
        actions.add(kind, values.toMap(), ok = onDismiss,
            errors = { e -> errors.clear(); errors.putAll(e); e.keys.firstOrNull()?.let { k -> runCatching { fields[k]?.requestFocus() } } },
            fail = { formError = it })
    }
    val title = when (kind) { AddKind.Jellyfin -> "Add Jellyfin"; AddKind.Xtream -> "Add Xtream Codes"; else -> "Add M3U playlist" }
    SideDrawer(title, onDismiss, width = 380.dp, leftCloses = false) { first ->
        @Composable
        fun field(key: String, label: String, placeholder: String = "", password: Boolean = false, keyboard: KeyboardType = KeyboardType.Uri) {
            val r = if (key == "name") first else fields.getOrPut(key) { FocusRequester() }
            if (key == "name") fields["name"] = first
            TextEntryBody(values[key].orEmpty(), { values[key] = it; errors.remove(key) }, label, r, placeholder = placeholder, password = password, keyboardType = keyboard, onDone = ::submit)
            errors[key]?.let { PanelError(it) }
        }
        field("name", "Name", when (kind) { AddKind.Jellyfin -> "Living room Jellyfin"; AddKind.Xtream -> "My IPTV provider"; else -> "My playlist" }, keyboard = KeyboardType.Text)
        if (kind != AddKind.M3u) {
            field("server_url", "Server address", "http://192.168.1.10:8096")
            field("username", "Username", keyboard = KeyboardType.Text)
            field("password", "Password", password = true, keyboard = KeyboardType.Password)
        }
        if (kind == AddKind.Xtream) {
            PanelSection("Stream format")
            PanelRow("MPEG-TS", { values["output"] = "ts" }, checkable = true, checked = values["output"] == "ts")
            PanelRow("HLS (m3u8)", { values["output"] = "m3u8" }, checkable = true, checked = values["output"] == "m3u8")
        }
        if (kind == AddKind.M3u) {
            field("url", "Playlist address", "https://example.com/playlist.m3u")
            PanelNote("A playlist file is uploaded from the web app: Upload a playlist file.")
            field("epg_url", "Guide (XMLTV) address, optional")
            field("refresh_hours", "Refresh every (hours, 0 = never)", keyboard = KeyboardType.Number)
        }
        formError?.let { PanelError(it) }
        PanelRow(if (busy) "Adding…" else "Add source", ::submit, enabled = !busy)
        PanelRow("Cancel", onDismiss)
    }
}

/** Linking Plex: the code to type at plex.tv/link, and a QR code that opens it, while the hub is asked every two seconds. */
@Composable
private fun PlexDrawer(plex: PlexLinking?, onDismiss: () -> Unit) {
    SideDrawer("Link Plex", onDismiss, width = 380.dp) { first ->
        when {
            plex?.error != null -> PanelError(plex.error)
            plex?.code == null -> PanelNote("Requesting a code…")
            else -> {
                PanelNote("Go to plex.tv/link (or scan the QR code to open it) and enter this code.")
                PanelSection("Your code")
                Text(plex.code, color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold, letterSpacing = 6.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp))
                plex.linkUrl?.let { Box(Modifier.fillMaxWidth().padding(vertical = 6.dp), contentAlignment = Alignment.Center) { QrTile(it, size = 156.dp) } }
                PanelNote("Waiting for you to approve it in Plex…")
            }
        }
        PanelRow("Cancel", onDismiss, Modifier.focusRequester(first))
    }
}

package com.streamhub.tv.feature.browse.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.MediaAnalysisKind
import com.streamhub.tv.core.data.model.MediaAnalysisStatus
import com.streamhub.tv.core.ui.components.ShButton
import com.streamhub.tv.core.ui.theme.LocalThemeTokens
import com.streamhub.tv.core.ui.theme.glass
import java.time.Instant
import kotlin.math.roundToInt

// ---- Parental -----------------------------------------------------------------------------------

const val GROUP_PAGE = 40
val MOVIE_CODES = listOf("G", "PG", "PG-13", "R", "NC-17")
val TV_CODES = listOf("TV-Y", "TV-Y7", "TV-G", "TV-PG", "TV-14", "TV-MA")

@Composable
internal fun ParentalPane(state: SettingsState, vm: SettingsViewModel, env: SettingsEnv) {
    val me = state.profile ?: return
    val config = state.config
    SettingsGroup("Content controls") {
        when {
            config == null -> SettingsNote("Checking content-control availability…")
            !config.contentPolicyEnabled -> {
                SettingsNote("Server-enforced content controls are not enabled. Profile labels and hidden groups are display preferences, not access restrictions.")
                SettingsLabel("Kids profile label")
                SettingsNote("This label alone does not block content. Server-enforced restrictions, when enabled, are managed separately by the owner.")
                ToggleRow(if (me.kids) "Kids label on" else "Kids label off", me.kids, vm::setKids, Modifier.testTag("settings:kids"), enabled = "kids" !in state.busy)
            }
            !env.access.can("users.manage") || me.contentRestricted -> SettingsNote("Content restrictions are managed by the owner. They cannot be changed in this profile’s preferences.")
            !config.ownerPinConfigured -> SettingsNote("Owner PIN setup is required before restricted profiles can be enabled. Open Settings → Profile → Owner PIN setup or recovery and request local VM approval.")
            else -> PolicyBlock(state, vm, env)
        }
    }
    GroupsGroup(state, vm)
}

/** Profile content restrictions: read here; saving needs the owner PIN, which the full Settings asks for. */
@Composable
private fun PolicyBlock(state: SettingsState, vm: SettingsViewModel, env: SettingsEnv) {
    SettingsLabel("Profile content restrictions")
    SettingsNote("Choose the profile to manage. Only explicitly allowed US movie and TV ratings are permitted when restrictions are on. Unknown or unrated content is blocked.")
    val profiles = state.profiles
    if (profiles == null) { SettingsNote("Loading…"); return }
    profiles.forEach { p ->
        SettingRow(p.name, { vm.choosePolicyProfile(p.id) }, memoryKey = "policy:${p.id}", checkable = true, checked = state.policyTarget == p.id)
    }
    val target = profiles.firstOrNull { it.id == state.policyTarget } ?: return
    if (target.isAdmin) SettingsNote("An owner's own profile cannot be restricted: the server refuses it. Use a separate profile for restrictions.")
    val policy = state.policy
    when {
        state.policyError != null -> SettingsNote(state.policyError, error = true)
        policy == null -> SettingsNote("Loading this profile’s policy…")
        else -> {
            SettingsLabel("Restrictions for ${target.name}")
            SettingsNote(if (policy.restricted) "Restrictions on" else "Restrictions off")
            if (policy.restricted) {
                SettingsNote("Movie ratings allowed: " + MOVIE_CODES.filter { it in policy.allowedMovieCodes }.ifEmpty { listOf("none") }.joinToString(", "))
                SettingsNote("TV ratings allowed: " + TV_CODES.filter { it in policy.allowedTvCodes }.ifEmpty { listOf("none") }.joinToString(", "))
                SettingsNote("Unrated and unknown content is blocked for restricted profiles.")
            }
            SettingsNote("Saving content restrictions requires the owner PIN, entered in the full Settings on this TV. Saving invalidates this profile’s existing sessions.")
            SettingsButtons { ShButton("Edit restrictions for ${target.name}", { env.actions.openWeb("/settings?tab=parental") }, enabled = policy.featureEnabled) }
        }
    }
}

/** Hide channel groups: a display preference for every profile, searched and paged in forties as on the web. */
@Composable
private fun GroupsGroup(state: SettingsState, vm: SettingsViewModel) {
    var search by rememberSaveable { mutableStateOf("") }
    var page by rememberSaveable { mutableStateOf(0) }
    var typing by remember { mutableStateOf(false) }
    val groups = state.groups
    val matching = groups.orEmpty().filter { it.path.ifBlank { it.name }.lowercase().contains(search.trim().lowercase()) }
    val hiddenParents = groups.orEmpty().filter { it.parent == null && it.hidden }.map { "${it.sourceId}|${it.name}" }.toSet()
    val pages = maxOf(1, (matching.size + GROUP_PAGE - 1) / GROUP_PAGE)
    val at = page.coerceIn(0, pages - 1)
    SettingsGroup("Hide channel groups", note = "This display preference applies to all profiles. It does not block playback or restrict access to a group.") {
        ChoiceRow("Search channel groups", search.ifBlank { "All groups" }, { typing = true }, Modifier.testTag("settings:group-search"))
        when {
            state.groupsError != null && groups == null -> { SettingsNote(state.groupsError, error = true); SettingsButtons { ShButton("Retry", { vm.loadGroups() }) } }
            groups == null -> SettingsNote("Loading…")
            matching.isEmpty() -> SettingsNote("No matching channel groups.")
            else -> matching.drop(at * GROUP_PAGE).take(GROUP_PAGE).forEach { g ->
                val path = g.path.ifBlank { g.name }
                if (g.parent != null && "${g.sourceId}|${g.parent}" in hiddenParents) {
                    SettingRow("Hidden with ${g.parent} · ${g.name}", {}, enabled = false, memoryKey = "group:${g.id}")
                } else {
                    SettingRow(path, { vm.hideGroup(g, !g.hidden) }, memoryKey = "group:${g.id}", detail = if (g.hidden) "Hidden" else "Shown", checkable = true, checked = g.hidden)
                }
            }
        }
        SettingsButtons {
            ShButton("Previous", { page = at - 1 }, enabled = at > 0)
            Text("Page ${at + 1} of $pages", color = glass.muted, fontSize = 14.sp, modifier = Modifier.padding(top = 10.dp))
            ShButton("Next", { page = at + 1 }, enabled = (at + 1) * GROUP_PAGE < matching.size)
        }
    }
    if (typing) TextEntryDrawer("Search channel groups", "Search channel groups", search, { search = it; page = 0; typing = false }, { typing = false },
        placeholder = "Search channel groups", confirmLabel = "Search", allowEmpty = true)
}

// ---- Previews & intros --------------------------------------------------------------------------

private val KIND_NAME = mapOf("previews" to "Scrub previews", "intro" to "Intro & credits")

/** 1.2 GB, 640 MB: one decimal below ten, none above (the web's formatBytes). */
fun formatBytes(n: Long): String {
    val units = listOf("bytes", "KB", "MB", "GB", "TB")
    var i = 0
    var v = n.toDouble()
    while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
    if (i == 0) return "$n bytes"
    val shown = if (v < 10) ((v * 10).roundToInt() / 10.0).let { if (it % 1.0 == 0.0) it.toInt().toString() else it.toString() } else v.roundToInt().toString()
    return "$shown ${units[i]}"
}

private fun shortAgo(iso: String?, now: Long = System.currentTimeMillis()): String? {
    val t = iso?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: return null
    val s = maxOf(0L, (now - t) / 1000)
    return when { s < 60 -> "just now"; s < 3600 -> "${(s / 60.0).roundToInt()} min ago"; s < 86_400 -> "${(s / 3600.0).roundToInt()} h ago"; else -> "${(s / 86_400.0).roundToInt()} d ago" }
}

/** "120 done · 4 queued · 0 failed", the share done, as the web's KindProgress counts them. */
fun kindProgress(k: MediaAnalysisKind): Pair<Float, String> {
    fun n(key: String) = k.states[key] ?: 0
    val done = n("done"); val queued = n("queued") + n("running"); val failed = n("failed")
    val waiting = n("fingerprinted"); val skipped = n("skipped")
    val total = done + queued + failed + waiting
    val parts = mutableListOf("%,d done".format(done), "%,d queued".format(queued))
    if (waiting > 0) parts += "%,d waiting for the rest of their season".format(waiting)
    parts += "%,d failed".format(failed)
    if (skipped > 0) parts += "%,d not needed".format(skipped)
    return (if (total > 0) done.toFloat() / total else 0f) to parts.joinToString(" · ")
}

@Composable
internal fun AnalysisPane(state: SettingsState, vm: SettingsViewModel) {
    val m = state.media
    fun on(field: String, kind: MediaAnalysisKind?) = when (field) { "scrub_previews" -> state.settings?.scrubPreviews; else -> state.settings?.introDetection } ?: kind?.enabled ?: true
    val saving = "analysis" in state.busy
    SettingsGroup("Background work", note = "The server prepares these quietly, one title at a time, at the lowest priority, for titles your sources don't already cover.") {
        val p = on("scrub_previews", m?.previews)
        ToggleRow("Scrub previews", p, { vm.setAnalysis("scrub_previews", it) }, Modifier.testTag("settings:ma-previews"), enabled = !saving,
            hint = "Small pictures above the progress bar while you skip through a film or episode.")
        val i = on("intro_detection", m?.intro)
        ToggleRow("Skip intro & credits detection", i, { vm.setAnalysis("intro_detection", it) }, Modifier.testTag("settings:ma-intro"), enabled = !saving,
            hint = "Listens for the theme tune each episode of a season shares, so you get Skip intro and Skip credits buttons.")
    }
    SettingsGroup("Status") {
        when {
            m != null -> StatusBlock(m)
            state.mediaError -> { SettingsNote("Couldn't get the status from the server just now."); SettingsButtons { ShButton("Try again", { vm.retryMedia() }) } }
            else -> SettingsNote("Loading status…")
        }
    }
}

@Composable
private fun StatusBlock(s: MediaAnalysisStatus) {
    var open by remember { mutableStateOf(false) }
    val g = glass
    if (!s.available) SettingsNote("The server can't open your files itself (or ffmpeg isn't installed), so nothing new is being prepared.", error = true)
    listOf("previews" to s.previews, "intro" to s.intro).forEach { (kind, k) ->
        val (share, counts) = kindProgress(k)
        val total = k.states.filterKeys { it != "skipped" }.values.sum()
        Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(KIND_NAME[kind]!!, color = g.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                Text(if (!k.enabled) "Off" else if (total > 0) "${(share * 100).roundToInt()}%" else "Nothing to do yet", color = g.dim, fontSize = 14.sp)
            }
            SettingsBar(share, off = !k.enabled)
            Text(counts, color = g.muted, fontSize = 13.sp)
        }
    }
    val running = s.running
    Fact("Now", running?.let { r -> (if (r.kind == "previews") "Making scrub previews for " else "Listening for the intro in ") + r.title + (shortAgo(r.startedAt)?.let { " · started $it" } ?: "") } ?: "Nothing running right now")
    Fact("Matching", if (s.fingerprint == "chromaprint") "Chromaprint, the precise audio matcher" else "ffmpeg's built-in audio matcher (Chromaprint isn't installed; a little less precise)")
    Fact("Preview storage", "${formatBytes(s.cacheBytes)} of ${formatBytes(s.cacheMaxBytes)}")
    SettingsBar(if (s.cacheMaxBytes > 0) minOf(1f, s.cacheBytes.toFloat() / s.cacheMaxBytes) else 0f, Modifier.padding(horizontal = 8.dp))
    if (s.recentFailures.isNotEmpty()) {
        SettingRow("Recent problems", { open = !open }, Modifier.padding(top = 6.dp), detail = "${s.recentFailures.size}", memoryKey = "ma:failures")
        if (open) s.recentFailures.forEach { f ->
            val name = f.title?.ifBlank { null } ?: KIND_NAME[f.kind] ?: f.kind
            SettingsNote("$name — " + listOfNotNull(if (f.title.isNullOrBlank()) null else KIND_NAME[f.kind] ?: f.kind, f.error?.ifBlank { null } ?: "Gave up after three tries", shortAgo(f.at)).joinToString(" · "))
        }
    }
}

@Composable
private fun Fact(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
        Text(label, color = glass.dim, fontSize = 14.sp, modifier = Modifier.width(140.dp))
        Text(value, color = glass.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
    }
}

// ---- About --------------------------------------------------------------------------------------

@Composable
internal fun AboutPane(state: SettingsState) {
    val me = state.profile
    SettingsGroup("StreamHub", meta = "1.0.0") { SettingsNote("A self-hosted hub for your own media and IPTV sources.") }
    SettingsGroup("Data sources") {
        Attribution("TMDB", "This product uses the TMDB API but is not endorsed or certified by TMDB.")
        Attribution("JustWatch", "Availability data by JustWatch.")
        Attribution("MDBList", "Ratings data by MDBList. Scores belong to Rotten Tomatoes, IMDb and Metacritic.")
    }
    val d = state.disclaimer
    SettingsGroup("Legal notice", meta = d?.let { "Version ${it.version}" }) {
        if (d == null) SettingsNote("Loading…")
        else {
            d.text.split(Regex("\n{2,}")).forEach { SettingsNote(it.replace("**", ""), maxLines = 40) }
            SettingsNote("Version ${d.version}. " + if (me?.disclaimerAcceptedVersion != null) "Accepted by ${me.name}." else "Not yet accepted on this profile.")
        }
    }
}

@Composable
private fun Attribution(name: String, text: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, color = glass.text, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(110.dp))
        Text(text, color = glass.muted, fontSize = 14.sp, lineHeight = 20.sp, modifier = Modifier.weight(1f))
    }
}

// ---- Controls and shortcuts ---------------------------------------------------------------------

private val KEYBOARD_HELP = listOf(
    "Browsing" to listOf("Tab, Shift Tab" to "Next or previous control", "/" to "Type a search", "Hold Enter" to "More actions for a poster or a channel", "Esc" to "Close a menu or go back"),
    "Playback" to listOf(
        "Space, K" to "Play or pause", "← →" to "Back or forward 10 seconds. Hold to move faster.", "J, L, PgDn, PgUp" to "Back or forward 10 seconds",
        "Shift PgDn, Shift PgUp" to "Back or forward 30 seconds", "Shift ←, Shift →" to "Back or forward 1 minute", "0 … 9" to "Jump to 0% … 90% of the title",
        "Home, End" to "Jump to the start or near the end", "Enter" to "Go to the chosen position now", "<, >" to "Slower or faster",
        "↑ ↓, PgUp, PgDn" to "Next or previous channel · Live TV", "0 … 9" to "Go to a channel number · Live TV", "Enter" to "Channel list · Live TV",
    ),
    "Sound and picture" to listOf(
        "↑ ↓" to "Volume up or down", "M" to "Mute", "C" to "Subtitles on or off", "A" to "Audio tracks",
        "S, O" to "Settings: speed, quality, aspect, sleep timer", "F" to "Full screen", "P" to "Picture in picture",
    ),
    "More" to listOf("I" to "Stream information", "?" to "This list", "Esc" to "Cancel a seek, close what is open, hide the controls, then leave"),
)

private val REMOTE_HELP = listOf(
    "Arrows move between controls. Press OK to select.",
    "Hold OK on a poster or a channel for more: My List, thumbs up or down.",
    "In a movie or episode, select the timeline and use Left or Right to seek.",
    "Select Search to speak. Select it again to type. If voice is unavailable, the keyboard opens immediately.",
    "Back closes the open menu or returns to the previous screen.",
)

private val TOUCH_HELP = listOf(
    "Press and hold a poster or a channel for more: My List, thumbs up or down.",
    "Tap the picture to show or hide playback controls.",
    "On seekable video, double-tap the left half to go back 10 seconds or the right half to go forward 10 seconds.",
    "Use the player's Back control to return to browsing.",
)

/** Controls and shortcuts, as the web's ShortcutHelp in the TV shell: Remote first, then Keyboard and Touch. */
@Composable
internal fun ControlsPane() {
    var mode by rememberSaveable { mutableStateOf("Remote") }
    SettingsGroup("Input method") {
        listOf("Remote", "Keyboard", "Touch").forEach { m ->
            SettingRow(m, { mode = m }, Modifier.testTag("settings:keys:$m"), checkable = true, checked = mode == m, memoryKey = "keys:$m")
        }
    }
    when (mode) {
        "Remote" -> SettingsGroup("Remote") { REMOTE_HELP.forEach { SettingsNote(it) } }
        "Touch" -> SettingsGroup("Touch") { TOUCH_HELP.forEach { SettingsNote(it) } }
        else -> KEYBOARD_HELP.forEach { (title, lines) ->
            SettingsGroup(title) {
                lines.forEach { (keys, does) ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 3.dp)) {
                        Text(keys, color = LocalThemeTokens.current.accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.width(190.dp))
                        Text(does, color = glass.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

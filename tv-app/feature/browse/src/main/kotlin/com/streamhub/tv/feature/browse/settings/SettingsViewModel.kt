package com.streamhub.tv.feature.browse.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.model.AuthConfig
import com.streamhub.tv.core.data.model.AuthSession
import com.streamhub.tv.core.data.model.ChannelGroup
import com.streamhub.tv.core.data.model.ContentPolicy
import com.streamhub.tv.core.data.model.Disclaimer
import com.streamhub.tv.core.data.model.LanguageCount
import com.streamhub.tv.core.data.model.MeAccount
import com.streamhub.tv.core.data.model.MediaAnalysisStatus
import com.streamhub.tv.core.data.model.PlaybackRecoveryStatus
import com.streamhub.tv.core.data.model.Profile
import com.streamhub.tv.core.data.model.RequestManagerInfo
import com.streamhub.tv.core.data.model.RequestManagerTest
import com.streamhub.tv.core.data.model.ServerSettings
import com.streamhub.tv.core.data.model.ServiceRegistryEntry
import com.streamhub.tv.core.data.model.Source
import com.streamhub.tv.core.data.model.SourceType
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import javax.inject.Inject

/** A short notice for the foot of the screen (the web app's toast). */
data class SettingsNotice(val message: String, val error: Boolean = false, val seq: Long = 0)

/** A row of Home as the profile's Home rows list shows it. */
data class HomeRowName(val id: String, val title: String)

/** Everything the Settings sections show. Each part is read when its section first opens. */
data class SettingsState(
    val profile: Profile? = null,
    /** False on a server without users (GET /auth/me answers 404): no Devices, no Users. */
    val hasUsers: Boolean = true,
    val config: AuthConfig? = null,
    val account: MeAccount? = null,
    val prefs: JsonObject? = null,
    val prefsError: String? = null,
    val sessions: List<AuthSession>? = null,
    val sessionsError: String? = null,
    val settings: ServerSettings? = null,
    val settingsError: String? = null,
    val languages: List<LanguageCount>? = null,
    val languagesError: String? = null,
    val homeRows: List<HomeRowName>? = null,
    val shelves: Map<String, List<String>> = emptyMap(),
    /** The shelf list as just saved, shown until the server's own copy has been read again. */
    val shelvesSaved: List<String>? = null,
    val groups: List<ChannelGroup>? = null,
    val groupsError: String? = null,
    val requestManager: RequestManagerInfo? = null,
    val requestTest: RequestManagerTest? = null,
    val media: MediaAnalysisStatus? = null,
    val mediaError: Boolean = false,
    val recovery: PlaybackRecoveryStatus? = null,
    val recoveryError: Boolean = false,
    val recoveryFeedback: SettingsNotice? = null,
    val services: List<Source>? = null,
    val registry: List<ServiceRegistryEntry> = emptyList(),
    val servicesError: String? = null,
    val disclaimer: Disclaimer? = null,
    val profiles: List<Profile>? = null,
    val policyTarget: String? = null,
    val policy: ContentPolicy? = null,
    val policyError: String? = null,
    /** What is being saved right now, by a key of the caller's ("name", "theme", "pref:autoplay_next"). */
    val busy: Set<String> = emptySet(),
    val nameError: String? = null,
    val notice: SettingsNotice? = null,
    /** Bumped after every change to the profile made here: the hidden web app reads it again. */
    val profileVersion: Int = 0,
)

/** How a change of a sign-in secret ended, for the dialogs that asked for it. */
sealed interface SecretResult {
    data object Saved : SecretResult
    /** The hub wants the current secret first (403 `current_pin_required`). */
    data object CurrentRequired : SecretResult
    data class Refused(val message: String, val lockedSeconds: Int = 0) : SecretResult
}

// ---- Profile preferences, read as the web app reads them ----------------------------------------

const val PREF_AUTOPLAY = "autoplay_next"
const val PREF_BACK_MINIMISES = "back_minimises"
const val PREF_IDLE = "idleSignOutMinutes.v1"
const val PREF_READING = "readingSize.v1"
const val PREF_POSTER = "posterSize.v1"
const val PREF_CAPTIONS = "captions.v1"
const val PREF_HOME_ROWS = "homeRows.v1"

val READING_SIZES = listOf("standard", "large", "largest")
val ART_SIZES = listOf("small", "standard", "large")
val CAPTION_COLORS = listOf("white", "yellow")
val CAPTION_BACKGROUNDS = listOf("solid", "dim", "clear")
val IDLE_PRESETS = listOf(0, 5, 15, 30, 60)

data class Captions(val size: String = "standard", val color: String = "white", val background: String = "dim")
data class HomeRowPrefs(val order: List<String> = emptyList(), val hidden: List<String> = emptyList())

private fun JsonObject?.bool(key: String): Boolean? = (this?.get(key) as? JsonPrimitive)?.booleanOrNull
private fun JsonObject?.str(key: String): String? = (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

/** `autoplay_next`: anything but an explicit false is on. */
fun autoplayOf(prefs: JsonObject?): Boolean = prefs.bool(PREF_AUTOPLAY) != false
/** `back_minimises`: only an explicit true is on. */
fun backMinimisesOf(prefs: JsonObject?): Boolean = prefs.bool(PREF_BACK_MINIMISES) == true
fun idleOf(prefs: JsonObject?): Int = (prefs?.get(PREF_IDLE) as? JsonPrimitive)?.intOrNull?.takeIf { it in 0..1440 } ?: 0
fun readingOf(prefs: JsonObject?): String = prefs.str(PREF_READING)?.takeIf { it in READING_SIZES } ?: "standard"
fun posterOf(prefs: JsonObject?): String = prefs.str(PREF_POSTER)?.takeIf { it in ART_SIZES } ?: "standard"
fun captionsOf(prefs: JsonObject?): Captions {
    val raw = prefs?.get(PREF_CAPTIONS) as? JsonObject ?: return Captions()
    val size = raw.str("size")?.takeIf { it in ART_SIZES }
    val color = raw.str("color")?.takeIf { it in CAPTION_COLORS }
    val background = raw.str("background")?.takeIf { it in CAPTION_BACKGROUNDS }
    return if (size != null && color != null && background != null) Captions(size, color, background) else Captions()
}
fun homeRowPrefsOf(prefs: JsonObject?): HomeRowPrefs {
    val raw = prefs?.get(PREF_HOME_ROWS) as? JsonObject ?: return HomeRowPrefs()
    fun list(k: String): List<String>? {
        val items = (raw[k] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: return null
        return if (items.any { it == null }) null else items.filterNotNull()
    }
    val order = list("order") ?: return HomeRowPrefs()
    val hidden = list("hidden") ?: return HomeRowPrefs()
    return HomeRowPrefs(order, hidden)
}
fun Captions.json(): JsonObject = buildJsonObject { put("size", size); put("color", color); put("background", background) }
fun HomeRowPrefs.json(): JsonObject = JsonObject(mapOf("order" to JsonArray(order.map(::JsonPrimitive)), "hidden" to JsonArray(hidden.map(::JsonPrimitive))))

/** Home's rows in the profile's order (rows it does not name keep the server's order, after those it does). */
fun orderedRows(rows: List<HomeRowName>, prefs: HomeRowPrefs): List<HomeRowName> {
    fun pos(id: String) = prefs.order.indexOf(id).let { if (it < 0) 1000 else it }
    return rows.sortedBy { pos(it.id) }
}

/** The order after moving [id] by [d] places, written out in full as the web app writes it. */
fun movedRows(rows: List<HomeRowName>, prefs: HomeRowPrefs, id: String, d: Int): HomeRowPrefs? {
    val ids = orderedRows(rows, prefs).map { it.id }.toMutableList()
    val i = ids.indexOf(id); val j = i + d
    if (i < 0 || j < 0 || j >= ids.size) return null
    ids[i] = ids[j].also { ids[j] = ids[i] }
    return prefs.copy(order = ids)
}

/** A name as the hub stores it: trimmed, inner runs of spaces made one. */
fun cleanName(raw: String) = raw.trim().replace(Regex("\\s+"), " ")
const val NAME_MAX = 40
fun nameProblem(raw: String): String? = when {
    cleanName(raw).isEmpty() -> "Enter a name."
    cleanName(raw).length > NAME_MAX -> "A name can be at most $NAME_MAX characters."
    else -> null
}

/** The server keeps at most this many Home shelves and shows the first twelve. */
const val SHELVES_MAX = 24
const val SHELVES_SHOWN = 12

private fun messageOf(e: Throwable, fallback: String = "Could not save."): String =
    (e as? ApiException)?.message?.takeIf { it.isNotBlank() } ?: e.message?.takeIf { it.isNotBlank() && e !is UnsupportedOperationException } ?: fallback

@HiltViewModel
class SettingsViewModel @Inject constructor(private val source: AccountSource) : ViewModel() {
    private val _state = MutableStateFlow(SettingsState())
    val state: StateFlow<SettingsState> = _state.asStateFlow()
    private var poll: Job? = null
    private var noticeSeq = 0L
    private val prefWrites = Mutex()
    private val shelfWrites = Mutex()
    private var shelfWaiting = 0

    private fun notify(message: String, error: Boolean = false) = _state.update { it.copy(notice = SettingsNotice(message, error, ++noticeSeq)) }
    fun noticeShown() = _state.update { it.copy(notice = null) }
    private fun busy(key: String, on: Boolean) = _state.update { it.copy(busy = if (on) it.busy + key else it.busy - key) }

    /** Who is signed in, what the server offers and the profile's preferences: read once per opening. */
    fun start() {
        viewModelScope.launch {
            val profile = source.currentProfile()
            _state.update { it.copy(profile = profile) }
            launch { runCatching { source.authConfig() }.onSuccess { c -> _state.update { it.copy(config = c) } } }
            launch {
                try { val a = source.meAccount(); _state.update { it.copy(account = a) } }
                catch (e: CancellationException) { throw e }
                catch (e: ApiException) { if (e.status == 404) _state.update { it.copy(hasUsers = false) } }
                catch (_: Exception) { }
            }
            launch { loadPrefs() }
            // The profile as the server has it now: a rename made on another device shows here.
            launch {
                runCatching { source.profiles() }.getOrNull()?.firstOrNull { it.id == profile?.id }?.let { fresh ->
                    if (fresh != _state.value.profile) { _state.update { it.copy(profile = fresh) }; source.saveProfile(fresh) }
                }
            }
        }
    }

    /** A section came into view: what it shows is read (again), and only its own polling runs. */
    fun opened(section: SettingsSection) {
        poll?.cancel(); poll = null
        when (section) {
            SettingsSection.Devices -> { loadSessions(); loadSettings() }
            SettingsSection.Languages -> loadLanguages()
            SettingsSection.Rows -> { loadHomeRows(); loadSettings(); loadShelves() }
            SettingsSection.Playback -> {
                loadSettings(); loadRequestManager()
                poll = viewModelScope.launch { while (isActive) { refreshRecovery(); delay(RECOVERY_POLL_MS) } }
            }
            SettingsSection.Services -> loadServices()
            SettingsSection.Parental -> { loadGroups(); loadProfiles() }
            SettingsSection.Analysis -> {
                loadSettings()
                poll = viewModelScope.launch { while (isActive) { refreshMedia(); delay(MEDIA_POLL_MS) } }
            }
            SettingsSection.About -> loadDisclaimer()
            SettingsSection.Profile -> refreshAccount()
            else -> Unit
        }
    }

    private fun refreshAccount() = viewModelScope.launch {
        runCatching { source.meAccount() }.onSuccess { a -> _state.update { it.copy(account = a) } }
    }

    // ---- Preferences ---------------------------------------------------------------------------

    fun loadPrefs() = viewModelScope.launch {
        val id = _state.value.profile?.id ?: source.currentProfile()?.id ?: return@launch
        try { val p = source.prefs(id); _state.update { it.copy(prefs = p, prefsError = null) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { _state.update { it.copy(prefsError = "Saved preferences could not be loaded.") } }
    }

    /**
     * Saves one namespace of the profile's preferences. Shown at once; writes go one after another
     * in the order they were made, and a failure puts the saved value back and says so.
     */
    fun savePref(namespace: String, value: JsonElement) {
        val s = _state.value
        val id = s.profile?.id ?: return
        val before = s.prefs ?: return
        _state.update { it.copy(prefs = JsonObject(before + (namespace to value))) }
        viewModelScope.launch {
            prefWrites.withLock {
                busy("pref:$namespace", true)
                try {
                    val doc = source.patchPref(id, namespace, value)
                    if (_state.value.profile?.id == id) _state.update { it.copy(prefs = doc) }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    _state.update { cur -> cur.copy(prefs = cur.prefs?.let { p -> before[namespace]?.let { JsonObject(p + (namespace to it)) } ?: JsonObject(p - namespace) }) }
                    notify("This preference could not be saved. Try again.", error = true)
                } finally { busy("pref:$namespace", false) }
            }
        }
    }

    fun setAutoplay(on: Boolean) = savePref(PREF_AUTOPLAY, JsonPrimitive(on))
    fun setBackMinimises(on: Boolean) = savePref(PREF_BACK_MINIMISES, JsonPrimitive(on))
    fun setIdle(minutes: Int) { if (minutes in 0..1440) savePref(PREF_IDLE, JsonPrimitive(minutes)) }
    fun setReading(size: String) = savePref(PREF_READING, JsonPrimitive(size))
    fun setPoster(size: String) = savePref(PREF_POSTER, JsonPrimitive(size))
    fun setCaptions(c: Captions) = savePref(PREF_CAPTIONS, c.json())
    fun setHomeRows(p: HomeRowPrefs) = savePref(PREF_HOME_ROWS, p.json())

    // ---- The profile ---------------------------------------------------------------------------

    /** PATCH /profiles/{id} with only [patch]; the TV's copy follows [local], and [said] is the notice. */
    private fun patchProfile(key: String, patch: JsonObject, local: (Profile) -> Profile, said: String?, onFail: ((Throwable) -> Unit)? = null) {
        val p = _state.value.profile ?: return
        if (key in _state.value.busy) return
        busy(key, true)
        viewModelScope.launch {
            try {
                source.patchProfile(p.id, patch)
                val next = local(_state.value.profile ?: p)
                source.saveProfile(next)
                _state.update { it.copy(profile = next, profileVersion = it.profileVersion + 1) }
                said?.let { notify(it) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { onFail?.invoke(e) ?: notify(messageOf(e), error = true) }
            finally { busy(key, false) }
        }
    }

    fun rename(raw: String) {
        nameProblem(raw)?.let { p -> _state.update { it.copy(nameError = p) }; return }
        val name = cleanName(raw)
        if (name == _state.value.profile?.name) return
        _state.update { it.copy(nameError = null) }
        patchProfile("name", buildJsonObject { put("name", name) }, { it.copy(name = name) }, "You're now $name.") { e ->
            _state.update { it.copy(nameError = messageOf(e)) }
        }
    }
    fun clearNameError() = _state.update { it.copy(nameError = null) }

    fun chooseTheme(id: String, name: String) {
        viewModelScope.launch { runCatching { source.applyTheme(id) } }
        patchProfile("theme", buildJsonObject { put("theme_id", id) }, { it.copy(themeId = id) }, "Theme: $name")
    }

    /** "All languages" ([code] null) or one language on or off, as the web's chips. */
    fun toggleLanguage(code: String?) {
        val p = _state.value.profile ?: return
        val next = when {
            code == null -> emptyList()
            code in p.languages -> p.languages - code
            else -> p.languages + code
        }
        patchProfile("languages", JsonObject(mapOf("languages" to JsonArray(next.map(::JsonPrimitive)))), { it.copy(languages = next) }, null)
    }

    fun setKids(on: Boolean) = patchProfile("kids", buildJsonObject { put("kids", on) }, { it.copy(kids = on) }, if (on) "Kids label on." else "Kids label off.")

    /**
     * Sets, changes or (with [pin] null) removes how this profile signs in on shared devices. The
     * TV's copy of the profile then says the new way at once, as the hub now does.
     */
    suspend fun saveSecret(pin: String?, kind: String?, current: String? = null): SecretResult {
        val p = _state.value.profile ?: return SecretResult.Refused("Not signed in.")
        return try {
            source.setProfilePin(p.id, pin, kind, current)
            val next = p.copy(hasPin = pin != null, pinKind = if (pin != null) kind ?: "pin" else null, pinArrows = if (pin != null && kind == "arrows") pin.length else null)
            source.saveProfile(next)
            _state.update { it.copy(profile = next, profileVersion = it.profileVersion + 1) }
            runCatching { source.refreshAccess() }
            SecretResult.Saved
        } catch (e: CancellationException) { throw e }
        catch (e: ApiException) {
            when {
                e.error?.code == "current_pin_required" -> SecretResult.CurrentRequired
                e.status == 429 -> SecretResult.Refused("Too many attempts. Try again later.", (e.retryAfterSeconds ?: 60).coerceIn(1, 3600))
                e.error?.code == "pin_invalid" -> SecretResult.Refused("That is not the current ${secretNoun(p.pinKind, p.hasPin, p.pinArrows)}.")
                else -> SecretResult.Refused(messageOf(e))
            }
        } catch (e: Exception) { SecretResult.Refused(messageOf(e)) }
    }

    /** Sets a first password (with a username) or changes it. Null when it was saved, else why not. */
    suspend fun savePassword(newPassword: String, current: String?, username: String?): String? = try {
        source.setPassword(newPassword, current, username)
        refreshAccount()
        null
    } catch (e: CancellationException) { throw e } catch (e: Exception) { messageOf(e, "The password could not be saved.") }

    fun unlink(method: String) {
        busy("unlink", true)
        viewModelScope.launch {
            try { source.unlinkMethod(method); notify("${METHOD_NAME[method] ?: method} sign-in removed."); refreshAccount() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { notify(messageOf(e, "That could not be removed."), error = true) }
            finally { busy("unlink", false) }
        }
    }

    // ---- Devices -------------------------------------------------------------------------------

    fun loadSessions() = viewModelScope.launch {
        try { val list = source.sessions(); _state.update { it.copy(sessions = list, sessionsError = null) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { _state.update { it.copy(sessionsError = ApiErrors.describe(e).body) } }
    }

    fun renameSession(s: AuthSession, label: String) = deviceChange("Device renamed.") { source.renameSession(s.sid, label.trim()) }
    fun shareSession(s: AuthSession, shared: Boolean) = deviceChange(null) { source.shareSession(s.sid, shared) }
    /** Signs [s] out. Answers through [onRevoked] whether it was this TV (which is then signed out too). */
    fun revokeSession(s: AuthSession, name: String, onRevoked: (current: Boolean) -> Unit) = deviceChange("$name was signed out.") {
        source.revokeSession(s.sid); onRevoked(s.current)
    }

    private fun deviceChange(said: String?, run: suspend () -> Unit) = viewModelScope.launch {
        try { run(); said?.let { notify(it) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { notify(if ((e as? ApiException)?.status == 404) DEVICE_GONE else messageOf(e), error = true) }
        loadSessions()
    }

    // ---- Server settings -----------------------------------------------------------------------

    fun loadSettings() = viewModelScope.launch {
        try { val s = source.settings(); _state.update { it.copy(settings = s, settingsError = null) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { _state.update { it.copy(settingsError = ApiErrors.describe(e).body) } }
    }

    /** PATCH /settings with one field, then the settings are read again. */
    fun patchSetting(field: String, value: JsonElement, said: String? = null) {
        busy("setting:$field", true)
        viewModelScope.launch {
            try { source.patchSettings(JsonObject(mapOf(field to value))); said?.let { notify(it) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { notify(messageOf(e), error = true) }
            finally { busy("setting:$field", false) }
            loadSettings()
        }
    }

    fun saveTmdbKey(key: String) = keyChange("TMDB key saved.") { source.setTmdbKey(key.trim()) }
    fun saveMdblistKey(key: String) = keyChange(if (key.isBlank()) "MDBList key removed." else "MDBList key saved.") { source.setMdblistKey(key.trim()) }
    private fun keyChange(said: String, run: suspend () -> Unit) = viewModelScope.launch {
        try { run(); notify(said) } catch (e: CancellationException) { throw e } catch (e: Exception) { notify(messageOf(e), error = true) }
        loadSettings()
    }

    fun loadRequestManager() = viewModelScope.launch {
        runCatching { source.requestManager() }.onSuccess { r -> _state.update { it.copy(requestManager = r) } }
    }
    fun saveRequestManager(url: String?, apiKey: String?) {
        busy("reqmgr", true)
        _state.update { it.copy(requestTest = null) }
        viewModelScope.launch {
            try {
                val saved = source.saveRequestManager(url, apiKey?.takeIf { it.isNotBlank() })
                _state.update { it.copy(requestManager = saved) }
                notify(if (saved.url != null) (if (saved.apiKeySet) "Request manager saved." else "Saved. Enter the API key for this server.") else "Request manager removed.")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notify(messageOf(e), error = true) }
            finally { busy("reqmgr", false) }
            loadSettings()
        }
    }
    fun testRequestManager() {
        busy("reqmgr", true)
        viewModelScope.launch {
            val r = try { source.testRequestManager() } catch (e: CancellationException) { throw e } catch (e: Exception) { RequestManagerTest(false, messageOf(e, "Could not run the test.")) }
            _state.update { it.copy(requestTest = r) }
            busy("reqmgr", false)
        }
    }

    // ---- Stream recovery -----------------------------------------------------------------------

    suspend fun refreshRecovery(): PlaybackRecoveryStatus? = try {
        source.recovery().also { r -> _state.update { it.copy(recovery = r, recoveryError = false) } }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { _state.update { it.copy(recoveryError = true) }; null }

    fun refreshRecoveryNow() = viewModelScope.launch { refreshRecovery() }

    /** Stop all streams or resume new playback, after the confirmation; the outcome is said as the web says it. */
    fun recover(stop: Boolean, done: () -> Unit) {
        busy("recovery", true)
        viewModelScope.launch {
            val feedback = try {
                if (stop) {
                    val r = source.stopAllStreams()
                    _state.update { it.copy(recovery = r) }
                    val partial = r.failed > 0 || r.cleanupFailed > 0
                    SettingsNotice(
                        if (partial) "Playback is paused. ${r.stopped} sessions stopped; ${r.failed} stop failures and ${r.cleanupFailed} cleanup failures remain. Review status and retry Stop all streams."
                        else "Stopped ${r.stopped} Streamhub-owned media sessions/connections. New playback is paused until an administrator resumes it.",
                        partial,
                    )
                } else {
                    val r = source.resumePlayback()
                    _state.update { it.copy(recovery = r) }
                    SettingsNotice(if (r.paused) "Playback is still paused. Refresh status before trying again." else "New playback is allowed. Viewers can choose a title or channel again.", r.paused)
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                refreshRecovery()
                SettingsNotice("Could not confirm the operation completed. Refresh status before retrying; do not assume streams stopped or playback resumed.", true)
            }
            _state.update { it.copy(recoveryFeedback = feedback) }
            busy("recovery", false)
            done()
        }
    }

    // ---- Previews & intros ---------------------------------------------------------------------

    suspend fun refreshMedia() {
        try { val m = source.mediaAnalysis(); _state.update { it.copy(media = m, mediaError = false) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { _state.update { it.copy(mediaError = true) } }
    }
    fun retryMedia() = viewModelScope.launch { refreshMedia() }
    fun setAnalysis(field: String, on: Boolean) {
        if ("analysis" in _state.value.busy) return
        busy("analysis", true)
        viewModelScope.launch {
            try { source.patchSettings(JsonObject(mapOf(field to JsonPrimitive(on)))) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { notify(messageOf(e), error = true) }
            finally { busy("analysis", false) }
            loadSettings(); refreshMedia()
        }
    }

    // ---- Languages, Home rows, Parental --------------------------------------------------------

    fun loadLanguages() = viewModelScope.launch {
        try { val l = source.channelLanguages(); _state.update { it.copy(languages = l, languagesError = null) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { _state.update { it.copy(languagesError = ApiErrors.describe(e).body) } }
    }

    fun loadHomeRows() = viewModelScope.launch {
        runCatching { source.home() }.onSuccess { h -> _state.update { it.copy(homeRows = h.rows.map { r -> HomeRowName(r.id, r.title) }) } }
    }

    fun loadShelves() = viewModelScope.launch {
        for (side in listOf("movies", "shows")) launch {
            runCatching { source.shelves(side) }.onSuccess { names -> _state.update { it.copy(shelves = it.shelves + (side to names)) } }
        }
    }

    /** Saves the Home shelves list; changes made quickly are sent one after another, each built on the one before. */
    fun saveShelves(next: List<String>, said: String? = null) {
        _state.update { it.copy(shelvesSaved = next) }
        shelfWaiting++
        viewModelScope.launch {
            shelfWrites.withLock {
                try { source.patchSettings(JsonObject(mapOf("home_shelves" to JsonArray(next.map(::JsonPrimitive))))); said?.let { notify(it) } }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { notify(messageOf(e), error = true) }
                if (--shelfWaiting > 0) return@withLock
                try { val s = source.settings(); _state.update { it.copy(settings = s) } } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                if (shelfWaiting == 0) _state.update { it.copy(shelvesSaved = null) }
            }
        }
    }

    fun loadGroups() = viewModelScope.launch {
        try { val g = source.allChannelGroups(); _state.update { it.copy(groups = g, groupsError = null) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { _state.update { it.copy(groupsError = ApiErrors.describe(e).body) } }
    }
    fun hideGroup(g: ChannelGroup, hidden: Boolean) = viewModelScope.launch {
        _state.update { s -> s.copy(groups = s.groups?.map { if (it.id == g.id) it.copy(hidden = hidden) else it }) }
        try { source.hideChannelGroup(g.id, hidden) } catch (e: CancellationException) { throw e } catch (e: Exception) { notify(messageOf(e), error = true) }
        loadGroups()
    }

    fun loadProfiles() = viewModelScope.launch {
        runCatching { source.profiles() }.onSuccess { p -> _state.update { it.copy(profiles = p) } }
    }
    fun choosePolicyProfile(id: String) {
        _state.update { it.copy(policyTarget = id, policy = null, policyError = null) }
        viewModelScope.launch {
            try { val p = source.contentPolicy(id); if (_state.value.policyTarget == id) _state.update { it.copy(policy = p) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.update { it.copy(policyError = ApiErrors.describe(e).body) } }
        }
    }

    // ---- Streaming services --------------------------------------------------------------------

    fun loadServices() = viewModelScope.launch {
        launch { runCatching { source.serviceRegistry() }.onSuccess { r -> _state.update { it.copy(registry = r) } } }
        try { val s = source.sources(); _state.update { it.copy(services = s, servicesError = null) } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { _state.update { it.copy(servicesError = ApiErrors.describe(e).body) } }
    }

    /** Ticks or unticks a service: a source of type streaming_service is added or removed, as on the web. */
    fun toggleService(key: String, name: String) {
        val on = _state.value.services.orEmpty().firstOrNull { it.type == SourceType.STREAMING_SERVICE && it.serviceKey == key }
        busy("svc:$key", true)
        viewModelScope.launch {
            try {
                if (on != null) { source.deleteSource(on.id); notify("$name removed.") }
                else { source.addService(key, name); notify("$name added.") }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notify(messageOf(e), error = true) }
            finally { busy("svc:$key", false) }
            loadServices()
        }
    }

    fun loadDisclaimer() = viewModelScope.launch {
        if (_state.value.disclaimer != null) return@launch
        runCatching { source.disclaimer() }.onSuccess { d -> _state.update { it.copy(disclaimer = d) } }
    }

    override fun onCleared() { poll?.cancel() }

    companion object {
        const val MEDIA_POLL_MS = 5_000L
        const val RECOVERY_POLL_MS = 10_000L
        const val DEVICE_GONE = "That device is no longer signed in."
        val METHOD_NAME = mapOf("google" to "Google", "plex" to "Plex", "password" to "Username and password")
    }
}

/** How a secret is named in a sentence: "PIN", "arrow pattern", "password". */
fun secretNoun(kind: String?, hasPin: Boolean, arrows: Int?): String = when (secretKind(kind, hasPin, arrows)) {
    "password" -> "password"; "arrows" -> "arrow pattern"; else -> "PIN"
}

/** Which kind a secret is, or null without one; an older hub says only has_pin and pin_arrows. */
fun secretKind(kind: String?, hasPin: Boolean, arrows: Int?): String? = when {
    !hasPin -> null
    kind in setOf("pin", "arrows", "password") -> kind
    arrows != null && arrows > 0 -> "arrows"
    else -> "pin"
}

/** "Signs in with a password", as the web's signsInWith. */
fun signsInWith(kind: String?, hasPin: Boolean, arrows: Int?): String = when (secretKind(kind, hasPin, arrows)) {
    "password" -> "Signs in with a password"
    "arrows" -> "Signs in with an arrow pattern${arrows?.let { " of $it arrows" } ?: ""}"
    "pin" -> "Signs in with a number PIN"
    else -> "No PIN"
}

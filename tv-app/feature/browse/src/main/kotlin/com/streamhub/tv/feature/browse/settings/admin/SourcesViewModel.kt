package com.streamhub.tv.feature.browse.settings.admin

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.api.PollResult
import com.streamhub.tv.core.data.model.ServiceRegistryEntry
import com.streamhub.tv.core.data.model.Source
import com.streamhub.tv.core.data.model.SourceCreate
import com.streamhub.tv.core.data.model.SourceTestResult
import com.streamhub.tv.core.data.model.SourceType
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import javax.inject.Inject

/** What can be added from the pane, in the web's order. */
enum class AddKind(val label: String, val hint: String, val type: SourceType) {
    Plex("Plex", "Link with a PIN or QR code", SourceType.PLEX),
    Jellyfin("Jellyfin", "Server address and sign-in", SourceType.JELLYFIN),
    Xtream("Xtream Codes", "IPTV provider login", SourceType.XTREAM),
    M3u("M3U playlist", "Playlist address", SourceType.M3U),
    ;
    val needsDisclaimer get() = type.requiresDisclaimer
}

/** One streaming service of the web's list (Sources.tsx SERVICES). */
data class ServiceChoice(val key: String, val name: String)

val SERVICES = listOf(
    ServiceChoice("netflix", "Netflix"), ServiceChoice("hulu", "Hulu"), ServiceChoice("disney", "Disney+"),
    ServiceChoice("prime", "Prime Video"), ServiceChoice("max", "Max"), ServiceChoice("appletv", "Apple TV+"),
    ServiceChoice("peacock", "Peacock"), ServiceChoice("paramount", "Paramount+"), ServiceChoice("youtube", "YouTube"),
    ServiceChoice("tubi", "Tubi"), ServiceChoice("pluto", "Pluto TV"),
)

/** Linking Plex: requesting a code ([code] null), waiting for it to be entered, or failed ([error]). */
data class PlexLinking(val code: String? = null, val linkUrl: String? = null, val error: String? = null)

data class SourcesState(
    val loading: Boolean = true,
    val error: String? = null,
    val sources: List<Source> = emptyList(),
    val registry: List<ServiceRegistryEntry> = emptyList(),
    /** The last test of each source, by id: shown in its drawer. */
    val tests: Map<String, SourceTestResult> = emptyMap(),
    val plex: PlexLinking? = null,
    val busy: Boolean = false,
    /** Xtream or M3U was asked for before the notice was accepted: the pane offers the web's notice. */
    val needsDisclaimer: Boolean = false,
    val notice: AdminNotice? = null,
) {
    val libraries: List<Source> get() = sources.filter { it.type != SourceType.STREAMING_SERVICE }
    val services: List<Source> get() = sources.filter { it.type == SourceType.STREAMING_SERVICE }
}

/**
 * Settings → Sources: the connected sources with Sync, Test, Enable and Remove, adding Plex (a PIN
 * polled as the web polls it), Jellyfin, Xtream and M3U, and the streaming services one subscribes
 * to. Calls, bodies, checks and words are the web's (Sources.tsx).
 */
@HiltViewModel
class SourcesViewModel @Inject constructor(private val source: AdminSource) : ViewModel(), SourcesActions {
    private val _state = MutableStateFlow(SourcesState())
    val state: StateFlow<SourcesState> = _state.asStateFlow()
    private var plexJob: Job? = null
    private var seq = 0L

    override fun start() { viewModelScope.launch { load() } }
    override fun retry() = start()
    /** The pane is gone: a Plex link in progress stops polling. */
    override fun stop() = cancelPlex()

    private suspend fun load(quiet: Boolean = false) {
        if (!quiet) _state.update { it.copy(loading = it.sources.isEmpty(), error = null) }
        try {
            val s = source.sources()
            _state.update { it.copy(loading = false, sources = s, error = null) }
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            _state.update { it.copy(loading = false, error = if (quiet && it.sources.isNotEmpty()) it.error else message(e)) }
        }
        if (_state.value.registry.isEmpty()) runCatching { source.serviceRegistry() }.onSuccess { r -> _state.update { it.copy(registry = r) } }
    }

    override fun noticeShown() = _state.update { it.copy(notice = null) }
    override fun disclaimerShown() = _state.update { it.copy(needsDisclaimer = false) }
    private fun notify(message: String, error: Boolean = false) = _state.update { it.copy(notice = AdminNotice(message, error, ++seq)) }

    override fun sync(s: Source) {
        viewModelScope.launch {
            try { source.syncSource(s.id); notify("Syncing ${s.name}…"); load(quiet = true) }
            catch (e: CancellationException) { throw e } catch (_: Exception) { notify("Could not start the sync.", true) }
        }
    }

    override fun test(s: Source) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try {
                val r = source.testSource(s.id)
                _state.update { it.copy(busy = false, tests = it.tests + (s.id to r)) }
                notify(r.message.ifBlank { if (r.ok) "Connection works." else "Connection failed." }, !r.ok)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _state.update { it.copy(busy = false, tests = it.tests + (s.id to SourceTestResult(false, e.message ?: "Test failed."))) }
                notify(e.message ?: "Test failed.", true)
            }
        }
    }

    override fun setEnabled(s: Source, enabled: Boolean) = change({ source.setSourceEnabled(s.id, enabled) }) {
        notify(if (enabled) "${s.name} is on." else "${s.name} is off.")
    }

    override fun remove(s: Source) = change({ source.deleteSource(s.id) }) { notify("Removed ${s.name}.") }

    /** On adds the service as a source; off removes it (the web's toggleService). */
    override fun toggleService(svc: ServiceChoice) {
        val existing = _state.value.services.firstOrNull { it.serviceKey == svc.key }
        if (existing != null) change({ source.deleteSource(existing.id) })
        else change({ source.createSource(SourceCreate(type = SourceType.STREAMING_SERVICE, name = svc.name, serviceKey = svc.key, config = JsonObject(emptyMap()))) })
    }

    private fun <T> change(block: suspend () -> T, ok: (T) -> Unit = {}) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try { val r = block(); _state.update { it.copy(busy = false) }; ok(r); load(quiet = true) }
            catch (e: CancellationException) { throw e } catch (e: Exception) { _state.update { it.copy(busy = false) }; notify(message(e), true) }
        }
    }

    /** Opening an add form: Xtream and M3U need the notice accepted first, as the web gates them. */
    override fun openAdd(kind: AddKind, open: () -> Unit) {
        if (!kind.needsDisclaimer) { open(); return }
        viewModelScope.launch {
            if (source.disclaimerAccepted()) open() else _state.update { it.copy(needsDisclaimer = true) }
        }
    }

    /**
     * Adds a Jellyfin, Xtream or M3U source from the form's [values]: checked as the web's schemas
     * check them ([errors] gets what is wrong, by field), then sent. 412 is the notice not accepted.
     */
    override fun add(kind: AddKind, values: Map<String, String>, ok: () -> Unit, errors: (Map<String, String>) -> Unit, fail: (String) -> Unit) {
        val problems = validate(kind, values)
        if (problems.isNotEmpty()) { errors(problems); return }
        val body = body(kind, values)
        viewModelScope.launch {
            _state.update { it.copy(busy = true) }
            try {
                source.createSource(body)
                _state.update { it.copy(busy = false) }
                notify("${body.name} added. Syncing…")
                ok()
                load(quiet = true)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _state.update { it.copy(busy = false) }
                if ((e as? ApiException)?.status == 412) { ok(); _state.update { it.copy(needsDisclaimer = true) } }
                else fail(e.message ?: "Could not add the source.")
            }
        }
    }

    // ---- Plex ----------------------------------------------------------------------------------

    /** POST /sources/plex/pin, then GET /sources/plex/pin/{id} every two seconds while it answers 428. */
    override fun startPlex() {
        plexJob?.cancel()
        _state.update { it.copy(plex = PlexLinking()) }
        plexJob = viewModelScope.launch {
            val pin = try { source.startPlexPin() } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _state.update { it.copy(plex = PlexLinking(error = e.message ?: "Could not start Plex linking.")) }
                return@launch
            }
            _state.update { it.copy(plex = PlexLinking(pin.code, pin.linkUrl)) }
            while (true) {
                delay(PLEX_POLL_MS)
                val r = try { source.pollPlexPin(pin.pinId) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    val status = (e as? ApiException)?.status
                    val why = if (status == 404 || status == 410) "That code has expired. Close this and start again for a new one." else "Plex linking failed. Close this and try again."
                    _state.update { it.copy(plex = it.plex?.copy(error = why)) }
                    return@launch
                }
                if (r is PollResult.Done) {
                    _state.update { it.copy(plex = null) }
                    notify("Plex linked. Your libraries are syncing.")
                    load(quiet = true)
                    return@launch
                }
            }
        }
    }

    override fun cancelPlex() {
        plexJob?.cancel(); plexJob = null
        _state.update { it.copy(plex = null) }
    }

    override fun onCleared() { plexJob?.cancel() }

    companion object {
        const val PLEX_POLL_MS = 2_000L
        fun message(e: Throwable): String = e.message?.takeIf { it.isNotBlank() } ?: "Something went wrong."

        private val HTTP = Regex("^https?://", RegexOption.IGNORE_CASE)

        private fun urlProblem(raw: String): String? {
            val v = raw.trim()
            val parsed = runCatching { URI(v) }.getOrNull()
            if (v.isEmpty() || parsed?.scheme == null || (parsed.host == null && parsed.authority == null)) return "Enter a full address starting with http:// or https://"
            if (!HTTP.containsMatchIn(v)) return "Address must start with http:// or https://"
            return null
        }

        /** The web's zod schemas for each form, as field → message; empty when the form is fine. */
        fun validate(kind: AddKind, v: Map<String, String>): Map<String, String> {
            val e = linkedMapOf<String, String>()
            fun s(k: String) = v[k].orEmpty()
            if (s("name").isBlank()) e["name"] = "Give the source a name"
            when (kind) {
                AddKind.Jellyfin, AddKind.Xtream -> {
                    urlProblem(s("server_url"))?.let { e["server_url"] = it }
                    if (s("username").isBlank()) e["username"] = "Enter a username"
                    if (s("password").isEmpty()) e["password"] = "Enter a password"
                }
                AddKind.M3u -> {
                    val url = s("url").trim()
                    if (url.isEmpty()) e["url"] = "Add a playlist address or choose a file"
                    else if (!HTTP.containsMatchIn(url)) e["url"] = "Address must start with http:// or https://"
                    val epg = s("epg_url").trim()
                    if (epg.isNotEmpty() && !HTTP.containsMatchIn(epg)) e["epg_url"] = "Address must start with http:// or https://"
                    val hours = s("refresh_hours").trim().ifEmpty { "0" }.toIntOrNull()
                    if (hours == null || hours !in 0..168) e["refresh_hours"] = "Enter a whole number of hours from 0 to 168"
                }
                AddKind.Plex -> {}
            }
            return e
        }

        /** The POST /sources body: the name apart, the rest as config, an M3U's empty fields left out. */
        fun body(kind: AddKind, v: Map<String, String>): SourceCreate {
            fun s(k: String) = v[k].orEmpty()
            val config: Map<String, JsonElement> = when (kind) {
                AddKind.Jellyfin -> mapOf("server_url" to JsonPrimitive(s("server_url").trim()), "username" to JsonPrimitive(s("username").trim()), "password" to JsonPrimitive(s("password")))
                AddKind.Xtream -> mapOf(
                    "server_url" to JsonPrimitive(s("server_url").trim()), "username" to JsonPrimitive(s("username").trim()),
                    "password" to JsonPrimitive(s("password")), "output" to JsonPrimitive(s("output").ifEmpty { "ts" }),
                )
                AddKind.M3u -> buildMap {
                    s("url").trim().takeIf { it.isNotEmpty() }?.let { put("url", JsonPrimitive(it)) }
                    s("epg_url").trim().takeIf { it.isNotEmpty() }?.let { put("epg_url", JsonPrimitive(it)) }
                    put("refresh_hours", JsonPrimitive(s("refresh_hours").trim().ifEmpty { "0" }.toInt()))
                }
                AddKind.Plex -> emptyMap()
            }
            return SourceCreate(type = kind.type, name = s("name").trim(), config = JsonObject(config))
        }
    }
}

package com.streamhub.tv.feature.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.PollResult
import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.auth.serverUrlCandidates
import com.streamhub.tv.core.data.model.DeviceCode
import com.streamhub.tv.core.data.repo.LocalPrefs
import com.streamhub.tv.core.data.repo.MeRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import com.streamhub.tv.core.ui.components.DISCLAIMER_TEXT
import com.streamhub.tv.core.ui.components.DISCLAIMER_VERSION
import com.streamhub.tv.core.ui.components.isDisclaimerAccepted


enum class OnboardingStep { Server, Disclaimer, Pairing, Done }

data class OnboardingState(
    val step: OnboardingStep = OnboardingStep.Server,
    val serverInput: String = "",
    val checking: Boolean = false,
    val error: String? = null,
    val disclaimerVersion: String = DISCLAIMER_VERSION,
    val disclaimerText: String = DISCLAIMER_TEXT,
    val deviceCode: DeviceCode? = null,
    val pairUrl: String? = null,
)

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val api: StreamHubApi,
    private val session: SessionStore,
    private val prefs: LocalPrefs,
    private val me: MeRepository,
) : ViewModel() {
    private val _state = MutableStateFlow(OnboardingState())
    val state: StateFlow<OnboardingState> = _state.asStateFlow()
    private var pollJob: Job? = null
    /** Asked to start at the address ([startAtServer]); the first step read from the session must not override it. */
    private var atServer = false

    init {
        viewModelScope.launch {
            val s = session.current()
            val accepted = isDisclaimerAccepted(prefs.disclaimerAcceptedVersion.first()) ||
                isDisclaimerAccepted(s.profile?.disclaimerAcceptedVersion)
            _state.update {
                it.copy(
                    serverInput = s.serverUrl.orEmpty(),
                    step = when {
                        // First run (BRIEF "Sources / onboarding", LEGAL.md): the legal gate comes before
                        // the server address and pairing. Uses the built-in copy until a server is known.
                        !accepted -> OnboardingStep.Disclaimer
                        s.isPaired -> OnboardingStep.Done
                        s.serverUrl.isNullOrBlank() -> OnboardingStep.Server
                        else -> OnboardingStep.Pairing
                    },
                )
            }
            if (atServer && _state.value.step != OnboardingStep.Disclaimer) _state.update { it.copy(step = OnboardingStep.Server) }
            if (_state.value.step == OnboardingStep.Disclaimer && !s.serverUrl.isNullOrBlank()) loadDisclaimer()
            if (_state.value.step == OnboardingStep.Pairing) startPairing()
        }
    }

    fun onServerInput(v: String) = _state.update { it.copy(serverInput = v, error = null) }

    fun submitServer() {
        val raw = _state.value.serverInput.trim()
        if (raw.isEmpty()) { _state.update { it.copy(error = "Enter your StreamHub address, e.g. 192.168.1.10:8787 or streamhub.example.com") }; return }
        val candidates = serverUrlCandidates(raw)
        _state.update { it.copy(checking = true, error = null) }
        viewModelScope.launch {
            // A bare name may be the hub on the home network (http, port 8787) or behind a proxy (https): try both.
            val base = candidates.firstOrNull { api.health(it) }
            if (base == null) {
                _state.update { it.copy(checking = false, error = "Couldn't reach ${candidates.first()}. Check the address and that the server is running.") }
                return@launch
            }
            session.setServerUrl(base)
            _state.update { it.copy(checking = false, serverInput = base) }
            val accepted = prefs.disclaimerAcceptedVersion.first()
            loadDisclaimer()
            // Accepted on first run with the built-in copy; the gate only reappears if the server's text is newer.
            if (isDisclaimerAccepted(accepted, _state.value.disclaimerVersion)) goPairing() else _state.update { it.copy(step = OnboardingStep.Disclaimer) }
        }
    }

    private suspend fun loadDisclaimer() {
        runCatching { api.disclaimer() }.onSuccess { d ->
            _state.update { it.copy(disclaimerVersion = d.version, disclaimerText = d.text.ifBlank { DISCLAIMER_TEXT }) }
        }
    }

    fun acceptDisclaimer() {
        viewModelScope.launch {
            val v = _state.value.disclaimerVersion
            prefs.setDisclaimerAccepted(v)
            val s = session.current()
            when {
                // Already paired (e.g. upgraded from a build without the first-run gate): record it and go Home.
                s.isPaired -> {
                    runCatching { api.acceptDisclaimer(v) }
                    s.profile?.let { session.updateProfile(it.copy(disclaimerAcceptedVersion = v)) }
                    _state.update { it.copy(step = OnboardingStep.Done) }
                }
                s.serverUrl.isNullOrBlank() -> _state.update { it.copy(step = OnboardingStep.Server) }
                // Server-side acceptance needs a profile token; it is posted after pairing (see finishPairing).
                else -> goPairing()
            }
        }
    }

    private fun goPairing() {
        _state.update { it.copy(step = OnboardingStep.Pairing) }
        startPairing()
    }

    fun startPairing() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch {
            val code = runCatching { api.startDevicePairing() }.getOrElse { e ->
                _state.update { it.copy(error = "Pairing failed: ${e.message}") }; return@launch
            }
            val base = session.current().serverUrl.orEmpty()
            _state.update { it.copy(deviceCode = code, pairUrl = "$base/pair?code=${code.userCode}", error = null) }
            val deadline = System.currentTimeMillis() + code.expiresIn * 1000L
            while (isActive && System.currentTimeMillis() < deadline) {
                delay(code.interval.coerceAtLeast(2) * 1000L)
                when (val r = runCatching { api.pollDevicePairing(code.deviceCode) }.getOrNull()) {
                    is PollResult.Done -> { finishPairing(r.value); return@launch }
                    else -> Unit // pending or transient error: keep polling
                }
            }
            if (isActive) startPairing() // code expired → fetch a fresh one
        }
    }

    private suspend fun finishPairing(tokens: com.streamhub.tv.core.data.model.AuthTokens) {
        session.saveTokens(tokens)
        val v = _state.value.disclaimerVersion
        if (tokens.profile.disclaimerAcceptedVersion != v) runCatching { api.acceptDisclaimer(v) }
        // Who was just signed in and what they may do, before the first screen asks. A failure here
        // must not hold up pairing: the shell reads it again.
        me.clear()
        runCatching { me.refresh() }
        _state.update { it.copy(step = OnboardingStep.Done) }
    }

    fun startAtServer() {
        atServer = true
        if (_state.value.step == OnboardingStep.Pairing) backToServer()
    }

    fun backToServer() {
        pollJob?.cancel()
        _state.update { it.copy(step = OnboardingStep.Server, deviceCode = null) }
    }
}

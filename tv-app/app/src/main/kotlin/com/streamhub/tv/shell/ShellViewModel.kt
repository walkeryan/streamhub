package com.streamhub.tv.shell

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.streamhub.tv.core.data.api.ApiErrors
import com.streamhub.tv.core.data.auth.AccessTokenSource
import com.streamhub.tv.core.data.auth.NativeCredential
import com.streamhub.tv.core.data.auth.Session
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.auth.ShellEntry
import com.streamhub.tv.core.data.auth.WebSessionTokens
import com.streamhub.tv.core.data.auth.shellEntry
import com.streamhub.tv.core.data.repo.PlaybackCoordinator
import com.streamhub.tv.core.data.repo.RoomRepository
import com.streamhub.tv.core.data.model.PlaybackRequest
import com.streamhub.tv.core.data.perf.LaunchTimeline
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What fills the screen. [Web] is the web app; every other one is native and covers it. */
enum class ShellScreen { Loading, Pairing, Web, Unreachable, Settings }

/**
 * What the shell shows, from the stored session and what happened in this run. Pure, so it is unit-tested.
 * [nativeFallback]: the page failed but the server answered the TV's own sign-in, so native browsing
 * carries on in front of the failed page rather than "Cannot reach your server".
 */
fun shellScreen(session: Session?, changingServer: Boolean, pageFailed: Boolean, settingsOpen: Boolean, nativeFallback: Boolean = false): ShellScreen = when {
    session == null -> ShellScreen.Loading
    changingServer || shellEntry(session) == ShellEntry.Pair -> ShellScreen.Pairing
    settingsOpen -> ShellScreen.Settings
    pageFailed && !nativeFallback -> ShellScreen.Unreachable
    else -> ShellScreen.Web
}

@HiltViewModel
class ShellViewModel @Inject constructor(
    private val sessions: SessionStore,
    private val tokens: AccessTokenSource,
    private val webSession: WebSessionTokens,
    val coordinator: PlaybackCoordinator,
    private val rooms: RoomRepository,
    private val native: NativeCredential,
) : ViewModel() {
    /** null until DataStore has loaded. */
    val session: StateFlow<Session?> = sessions.session.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val changingServer = MutableStateFlow(false)
    private val pageFailed = MutableStateFlow(false)
    private val settingsOpen = MutableStateFlow(false)
    /** The page failed and native browsing carries on with the TV's own sign-in (see [pageFailed]). */
    private val nativeFallback = MutableStateFlow(false)
    /** Native browsing is on for this device (set by the activity, which knows the device and the setting). */
    private val nativeAllowed = MutableStateFlow(false)
    /** A screen only the web app has was asked for while it was down: a failure now is shown, not covered. */
    private var webWanted = false
    private var probing = false

    val screen: StateFlow<ShellScreen> = combine(session, changingServer, pageFailed, settingsOpen, nativeFallback, ::shellScreen)
        .stateIn(viewModelScope, SharingStarted.Eagerly, ShellScreen.Loading)

    /** Why the web app signed out, said over the pairing screen; null once acknowledged. */
    val signedOutNotice = MutableStateFlow<String?>(null)

    /** Each visit to pairing gets a fresh onboarding (a new view-model key). */
    var pairingRun = 0
        private set
    /** Pairing opened from "Change server": it starts at the address rather than at a code. */
    var pairingAtServer = false
        private set

    fun nativeBrowsing(on: Boolean) { nativeAllowed.value = on }

    /** Native browsing is in front of a page that failed to load. */
    val onNativeFallback: Boolean get() = pageFailed.value && nativeFallback.value

    /**
     * The page failed to load. With native browsing on, the TV first renews its own sign-in: when the
     * server answers, native browsing carries on (the failed page stays hidden behind it); otherwise, or
     * when a web-only screen was just asked for, "Cannot reach your server" is shown as before.
     */
    fun pageFailed() {
        if (pageFailed.value || probing) return
        val wanted = webWanted
        webWanted = false
        if (wanted || !nativeAllowed.value) { nativeFallback.value = false; pageFailed.value = true; return }
        probing = true
        viewModelScope.launch {
            val answered = try { native.renew() != null } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            probing = false
            nativeFallback.value = answered
            pageFailed.value = true
        }
    }

    fun retry() { pageFailed.value = false; nativeFallback.value = false; settingsOpen.value = false }

    /** A screen only the web app has, asked for while native browsing covers a failed page: load the page again. */
    fun retryForWeb() { webWanted = true; retry() }
    fun openSettings() { settingsOpen.value = true }
    fun closeSettings() { settingsOpen.value = false }

    fun changeServer() {
        pairingRun++; pairingAtServer = true
        settingsOpen.value = false; pageFailed.value = false; nativeFallback.value = false; changingServer.value = true
    }

    /** Onboarding finished: the TV holds a new pair, which the shell writes into the web app next. */
    fun paired() { changingServer.value = false; pageFailed.value = false; nativeFallback.value = false; pairingAtServer = false }

    /** The web app said it has no session any more (signed out, revoked, never seeded): back to pairing. */
    fun signedOut(reason: String?) {
        viewModelScope.launch {
            coordinator.clearForProfileSwitch()
            sessions.clearTokens()
            pairingRun++; pairingAtServer = false
            settingsOpen.value = false; pageFailed.value = false; nativeFallback.value = false
            signedOutNotice.value = reason
        }
    }

    /** "Sign out of this TV" in the native settings: the same, without a reason to show. */
    fun signOutHere() = signedOut(null)

    /** The pair [expected] held is in the web app's storage now: the TV lets go of its refresh token. */
    suspend fun handOver(expected: Session): Boolean = sessions.handOverToWeb(expected)

    /**
     * The web app was in front of native browsing and steps back: the TV takes the session the web app is
     * in now. Native browsing comes back with what it had loaded and asks the server nothing, so after a
     * switch in "Who's watching?" it kept the previous person's name and Home until some later request of
     * theirs was refused. The same person changes nothing.
     */
    fun adoptWebSession() {
        viewModelScope.launch { adoptWebSessionNow() }
    }

    /**
     * The same, waited for: returns once the web app's person is this TV's (or the page did not say).
     * The TV's own credential for that person is asked from the server after, and is not waited for.
     */
    suspend fun adoptWebSessionNow() {
        try { if (webSession.adoptPerson()) viewModelScope.launch { webSession.settleNative() } }
        catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }

    /**
     * Play pressed in the web app. The web app's current token (and person) is taken first, so the
     * player's checks start from the session the web app is in; then the TV resolves for itself.
     */
    /** A title got focus in the web app: see [PlaybackCoordinator.prepare]. Needs no token of its own: the API client has the web app's. */
    fun prepare(request: PlaybackRequest): Boolean = coordinator.prepare(request)

    /** Runs [then] (main thread) once the web app's current token, and so its person, is this TV's too. Nothing when the web app has no session. */
    fun withWebSession(then: () -> Unit) {
        viewModelScope.launch {
            try { tokens.currentAccessToken(null) ?: return@launch; then() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { coordinator.reportError(ApiErrors.describe(e)) }
        }
    }

    fun play(play: ShellPlay, via: String = "bridge") {
        LaunchTimeline.begin("$via ${(play as? ShellPlay.Title)?.request?.id ?: "room"}")
        viewModelScope.launch {
            try {
                tokens.currentAccessToken(null) ?: return@launch // no session in the web app: it signs out itself
                LaunchTimeline.mark("token")
                when (play) {
                    is ShellPlay.Title -> coordinator.playFromShell(play.request, play.startPositionMs)
                    is ShellPlay.Room -> coordinator.open(rooms.joinHeld(play.code, play.memberToken, play.allowUnverifiedAudio))
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { coordinator.reportError(ApiErrors.describe(e)) }
        }
    }
}

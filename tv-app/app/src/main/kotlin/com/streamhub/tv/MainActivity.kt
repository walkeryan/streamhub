package com.streamhub.tv

import com.streamhub.tv.core.data.repo.DeviceSignals
import com.streamhub.tv.core.ui.components.OwnerMessageBanner
import kotlinx.coroutines.flow.first
import android.content.Intent
import android.app.PictureInPictureParams
import android.content.res.Configuration
import android.net.Uri
import android.util.Rational
import android.view.WindowManager
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.streamhub.tv.feature.player.MultiviewHandoff
import com.streamhub.tv.feature.player.MultiviewPick
import com.streamhub.tv.feature.player.MultiviewStart
import com.streamhub.tv.feature.player.PaneTitle
import com.streamhub.tv.feature.player.SplitPickBanner
import com.streamhub.tv.feature.player.cancelledPair
import com.streamhub.tv.feature.player.pickedPair
import com.streamhub.tv.core.ui.components.DeviceKind
import com.streamhub.tv.shell.RootBack
import com.streamhub.tv.shell.OverlayClose
import com.streamhub.tv.shell.nativeScreenName
import com.streamhub.tv.shell.asksOwnerInbox
import com.streamhub.tv.shell.SafeArea
import com.streamhub.tv.shell.Bounds
import com.streamhub.tv.shell.touchPageFrame
import com.streamhub.tv.shell.WebPlayerState
import com.streamhub.tv.shell.PAUSE_MEDIA_SCRIPT
import com.streamhub.tv.shell.drawsEdgeToEdge
import com.streamhub.tv.shell.entersPipOnLeave
import com.streamhub.tv.shell.hidesSystemBars
import com.streamhub.tv.shell.hostName
import com.streamhub.tv.shell.nativeBrowseFor
import com.streamhub.tv.shell.offersNativeBrowseSetting
import com.streamhub.tv.shell.opensOutside
import com.streamhub.tv.shell.playsNatively
import com.streamhub.tv.shell.rootBackFor
import com.streamhub.tv.shell.safeAreaCss
import com.streamhub.tv.shell.safeAreaScript
import com.streamhub.tv.shell.shellOrientation
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import com.streamhub.tv.shell.ExitConfirmation
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.streamhub.tv.core.data.api.UserError
import com.streamhub.tv.core.data.auth.WebTokenBroker
import com.streamhub.tv.core.data.handoff.HandoffResult
import com.streamhub.tv.core.data.repo.PlayEvent
import com.streamhub.tv.core.data.perf.LaunchTimeline
import com.streamhub.tv.core.player.PlayerFactory
import com.streamhub.tv.shell.preloadPlayer
import com.streamhub.tv.core.ui.components.AudioSourceDialog
import com.streamhub.tv.core.ui.components.ErrorDialog
import com.streamhub.tv.core.ui.components.HandoffQrDialog
import com.streamhub.tv.core.ui.components.ScreenBackground
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.feature.onboarding.OnboardingScreen
import com.streamhub.tv.feature.onboarding.WhoIsWatchingScreen
import com.streamhub.tv.shell.ThisTvPane
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.focusProperties
import com.streamhub.tv.shell.BACK_SCRIPT
import com.streamhub.tv.shell.BackOutcome
import com.streamhub.tv.shell.KeepClearReport
import com.streamhub.tv.shell.PLAYBACK_ENDED_SCRIPT
import com.streamhub.tv.shell.ShellBridge
import com.streamhub.tv.shell.NativePlayer
import com.streamhub.tv.shell.CastAction
import com.streamhub.tv.shell.CastReceiver
import com.streamhub.tv.shell.CastCommandRunner
import com.streamhub.tv.shell.PlayerLink
import com.streamhub.tv.shell.PxRect
import com.streamhub.tv.shell.miniPlayerEventJson
import com.streamhub.tv.shell.miniPlayerScript
import com.streamhub.tv.shell.VoiceCommand
import com.streamhub.tv.shell.imeEventJson
import com.streamhub.tv.shell.voiceEventJson
import com.streamhub.tv.feature.player.MiniPlayerCommand
import com.streamhub.tv.shell.ShellScreen
import com.streamhub.tv.shell.ShellViewModel
import com.streamhub.tv.shell.ShellWebController
import com.streamhub.tv.shell.TvSettingsScreen
import com.streamhub.tv.shell.UpdatePromptDialog
import com.streamhub.tv.shell.UpdatePromptViewModel
import com.streamhub.tv.shell.UnreachableScreen
import com.streamhub.tv.shell.backOutcome
import com.streamhub.tv.shell.createShellWebView
import com.streamhub.tv.shell.keepClearPx
import com.streamhub.tv.shell.mayLoad
import com.streamhub.tv.shell.pipInCss
import com.streamhub.tv.shell.tokenRequestScript
import com.streamhub.tv.shell.webSessionJson
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.model.PlaybackRequest
import com.streamhub.tv.feature.browse.BrowseActions
import com.streamhub.tv.feature.browse.BrowseHost
import com.streamhub.tv.feature.browse.BrowseHostState
import com.streamhub.tv.feature.browse.BrowseNavigator
import com.streamhub.tv.feature.browse.Dest
import com.streamhub.tv.googletv.DeepLink
import com.streamhub.tv.googletv.WatchNextPublisher
import com.streamhub.tv.googletv.parseDeepLink
import com.streamhub.tv.googletv.webTitleRoute
import kotlinx.coroutines.flow.distinctUntilChanged
import com.streamhub.tv.shell.CastReceiverLoop
import com.streamhub.tv.shell.CURRENT_ROUTE_SCRIPT
import com.streamhub.tv.shell.HubCastReceiverApi
import com.streamhub.tv.shell.NativeBrowseViewModel
import com.streamhub.tv.shell.PendingCastDialog
import com.streamhub.tv.shell.PhoneControlDialog
import com.streamhub.tv.shell.SHELL_API_READY_SCRIPT
import com.streamhub.tv.shell.ShellPlay
import com.streamhub.tv.shell.WebOverlay
import com.streamhub.tv.shell.castPlayback
import com.streamhub.tv.shell.jsAnswer
import com.streamhub.tv.shell.openRouteScript
import com.streamhub.tv.shell.overlayDone
import com.streamhub.tv.shell.validWebRoute
import com.streamhub.tv.shell.webScreenName
import com.streamhub.tv.core.data.crash.CrashReportSender
import com.streamhub.tv.core.data.crash.CrashReports
import com.streamhub.tv.core.data.crash.CrashTrail
import com.streamhub.tv.core.data.crash.ShellEvent
import com.streamhub.tv.feature.browse.PersonBrowsing
import androidx.compose.runtime.SideEffect
import javax.inject.Inject

/**
 * The shell: the paired server's web app, full screen, in a WebView. Everything a person browses is
 * the web app, so every change to it reaches the TV at once. Native are only pairing (server address,
 * device code), "Cannot reach your server", the TV's own settings, and playback: Play in the web app
 * comes here through the bridge ([ShellBridge]) and opens [PlayerActivity].
 *
 * The WebView lives as long as the activity, which handles configuration changes itself (manifest),
 * so neither a change of display mode nor a trip to the player or the home screen reloads the page.
 *
 * Phones and tablets (a Galaxy Z Fold folded or open) run the same APK: there the web app is the whole
 * interface, browsing and playback, in its touch layouts; the screen turns, the page is drawn edge to
 * edge and told the system bars' size. Every such difference is decided by [kind] through TouchShell.kt,
 * whose answers for a TV are what the shell did before.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var themes: ThemeRepository
    @Inject lateinit var tokenBroker: WebTokenBroker
    @Inject lateinit var api: StreamHubApi
    @Inject lateinit var playerFactory: PlayerFactory
    @Inject lateinit var watchNext: WatchNextPublisher
    @Inject lateinit var signals: DeviceSignals
    @Inject lateinit var crashSender: CrashReportSender

    private val vm: ShellViewModel by viewModels()
    private val updatePrompt: UpdatePromptViewModel by viewModels()
    private val browseVm: NativeBrowseViewModel by viewModels()
    /** Native browsing's back stack and focus for whoever is watching, kept while the web app or the player is in front. */
    private val browseState: BrowseHostState get() = browseVm.people.state
    /** The web app is loaded and has installed `window.streamhubShell` (it can answer token requests). */
    private val webAppReady = MutableStateFlow(false)
    /** The page failed to load: token questions are not put to it (they end unanswered at once). */
    @Volatile private var pageDown = false
    /** The web app shown over native browsing (a screen that is not native yet), or null. */
    private val overlay = MutableStateFlow<WebOverlay?>(null)
    /** Bumped when what native screens show may have changed (the player closed, the web app was in front). */
    private val refreshKey = MutableStateFlow(0)
    private val phoneControlOpen = MutableStateFlow(false)
    /** The native "Who's watching?" over native browsing (Switch Profile), and how many times it has opened. */
    private val switchProfileOpen = MutableStateFlow(false)
    private var switchProfileRun = 0
    /** Token requests that came before the web app could answer; asked once it can. */
    private val pendingTokenAsks = ArrayList<Pair<String, String?>>()
    private var pendingRoute: String? = null
    /** A `streamhub://` link (Watch Next, Assistant, another app) waiting for the web app and a person to be ready. */
    private val pendingLink = MutableStateFlow<DeepLink?>(null)
    /** Native browsing is on and the web app is the screen (it may be in front as [overlay]). Read by the bridge thread. */
    @Volatile private var nativeMode = false
    private val receiverOn = MutableStateFlow(false)
    private val castLoop by lazy {
        CastReceiverLoop(HubCastReceiverApi(api), lifecycleScope, apply = ::receiveCast, resultOf = CastReceiver::resultOf, playback = { castPlayback(CastReceiver.info) })
    }
    /** Native browsing is what is on screen: the web app is loaded but hidden. */
    private val nativeShown: Boolean get() = nativeMode && overlay.value == null
    private lateinit var webView: WebView
    private lateinit var composeView: ComposeView
    private lateinit var controller: ShellWebController
    /** What this runs on, read once at start (a Fold stays a phone open or closed). */
    private lateinit var kind: DeviceKind
    private val capabilities by lazy { DeviceCapabilities.json(this, hostName(kind), nativePlayer = playsNatively(kind)) }
    /** A phone or tablet's web player, as the page reports it (`web_player`). Always the default on a TV. */
    private val webPlayer = MutableStateFlow(WebPlayerState())
    /** The system bars around the page as last told to it (touch devices only). */
    private var safeArea: SafeArea? = null

    private val speech by lazy { VoiceSearch(this, ::voiceEvent) }

    /** What the speech recognizer reports goes to native Search while it is in front, else to the web app's search field. */
    private fun voiceEvent(state: String, words: String? = null, error: String? = null) {
        if (nativeShown && browseState.searching) when (state) {
            "listening" -> browseState.listening()
            "partial" -> browseState.heard(words.orEmpty(), final = false)
            "final" -> browseState.heard(words.orEmpty(), final = true)
            "error" -> browseState.voiceFailed(error)
            else -> browseState.voiceIdle()
        } else sendToPage(miniPlayerScript(voiceEventJson(state, words, error)))
    }
    private var awaitingMic = false
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (awaitingMic) {
            awaitingMic = false
            if (!granted) voiceEvent("error", error = "permission")
            else if (vm.screen.value == ShellScreen.Web && controller.ready) speech.start()
        }
    }
    private var imeVisible = false

    private fun voice(command: VoiceCommand) {
        if (command == VoiceCommand.Stop) {
            if (awaitingMic) {
                awaitingMic = false
                voiceEvent("idle")
            }
            speech.stop()
        } else if (!awaitingMic && !speech.listening) {
            if (!VoiceSearch.available(this)) {
                voiceEvent("error", error = "unavailable")
            } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                speech.start()
            } else {
                awaitingMic = true
                micPermission.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    /**
     * The native player is open, full screen or as the mini player (see [PlayerLink]): the page keeps
     * running (it answers token requests) and is told when it closes.
     */
    private val playerOpen: Boolean get() = launching || PlayerLink.state.value != NativePlayer.None
    /** A player was started and has not said it is up yet. */
    private var launching = false
    private var backPending = false
    private val exitConfirmation = ExitConfirmation()
    private var exitPrompt: Toast? = null

    private fun resetExit() {
        exitConfirmation.reset()
        exitPrompt?.cancel()
        exitPrompt = null
    }

    /**
     * Play pressed in the web app or in native browsing. While a picture is being chosen for the split
     * screen ([MultiviewPick]) the title does not open the player: it opens beside the one that is kept.
     */
    private fun play(play: ShellPlay) {
        val pick = MultiviewHandoff.pick.value
        if (pick == null) { vm.play(play); return }
        runOnUiThread {
            val request = (play as? ShellPlay.Title)?.request
            when {
                // A room is one picture for everyone: it is joined as always, and the choice is over.
                request == null -> { MultiviewHandoff.pick.value = null; vm.play(play) }
                request.catchupProgrammeId != null || request.rewindAt != null -> splitNote("A programme from earlier cannot share the screen. Choose something else.")
                else -> {
                    val pair = pickedPair(pick, PaneTitle(request.id, sourceId = request.sourceId, variantId = request.variantId, startMs = play.startPositionMs))
                    if (pair == null) splitNote("That is already on. Choose something else to play beside it.") else openSplit(pair)
                }
            }
        }
    }

    private fun splitNote(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun openSplit(pair: MultiviewStart) {
        MultiviewHandoff.pick.value = null
        resetExit()
        vm.withWebSession {
            if (isFinishing || isDestroyed) return@withWebSession
            MultiviewHandoff.start = pair
            startActivity(Intent(this, MultiviewActivity::class.java))
        }
    }

    /** Back from the first screen while a picture is being chosen: back to what was on, the pair or the one title. */
    private fun cancelSplitPick(pick: MultiviewPick) {
        val pair = cancelledPair(pick)
        if (pair != null) openSplit(pair)
        else {
            MultiviewHandoff.pick.value = null
            resetExit()
            vm.play(ShellPlay.Title(PlaybackRequest(pick.keep.id, sourceId = pick.keep.sourceId, variantId = pick.keep.variantId), pick.keep.startMs))
        }
    }

    private fun rootBack() {
        MultiviewHandoff.pick.value?.let { cancelSplitPick(it); return }
        // A phone keeps its place in the background, like any other app; the TV asks for a second press.
        if (rootBackFor(kind) == RootBack.MoveToBack) { resetExit(); moveTaskToBack(true); return }
        if (exitConfirmation.press(SystemClock.elapsedRealtime())) {
            resetExit()
            finish()
        } else {
            exitPrompt?.cancel()
            exitPrompt = Toast.makeText(this, "Press Back again to exit", Toast.LENGTH_SHORT).also { it.show() }
        }
    }

    private fun navigateBack() {
        if (backPending) return
        if (speech.listening) { resetExit(); speech.stop(); return }
        if (vm.screen.value != ShellScreen.Web || nativeShown) { rootBack(); return }
        val shownOver = overlay.value
        if (!controller.ready) { if (shownOver != null && shownOver.attention == null) closeOverlay() else rootBack(); return }
        backPending = true
        webView.evaluateJavascript(BACK_SCRIPT) { answer ->
            backPending = false
            if (!isFinishing && !isDestroyed && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                val over = overlay.value
                if (over != null) {
                    resetExit()
                    webView.evaluateJavascript(CURRENT_ROUTE_SCRIPT) { now -> if (overlay.value == over && overlayDone(over, backOutcome(answer), jsAnswer(now))) closeOverlay() }
                } else if (backOutcome(answer) == BackOutcome.Exit) rootBack() else resetExit()
            }
        }
    }
    /** What the page last asked the picture-in-picture window to stay off (its `keep_clear` message). */
    private var keepClear: KeepClearReport? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kind = DeviceKind.of(this, resources.configuration.smallestScreenWidthDp)
        applyOrientation()
        if (drawsEdgeToEdge(kind)) {
            // The theme's full-screen flag is for the TV: a phone shows its status bar, drawn over by the page.
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = navigateBack()
        })
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        webView = createShellWebView(this, touch = kind.isTouch)
        // Once the page is up: the decoder lists read and an engine ready for the first Play (PlayerFactory.warm).
        webView.postDelayed({ if (!isFinishing) playerFactory.warm() }, WARM_AFTER_START_MS)
        controller = ShellWebController(
            webView,
            sessionJson = { s -> s.refreshToken?.let { refresh -> s.profile?.let { webSessionJson(s.accessToken.orEmpty(), refresh, it) } } },
            handOver = { s, done -> lifecycleScope.launch { done(vm.handOver(s)) } },
            // Questions to the page that failed end now, so whoever asked carries on with the TV's own sign-in.
            onFailed = { pageDown = true; dropTokenAsks(); vm.pageFailed() },
            // The page's renderer died (memory pressure): a new activity brings a new WebView.
            onRendererGone = { recreate() },
            openOutside = if (kind.isTouch) ::openOutside else null,
        )
        webView.webViewClient = controller.client
        webView.addJavascriptInterface(
            ShellBridge(
                tokens = tokenBroker,
                capabilities = { capabilities },
                pageAllowed = { val s = vm.session.value?.serverUrl; val url = webView.url; s != null && url != null && mayLoad(s, url) },
                onCast = ::receiveCast,
                onPlay = ::play,
                onPrepare = { request -> vm.prepare(request); playerFactory.warm() },
                onSignedOut = vm::signedOut,
                onMiniPlayerCommand = PlayerLink::command,
                onVoiceCommand = ::voice,
                onKeepClear = { report -> keepClear = report; applyKeepClear() },
                receiverNative = { nativeMode },
                onAttention = ::attention,
                onOpenNative = { screen -> if (screen == "tv_settings") vm.openSettings() else phoneControlOpen.value = true },
                onWebPlayer = { state -> if (kind.isTouch) webPlayer.value = state },
            ),
            ShellBridge.NAME,
        )
        tokenBroker.onUnresponsive = { webView.post(::restartStuckPage) }
        tokenBroker.attach { id, rejected ->
            if (pageDown) false
            else if (webAppReady.value) { webView.post { webView.evaluateJavascript(tokenRequestScript(id, rejected), null) }; true }
            // Native browsing asks before the page has finished starting: the question waits for it.
            // Parked first, kept second: the main thread may take the kept question and put it to the page at any moment.
            else if (nativeMode) {
                tokenBroker.park(id); synchronized(pendingTokenAsks) { pendingTokenAsks += id to rejected }
                // The page came up between the check above and here: its kept questions were asked already, so this one is asked now.
                if (webAppReady.value) webView.post(::askKeptTokenQuestions)
                true
            }
            else if (!controller.ready) false
            else { webView.post { webView.evaluateJavascript(tokenRequestScript(id, rejected), null) }; true }
        }
        controller.onReadyChanged = { ready ->
            if (ready) { pageDown = false; probeShellApi(); safeArea?.let { sendToPage(safeAreaScript(it)) } } else webAppReady.value = false
            // A page that reloads has no player open any more.
            if (!ready && kind.isTouch) webPlayer.value = WebPlayerState()
        }

        // The page edits a field only after OK (it never takes the caret as focus passes over it); when the
        // on-screen keyboard closes, by its Done key or Back, the page is told so editing ends there too.
        ViewCompat.setOnApplyWindowInsetsListener(webView) { view, insets ->
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (visible != imeVisible) { imeVisible = visible; sendToPage(miniPlayerScript(imeEventJson(visible))) }
            if (drawsEdgeToEdge(kind)) applyTouchInsets(insets, visible)
            ViewCompat.onApplyWindowInsets(view, insets)
        }

        composeView = ComposeView(this).apply { setContent { ShellContent() } }
        setContentView(FrameLayout(this).apply {
            addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(composeView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        })

        // A link this activity was started with; a recreation (the renderer went away) does not replay it.
        if (savedInstanceState == null) takeLink(intent)
        // Whose Continue Watching the launcher's Watch Next row shows: cleared on a sign-out or a switch.
        watchNext.follow(lifecycleScope)

        // The owner's messages and stops are asked for while the app is on show.
        if (asksOwnerInbox(kind)) lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { signals.watch() } }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.CREATED) {
                launch { vm.session.collect { s -> if (s != null) controller.show(s) } }
                // A link opens once someone is signed in and the web app is up (it gives the API its token),
                // and not while "Who's watching?" is choosing who that is.
                launch {
                    combine(pendingLink, vm.screen, webAppReady, browseVm.enabled, overlay) { link, screen, ready, native, over ->
                        link.takeIf { screen == ShellScreen.Web && ready && native != null && over?.attention == null }
                    }.collect { link -> if (link != null && pendingLink.value == link) { pendingLink.value = null; openLink(link) } }
                }
                // The web app is up for a person (at start, after pairing, after a switch): the Watch Next row follows.
                launch {
                    combine(webAppReady, browseVm.profileId) { ready, id -> id.takeIf { ready } }.distinctUntilChanged()
                        .collect { if (it != null) { watchNext.refreshSoon(); crashSender.sendSoon() } }
                }
                launch { vm.screen.collect { checkForUpdate() } }
                launch {
                    combine(vm.screen, browseVm.enabled, overlay) { screen, native, over -> Triple(screen, nativeBrowseFor(kind, native), over) }.collect { (screen, native, _) ->
                        vm.nativeBrowsing(native == true)
                        nativeMode = screen == ShellScreen.Web && native == true
                        receiverOn.value = nativeMode && browseVm.phoneControl.value == true
                        showScreen(screen)
                    }
                }
                launch { browseVm.phoneControl.collect { receiverOn.value = nativeMode && it == true } }
                launch { browseVm.profileId.collect { if (it != null) refreshKey.value++ } }
                launch { castLoop.run(receiverOn) }
                launch { followPlayer() }
                if (kind.isTouch) launch { webPlayer.collect(::onWebPlayer) }
            }
        }
    }

    /**
     * The native player as [PlayerLink] reports it. While it is the mini player the web app gets a
     * `mini_player` event with every change (about once a second) and draws its bar; when it stops
     * being one the event says null. When the player closes, the page reads progress again.
     */
    private suspend fun followPlayer() {
        var last: NativePlayer = NativePlayer.None
        PlayerLink.state.collect { now ->
            if (now != NativePlayer.None) launching = false
            if (now is NativePlayer.Mini) sendToPage(miniPlayerScript(miniPlayerEventJson(now.info, now.bounds?.let(::pipForPage), KEEP_CLEAR_SUPPORTED)))
            else if (last is NativePlayer.Mini) sendToPage(miniPlayerScript(miniPlayerEventJson(null)))
            // Keep-clear areas only mean something while the picture-in-picture window is up.
            if ((now is NativePlayer.Mini) != (last is NativePlayer.Mini)) applyKeepClear()
            if (now == NativePlayer.None && last != NativePlayer.None) {
                // Progress shown on tiles and rows is read again; focus and screen are where they were.
                // The page takes the remote's keys back at once, not on the first press after the player.
                if (nativeMode) { browseVm.invalidateProgress(); refreshKey.value++ }
                if (nativeShown) composeView.requestFocus()
                else if (vm.screen.value == ShellScreen.Web && !webView.hasFocus()) webView.requestFocus()
                sendToPage(PLAYBACK_ENDED_SCRIPT)
                checkForUpdate() // a check that came due while the player was up
                // Once the player's last position has reached the hub, the Watch Next row shows it.
                watchNext.refreshSoon(WATCH_NEXT_AFTER_PLAYER_MS)
            }
            last = now
        }
    }

    private fun sendToPage(script: String) { if (controller.ready) webView.evaluateJavascript(script, null) }

    /**
     * While the native player is in picture-in-picture, the WebView declares the page's keep-clear rects
     * (the focused element, the mini player bar) so the system's PiP placement tries to stay off them
     * (Android 13+; best effort, see PipLayout.kt). Otherwise it declares none.
     */
    private fun applyKeepClear() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val report = keepClear.takeIf { PlayerLink.state.value is NativePlayer.Mini && webView.visibility == View.VISIBLE }
        @Suppress("DEPRECATION") // getScale(): only the fallback when the page did not give its viewport width
        val rects = report?.let { keepClearPx(it, webView.width, webView.height, webView.scale) }.orEmpty()
        webView.setPreferKeepClearRects(rects.map { Rect(it.left, it.top, it.right, it.bottom) })
    }

    /** The picture-in-picture window in the page's CSS px, for the page's own fallback (web-app/src/player/pipAvoid.ts). */
    private fun pipForPage(bounds: PxRect) = IntArray(2).let { at ->
        webView.getLocationOnScreen(at)
        @Suppress("DEPRECATION")
        pipInCss(bounds, at[0], at[1], webView.width, webView.height, keepClear?.viewportWidth, webView.scale)
    }

    /** The web app, or a native screen over it. Only one of them takes the remote's keys. */
    private fun showScreen(screen: ShellScreen) {
        // With native browsing the web app stays loaded (it owns the session and answers token requests)
        // but is hidden and takes no keys, unless a screen of it is shown over native browsing.
        val web = screen == ShellScreen.Web && !nativeShown
        if (screen != ShellScreen.Web) CrashTrail.screen = "shell:$screen" else if (web && overlay.value == null) CrashTrail.screen = "web"
        webView.visibility = if (web) View.VISIBLE else View.INVISIBLE
        webView.isFocusable = web
        composeView.descendantFocusability = if (web) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (web) webView.requestFocus() else composeView.requestFocus()
    }

    /**
     * The page is loaded but answers nothing (WebTokenBroker.onUnresponsive): start it again, at most
     * once in two minutes and only while this screen is in front (behind the player a page may be
     * paused, which is not a fault). A page whose process hangs cannot be reloaded, so the process is
     * ended where Android allows it; the shell then comes back with a new page (onRendererGone).
     */
    private fun restartStuckPage() {
        if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (pageRestartedAt != 0L && now - pageRestartedAt < PAGE_RESTART_EVERY_MS) return
        pageRestartedAt = now
        // Written down like a crash: on the screen this looks like one (the app starts again).
        CrashReports.record("page_restart", ShellEvent("The hidden web page answered no token question in time; it was started again."))
        dropTokenAsks()
        val ended = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && runCatching { webView.webViewRenderProcess?.terminate() == true }.getOrDefault(false)
        if (!ended) vm.session.value?.let(controller::reload)
    }

    /** The page failed: token questions that waited for it, and any it was asked, end unanswered now. */
    private fun dropTokenAsks() {
        synchronized(pendingTokenAsks) { pendingTokenAsks.clear() }
        tokenBroker.silence()
    }

    /** The page's shell API is checked for after every load; token requests that waited are asked then. */
    private fun probeShellApi() {
        lifecycleScope.launch {
            for (attempt in 0 until 80) {
                if (!controller.ready) return@launch
                if (evaluate(SHELL_API_READY_SCRIPT)?.trim() == "true") break
                delay(150)
            }
            if (!controller.ready) return@launch
            webAppReady.value = true
            askKeptTokenQuestions()
            pendingRoute?.let { pendingRoute = null; openWebRoute(it) }
        }
    }

    /** Token questions kept while the page was starting are put to it; each one's time to answer starts now. Main thread. */
    private fun askKeptTokenQuestions() {
        if (isDestroyed || !webAppReady.value) return
        val asks = synchronized(pendingTokenAsks) { pendingTokenAsks.toList().also { pendingTokenAsks.clear() } }
        asks.forEach { (id, rejected) -> tokenBroker.put(id); webView.evaluateJavascript(tokenRequestScript(id, rejected), null) }
    }

    private suspend fun evaluate(script: String): String? = suspendCancellableCoroutine { c ->
        webView.evaluateJavascript(script) { if (c.isActive) c.resume(it) }
    }

    /** A screen native browsing does not have: the web app, moved to [route] without reloading, over native browsing. */
    private fun openWebRoute(route: String) {
        if (!validWebRoute(route)) return
        if (vm.onNativeFallback) {
            // Native browsing covers a page that failed: load it again for this screen; failing again shows why.
            pageDown = false
            vm.retryForWeb()
            vm.session.value?.let(controller::reload)
        }
        CrashTrail.screen = webScreenName(route)
        overlayClose.keep()
        if (!webAppReady.value) { pendingRoute = route; overlay.value = WebOverlay(route, null); return }
        webView.evaluateJavascript(openRouteScript(route)) { base -> overlay.value = WebOverlay(route, jsAnswer(base)) }
        overlay.value = WebOverlay(route, null)
    }

    /**
     * The web app steps back and native browsing shows again, once the web app's person is this TV's
     * (see [OverlayClose]). A page that is not up is not waited for; [now] does not wait at all.
     */
    private fun closeOverlay(now: Boolean = false) {
        if (overlay.value == null || now || !webAppReady.value) overlayClose.closeNow() else overlayClose.close()
    }
    private val overlayClose by lazy {
        OverlayClose(lifecycleScope, ADOPT_BEFORE_CLOSE_MS, adopt = { vm.adoptWebSessionNow() }, adoptLater = { vm.adoptWebSession() }, show = ::showNativeAgain)
    }

    private fun showNativeAgain() {
        overlay.value = null
        refreshKey.value++
    }

    /** The web app asks to be in front of native browsing ("Who's watching?"), or is done. */
    private fun attention(kind: String, on: Boolean) {
        if (!nativeMode) return
        val now = overlay.value
        // A close may be waiting for the web app's person: the page asks to be in front again, so it stays.
        if (on) { overlayClose.keep(); CrashTrail.screen = "web:$kind"; overlay.value = (now ?: WebOverlay("", null)).copy(attention = kind) }
        else if (now?.attention == kind) closeOverlay()
    }

    /** The system's search request (some remotes' search key): StreamHub's own voice search. */
    override fun onSearchRequested(): Boolean {
        if (vm.screen.value != ShellScreen.Web || !controller.ready) return false
        if (nativeShown) browseState.openSearch()
        voice(VoiceCommand.Start)
        return true
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode != KeyEvent.KEYCODE_BACK) resetExit()
        // Native browsing takes Back itself (its menu, its screens); at the bottom it reaches navigateBack.
        if (event.keyCode == KeyEvent.KEYCODE_BACK && vm.screen.value == ShellScreen.Web && nativeShown) return super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_BACK && vm.screen.value == ShellScreen.Web) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) navigateBack()
            return true
        }
        // The remote's search keys, when the system passes them on: StreamHub's own voice search.
        if (VoiceSearch.isSearchKey(event.keyCode) && vm.screen.value == ShellScreen.Web && controller.ready) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) { if (nativeShown) browseState.openSearch(); voice(VoiceCommand.Start) }
            return true
        }
        // The remote's play/pause and seek keys drive the mini player while it is up.
        if (PlayerLink.state.value is NativePlayer.Mini) miniPlayerKey(event.keyCode)?.let { c ->
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) PlayerLink.command(c)
            return true
        }
        if (vm.screen.value == ShellScreen.Web && !nativeShown && !webView.hasFocus()) webView.requestFocus()
        return super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        takeLink(intent)
    }

    /** Keeps a `streamhub://` link [intent] carries until it can be opened (see the collector in onCreate). */
    private fun takeLink(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        parseDeepLink(intent.dataString)?.let { pendingLink.value = it }
    }

    /**
     * Opens a link: a title's page (native browsing's, else the web app's), Play (the same path as Play in
     * the web app, from where the person left off), or Home. What was on screen gives way to it.
     */
    private fun openLink(link: DeepLink) {
        val native = nativeBrowseFor(kind, browseVm.enabled.value) == true
        when (link) {
            is DeepLink.Play -> vm.play(ShellPlay.Title(PlaybackRequest(link.id), null), via = "link")
            is DeepLink.Title -> if (native) nativeHome().push(Dest.Title(link.id)) else showWebRoute(webTitleRoute(link.id))
            DeepLink.Home -> if (native) nativeHome() else showWebRoute("/")
        }
    }

    /** Native browsing at Home, the web app and the menu out of the way; its navigator, to go on from there. */
    private fun nativeHome(): BrowseNavigator {
        if (overlay.value != null) closeOverlay(now = true)
        browseState.menuOpen.value = false
        return browseState.navigator.also { it.home() }
    }

    /** The web app, when it is the screen, moved to [route] without reloading. */
    private fun showWebRoute(route: String) {
        if (validWebRoute(route) && controller.ready) webView.evaluateJavascript(openRouteScript(route), null)
    }

    override fun onStart() {
        super.onStart()
        // A player that was started but never came up (nothing to play) does not block the next one.
        if (PlayerLink.state.value == NativePlayer.None) launching = false
        webView.onResume()
        webView.resumeTimers()
        checkForUpdate()
    }

    /** Asks the server for a newer build when the web app is in front (see UpdatePromptRules for how often). */
    private fun checkForUpdate() = updatePrompt.checkIfDue(onWebApp = vm.screen.value == ShellScreen.Web, playerOpen = playerOpen)

    override fun onStop() {
        resetExit()
        voice(VoiceCommand.Stop)
        // A phone that leaves the app (or closes its picture-in-picture window) stops the web player's picture.
        if (kind.isTouch && webPlayer.value.active && !isChangingConfigurations) sendToPage(PAUSE_MEDIA_SCRIPT)
        // Backgrounded: the page rests. Behind the native player it keeps running, to answer token requests.
        if (!playerOpen) { webView.onPause(); webView.pauseTimers() }
        super.onStop()
    }

    override fun onDestroy() {
        tokenBroker.onUnresponsive = null
        tokenBroker.detach()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    // ---- Phones and tablets (TouchShell.kt) --------------------------------------------------------

    private fun applyOrientation() {
        val wanted = shellOrientation(kind, resources.configuration.smallestScreenWidthDp, webPlayer.value.active)
        if (requestedOrientation != wanted) requestedOrientation = wanted
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Folded or opened: the inner screen plays any way up, the cover screen in landscape.
        if (kind.isTouch) applyOrientation()
    }

    /**
     * Outside the web player the page sits inside the system bars (the window background shows behind them),
     * so no screen has to pad itself for a status bar. The web player is drawn under the bars, which it hides,
     * and is told their size (`--shell-inset-*`). While the keyboard is up the WebView ends above it, so the
     * field being typed in stays in view (adjustResize does not resize an edge-to-edge window).
     */
    private fun applyTouchInsets(insets: WindowInsetsCompat, imeShown: Boolean) {
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        val frame = touchPageFrame(
            Bounds(bars.left, bars.top, bars.right, bars.bottom), if (imeShown) ime.bottom else 0, webPlayer.value.active,
        )
        val params = webView.layoutParams as? FrameLayout.LayoutParams
        if (params != null && (params.leftMargin != frame.margins.left || params.topMargin != frame.margins.top ||
                params.rightMargin != frame.margins.right || params.bottomMargin != frame.margins.bottom)) {
            params.setMargins(frame.margins.left, frame.margins.top, frame.margins.right, frame.margins.bottom)
            webView.layoutParams = params
        }
        val u = frame.underBars
        val area = safeAreaCss(u.top, u.right, u.bottom, u.left, resources.displayMetrics.density, imeShown)
        if (area != safeArea) { safeArea = area; sendToPage(safeAreaScript(area)) }
    }

    /** The web player went full screen or left it, started or stopped. */
    private fun onWebPlayer(state: WebPlayerState) {
        applyOrientation()
        // In and out of the player the page moves under the bars or back inside them.
        ViewCompat.requestApplyInsets(webView)
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        if (hidesSystemBars(kind, state.active)) {
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            bars.hide(WindowInsetsCompat.Type.systemBars())
        } else bars.show(WindowInsetsCompat.Type.systemBars())
        // Android 12 on: going home while it plays shrinks it into picture-in-picture by itself.
        if (pipSupported && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching { setPictureInPictureParams(pipParams(state)) }
    }

    private val pipSupported by lazy { PlayerLink.pipSupported(this) }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.O)
    private fun pipParams(state: WebPlayerState): PictureInPictureParams = PictureInPictureParams.Builder()
        .setAspectRatio(Rational(16, 9))
        .apply { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setAutoEnterEnabled(entersPipOnLeave(kind, state, pipSupported)).setSeamlessResizeEnabled(true) }
        .build()

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Before Android 12 picture-in-picture is entered here.
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.O until Build.VERSION_CODES.S && entersPipOnLeave(kind, webPlayer.value, pipSupported)) {
            runCatching { enterPictureInPictureMode(pipParams(webPlayer.value)) }
        }
    }

    /** A link away from the server, on a phone or tablet: the browser (or the app for it) opens it. */
    private fun openOutside(url: String) {
        val server = vm.session.value?.serverUrl ?: return
        if (!opensOutside(kind, server, url)) return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)) }
            .onFailure { Toast.makeText(this, "No app can open this link.", Toast.LENGTH_SHORT).show() }
    }

    private val castRunner by lazy {
        CastCommandRunner(
            lifecycleScope, PlayerLink.state, PlayerLink::closeOpenPlayer, { MultiviewHandoff.pick.value = null; vm.play(it, via = "cast") }, { PlayerLink.castControl },
            // What Play asks first is asked now, while the open player (a post-play screen included) closes:
            // a load from the phone starts as fast as a local press of Play.
            beforeLoad = { load -> (load as? ShellPlay.Title)?.let { vm.prepare(it.request) }; playerFactory.warm() },
        )
    }

    private fun receiveCast(action: CastAction) = castRunner.run(action)

    private fun openPlayer(key: String) {
        if (launching || PlayerLink.state.value == NativePlayer.FullScreen) return
        // One mini player at a time: a new title replaces the one in picture-in-picture.
        PlayerLink.closeOpenPlayer()
        launching = true
        // The title starts loading on the engine the player takes, while the activity opens.
        preloadPlayer(vm.coordinator, playerFactory, key)
        LaunchTimeline.mark("start_activity")
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_KEY, key))
    }

    private companion object {
        const val WARM_AFTER_START_MS = 4_000L
        const val PAGE_RESTART_EVERY_MS = 120_000L
        /** Outlives the activity: ending the page's process recreates it, and the wait must hold across that. */
        private var pageRestartedAt = 0L
        /** How long the web app has to say who is watching before native browsing shows again anyway. */
        private const val ADOPT_BEFORE_CLOSE_MS = 1_500L
        /** The player's final progress report is on its way when it closes; Watch Next is read after it. */
        const val WATCH_NEXT_AFTER_PLAYER_MS = 2_500L
        /** View.setPreferKeepClearRects exists from Android 13 (API 33). */
        val KEEP_CLEAR_SUPPORTED = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    }

    private fun miniPlayerKey(code: Int): MiniPlayerCommand? = when (code) {
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> MiniPlayerCommand.PlayPause
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> MiniPlayerCommand.SeekBy(30_000)
        KeyEvent.KEYCODE_MEDIA_REWIND -> MiniPlayerCommand.SeekBy(-10_000)
        KeyEvent.KEYCODE_MEDIA_NEXT -> MiniPlayerCommand.Next
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> MiniPlayerCommand.Previous
        else -> null
    }

    @Composable
    private fun ShellContent() {
        val selected by themes.selectedThemeId.collectAsStateWithLifecycle(ThemeRepository.DEFAULT_THEME)
        val screen by vm.screen.collectAsStateWithLifecycle()
        val session by vm.session.collectAsStateWithLifecycle()
        StreamHubTheme(tokens = themes.tokens(selected)) {
            // A phone's native screens (pairing, settings, "Cannot reach") stay clear of its bars, cutout and keyboard.
            TouchSafe {
            when (screen) {
                ShellScreen.Loading -> ScreenBackground {}
                ShellScreen.Pairing -> key(vm.pairingRun) {
                    OnboardingScreen(onDone = vm::paired, startAtServer = vm.pairingAtServer, vm = hiltViewModel(key = "onboarding-${vm.pairingRun}"))
                }
                ShellScreen.Unreachable -> UnreachableScreen(
                    session?.serverUrl,
                    onRetry = { pageDown = false; vm.retry(); session?.let(controller::reload) },
                    onChangeServer = vm::changeServer,
                    onSettings = vm::openSettings,
                    kind = kind,
                )
                ShellScreen.Settings -> {
                    val native by browseVm.enabled.collectAsStateWithLifecycle()
                    TvSettingsScreen(BuildConfig.VERSION_NAME, onBack = vm::closeSettings, onChangeServer = vm::changeServer, onSignOut = vm::signOutHere,
                        nativeBrowse = if (offersNativeBrowseSetting(kind)) native else null, onNativeBrowse = browseVm::setEnabled, kind = kind)
                }
                ShellScreen.Web -> NativeBrowsing()
            }
            }
            val pick by MultiviewHandoff.pick.collectAsStateWithLifecycle()
            pick?.takeIf { screen == ShellScreen.Web }?.let { Box(Modifier.fillMaxSize()) { SplitPickBanner(it, Modifier.align(Alignment.TopCenter)) } }
            ReceiverDialogs()
            PlaybackDialogs()
            val update by updatePrompt.state.collectAsStateWithLifecycle()
            UpdatePromptDialog(update, BuildConfig.VERSION_NAME, onInstall = updatePrompt::install, onLater = updatePrompt::later)
            val notice by vm.signedOutNotice.collectAsState()
            notice?.let { ErrorDialog(UserError("Signed out", it, canRetry = false), onRetry = {}, onDismiss = { vm.signedOutNotice.value = null }) }
            // A message from the owner, over the web app and the native screens alike. It takes no focus.
            // On a phone or tablet the web app shows it (see asksOwnerInbox).
            if (asksOwnerInbox(kind)) {
                val ownerMessage by signals.message.collectAsStateWithLifecycle()
                OwnerMessageBanner(ownerMessage?.fromName, ownerMessage?.text)
            }
        }
    }

    /** On a touch device: [content] inside the safe drawing area. On a TV: [content] as it always was. */
    @Composable
    private fun TouchSafe(content: @Composable () -> Unit) {
        if (drawsEdgeToEdge(kind)) Box(Modifier.fillMaxSize().safeDrawingPadding()) { content() } else content()
    }

    /** Native browsing, when it is on and the web app is not shown over it. */
    @Composable
    private fun NativeBrowsing() {
        val native by browseVm.enabled.collectAsStateWithLifecycle()
        val over by overlay.collectAsStateWithLifecycle()
        val refresh by refreshKey.collectAsStateWithLifecycle()
        val access by browseVm.access.collectAsStateWithLifecycle()
        if (nativeBrowseFor(kind, native) != true || over != null) return
        val actions = remember {
            BrowseActions(
                play = { id, start -> play(ShellPlay.Title(PlaybackRequest(id), start)) },
                playRequest = { request, start -> play(ShellPlay.Title(request, start)) },
                openWeb = ::openWebRoute,
                openTvSettings = vm::openSettings,
                openPhoneControl = { phoneControlOpen.value = true },
                toggleFavorite = browseVm::toggleFavorite,
                voice = { start -> voice(if (start) VoiceCommand.Start else VoiceCommand.Stop) },
                // A guide preview never plays beside the player, nor while the app is in the background.
                previewAllowed = { !playerOpen && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) },
                openSwitchProfile = { switchProfileRun++; switchProfileOpen.value = true },
                signOut = vm::signOutHere,
                // Settings changed the profile natively: the hidden web app (which owns the session) reads it again.
                profileChanged = { vm.session.value?.let(controller::reload) },
                thisTv = {
                    val nativeOn by browseVm.enabled.collectAsStateWithLifecycle()
                    ThisTvPane(
                        BuildConfig.VERSION_NAME, onChangeServer = vm::changeServer, onSignOut = vm::signOutHere,
                        nativeBrowse = if (offersNativeBrowseSetting(kind)) nativeOn else null, onNativeBrowse = browseVm::setEnabled,
                        onPhoneControl = { phoneControlOpen.value = true },
                    )
                },
            )
        }
        val switching by switchProfileOpen.collectAsStateWithLifecycle()
        Box(Modifier.fillMaxSize()) {
            // Each person has their own screens and view models: after a switch nothing of the last person is drawn.
            PersonBrowsing(browseVm.people) { state ->
                // For a crash report: the kind of screen in front, never which title.
                val screen = nativeScreenName(state.navigator.current)
                SideEffect { CrashTrail.screen = screen }
                BrowseHost(actions, access, state = state, refreshKey = refresh)
            }
            // Switch Profile: the native picker over browsing. A switch re-seeds the web app itself (see SessionStore.saveUserSwitchTokens).
            if (switching) Box(
                Modifier.fillMaxSize()
                    .focusProperties { onExit = { cancelFocusChange() } }
                    .focusGroup(),
            ) {
                val done: () -> Unit = { switchProfileOpen.value = false; refreshKey.value += 1 }
                WhoIsWatchingScreen(
                    gate = false, onDone = done, onAbsent = done, onBack = { switchProfileOpen.value = false },
                    vm = hiltViewModel(key = "who-$switchProfileRun"),
                )
            }
        }
    }

    /** Phone control: a phone asking to connect (Allow / Decline) and the settings, while the TV runs the receiver. */
    @Composable
    private fun ReceiverDialogs() {
        val ui by castLoop.ui.collectAsStateWithLifecycle()
        val phone by browseVm.phoneControl.collectAsStateWithLifecycle()
        val open by phoneControlOpen.collectAsStateWithLifecycle()
        if (ui.enabled && ui.pending) PendingCastDialog(ui, onAccept = { lifecycleScope.launch { castLoop.decide(true) } }, onDecline = { lifecycleScope.launch { castLoop.decide(false) } })
        else if (open) PhoneControlDialog(ui, phone == true, onToggle = browseVm::setPhoneControl,
            onRemove = { lifecycleScope.launch { castLoop.decide(false) } }, onClose = { phoneControlOpen.value = false })
    }

    /** What a press of Play can lead to besides the player: an audio choice, another app's QR code, a refusal. */
    @Composable
    private fun PlaybackDialogs() {
        var audioChoice by remember { mutableStateOf<PlayEvent.ChooseAudio?>(null) }
        var playError by remember { mutableStateOf<UserError?>(null) }
        var qr by remember { mutableStateOf<HandoffResult.ShowQr?>(null) }
        LaunchedEffect(Unit) {
            vm.coordinator.events.collect { e ->
                when (e) {
                    is PlayEvent.ChooseAudio -> { playError = null; audioChoice = e }
                    is PlayEvent.StartPlayer -> { playError = null; openPlayer(e.key) }
                    is PlayEvent.Handoff -> if (e.result is HandoffResult.ShowQr) qr = e.result as HandoffResult.ShowQr
                    is PlayEvent.Error -> { audioChoice = null; playError = e.error }
                }
            }
        }
        audioChoice?.let { choice ->
            AudioSourceDialog(choice.options, onDismiss = { audioChoice = null; vm.coordinator.cancelPending() }) { variant, confirmed ->
                audioChoice = null
                vm.coordinator.chooseAudio(choice.request, variant, confirmed)
            }
        }
        qr?.let { HandoffQrDialog(it.webUrl, it.serviceName) { qr = null } }
        playError?.let { error ->
            ErrorDialog(error, onRetry = { playError = null; vm.coordinator.retryLast() }, onDismiss = { playError = null; vm.coordinator.dismissError() })
        }
    }
}

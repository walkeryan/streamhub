package com.streamhub.tv

import android.app.ActivityManager
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.util.Rational
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.session.MediaSession
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.auth.ShellEntry
import com.streamhub.tv.core.data.auth.shellEntry
import com.streamhub.tv.core.data.repo.DeviceSignals
import com.streamhub.tv.core.data.repo.PlaybackCoordinator
import com.streamhub.tv.core.data.perf.LaunchTimeline
import com.streamhub.tv.core.ui.components.DeviceKind
import com.streamhub.tv.core.ui.components.OwnerMessageBanner
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.feature.player.MiniPlayerCommand
import com.streamhub.tv.feature.player.MultiviewHandoff
import com.streamhub.tv.feature.player.MultiviewPick
import com.streamhub.tv.feature.player.PaneTitle
import com.streamhub.tv.feature.player.PlayerScreen
import com.streamhub.tv.feature.player.PlayerViewModel
import com.streamhub.tv.feature.player.miniPlayerInfo
import com.streamhub.tv.feature.player.playerSession
import com.streamhub.tv.feature.player.systemControls
import com.streamhub.tv.shell.NativePlayer
import com.streamhub.tv.shell.CastReceiver
import com.streamhub.tv.shell.CastTarget
import com.streamhub.tv.shell.applyCastCommand
import com.streamhub.tv.feature.player.ControlsFocus
import com.streamhub.tv.shell.PlayerLink
import com.streamhub.tv.shell.PxRect
import com.streamhub.tv.shell.asksOwnerInbox
import com.streamhub.tv.shell.pipAspect
import com.streamhub.tv.shell.pipSourceRect
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

/**
 * The native player (rooms, recordings, live zapping, audio tracks, passthrough) as the shell's
 * playback surface. It finds what to play under [EXTRA_KEY], parked by PlaybackCoordinator after the
 * TV resolved the web app's request itself. Close leaves it and the web app is where it was.
 *
 * Mini player: the minimise button puts this activity into picture-in-picture, and so does Back while
 * a title plays when the profile turned on "Back shrinks to mini player" (`back_minimises`; by default
 * Back closes the player). The window takes the picture's own aspect ratio (16:9 until the video size
 * is known) and the picture's place on screen as its source rect hint (see PipLayout.kt for what Android
 * does and does not promise). The system then moves it into a task of its own and the shell's web app
 * shows full screen underneath, drawing its mini player bar from the `mini_player` events the shell
 * forwards; the bar's buttons come back as commands. Both travel through [PlayerLink] (a process-wide
 * object: the two activities share the process, and an activity result cannot follow the player into
 * its own task). Expand brings this activity back to full screen; closing the picture-in-picture
 * window, or Close in the bar, stops playback.
 *
 * The screen is kept awake by the video surface while the picture plays, and only then.
 *
 * While it is open the player has a media session ([playerSession]): the system's "now playing", Google
 * Assistant and media keys the screen does not take reach it, with the title, artwork and position of
 * what plays. Their commands go through the view model like the remote's. It is released with the player.
 */
@AndroidEntryPoint
class PlayerActivity : ComponentActivity() {
    @Inject lateinit var themes: ThemeRepository
    @Inject lateinit var sessions: SessionStore
    @Inject lateinit var coordinator: PlaybackCoordinator
    @Inject lateinit var signals: DeviceSignals

    private val vm: PlayerViewModel by viewModels()
    private val pip = MutableStateFlow(false)
    /** Where the picture-in-picture window is on screen, read about once a second while in it (best effort). */
    private val pipBounds = MutableStateFlow<PxRect?>(null)
    /** The aspect ratio the window was last given, so a new one is set only when the video's changes. */
    private var pipAspectSet: Pair<Int, Int>? = null
    private val pipSupported by lazy { PlayerLink.pipSupported(this) }
    private var session: MediaSession? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LaunchTimeline.mark("activity_create")
        // PlayerViewModel reads the key from its SavedStateHandle, which an activity fills from its extras.
        val key = intent.getStringExtra(EXTRA_KEY) ?: run { finish(); return }
        CastReceiver.attach(coordinator.requestFor(key)?.id)
        PlayerLink.attach(this)
        PlayerLink.registerCast(this) { command -> applyCastCommand(castTarget, command, CastReceiver.info) }
        setContent {
            val selected by themes.selectedThemeId.collectAsStateWithLifecycle(ThemeRepository.DEFAULT_THEME)
            val inPip by pip.collectAsStateWithLifecycle()
            StreamHubTheme(tokens = themes.tokens(selected)) {
                PlayerScreen(onExit = ::close, vm = vm, onMinimise = if (pipSupported) ::minimise else null, inPip = inPip, onTwoChannels = ::openTwoChannels)
                // A message from the owner, over the picture. It takes no focus and does not touch playback.
                // In picture-in-picture the shell behind shows it instead of this small window.
                val ownerMessage by signals.message.collectAsStateWithLifecycle()
                if (!inPip) OwnerMessageBanner(ownerMessage?.fromName, ownerMessage?.text)
            }
        }
        if (pipSupported && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) runCatching { setPictureInPictureParams(pipParams()) }
        session = runCatching { playerSession(this, vm.player.exoPlayer, vm.systemControls(::close), "player-${sessionIds.incrementAndGet()}") }
            .onFailure { Log.w(TAG, "No media session: ${it.message}") }
            .getOrNull()
        // The owner's messages and stops are asked for while this screen is on show.
        if (asksOwnerInbox(DeviceKind.of(this, resources.configuration.smallestScreenWidthDp))) lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { signals.watch() } }
        // Signed out meanwhile (the web app had no token to give): nothing here can play.
        lifecycleScope.launch { sessions.session.first { shellEntry(it) == ShellEntry.Pair }; close() }
        // How this player is shown, for the shell: about once a second (positions are whole seconds) and on every change.
        lifecycleScope.launch {
            combine(vm.state, vm.player.state, pip, pipBounds) { s, ps, mini, bounds ->
                val info = miniPlayerInfo(s, ps, vm.player.wantsToPlay)
                if (PlayerLink.owns(this@PlayerActivity)) CastReceiver.info = info?.copy(playing = ps.isPlaying)
                if (mini) NativePlayer.Mini(info, bounds) else NativePlayer.FullScreen
            }.distinctUntilChanged().collect { PlayerLink.publish(this@PlayerActivity, it) }
        }
        // The window's shape follows the picture: a new video size (another title, another stream) updates it.
        lifecycleScope.launch { vm.player.state.collect { updatePipParams() } }
        // The system may move the window (keep-clear areas, its own placement) without telling the activity.
        lifecycleScope.launch {
            pip.collectLatest { on ->
                if (!on) { pipBounds.value = null; return@collectLatest }
                while (true) { pipBounds.value = readPipBounds(); delay(PIP_BOUNDS_EVERY_MS) }
            }
        }
        lifecycleScope.launch { PlayerLink.commands.collect(::onCommand) }
    }

    /** The phone's commands (cast) as this player carries them out; see [applyCastCommand]. */
    private val castTarget = object : CastTarget {
        override val inRoom get() = vm.state.value.room != null || vm.state.value.roomCode != null
        override val postPlay get() = vm.postPlayShowing
        override val ended get() = vm.player.state.value.ended
        override fun userInteracted() = vm.userInteracted()
        override fun resume() = vm.resumePlayback()
        override fun pause() = vm.pausePlayback()
        override fun seekBy(deltaMs: Long) = vm.scrubBy(deltaMs)
        override fun replay() = vm.postPlayReplay()
        override fun showControls(timeline: Boolean) = vm.showOsd(if (timeline) ControlsFocus.Timeline else ControlsFocus.PlayPause)
        override fun close() = this@PlayerActivity.close()
    }

    private fun onCommand(c: MiniPlayerCommand) {
        // A player that is being replaced still closes; everything else is the current player's.
        if (c == MiniPlayerCommand.Close) { close(); return }
        if (!PlayerLink.owns(this)) return
        // A press on the bar is somebody watching, like a key press in full screen.
        vm.userInteracted()
        when (c) {
            MiniPlayerCommand.PlayPause -> vm.togglePlayPause()
            is MiniPlayerCommand.SeekBy -> vm.scrubBy(c.deltaMs)
            MiniPlayerCommand.Next -> vm.playNextEpisode()
            MiniPlayerCommand.Previous -> vm.playPreviousEpisode()
            MiniPlayerCommand.Expand -> expand()
            MiniPlayerCommand.Close -> Unit
        }
    }

    /** The picture's aspect ratio (clamped to what Android takes), or null before the video size is known. */
    private fun videoAspect(): Pair<Int, Int>? = vm.player.stats().let { pipAspect(it.width, it.height) }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun pipParams(): PictureInPictureParams {
        val aspect = videoAspect() ?: (16 to 9)
        pipAspectSet = aspect
        val builder = PictureInPictureParams.Builder().setAspectRatio(Rational(aspect.first, aspect.second))
        // The fitted picture on screen: the enter animation starts from it, not from the letterboxed frame.
        val root = window.decorView
        pipSourceRect(root.width, root.height, aspect)?.let { builder.setSourceRectHint(Rect(it.left, it.top, it.right, it.bottom)) }
        return builder.build()
    }

    /** Hands the system new params when the video's aspect ratio changed (also while in picture-in-picture). */
    private fun updatePipParams() {
        if (!pipSupported || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val aspect = videoAspect() ?: return
        if (aspect == pipAspectSet) return
        runCatching { setPictureInPictureParams(pipParams()) }.onFailure { Log.w(TAG, "Picture-in-picture params refused: ${it.message}") }
    }

    /** The picture-in-picture window on screen: the activity's own window bounds while it is in that mode. */
    private fun readPipBounds(): PxRect? {
        if (!isInPictureInPictureMode) return null
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) windowManager.currentWindowMetrics.bounds
        else {
            val root = window.decorView
            val at = IntArray(2).also(root::getLocationOnScreen)
            Rect(at[0], at[1], at[0] + root.width, at[1] + root.height)
        }
        return PxRect(r.left, r.top, r.right, r.bottom).takeIf { !it.isEmpty }
    }

    /** Into picture-in-picture: overlays close first, the picture keeps playing. */
    private fun minimise() {
        if (!pipSupported || Build.VERSION.SDK_INT < Build.VERSION_CODES.O || isInPictureInPictureMode) return
        vm.hideOverlay()
        val entered = try { enterPictureInPictureMode(pipParams()) } catch (e: IllegalStateException) { Log.w(TAG, "No picture-in-picture: ${e.message}"); false }
        if (!entered) close()
    }

    /**
     * Back to full screen from picture-in-picture. Starting this activity again from its own (pinned)
     * task brings that task out of picture-in-picture; moving the task to the front first covers
     * builds that need it. The new intent only says "expand" (see [onNewIntent]).
     */
    private fun expand() {
        if (!isInPictureInPictureMode) return
        runCatching { getSystemService(ActivityManager::class.java)?.appTasks?.firstOrNull { it.taskInfo.taskId == taskId }?.moveToFront() }
        runCatching {
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(EXTRA_EXPAND, true),
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Only "expand" ever comes here; a new title opens a new player (the shell closes this one first).
        if (intent.getBooleanExtra(EXTRA_EXPAND, false)) vm.showOsd()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        pip.value = isInPictureInPictureMode
        if (isInPictureInPictureMode) pipBounds.value = readPipBounds()
        when {
            isInPictureInPictureMode -> Unit
            // Left picture-in-picture without coming back to the front: its window was closed.
            !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) -> close()
            else -> vm.showOsd()
        }
    }

    override fun onStop() {
        super.onStop()
        // The picture-in-picture window was dismissed (it is stopped while still in that mode): playback ends.
        if (pip.value && !isChangingConfigurations) close()
    }

    /**
     * "Split screen": this player closes and the app's browse comes back with a banner; what the viewer
     * plays there next opens beside this title ([MultiviewPick], taken up by MainActivity). The stream is
     * let go first (the coordinator stops the registered player), and a film keeps its place.
     */
    private fun openTwoChannels(first: PaneTitle) {
        if (isFinishing || isInPictureInPictureMode) return
        lifecycleScope.launch {
            val at = vm.player.state.value.positionMs.takeIf { !first.live && it > 0 }
            vm.player.stop()
            coordinator.clearForProfileSwitch()
            MultiviewHandoff.pick.value = MultiviewPick(first.copy(startMs = at))
            close()
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        CastReceiver.interactionAt = System.currentTimeMillis()
    }

    /** Stops playback and leaves; a player in a task of its own takes that task with it. */
    private fun close() {
        if (isFinishing) return
        if (isTaskRoot) finishAndRemoveTask() else finish()
    }

    override fun onDestroy() {
        // Before the view model releases the engine the session wraps.
        session?.release()
        session = null
        PlayerLink.detach(this)
        super.onDestroy()
    }

    companion object {
        /** Must be "key": the name PlayerViewModel reads. */
        const val EXTRA_KEY = "key"
        private const val EXTRA_EXPAND = "expand"
        private const val TAG = "StreamHubPlayer"
        private const val PIP_BOUNDS_EVERY_MS = 1_000L
        /** Media session ids: unique per player, since the next one may open before this one is gone. */
        private val sessionIds = AtomicInteger()
    }
}

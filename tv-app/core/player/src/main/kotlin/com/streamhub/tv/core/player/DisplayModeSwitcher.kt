package com.streamhub.tv.core.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer

/**
 * Switches the screen to the mode [DisplayModeMatch] picks for what is playing, while this is on screen,
 * and puts back the mode the screen had when it leaves. Both off does nothing.
 */
@Composable
fun MatchDisplayMode(player: StreamHubPlayer, frameRate: Boolean, resolution: Boolean) {
    val activity = LocalContext.current.findActivity() ?: return
    DisposableEffect(player, activity, frameRate, resolution) {
        if (!frameRate && !resolution) return@DisposableEffect onDispose {}
        val switcher = DisplayModeSwitcher(activity, player.exoPlayer, frameRate, resolution)
        switcher.start()
        onDispose { switcher.stop() }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * A switch blanks most TVs for a second or two and drops HDMI sound while it settles, so playback is
 * held from the switch until the screen says it has changed (and a moment more), or [HOLD_MAX_MS].
 */
@OptIn(UnstableApi::class)
internal class DisplayModeSwitcher(
    private val activity: Activity,
    private val exo: ExoPlayer,
    private val frameRate: Boolean,
    private val resolution: Boolean,
) : Player.Listener, DisplayManager.DisplayListener {
    private val handler = Handler(Looper.getMainLooper())
    private val displays = activity.getSystemService(DisplayManager::class.java)
    private val original = activity.window.attributes.preferredDisplayModeId
    private var wanted: Int? = null
    private var held = false
    private val resume = Runnable { release() }

    fun start() {
        exo.addListener(this)
        displays?.registerDisplayListener(this, handler)
        check()
    }

    fun stop() {
        exo.removeListener(this)
        displays?.unregisterDisplayListener(this)
        handler.removeCallbacks(resume)
        release()
        if (wanted != null) setMode(original)
        wanted = null
    }

    override fun onTracksChanged(tracks: Tracks) = check()
    override fun onVideoSizeChanged(videoSize: VideoSize) = check()

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        // Someone pressed play meanwhile: the hold is theirs to end, not ours.
        if (playWhenReady && held) { held = false; handler.removeCallbacks(resume) }
    }

    override fun onDisplayAdded(displayId: Int) = Unit
    override fun onDisplayRemoved(displayId: Int) = Unit
    override fun onDisplayChanged(displayId: Int) {
        val d = display() ?: return
        if (displayId != d.displayId || !held || d.mode.modeId != wanted) return
        handler.removeCallbacks(resume)
        handler.postDelayed(resume, SETTLE_MS)
    }

    private fun check() {
        val format = exo.videoFormat ?: return
        val d = display() ?: return
        val modes = d.supportedModes.map { it.screenMode() }
        val current = d.mode.screenMode()
        val fps = format.frameRate.takeIf { frameRate && it != Format.NO_VALUE.toFloat() && it > 0f }
        val w = if (resolution) format.width.coerceAtLeast(0) else 0
        val h = if (resolution) format.height.coerceAtLeast(0) else 0
        if (fps == null && (w == 0 || h == 0)) return
        val target = DisplayModeMatch.pick(modes, current, fps, w, h)
        if (target.id == current.id || target.id == wanted) return
        wanted = target.id
        if (exo.playWhenReady) {
            held = true
            exo.playWhenReady = false
        }
        handler.removeCallbacks(resume)
        handler.postDelayed(resume, HOLD_MAX_MS)
        setMode(target.id)
    }

    private fun release() {
        if (!held) return
        held = false
        exo.playWhenReady = true
    }

    private fun setMode(id: Int) {
        val window = activity.window
        window.attributes = window.attributes.also { it.preferredDisplayModeId = id }
    }

    private fun display(): Display? =
        if (Build.VERSION.SDK_INT >= 30) activity.display
        else @Suppress("DEPRECATION") activity.windowManager.defaultDisplay

    private fun Display.Mode.screenMode() = ScreenMode(modeId, physicalWidth, physicalHeight, refreshRate)

    private companion object {
        const val SETTLE_MS = 1_200L
        const val HOLD_MAX_MS = 4_000L
    }
}

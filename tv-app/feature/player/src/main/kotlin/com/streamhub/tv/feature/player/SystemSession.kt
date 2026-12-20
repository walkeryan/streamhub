package com.streamhub.tv.feature.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession

/**
 * What the system may ask of the player through its media session: the remote's media keys when the
 * player's own screen does not take them, Google Assistant ("pause", "skip forward 30 seconds"), the
 * "now playing" panel. Each goes the way the same press on the remote goes ([PlayerViewModel]), so a
 * watch room hears about it, a live stream's buffered history is kept and progress is reported.
 */
interface SystemControls {
    fun play()
    fun pause()
    /** Moves by [deltaMs] from where the picture is (negative: back). */
    fun seekBy(deltaMs: Long)
    /** "Stop": the player closes, as Back does. */
    fun stop()
}

/**
 * The player as the media session sees it: what it shows (title, artwork and position come from the
 * playing item's metadata, see MediaItemMapper) is the engine's own, every command is [controls]'.
 * Playlist commands are not offered (the player plays one title; Up next is its own card), nor are
 * speed, item changes and preparing again, which only the player's screen decides.
 */
@OptIn(UnstableApi::class)
class SystemControlledPlayer(player: Player, private val controls: SystemControls) : ForwardingPlayer(player) {
    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon().removeAll(*HIDDEN_COMMANDS).build()

    override fun isCommandAvailable(command: Int): Boolean = command !in HIDDEN_COMMANDS && super.isCommandAvailable(command)

    override fun play() = controls.play()
    override fun pause() = controls.pause()
    override fun setPlayWhenReady(playWhenReady: Boolean) = if (playWhenReady) controls.play() else controls.pause()
    override fun seekTo(positionMs: Long) = controls.seekBy(positionMs - currentPosition)
    override fun seekTo(mediaItemIndex: Int, positionMs: Long) = controls.seekBy(positionMs - currentPosition)
    override fun seekBack() = controls.seekBy(-SEEK_STEP_MS)
    override fun seekForward() = controls.seekBy(SEEK_STEP_MS)
    override fun getSeekBackIncrement(): Long = SEEK_STEP_MS
    override fun getSeekForwardIncrement(): Long = SEEK_STEP_MS
    override fun stop() = controls.stop()

    companion object {
        /** As RW / FF on the remote. */
        const val SEEK_STEP_MS = 30_000L
        private val HIDDEN_COMMANDS = intArrayOf(
            Player.COMMAND_PREPARE,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SET_SPEED_AND_PITCH,
            Player.COMMAND_SET_MEDIA_ITEM,
            Player.COMMAND_CHANGE_MEDIA_ITEMS,
            Player.COMMAND_SET_SHUFFLE_MODE,
            Player.COMMAND_SET_REPEAT_MODE,
        )
    }
}

/**
 * The media session of one open player, released with it. [id] must be unique while it lives: a new
 * player can open while the one it replaces is still closing.
 */
@OptIn(UnstableApi::class)
fun playerSession(context: Context, player: Player, controls: SystemControls, id: String): MediaSession =
    MediaSession.Builder(context, SystemControlledPlayer(player, controls)).setId(id).build()

/** [SystemControls] over the player's view model: the same calls as the remote's keys and the mini player's bar. */
fun PlayerViewModel.systemControls(close: () -> Unit): SystemControls = object : SystemControls {
    override fun play() { userInteracted(); resumePlayback() }
    override fun pause() { userInteracted(); pausePlayback() }
    override fun seekBy(deltaMs: Long) { userInteracted(); if (deltaMs != 0L) scrubBy(deltaMs) }
    override fun stop() = close()
}

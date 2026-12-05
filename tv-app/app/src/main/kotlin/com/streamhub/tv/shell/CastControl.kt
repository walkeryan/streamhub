package com.streamhub.tv.shell

import com.streamhub.tv.feature.player.MiniPlayerInfo

/** What a command from the phone (cast `play`, `pause`, `seek`, `stop`) can do to the open player. */
interface CastTarget {
    /** In a watch room the room decides: the phone's commands are refused. */
    val inRoom: Boolean
    /** The post-play screen is up: the picture is in its corner, and the control row stays away. */
    val postPlay: Boolean
    /** The title has played to its end (the post-play screen's last stage). */
    val ended: Boolean
    fun userInteracted()
    fun resume()
    fun pause()
    /** As Left/Right on the remote: the skip indicator shows the jump. */
    fun seekBy(deltaMs: Long)
    /** Play pressed on the phone after the end: the title from the start. */
    fun replay()
    /** The control row (timeline focused after a seek), as a press on the remote shows it. */
    fun showControls(timeline: Boolean)
    fun close()
}

/**
 * Applies a cast command to the player showing [shown]; true when it was taken (the shell then waits
 * for the player to show the result, see [castApplied], and acknowledges "ok" or "error").
 *
 *  - Only for the title on screen ([CastAction.id] must be [shown]'s), never in a watch room.
 *  - Play and pause act and bring up the restyled control row, as the remote's keys do; a seek moves
 *    like Left/Right (the skip indicator shows the jump) with the timeline focused. A live title is not seeked.
 *  - On the post-play screen the control row stays away (the screen keeps focus); play after the end
 *    replays the title from the start; a seek back before the credits closes the screen by itself.
 *  - Stop closes the player (the post-play screen with it).
 *  - `load` never comes here: the shell closes this player and plays the new title (see MainActivity).
 */
fun applyCastCommand(target: CastTarget, command: CastAction, shown: MiniPlayerInfo?): Boolean {
    if (shown == null || command.id != shown.id || target.inRoom) return false
    target.userInteracted()
    when (command.action) {
        "play" -> {
            if (target.ended) target.replay() else target.resume()
            if (!target.postPlay) target.showControls(timeline = false)
        }
        "pause" -> {
            target.pause()
            if (!target.postPlay) target.showControls(timeline = false)
        }
        "seek" -> {
            val position = command.position ?: return false
            val duration = shown.durationMs ?: return false
            if (shown.live) return false
            target.seekBy(position.coerceAtMost(duration) - shown.positionMs)
            if (!target.postPlay) target.showControls(timeline = true)
        }
        "stop" -> target.close()
        else -> return false
    }
    return true
}

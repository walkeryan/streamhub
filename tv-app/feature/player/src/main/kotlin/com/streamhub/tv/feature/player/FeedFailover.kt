package com.streamhub.tv.feature.player

/**
 * Moving on to another feed of a game when the one being watched stops.
 *
 * A game is often carried by several channels at once. When the live channel on screen is one of
 * them and it stops working for longer than [STALL_SWITCH_MS] while the viewer wants it to play,
 * the player switches to the next feed of the same
 * game (GET /playback/alternates). A run of failures visits each feed at most once, in the order
 * the server gives (the feeds after this one, wrapping round); once every feed has been tried the
 * player's own reconnect and error handling take over. A feed that plays steadily for
 * [STEADY_RESET_MS] ends the run. Nothing here ever goes back to a feed because it recovered.
 *
 * "Stops working" means no new video is arriving: neither does the picture move nor does the
 * buffered position grow (or the stream failed). A frozen picture while video still arrives (a
 * hold for the reserve, a slow start) is the feed recovering, not failing, and never counts.
 *
 * At the live edge the player does not wait for the picture to stop. A channel plays some seconds
 * behind live (LoadingPolicy.LIVE_BEHIND_MS), and those seconds go on playing after the feed has
 * died: no new video for [STARVED_SWITCH_MS] moves on while they last, so the next feed is being
 * fetched under a picture that still moves. A player that gave up with an error moves on at once.
 *
 * Start-up is not a stall: a channel the viewer chose is watched only once it has played. A feed
 * this run switched to gets [STARTUP_GRACE_MS] to start; one that has not played by then failed too.
 *
 * The rules and numbers of the web player's feedFailover.ts, plus the early move at the live edge
 * and on a player error. Times are any monotonic clock in ms.
 */
internal object FeedFailover {
    /** No picture progress and no new video for longer than this, while the viewer wants to play, is a stall. */
    const val STALL_SWITCH_MS = 5_000L
    /**
     * No new video for longer than this at the live edge, while the picture still plays what it has, is a
     * dead feed. Pieces of a live channel arrive at most about 5 s apart (the longest piece plus a look
     * at the list), so a healthy feed never reaches it.
     */
    const val STARVED_SWITCH_MS = 6_000L
    /** How long a feed switched to automatically has to start before it counts as failed too. */
    const val STARTUP_GRACE_MS = 10_000L
    /** A feed that plays this long without a stall ends the failover run. */
    const val STEADY_RESET_MS = 30_000L
    /** How often a live channel whose player stopped is asked for again, with no other feed to move to, before the viewer is. */
    const val MAX_LIVE_RETRIES = 2

    data class Watch(
        val channel: String,
        val startedAt: Long,
        /** Its picture has moved at least once since it started. */
        val played: Boolean = false,
        /** Since when neither picture nor video has moved while meant to play; null while it plays, receives or is paused. */
        val troubleSince: Long? = null,
        /** Since when it has played without a break. */
        val steadySince: Long? = null,
        /** Since when no new video has arrived at the live edge while meant to play; null while it arrives, is paused or is behind live. */
        val starvedSince: Long? = null,
        /** The failover run: the channels tried in it, the one that first failed first. Empty: no run. */
        val tried: List<String> = emptyList(),
        /** Every feed of this run was tried, or there was none: the player's own recovery is in charge. */
        val exhausted: Boolean = false,
    )

    /**
     * A place in the stream, from a place in the player's list of it. The player counts positions from
     * the start of the list it holds, and a live channel's list drops its oldest piece for every new one.
     * So on the list a healthy channel stands still: the picture's position and the buffered position
     * both step forward as video arrives and back again as the list moves on. [slidMs] is how far the
     * list's start has moved along the stream since the channel started; adding it gives a position that
     * only grows while video arrives, which is what [observe]'s progressing and arriving mean.
     */
    fun onStream(positionMs: Long, slidMs: Long): Long = positionMs + slidMs

    /** A channel the viewer chose: a fresh watch, no run. */
    fun watchChannel(channel: String, now: Long) = Watch(channel, now)

    /** The feed a switch moved to: the run goes on with it. */
    fun watchSwitched(previous: Watch, channel: String, now: Long): Watch {
        val tried = previous.tried.ifEmpty { listOf(previous.channel) }
        return Watch(channel, now, tried = if (channel in tried) tried else tried + channel)
    }

    /**
     * One look at the picture. [progressing]: it moved since the last look. [arriving]: new video came
     * in since then (the buffered position grew; false once the stream failed). [paused]: not meant to
     * play (paused by the viewer, held for an audio choice, an error no other feed would get past).
     * [atLiveEdge]: playing the live moment, not the buffer's past, where video is fetched as it is needed.
     */
    fun observe(watch: Watch, now: Long, progressing: Boolean, paused: Boolean, arriving: Boolean = false, atLiveEdge: Boolean = false): Watch =
        looked(watch, now, progressing, paused, arriving)
            .copy(starvedSince = if (arriving || paused || !atLiveEdge) null else watch.starvedSince ?: now)

    private fun looked(watch: Watch, now: Long, progressing: Boolean, paused: Boolean, arriving: Boolean): Watch = when {
        progressing -> {
            val steadySince = watch.steadySince ?: now
            // Long enough on one feed: a later stall is a new run, which may visit every feed again.
            val settled = (watch.tried.isNotEmpty() || watch.exhausted) && now - steadySince >= STEADY_RESET_MS
            val next = watch.copy(played = true, troubleSince = null, steadySince = steadySince)
            if (settled) next.copy(tried = emptyList(), exhausted = false) else next
        }
        // Held or starting while video comes in: not trouble, but not play either (neither played nor steady).
        paused || arriving -> watch.copy(troubleSince = null, steadySince = null)
        else -> watch.copy(steadySince = null, troubleSince = watch.troubleSince ?: now)
    }

    /** Is it time to move on to another feed? [gaveUp]: the player stopped with an error and is not reconnecting. */
    fun shouldSwitch(watch: Watch, now: Long, gaveUp: Boolean = false): Boolean {
        if (watch.exhausted) return false
        // A channel the viewer just chose is starting, not stalling; one this run moved to has a grace to start.
        if (!watch.played) return watch.tried.isNotEmpty() && (watch.troubleSince != null || gaveUp) && now - watch.startedAt > STARTUP_GRACE_MS
        if (gaveUp) return true
        if (watch.starvedSince?.let { now - it > STARVED_SWITCH_MS } == true) return true
        val since = watch.troubleSince ?: return false
        return now - since > STALL_SWITCH_MS
    }

    /** The first of [alternates] (channel ids in the server's order) this run has not tried, or null. */
    fun nextFeed(watch: Watch, alternates: List<String>): String? {
        val tried = watch.tried.toSet() + watch.channel
        return alternates.firstOrNull { it !in tried }
    }

    /**
     * The player gave up ([gaveUp]) and there is no other feed to move to: every one was tried, or the
     * viewer's own channel never played and so has no run. Ask for the same channel again? [retrying]: a
     * retry is already on its way. [retries]: how often it was asked for again since it last played steadily.
     */
    fun retrySame(watch: Watch, gaveUp: Boolean, retrying: Boolean, retries: Int): Boolean =
        gaveUp && !retrying && retries < MAX_LIVE_RETRIES && (watch.exhausted || (!watch.played && watch.tried.isEmpty()))

    /** It has played without a break for long enough that a later stop starts its retries from the beginning. */
    fun playedSteadily(watch: Watch, now: Long): Boolean = watch.steadySince?.let { now - it >= STEADY_RESET_MS } == true

    /** Nothing (more) to switch to: the stall is the player's own until a feed plays steadily again. */
    fun giveUp(watch: Watch) = watch.copy(exhausted = true)

    /** The notice shown when the player moved on. */
    fun notice(from: String, to: String) = "$from stopped — switched to $to"
}

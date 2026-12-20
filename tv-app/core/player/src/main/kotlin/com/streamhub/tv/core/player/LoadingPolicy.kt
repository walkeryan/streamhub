package com.streamhub.tv.core.player

/**
 * How far ahead the player reads, and how long it waits on a connection that has gone quiet.
 *
 * The buffer has one size, not a low and a high mark. With two marks the player fills to the high
 * one and then reads nothing until playback has used the difference: 35 s of silence on the
 * connection with marks of 15 s and 50 s. A proxy between the TV and the server may close a
 * response nobody has read for about 30 s, and did, on every film: the player then found a dead
 * connection each time it came back for more, with at most the low mark left to play. With one
 * size the player reads a little every few seconds, so the connection is never idle while a film
 * plays, and a connection that does die (the film was paused) is found with a full buffer in hand.
 */
internal object LoadingPolicy {
    const val BUFFER_MS = 50_000
    /**
     * What a pane of two channels loads ahead. Its playlist lists the last half minute and it has no
     * timeshift behind it: a player that loaded 50 s ahead and then paused loading came back to ask for
     * a segment the list had already rolled past. Kept well inside the list, it always asks in time.
     */
    const val PANE_BUFFER_MS = 12_000
    const val START_AFTER_MS = 1_500
    const val START_AFTER_STALL_MS = 3_000

    /** A dead connection can cost this long to notice. Kept well inside [BUFFER_MS], so it never shows. */
    const val READ_TIMEOUT_MS = 15_000

    /** The longest piece a live channel is usually cut into: the server cuts at the feed's own keyframes. */
    const val LIVE_PIECE_MS = 4_000L

    /**
     * How far behind the live moment a channel plays. A piece of a live channel can only be fetched once
     * it is complete (up to [LIVE_PIECE_MS] old by then), is noticed on the next look at the list (about
     * one more piece) and still has to arrive. Playing 8 s behind left nothing in hand on a channel cut
     * into 4 s pieces: the picture stopped every time a piece was a moment late. Four pieces behind keeps
     * two in hand through that, at the cost of seeing a goal a few seconds later.
     */
    const val LIVE_BEHIND_MS = 4 * LIVE_PIECE_MS
}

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
    const val START_AFTER_MS = 1_500
    const val START_AFTER_STALL_MS = 3_000

    /** A dead connection can cost this long to notice. Kept well inside [BUFFER_MS], so it never shows. */
    const val READ_TIMEOUT_MS = 15_000
}

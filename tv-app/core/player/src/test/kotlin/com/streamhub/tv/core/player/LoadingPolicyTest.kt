package com.streamhub.tv.core.player

import org.junit.Assert.assertTrue
import org.junit.Test

class LoadingPolicyTest {
    @Test
    fun `a dead connection is noticed and replaced while most of the buffer is still unplayed`() {
        assertTrue(LoadingPolicy.READ_TIMEOUT_MS * 2 <= LoadingPolicy.BUFFER_MS)
    }

    @Test
    fun `playback starts and restarts on far less than the buffer holds`() {
        assertTrue(LoadingPolicy.START_AFTER_MS <= LoadingPolicy.START_AFTER_STALL_MS)
        assertTrue(LoadingPolicy.START_AFTER_STALL_MS * 4 <= LoadingPolicy.BUFFER_MS)
    }

    @Test
    fun `a live channel keeps two pieces in hand after one has been made, noticed and fetched`() {
        // Made (one piece old), noticed on the next look at the list (one more): two pieces are gone before it can play.
        val gone = 2 * LoadingPolicy.LIVE_PIECE_MS
        assertTrue(LoadingPolicy.LIVE_BEHIND_MS - gone >= 2 * LoadingPolicy.LIVE_PIECE_MS)
        // The pause after a stall (START_AFTER_STALL_MS) fits inside what is kept in hand.
        assertTrue(LoadingPolicy.START_AFTER_STALL_MS <= LoadingPolicy.LIVE_BEHIND_MS - gone)
        assertTrue(LoadingPolicy.LIVE_BEHIND_MS < LoadingPolicy.BUFFER_MS)
        assertTrue(MediaItemMapper.LIVE_TARGET_OFFSET_MS == LoadingPolicy.LIVE_BEHIND_MS)
    }
}

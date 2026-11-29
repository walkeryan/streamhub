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
}

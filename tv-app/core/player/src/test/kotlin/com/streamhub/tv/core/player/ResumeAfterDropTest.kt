package com.streamhub.tv.core.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResumeAfterDropTest {
    @Test
    fun `a dropped or slow connection is worth another try`() {
        assertTrue(resumesAfter(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertTrue(resumesAfter(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        assertTrue(resumesAfter(PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertTrue(resumesAfter(PlaybackException.ERROR_CODE_TIMEOUT))
    }

    @Test
    fun `a hub that is restarting is waited for, a missing file is not`() {
        val bad = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        assertTrue(resumesAfter(bad, 502))
        assertTrue(resumesAfter(bad, 503))
        assertTrue(resumesAfter(bad, 429))
        assertFalse(resumesAfter(bad, 404))
        assertFalse(resumesAfter(bad, 410))
        assertFalse(resumesAfter(bad, null))
    }

    @Test
    fun `a file the TV cannot play is not retried`() {
        assertFalse(resumesAfter(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
        assertFalse(resumesAfter(PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED))
    }

    @Test
    fun `tries wait longer each time and give up after about two minutes`() {
        assertEquals(1_000L, resumeBackoffMs(1))
        assertEquals(2_000L, resumeBackoffMs(2))
        assertEquals(StreamHubPlayer.MAX_BACKOFF_MS, resumeBackoffMs(20))
        val total = (1..StreamHubPlayer.MAX_RESUMES).sumOf { resumeBackoffMs(it) }
        assertTrue(total in 90_000L..180_000L)
    }
}

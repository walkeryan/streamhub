package com.streamhub.tv.feature.player

import com.streamhub.tv.core.player.PlayerUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class PlaybackIndicatorsTest {
    @Test fun timelineTicksLeaveControlsAloneWhilePlaybackChangesReachThem() {
        val playing = PlayerUiState(isPlaying = true)
        val tick = playing.copy(positionMs = 500L, bufferedMs = 8_000L, durationMs = 24_000L)
        assertEquals(playing.indicators(), tick.indicators())
        assertNotEquals(playing.indicators(), tick.copy(buffering = true).indicators())
        assertNotEquals(playing.indicators(), tick.copy(error = "Stream stopped").indicators())
        assertNotEquals(playing.indicators(), tick.copy(subtitlesOff = false).indicators())
    }
}

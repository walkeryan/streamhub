package com.streamhub.tv.core.data

import com.streamhub.tv.core.data.api.withDevice
import com.streamhub.tv.core.data.model.PlaybackDevice
import com.streamhub.tv.core.data.model.PlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackDeviceTest {
    private val tv = PlaybackDevice(videoCodecs = listOf("h264"), audioCodecs = listOf("aac"))

    @Test fun aRequestForTheFileSaysWhatTheTvDecodes() {
        assertEquals(tv, withDevice(PlaybackRequest(id = "lib:1"), tv).device)
    }

    @Test fun notForTheConvertedFormAPreviewAnotherClientOrAnUnknownTv() {
        assertNull(withDevice(PlaybackRequest(id = "lib:1", preferHls = true), tv).device)
        assertNull(withDevice(PlaybackRequest(id = "ch:1", previewOnly = true), tv).device)
        assertNull(withDevice(PlaybackRequest(id = "lib:1", client = "web"), tv).device)
        assertNull(withDevice(PlaybackRequest(id = "lib:1"), null).device)
    }
}

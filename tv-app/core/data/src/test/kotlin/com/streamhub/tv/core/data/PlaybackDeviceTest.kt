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

    @Test fun theConvertedFormSaysWhatTheScreenShows() {
        val sdr = tv.copy(hdr = emptyList())
        assertEquals(sdr, withDevice(PlaybackRequest(id = "lib:1", preferHls = true), sdr).device)
    }

    @Test fun dolbyVisionProfilesAndAtmosGoWithTheRequest() {
        val dv = tv.copy(dolbyVisionProfiles = listOf(5, 8), atmos = true)
        assertEquals(dv, withDevice(PlaybackRequest(id = "lib:1"), dv).device)
    }

    @Test fun notForAPreviewAnotherClientOrAnUnknownTv() {
        assertNull(withDevice(PlaybackRequest(id = "ch:1", previewOnly = true), tv).device)
        assertNull(withDevice(PlaybackRequest(id = "lib:1", client = "web"), tv).device)
        assertNull(withDevice(PlaybackRequest(id = "lib:1"), null).device)
    }
}

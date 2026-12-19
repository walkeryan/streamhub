package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.api.StreamHubJson
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackDevice
import com.streamhub.tv.core.data.model.PlaybackMode
import com.streamhub.tv.core.data.model.PlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceGapsTest {
    private val file = PlaybackDescriptor(id = "lib:1", mode = PlaybackMode.DIRECT, tvCompatibleAvailable = true)

    @Test fun aFileTheTvCannotPlayIsConvertedBeforeItIsTried() {
        assertTrue(DeviceGaps.convertFirst(file.copy(deviceGaps = listOf("audio")), PlaybackRequest(id = "lib:1")))
    }

    @Test fun nothingChangesWhenTheTvCanPlayItOrTheServerCannotConvert() {
        assertFalse(DeviceGaps.convertFirst(file, PlaybackRequest(id = "lib:1")))
        assertFalse(DeviceGaps.convertFirst(file.copy(deviceGaps = listOf("audio"), tvCompatibleAvailable = false), PlaybackRequest(id = "lib:1")))
    }

    @Test fun theConvertedFormIsNeverAskedForAgain() {
        assertFalse(DeviceGaps.convertFirst(file.copy(deviceGaps = listOf("audio")), PlaybackRequest(id = "lib:1", preferHls = true)))
    }

    @Test fun onlyTenBitHevcTheTvCannotDecodeKeepsTheConvertedFormOffHevc() {
        assertTrue(DeviceGaps.hevcRefused(file.copy(deviceGaps = listOf("hevc_10bit"))))
        assertFalse(DeviceGaps.hevcRefused(file.copy(deviceGaps = listOf("dolby_vision", "audio"))))
    }

    @Test fun theGapsAreReadFromTheServersAnswer() {
        val d = StreamHubJson.decodeFromString(
            PlaybackDescriptor.serializer(),
            """{"id":"lib:1","mode":"direct","tv_compatible_available":true,"device_gaps":["dolby_vision","audio"]}""",
        )
        assertEquals(listOf("dolby_vision", "audio"), d.deviceGaps)
    }

    @Test fun theDeviceIsSentAsTheServerNamesIt() {
        val s = StreamHubJson.encodeToString(
            PlaybackRequest.serializer(),
            PlaybackRequest(id = "x", device = PlaybackDevice(videoCodecs = listOf("h264", "hevc"), hevcMain10 = false, audioCodecs = listOf("aac", "ac3"))),
        )
        assertTrue(s, s.contains("\"device\":{\"video_codecs\":[\"h264\",\"hevc\"],\"hevc_main10\":false,\"audio_codecs\":[\"aac\",\"ac3\"]"))
        assertFalse(StreamHubJson.encodeToString(PlaybackRequest.serializer(), PlaybackRequest(id = "x")).contains("\"device\""))
    }
}

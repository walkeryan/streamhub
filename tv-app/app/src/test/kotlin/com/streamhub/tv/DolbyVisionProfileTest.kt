package com.streamhub.tv

import android.media.MediaCodecInfo.CodecProfileLevel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DolbyVisionProfileTest {
    @Test fun eachProfileBitIsItsProfileNumber() {
        assertEquals(0, DeviceCapabilities.dolbyVisionProfile(CodecProfileLevel.DolbyVisionProfileDvavPer))
        assertEquals(4, DeviceCapabilities.dolbyVisionProfile(CodecProfileLevel.DolbyVisionProfileDvheDtr))
        assertEquals(5, DeviceCapabilities.dolbyVisionProfile(CodecProfileLevel.DolbyVisionProfileDvheStn))
        assertEquals(7, DeviceCapabilities.dolbyVisionProfile(CodecProfileLevel.DolbyVisionProfileDvheDtb))
        assertEquals(8, DeviceCapabilities.dolbyVisionProfile(CodecProfileLevel.DolbyVisionProfileDvheSt))
        assertEquals(9, DeviceCapabilities.dolbyVisionProfile(CodecProfileLevel.DolbyVisionProfileDvavSe))
    }

    @Test fun anythingElseIsNoProfile() {
        assertNull(DeviceCapabilities.dolbyVisionProfile(0))
        assertNull(DeviceCapabilities.dolbyVisionProfile(0x30))
        assertNull(DeviceCapabilities.dolbyVisionProfile(1 shl 12))
    }
}

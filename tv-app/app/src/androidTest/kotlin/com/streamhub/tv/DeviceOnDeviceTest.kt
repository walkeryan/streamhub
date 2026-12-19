package com.streamhub.tv

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The app opens on a fresh install, and says what it plays as the hub reads it. */
@RunWith(AndroidJUnit4::class)
class DeviceOnDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun theAppOpensOnAFreshInstallAndStaysOpen() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            // Long enough for the first screen to compose and the shell to start loading.
            Thread.sleep(5_000)
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
        }
    }

    @Test fun whatItPlaysIsReadFromTheDevice() {
        val device = checkNotNull(DeviceCapabilities.playbackDevice(context)) { "the device's decoders could not be read" }
        assertTrue("h264 in ${device.videoCodecs}", "h264" in device.videoCodecs)
        assertTrue("aac in ${device.audioCodecs}", "aac" in device.audioCodecs)
        val json = DeviceCapabilities.json(context)
        assertTrue(json, json.contains("\"host\":\"tv\""))
    }
}

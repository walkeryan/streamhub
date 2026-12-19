package com.streamhub.tv

import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
        val caps = Json.parseToJsonElement(DeviceCapabilities.json(context)).jsonObject
        assertEquals("tv", caps["host"]?.jsonPrimitive?.content)
        val video = caps["video_codecs"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
        // Every Android TV image decodes H.264; an empty list means the decoders could not be read.
        assertTrue("h264 in $video", "h264" in video)
    }
}

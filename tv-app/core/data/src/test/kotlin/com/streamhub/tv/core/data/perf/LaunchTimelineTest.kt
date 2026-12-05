package com.streamhub.tv.core.data.perf

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class LaunchTimelineTest {
    private var now = 0L
    private val lines = mutableListOf<String>()

    @Before fun setUp() {
        LaunchTimeline.cancel()
        LaunchTimeline.clock = { now }
        LaunchTimeline.log = { lines += it }
    }

    @After fun tearDown() {
        LaunchTimeline.cancel()
        LaunchTimeline.clock = { System.nanoTime() / 1_000_000 }
        LaunchTimeline.log = { }
    }

    @Test fun aRunLogsEveryStepOnceFromThePressToTheFirstFrame() {
        LaunchTimeline.begin("lib:a")
        now = 30; LaunchTimeline.mark("token")
        now = 200; LaunchTimeline.mark("options")
        now = 250; LaunchTimeline.mark("options") // a second time does not move it
        now = 640; LaunchTimeline.mark("resolved")
        now = 900
        val line = LaunchTimeline.finish()
        assertEquals("launch lib:a total=900ms token=+30 options=+200 resolved=+640 first_frame=+900", line)
        assertEquals(listOf(line), lines)
        assertEquals(line, LaunchTimeline.last)
        assertNull(LaunchTimeline.elapsed())
    }

    @Test fun marksOutsideARunCostNothingAndAFrameWithoutARunLogsNothing() {
        LaunchTimeline.mark("options")
        assertNull(LaunchTimeline.finish())
        assertEquals(emptyList<String>(), lines)
    }

    @Test fun aNewPressStartsAfreshAndACancelledRunNeverLogs() {
        LaunchTimeline.begin("lib:a"); now = 100; LaunchTimeline.mark("options")
        LaunchTimeline.begin("lib:b"); now = 150; LaunchTimeline.mark("resolved")
        assertEquals("launch lib:b total=50ms resolved=+50 first_frame=+50", LaunchTimeline.finish())
        LaunchTimeline.begin("lib:c"); LaunchTimeline.cancel(); now = 999
        assertNull(LaunchTimeline.finish())
    }

    @Test fun aRunThatNeverReachedAFrameIsDroppedWhenStale() {
        LaunchTimeline.begin("lib:a")
        now = LaunchTimeline.STALE_MS + 1
        LaunchTimeline.mark("resolved")
        assertNull(LaunchTimeline.elapsed())
        assertNull(LaunchTimeline.finish())
    }
}

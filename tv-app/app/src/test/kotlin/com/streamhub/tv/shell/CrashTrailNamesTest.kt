package com.streamhub.tv.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What a crash report says about the screen in front and about Android's reason for an ending. */
class CrashTrailNamesTest {
    @Test fun aWebScreenIsNamedByItsKindNeverByWhatItShows() {
        assertEquals("web:title", webScreenName("/title/tmdb%3Amovie%3A1581"))
        assertEquals("web:requests", webScreenName("/requests?mine=1"))
        assertEquals("web:room", webScreenName("/room/ABCD?start=1"))
        assertEquals("web:home", webScreenName("/"))
        assertEquals("web:home", webScreenName("/?who=1"))
        assertEquals("web:home", webScreenName(null))
    }

    @Test fun aFirstWordThatCouldBeSomeonesTextIsNotPassedOn() {
        assertEquals("web:other", webScreenName("/a title with spaces/1"))
        assertEquals("web:other", webScreenName("/" + "x".repeat(40)))
        assertEquals("web:other", webScreenName("/tmdb%3Amovie%3A1"))
    }

    @Test fun endingsNoExceptionHandlerSeesAreReported() {
        assertEquals("CRASH_NATIVE", exitReasonToReport(5, inFront = false))
        assertEquals("ANR", exitReasonToReport(6, inFront = true))
        assertEquals("LOW_MEMORY", exitReasonToReport(3, inFront = true))
    }

    @Test fun ordinaryEndingsAndAJavaCrashAlreadyWrittenAreNot() {
        assertNull("a Java crash has its own report, with a stack", exitReasonToReport(4, inFront = true))
        assertNull("Android ends apps in the background all the time", exitReasonToReport(3, inFront = false))
        assertNull("the person closed it", exitReasonToReport(10, inFront = true))
        assertNull(exitReasonToReport(1, inFront = true))
    }
}

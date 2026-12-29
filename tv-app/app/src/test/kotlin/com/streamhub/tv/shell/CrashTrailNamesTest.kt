package com.streamhub.tv.shell

import com.streamhub.tv.feature.browse.Dest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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

    @Test fun aNativeScreenIsNamedByItsKindInWordsTheReleaseBuildCannotRename() {
        assertEquals("native:Title", nativeScreenName(Dest.Title("tmdb:movie:1581")))
        assertEquals("native:Home", nativeScreenName(Dest.Home()))
        assertEquals("native:Person", nativeScreenName(Dest.Person("42", "Someone Famous")))
        assertEquals("native:Library", nativeScreenName(Dest.Library("lib:1", "Films")))
        assertEquals("native:Live", nativeScreenName(Dest.Live))
        assertEquals("native:Settings", nativeScreenName(Dest.Settings("profile")))
        assertEquals("native:MyList", nativeScreenName(Dest.MyList()))
        assertEquals("native:Requests", nativeScreenName(Dest.Requests()))
    }

    @Test fun anEndingFromBeforeThisBuildWasInstalledIsNotReportedAsThisBuilds() {
        // 1.13.x crashed in native code at 1000; 1.14.1 was installed at 2000. Android still remembers
        // the ending and does not say which build it was. Before, the first start of 1.14.1 sent it as
        // "TV app exit in 1.14.1".
        assertFalse(exitIsThisBuilds(atMs = 1_000, reportedUpToMs = 0, installedAtMs = 2_000))
        assertTrue(exitIsThisBuilds(atMs = 3_000, reportedUpToMs = 0, installedAtMs = 2_000))
        assertFalse("each ending is reported once", exitIsThisBuilds(atMs = 3_000, reportedUpToMs = 3_000, installedAtMs = 2_000))
        assertTrue("install time not known: nothing is held back", exitIsThisBuilds(atMs = 3_000, reportedUpToMs = 0, installedAtMs = 0))
    }
}

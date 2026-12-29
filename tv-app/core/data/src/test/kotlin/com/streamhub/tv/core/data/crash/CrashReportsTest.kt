package com.streamhub.tv.core.data.crash

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.Instant

/** Crash reports: what is written, what is taken out of it, and when a report is sent or kept. */
class CrashReportsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun report(error: Throwable = IllegalStateException("boom")) =
        crashReport("crash", error, "main", "1.14.1", 60, at = Instant.parse("2026-12-29T22:18:56Z"), screen = "web:title", device = "TV", android = 34)

    @Test fun aReportSaysWhereTheCodeFailed() {
        val r = report(IllegalArgumentException("Key \"lib:movie:1\" was already used"))
        assertEquals("crash", r.kind)
        assertEquals("1.14.1", r.appVersion)
        assertEquals(60, r.versionCode)
        assertEquals("2026-12-29T22:18:56Z", r.at)
        assertEquals("main", r.thread)
        assertEquals("java.lang.IllegalArgumentException", r.exception)
        assertEquals("Key \"lib:movie:1\" was already used", r.message)
        assertTrue(r.stack!!.contains("CrashReportsTest"))
        assertEquals("web:title", r.screen)
    }

    @Test fun tokensAndQueriesNeverLeaveTheTv() {
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.c2lnbmF0dXJlc2lnbmF0dXJl"
        val r = report(RuntimeException("GET http://user:pw@hub.example:8787/api/v1/stream/x.m3u8?token=abc123secret&t=5#frag failed; Authorization: Bearer $jwt; refresh_token=\"r3fr3sh-value\" raw $jwt"))
        val text = r.message + "\n" + r.stack
        assertFalse(text, text.contains("abc123secret"))
        assertFalse(text, text.contains(jwt))
        assertFalse(text, text.contains("r3fr3sh-value"))
        assertFalse(text, text.contains("user:pw"))
        assertFalse(text, text.contains("t=5"))
        // What helps to read the report stays: the host and the path.
        assertTrue(text, text.contains("http://hub.example:8787/api/v1/stream/x.m3u8?***"))
    }

    @Test fun aLongTextIsCut() {
        val r = report(RuntimeException("x ".repeat(5_000)))
        assertTrue(r.message!!.length <= MESSAGE_MAX)
        assertTrue(r.stack!!.length <= STACK_MAX)
    }

    @Test fun aReportIsWrittenAndReadBackAndOnlyTheNewestFewAreKept() {
        val store = CrashReportStore(tmp.newFolder("crash"), keep = 3)
        repeat(5) { store.write(report(IllegalStateException("n$it"))); Thread.sleep(2) }
        assertEquals(listOf("n2", "n3", "n4"), store.pending().map { it.second.message })
    }

    @Test fun aFileThatCannotBeReadIsDropped() {
        val dir = tmp.newFolder("crash")
        java.io.File(dir, "1-bad.json").writeText("{not json")
        val store = CrashReportStore(dir)
        assertTrue(store.pending().isEmpty())
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun sentReportsGoAndAReportThatMustWaitStaysWithEveryLaterOne() = runBlocking {
        val store = CrashReportStore(tmp.newFolder("crash"))
        listOf("a", "b", "c").forEach { store.write(report(IllegalStateException(it))); Thread.sleep(2) }
        val posted = ArrayList<String?>()
        val sent = sendCrashReports(store) { r -> posted += r.message; if (r.message == "b") CrashSent.Later else CrashSent.Done }
        assertEquals(1, sent)
        assertEquals(listOf("a", "b"), posted)
        assertEquals(listOf("b", "c"), store.pending().map { it.second.message })
    }

    @Test fun aSendThatThrowsKeepsTheReport() = runBlocking {
        val store = CrashReportStore(tmp.newFolder("crash"))
        store.write(report())
        assertEquals(0, sendCrashReports(store) { throw java.io.IOException("offline") })
        assertEquals(1, store.pending().size)
    }

    @Test fun anUncaughtExceptionIsWrittenBeforeTheAppEndsAsBefore() {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        try {
            var passedOn: Throwable? = null
            Thread.setDefaultUncaughtExceptionHandler { _, e -> passedOn = e }
            CrashTrail.screen = "native:Title"
            CrashReports.install(tmp.newFolder("crash"), "1.14.1", 60, "TV", 34)
            val t = Thread({ throw IllegalStateException("FocusRequester is not initialized") }, "worker-1")
            t.start(); t.join()
            val written = CrashReports.pendingStore!!.pending().single().second
            assertEquals("crash", written.kind)
            assertEquals("worker-1", written.thread)
            assertEquals("java.lang.IllegalStateException", written.exception)
            assertEquals("native:Title", written.screen)
            // The handler that was there before still gets the exception: the app ends as usual.
            assertNotNull(passedOn)
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
            CrashTrail.screen = null
        }
    }

    @Test fun aBackgroundJobThatFailsIsWrittenDownAndStopsNothing() = runBlocking {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        try {
            var reachedDefaultHandler = false
            Thread.setDefaultUncaughtExceptionHandler { _, _ -> reachedDefaultHandler = true }
            CrashReports.install(tmp.newFolder("crash"), "1.14.1", 60, null, null, catchUncaught = false)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + BackgroundFailures)
            val failing = scope.launch { throw IllegalStateException("row gone") }
            var otherRan = false
            val other = scope.launch { otherRan = true }
            joinAll(failing, other)
            assertFalse("the exception must not reach the handler that ends the app", reachedDefaultHandler)
            assertTrue(otherRan)
            val written = CrashReports.pendingStore!!.pending().single().second
            assertEquals("background", written.kind)
            assertEquals("row gone", written.message)
        } finally { Thread.setDefaultUncaughtExceptionHandler(before) }
    }

    @Test fun aFailingLoopWritesOnlyAFewReports() {
        CrashReports.install(tmp.newFolder("crash"), "1.14.1", 60, null, null, catchUncaught = false)
        repeat(50) { CrashReports.record("background", IllegalStateException("again")) }
        assertEquals(5, CrashReports.pendingStore!!.pending().size)
    }

    @Test fun androidsOwnAccountOfAnEndingIsAReportWithoutAStack() {
        val r = exitReport("CRASH_NATIVE", "crash in tid 1 at https://hub.example/x?token=abc", 1_798_582_736_000, "1.14.1", 60)
        assertEquals("exit", r.kind)
        assertEquals("CRASH_NATIVE", r.exception)
        assertNull(r.stack)
        assertFalse(r.message!!.contains("abc"))
    }
}

class CrashSentTest {
    @Test fun aTakenReportAndOneTheServerWillNeverTakeGo() {
        listOf(204, 200, 404, 413, 422, 400).forEach { assertEquals("$it", CrashSent.Done, crashSentFor(it)) }
    }

    @Test fun notSignedInTooManyOrAServerFaultWait() {
        listOf(401, 403, 408, 429, 500, 502, 503).forEach { assertEquals("$it", CrashSent.Later, crashSentFor(it)) }
    }
}

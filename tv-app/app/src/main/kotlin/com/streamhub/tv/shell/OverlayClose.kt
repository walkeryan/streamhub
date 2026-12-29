package com.streamhub.tv.shell

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The web app steps back and native browsing shows again, in the right order.
 *
 * "Who's watching?" may have handed this TV to someone else while the web app was in front. So
 * [adopt] takes the web app's person first (at most [waitMs]) and only then [show] puts native
 * browsing in front; its first frames and first requests are that person's.
 *
 * During that short wait the web app may ask to be in front again (the next person has a disclaimer
 * to accept: the page says "not in front" for a moment and "in front" again as soon as the server
 * has answered). [keep] is called then, and the close that was waiting does not happen. Before, the
 * close looked at the overlay's value, which was the same again, and hid the page that had just asked.
 *
 * Everything here runs on the main thread.
 */
class OverlayClose(
    private val scope: CoroutineScope,
    private val waitMs: Long,
    /** Takes the web app's person as this TV's; returns when that is done. */
    private val adopt: suspend () -> Unit,
    /** The same, not waited for: used when [adopt] ran out of time or was not waited for at all. */
    private val adoptLater: () -> Unit,
    /** Native browsing in front. */
    private val show: () -> Unit,
) {
    private var waiting: Job? = null

    /** A close is waiting for the web app's person. */
    val pending: Boolean get() = waiting?.isActive == true

    /** The web app is done: native browsing shows once the web app's person is known. A second call while one waits changes nothing. */
    fun close() {
        if (pending) return
        waiting = scope.launch {
            val adopted = withTimeoutOrNull(waitMs) { adopt() } != null
            waiting = null
            show()
            if (!adopted) adoptLater()
        }
    }

    /** Native browsing in front at once (Back at the bottom, a page that is not up); the person is taken after. */
    fun closeNow() {
        drop()
        show()
        adoptLater()
    }

    /** The web app is wanted in front (again, or for another page): a close that was waiting is called off. */
    fun keep() {
        if (!pending) return
        drop()
        // The wait was cut short; who is watching is still taken, without holding anything up.
        adoptLater()
    }

    private fun drop() { waiting?.cancel(); waiting = null }
}

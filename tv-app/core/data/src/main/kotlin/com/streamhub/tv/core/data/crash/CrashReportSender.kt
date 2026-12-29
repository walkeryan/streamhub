package com.streamhub.tv.core.data.crash

import com.streamhub.tv.core.data.api.ApiException
import com.streamhub.tv.core.data.api.StreamHubApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the server's answer to a report means for the file. 401 and 403 (nobody signed in yet), 429
 * (too many) and every server or network failure keep it for the next start. Any other refusal (a
 * server too old to have the route, a report it will never take) drops it, so it is not sent for ever.
 */
fun crashSentFor(status: Int): CrashSent = when {
    status in 200..299 -> CrashSent.Done
    status == 401 || status == 403 || status == 408 || status == 429 || status >= 500 -> CrashSent.Later
    else -> CrashSent.Done
}

/** Sends the reports written before this start, once someone is signed in. */
@Singleton
class CrashReportSender @Inject constructor(private val api: StreamHubApi) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + BackgroundFailures)
    private var job: Job? = null

    /** Called when the app is up for a person. Does nothing when nothing waits or a send is under way. */
    @Synchronized fun sendSoon() {
        val store = CrashReports.pendingStore ?: return
        if (job?.isActive == true) return
        job = scope.launch {
            sendCrashReports(store) { report ->
                try { api.reportTvCrash(report); CrashSent.Done }
                catch (e: ApiException) { crashSentFor(e.status) }
            }
        }
    }
}

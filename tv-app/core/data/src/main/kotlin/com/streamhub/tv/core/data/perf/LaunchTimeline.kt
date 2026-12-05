package com.streamhub.tv.core.data.perf

/**
 * How long a press of Play takes to reach the first frame, phase by phase. The press (the bridge's
 * `play()`, a cast `load`, Up next) [begin]s a run; every step on the way [mark]s itself once; the
 * first rendered frame [finish]es the run and logs one line under [TAG]:
 *
 *     launch lib:abc total=812ms token=+31 options=+204 resolved=+655 start_activity=+661 activity_create=+702 … first_frame=+812
 *
 * Read it with `adb logcat -s StreamHubLaunch`. A mark outside a run is ignored, so the marks cost
 * nothing on paths that are not a launch (a zap, a retry). Process-wide because one launch crosses the
 * shell, the coordinator and the player activity. Times are the monotonic clock ([clock], swappable in tests).
 */
object LaunchTimeline {
    const val TAG = "StreamHubLaunch"
    /** A run that never reached a frame (a refusal, Back during loading) is dropped after this long. */
    const val STALE_MS = 120_000L

    @Volatile var clock: () -> Long = { System.nanoTime() / 1_000_000 }
    @Volatile var log: (String) -> Unit = { line -> runCatching { android.util.Log.i(TAG, line) } }

    private var label: String? = null
    private var startedAt = 0L
    private val marks = LinkedHashMap<String, Long>()
    /** The last finished run's line, for tests and the bench. */
    @Volatile var last: String? = null
        private set

    @Synchronized fun begin(what: String) {
        label = what
        startedAt = clock()
        marks.clear()
        marks["intent"] = 0
    }

    /** Records [step] once per run (the first time it happens counts). */
    @Synchronized fun mark(step: String) {
        if (label == null) return
        val at = clock() - startedAt
        if (at > STALE_MS) { label = null; marks.clear(); return }
        marks.putIfAbsent(step, at)
    }

    /** Elapsed time of the current run, or null outside one. */
    @Synchronized fun elapsed(): Long? = if (label == null) null else clock() - startedAt

    /** Ends the run at [step] and logs it; null when no run was going on. */
    @Synchronized fun finish(step: String = "first_frame"): String? {
        val what = label ?: return null
        mark(step)
        if (label == null) return null
        val total = marks[step] ?: return null
        val line = "launch $what total=${total}ms " + marks.entries.filter { it.key != "intent" }.joinToString(" ") { "${it.key}=+${it.value}" }
        label = null
        marks.clear()
        last = line
        log(line)
        return line
    }

    @Synchronized fun cancel() { label = null; marks.clear() }
}

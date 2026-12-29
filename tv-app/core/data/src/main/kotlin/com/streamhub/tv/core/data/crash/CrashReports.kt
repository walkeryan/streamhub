package com.streamhub.tv.core.data.crash

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.Instant

/**
 * What the TV app writes down when it stops by itself, and sends to its server the next time it
 * starts (POST /app/tv/crash). It says where the code failed. It holds no token, no address with a
 * query, and nothing a person typed or watched.
 */
@Serializable
data class CrashReport(
    /** `crash`: the app stopped. `background`: a background job failed and the app went on. `page_restart`: the hidden web page was started again. `exit`: Android ended the app (see [exitReport]). */
    val kind: String,
    @SerialName("app_version") val appVersion: String,
    @SerialName("version_code") val versionCode: Int,
    /** When it happened (ISO 8601, UTC). */
    val at: String,
    val thread: String? = null,
    /** The exception's class name. */
    val exception: String,
    val message: String? = null,
    val stack: String? = null,
    /** The kind of screen that was in front (see [CrashTrail]); never a title or an address. */
    val screen: String? = null,
    val device: String? = null,
    val android: Int? = null,
)

/** The screen in front, kept so a report can say where the person was. Only a kind of screen, such as `native:Title` or `web:title`. */
object CrashTrail {
    @Volatile var screen: String? = null
}

private val URL_RE = Regex("""\b([a-zA-Z][a-zA-Z0-9+.-]*://)([^\s/?#"'<>]*)([^\s?#"'<>]*)(\?[^\s#"'<>]*)?(#[^\s"'<>]*)?""")
private val BEARER_RE = Regex("""(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=-]{8,}""")
private val NAMED_RE = Regex("""(?i)\b(password|passwd|pin|token|access_token|refresh_token|member_token|api_key|apikey|secret|authorization|access|refresh)(["']?\s*[=:]\s*["']?)[^\s&"',;}]+""")
private val JWT_RE = Regex("""\beyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{6,}\b""")
private val LONG_SECRET_RE = Regex("""\b[A-Za-z0-9_-]{40,}\b""")

/**
 * [text] without what must not leave the TV: an address keeps its host and path but loses its sign-in
 * part and its query, and anything that looks like a token or password is replaced by `***`.
 */
fun scrubCrashText(text: String): String {
    var out = URL_RE.replace(text) { m -> m.groupValues[1] + m.groupValues[2].substringAfterLast('@') + m.groupValues[3] + if (m.groupValues[4].isNotEmpty()) "?***" else "" }
    out = BEARER_RE.replace(out) { it.groupValues[1] + " ***" }
    out = NAMED_RE.replace(out) { it.groupValues[1] + it.groupValues[2] + "***" }
    out = JWT_RE.replace(out, "***")
    return LONG_SECRET_RE.replace(out, "***")
}

internal fun clip(text: String, max: Int): String = if (text.length <= max) text else text.take(max - 1) + "…"

/** Builds the report for [error]. Every text is scrubbed ([scrubCrashText]) and cut to what the server takes. */
fun crashReport(
    kind: String, error: Throwable, thread: String?, appVersion: String, versionCode: Int,
    at: Instant = Instant.now(), screen: String? = CrashTrail.screen, device: String? = null, android: Int? = null,
): CrashReport {
    val trace = StringWriter().also { runCatching { error.printStackTrace(PrintWriter(it)) } }.toString()
    return CrashReport(
        kind = kind, appVersion = clip(appVersion, 32), versionCode = versionCode, at = at.toString(),
        thread = thread?.let { clip(scrubCrashText(it), 100) },
        exception = clip(error.javaClass.name, 200),
        message = error.message?.let { clip(scrubCrashText(it), MESSAGE_MAX) },
        stack = clip(scrubCrashText(trace), STACK_MAX),
        screen = screen?.let { clip(it, 100) }, device = device?.let { clip(it, 100) }, android = android,
    )
}

/** Why Android ended the app, as it tells it on the next start (ApplicationExitInfo), for the endings no exception handler sees. */
fun exitReport(
    reason: String, description: String?, atMs: Long, appVersion: String, versionCode: Int, device: String? = null, android: Int? = null,
): CrashReport = CrashReport(
    kind = "exit", appVersion = clip(appVersion, 32), versionCode = versionCode, at = Instant.ofEpochMilli(atMs).toString(),
    exception = clip(reason, 200), message = description?.let { clip(scrubCrashText(it), MESSAGE_MAX) },
    device = device?.let { clip(it, 100) }, android = android,
)

const val MESSAGE_MAX = 1_000
const val STACK_MAX = 12_000

/**
 * Reports waiting to be sent, one small file each in the app's private storage. Writing is plain
 * blocking file work: it runs inside the uncaught-exception handler, where nothing else can be trusted.
 * At most [keep] reports wait; the oldest go first.
 */
class CrashReportStore(private val dir: File, private val keep: Int = 5) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    @Synchronized fun write(report: CrashReport): File? = runCatching {
        dir.mkdirs()
        val file = File(dir, "${System.currentTimeMillis()}-${System.nanoTime().toString(36)}.json")
        file.writeText(json.encodeToString(CrashReport.serializer(), report))
        files().dropLast(keep).forEach { it.delete() }
        file
    }.getOrNull()

    /** Oldest first. A file that cannot be read is deleted. */
    @Synchronized fun pending(): List<Pair<File, CrashReport>> = files().mapNotNull { f ->
        runCatching { f to json.decodeFromString(CrashReport.serializer(), f.readText()) }.getOrElse { f.delete(); null }
    }

    @Synchronized fun delete(file: File) { file.delete() }

    private fun files(): List<File> = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") }?.sortedBy { it.name }.orEmpty()
}

/** What the server said to one report. */
enum class CrashSent {
    /** Taken, or refused for good (the server will never take it): the file goes. */
    Done,
    /** Not now (no sign-in, no network, too many): the file waits for the next start. */
    Later,
}

/** Sends every waiting report with [post], oldest first, and stops at the first that has to wait. Returns how many went. */
suspend fun sendCrashReports(store: CrashReportStore, post: suspend (CrashReport) -> CrashSent): Int {
    var sent = 0
    for ((file, report) in store.pending()) {
        val result = try { post(report) } catch (e: CancellationException) { throw e } catch (_: Exception) { CrashSent.Later }
        if (result == CrashSent.Later) break
        store.delete(file)
        sent++
    }
    return sent
}

/**
 * The app's crash reporting. [install] is called once when the app starts. After that an uncaught
 * exception is written to a file before the app stops as it always did, and [record] writes a report
 * for a failure the app got over.
 */
object CrashReports {
    @Volatile private var store: CrashReportStore? = null
    @Volatile private var appVersion = "?"
    @Volatile private var versionCode = 0
    @Volatile private var device: String? = null
    @Volatile private var android: Int? = null
    /** No more than this many reports of failures the app got over, per start: a failing loop must not fill the storage. */
    private val recorded = java.util.concurrent.atomic.AtomicInteger(0)
    private const val RECORD_MAX = 5

    val pendingStore: CrashReportStore? get() = store

    fun install(dir: File, appVersion: String, versionCode: Int, device: String?, android: Int?, catchUncaught: Boolean = true) {
        store = CrashReportStore(dir)
        this.appVersion = appVersion; this.versionCode = versionCode; this.device = device; this.android = android
        recorded.set(0)
        if (!catchUncaught) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Nothing here may throw: the app must still end the way Android expects.
            runCatching { store?.write(crashReport("crash", error, thread.name, this.appVersion, this.versionCode, device = this.device, android = this.android)) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** A failure the app got over ([kind] `background` or `page_restart`): written like a crash, and the app goes on. */
    fun record(kind: String, error: Throwable, thread: String? = Thread.currentThread().name) {
        if (recorded.incrementAndGet() > RECORD_MAX) return
        runCatching { store?.write(crashReport(kind, error, thread, appVersion, versionCode, device = device, android = android)) }
    }

    /** Android's own account of how the app ended last time (see [exitReport]). */
    fun recordExit(reason: String, description: String?, atMs: Long) {
        runCatching { store?.write(exitReport(reason, description, atMs, appVersion, versionCode, device, android)) }
    }
}

/**
 * For the app's long-lived background jobs (the launcher's Watch Next row, fetching ahead of Play,
 * who is signed in). Without a handler, one exception that slips out of such a job stops the whole
 * app. With this one the job ends, the failure is written down for the next report, and the app goes on.
 */
val BackgroundFailures = CoroutineExceptionHandler { _, error -> CrashReports.record("background", error) }

/** A marker exception for reports that are not about an exception (the hidden web page was started again). */
class ShellEvent(message: String) : RuntimeException(message)

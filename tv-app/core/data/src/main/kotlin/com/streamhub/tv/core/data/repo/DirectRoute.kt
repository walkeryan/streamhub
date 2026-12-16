package com.streamhub.tv.core.data.repo

import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.auth.normalizeServerUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Where the player fetches video from right now. The server the TV is paired with may sit behind a
 * tunnel that is slow for video; the hub can also be reached at a direct address (the home network,
 * a forwarded port). [serverOrigin] is the paired server, [directOrigin] an address that has proved
 * to be that same server.
 */
data class DirectStream(val serverOrigin: String, val directOrigin: String)

/**
 * The route in use, read by the player's HTTP source on its loading thread. Process-wide because a
 * player engine is built before anything is injected into it.
 */
object DirectStreams {
    @Volatile var route: DirectStream? = null

    /** Called by the player when the direct address stopped answering: video goes back to the server. */
    @Volatile var onFailure: ((DirectStream) -> Unit)? = null

    /** [url] on the direct address when it is a stream of the paired server; else [url] as it is. */
    fun rewrite(url: String): String = route?.let { directUrl(url, it) } ?: url

    fun failed(route: DirectStream) {
        if (this.route == route) this.route = null
        onFailure?.invoke(route)
    }
}

private const val STREAM_PATH = "/api/v1/stream/"

/** Only the hub's own stream addresses move: nothing else carries a token meant for that server. */
fun directUrl(url: String, route: DirectStream): String {
    val prefix = route.serverOrigin + STREAM_PATH
    return if (url.startsWith(prefix, ignoreCase = true)) route.directOrigin + url.substring(route.serverOrigin.length) else url
}

/** The answer a server holding [probeKeyHex] gives to [nonce]: hex HMAC-SHA256 (hub: Crypto.probe_answer). */
fun probeAnswer(probeKeyHex: String, nonce: String): String? = runCatching {
    val key = probeKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
        .doFinal(nonce.toByteArray()).joinToString("") { "%02x".format(it) }
}.getOrNull()

/** Asks [origin] to answer [nonce]; null when it does not answer in time or not as a hub does. */
typealias DirectProbe = suspend (origin: String, nonce: String) -> String?

/** What the paired server says to try; null from a server that has no such thing, or when it cannot be asked. */
private suspend fun told(api: StreamHubApi): Pair<List<String>, String>? =
    try { api.connections().let { it.direct to it.probeKey } } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }

private suspend fun httpProbe(origin: String, nonce: String): String? = withContext(Dispatchers.IO) {
    runCatching {
        val c = URL("$origin/api/v1/direct/probe?nonce=$nonce").openConnection() as HttpURLConnection
        try {
            c.connectTimeout = DirectRoute.PROBE_TIMEOUT_MS
            c.readTimeout = DirectRoute.PROBE_TIMEOUT_MS
            c.instanceFollowRedirects = false
            if (c.responseCode != 200) return@runCatching null
            val body = c.inputStream.use { it.readNBytesCompat(4096) }
            Json.parseToJsonElement(body).jsonObject["answer"]?.jsonPrimitive?.content
        } finally { c.disconnect() }
    }.getOrNull()
}

private fun java.io.InputStream.readNBytesCompat(limit: Int): String {
    val buffer = ByteArray(limit)
    var n = 0
    while (n < limit) { val r = read(buffer, n, limit - n); if (r < 0) break; n += r }
    return String(buffer, 0, n)
}

/**
 * Finds the direct address to use (GET /connections, then /direct/probe on each in order) and keeps
 * [DirectStreams] in step. An address is used only after it has answered a nonce of ours under the
 * key the paired server gave, so a stream token never goes to some other machine that happens to sit
 * at that address on another network. Nothing here can fail playback: without a proven address the
 * player fetches from the paired server as it always has.
 */
@Singleton
class DirectRoute internal constructor(
    private val connections: suspend () -> Pair<List<String>, String>?,
    private val serverUrl: suspend () -> String?,
    private val probe: DirectProbe,
    private val now: () -> Long,
    private val scope: CoroutineScope,
) {
    @Inject constructor(api: StreamHubApi, sessions: SessionStore) : this(
        { told(api) },
        { sessions.current().serverUrl },
        { origin, nonce -> httpProbe(origin, nonce) },
        { System.currentTimeMillis() },
        CoroutineScope(SupervisorJob() + Dispatchers.Default),
    )

    private val random = SecureRandom()
    @Volatile private var checkedAt = Long.MIN_VALUE
    private var running: Job? = null

    init { DirectStreams.onFailure = { checkedAt = now() - FRESH_MS + RETRY_AFTER_FAILURE_MS } }

    /** Looks again unless it has looked lately. Returns at once; [settle] waits for the answer. */
    @Synchronized
    fun refreshSoon() {
        if (running?.isActive == true) return
        if (checkedAt != Long.MIN_VALUE && now() - checkedAt < FRESH_MS) return
        running = scope.launch { refresh() }
    }

    /** Before the first play: gives a look already under way a moment, so that play is direct too. */
    suspend fun settle() {
        refreshSoon()
        val job = synchronized(this) { running } ?: return
        withTimeoutOrNull(SETTLE_MS) { job.join() }
    }

    internal suspend fun refresh() {
        val server = serverUrl()?.takeIf { it.isNotBlank() }?.let(::normalizeServerUrl)
        val told = if (server == null) null else connections()
        var found: DirectStream? = null
        if (server != null && told != null) {
            for (candidate in told.first.take(MAX_CANDIDATES)) {
                val origin = candidate.trim().trimEnd('/')
                if (origin.isEmpty() || origin.equals(server, ignoreCase = true)) continue
                val nonce = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
                val expected = probeAnswer(told.second, nonce) ?: break
                val answer = withTimeoutOrNull(PROBE_TIMEOUT_MS * 2L) { probe(origin, nonce) }
                if (answer != null && answer.equals(expected, ignoreCase = true)) { found = DirectStream(server, origin); break }
            }
        }
        DirectStreams.route = found
        checkedAt = now()
    }

    /** Another server or profile: what was proved for the last one no longer holds. */
    fun clear() { DirectStreams.route = null; checkedAt = Long.MIN_VALUE }

    companion object {
        const val PROBE_TIMEOUT_MS = 1_500
        const val SETTLE_MS = 2_000L
        /** A TV does not move between networks often; a failed fetch asks again sooner. */
        const val FRESH_MS = 5 * 60_000L
        const val RETRY_AFTER_FAILURE_MS = 30_000L
        const val MAX_CANDIDATES = 4
    }
}

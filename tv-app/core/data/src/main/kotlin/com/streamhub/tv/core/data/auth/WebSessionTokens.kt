package com.streamhub.tv.core.data.auth

import com.streamhub.tv.core.data.api.StreamHubJson
import com.streamhub.tv.core.data.model.Profile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** What the web app answered when the TV asked for a current access token: the token and whose it is. */
data class WebToken(val access: String, val profile: Profile) {
    override fun toString(): String = "WebToken(access=[REDACTED], profile=${profile.id})"
}

/** Where the HTTP client gets an access token once the web app owns the session. */
interface AccessTokenSource {
    /**
     * A current access token, or null when there is none (the web app is signed out or not loaded).
     * [rejected] is the token the server just refused: the web app refreshes when it still holds that
     * one (or its own has expired) and otherwise answers with what it holds.
     */
    suspend fun currentAccessToken(rejected: String?): String?
}

/** What [shellEntry] decides the shell shows on start. */
enum class ShellEntry {
    /** No server, or no session: the native pairing screens. */
    Pair,
    /** A pair the TV holds (a pairing just made, or an install from before the shell): written into the web app first. */
    Seed,
    /** The web app holds the session. */
    Web,
}

fun shellEntry(s: Session): ShellEntry = when {
    s.serverUrl.isNullOrBlank() -> ShellEntry.Pair
    !s.refreshToken.isNullOrBlank() && s.profile != null -> ShellEntry.Seed
    s.webOwned && s.profile != null -> ShellEntry.Web
    else -> ShellEntry.Pair
}

/**
 * The session after the pair [expected] held was seeded into the web app: no refresh token, owned by
 * the web app, the same identity (a legacy session without a generation gets the one derived from
 * its refresh token, so everything bound to it carries on). Null when [current] is no longer that pair.
 */
fun handedOverSession(expected: Session, current: Session): Session? {
    if (expected.refreshToken.isNullOrBlank() || expected.refreshToken != current.refreshToken || expected.serverUrl != current.serverUrl) return null
    return current.copy(refreshToken = null, webOwned = true, generation = switchSessionGeneration(current))
}

/**
 * The session after the web app answered [token]. Only a session the web app owns takes one. The
 * same person keeps the session's identity (progress reports and stream leases carry on); another
 * person (switched in the web app) is a new session, so nothing bound to the previous one continues.
 */
fun adoptedWebSession(current: Session, token: WebToken, newGeneration: () -> String): Session? {
    if (!current.webOwned || current.serverUrl.isNullOrBlank()) return null
    val generation = if (current.profile?.id == token.profile.id) current.generation ?: newGeneration() else newGeneration()
    return current.copy(accessToken = token.access, profile = token.profile, generation = generation)
}

/** An access token as the bridge may carry it: printable ASCII without spaces, of a sane length. */
internal fun plausibleToken(value: String): Boolean = value.length in 8..8192 && value.all { it in '!'..'~' }

/**
 * Reads the web app's answer to a token request: `{"access": "…", "profile": {…}}`, or `null` when
 * it has no session. Anything else (a wrong type, a missing person, a token with spaces) is null too.
 */
fun parseWebToken(json: String?): WebToken? {
    if (json == null || json.length > 65_536) return null
    val root = runCatching { StreamHubJson.parseToJsonElement(json) }.getOrNull() ?: return null
    if (root is JsonNull || root !is JsonObject) return null
    val access = (root["access"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    if (!plausibleToken(access)) return null
    val profileJson = root["profile"] as? JsonObject ?: return null
    val profile = runCatching { StreamHubJson.decodeFromJsonElement(Profile.serializer(), profileJson.jsonObject) }.getOrNull() ?: return null
    if (profile.id.isBlank() || profile.id.length > 256) return null
    return WebToken(access, profile)
}

/** How a token request ended: the page [Answered] (null: it has no session), or it stayed [Silent]. */
sealed interface PageAnswer {
    data class Answered(val token: WebToken?) : PageAnswer
    /** No page to ask, it did not answer in time, or it went away meanwhile. */
    data object Silent : PageAnswer
}

/**
 * The page answered a token request with the very token the server had just refused: it could not
 * renew it (its own request failed, or it is not running properly). That is no answer; the TV's own
 * credential is tried instead, as when the page says nothing.
 */
fun pageCouldNotRenew(answer: WebToken, rejected: String?): Boolean = rejected != null && answer.access == rejected

/**
 * Native → web token requests. The shell [attach]es a channel that asks the page (it calls
 * `window.streamhubShell.token(id, rejected)`); the page answers through the bridge with the same
 * id, which [deliver] matches to the waiting request. Ids are random and single-use, so only an
 * answer to a question this TV asked is taken.
 */
@Singleton
class WebTokenBroker internal constructor(private val timeoutMs: Long) {
    @Inject constructor() : this(TIMEOUT_MS)

    private val pending = ConcurrentHashMap<String, CompletableDeferred<PageAnswer>>()
    @Volatile private var channel: ((id: String, rejected: String?) -> Boolean)? = null
    /**
     * Told when the page took [UNRESPONSIVE_AFTER] questions in a row and answered none of them in time:
     * it is loaded but not running (Android freezes a hidden page's process, and one that does not
     * thaw leaves every native screen refused). The shell restarts the page. Called on the asker's thread.
     */
    @Volatile var onUnresponsive: (() -> Unit)? = null
    private val unanswered = java.util.concurrent.atomic.AtomicInteger(0)
    /** Questions that wait for a page that is still starting; each is completed when it is put to the page. */
    private val parked = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /**
     * Question [id] waits for a page that is still starting (the shell asks it once the page is up).
     * The shell calls this before it keeps the question, so [put] always comes after. While it waits,
     * the page does not have it: running out of time here is not a page that fails to answer.
     * Before this, two such waits ended the page's process while it was only loading.
     */
    fun park(id: String) { if (pending.containsKey(id)) parked.putIfAbsent(id, CompletableDeferred()) }
    /**
     * Question [id] has now been put to the page. Its time to answer starts here, not when the
     * question was asked: a page that took 14 seconds to start had one second left to answer, missed
     * it, and was ended although it had just come up.
     */
    fun put(id: String) { parked[id]?.complete(Unit) }
    private val random = SecureRandom()

    /** [ask] sends the request to the page; false when there is no page to ask. */
    fun attach(ask: (id: String, rejected: String?) -> Boolean) { channel = ask }
    fun detach() { channel = null; silence() }

    /** Every question still waiting ends unanswered (the page failed or went away), so its asker moves on at once. */
    fun silence() {
        pending.values.forEach { it.complete(PageAnswer.Silent) }; pending.clear()
        parked.values.forEach { it.complete(Unit) }; parked.clear()
    }

    suspend fun request(rejected: String?): WebToken? = (ask(rejected) as? PageAnswer.Answered)?.token

    suspend fun ask(rejected: String?): PageAnswer {
        val ask = channel ?: return PageAnswer.Silent
        val id = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val answer = CompletableDeferred<PageAnswer>()
        pending[id] = answer
        return try {
            if (!ask(id, rejected)) return PageAnswer.Silent
            // Parked: first the wait for the page to start (not counted against it), then its own time to answer.
            val start = parked[id]
            if (start != null && withTimeoutOrNull(timeoutMs) { start.await() } == null) return PageAnswer.Silent
            withTimeoutOrNull(timeoutMs) { answer.await() } ?: PageAnswer.Silent.also { timedOut() }
        } finally { pending.remove(id); parked.remove(id) }
    }

    /** The page's answer to request [id] (raw JSON from the bridge). False for an id nobody is waiting on. */
    fun deliver(id: String, json: String?): Boolean {
        unanswered.set(0)  // any answer, even a late one, says the page runs
        return pending.remove(id)?.complete(PageAnswer.Answered(parseWebToken(json))) ?: false
    }

    private fun timedOut() {
        if (unanswered.incrementAndGet() < UNRESPONSIVE_AFTER) return
        unanswered.set(0)
        onUnresponsive?.invoke()
    }

    private companion object { const val TIMEOUT_MS = 15_000L; const val UNRESPONSIVE_AFTER = 2 }
}

/**
 * The app's [AccessTokenSource]: asks the web app and keeps what it answers as this TV's session. When
 * the page does not answer (no page, it failed, it is hidden), native screens carry on with the TV's
 * own credential instead (see NativeSession.kt), which the first answer of the web app sets up.
 */
@Singleton
class WebSessionTokens internal constructor(
    private val broker: WebTokenBroker,
    private val adopt: suspend (WebToken) -> Boolean,
    private val ensureNative: suspend () -> Unit,
    private val nativeToken: suspend (rejected: String?) -> String?,
) : AccessTokenSource {
    @Inject constructor(broker: WebTokenBroker, store: SessionStore, native: NativeCredential) :
        this(broker, store::adoptWebToken, native::ensure, native::accessToken)

    override suspend fun currentAccessToken(rejected: String?): String? {
        val answer = broker.ask(rejected)
        // A page that answered "no session" is signed out, and the shell follows it; only silence falls back.
        if (answer is PageAnswer.Silent) return nativeToken(rejected)
        val token = (answer as PageAnswer.Answered).token ?: return null
        if (pageCouldNotRenew(token, rejected)) return nativeToken(rejected)
        if (!adopt(token)) return null
        settleNative()
        return token.access
    }

    /**
     * Asks the page who is watching and makes that person this TV's. True when the page answered.
     * Unlike [currentAccessToken] it does not wait for the TV's own credential ([settleNative]): that
     * is a request to the server, and whoever only needs to know the person (native browsing coming
     * back in front) must not wait for it.
     */
    suspend fun adoptPerson(): Boolean {
        val answer = broker.ask(null) as? PageAnswer.Answered ?: return false
        answer.token?.let { adopt(it) }
        return true
    }

    /** Makes sure the session has the TV's own credential. Its failure changes nothing: the next answer tries again. */
    suspend fun settleNative() {
        try { ensureNative() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
    }
}

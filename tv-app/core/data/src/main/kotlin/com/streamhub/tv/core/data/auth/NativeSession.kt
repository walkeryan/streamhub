package com.streamhub.tv.core.data.auth

import com.streamhub.tv.core.data.api.StreamHubJson
import com.streamhub.tv.core.data.di.BareHttp
import com.streamhub.tv.core.data.model.NativeRefreshRequest
import com.streamhub.tv.core.data.model.NativeTokenResponse
import com.streamhub.tv.core.data.model.NativeTokens
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/*
 * The TV's own sign-in. The TV hands its refresh token to the web app it shows and from then on asks
 * the page for access tokens (WebSessionTokens). When the page cannot answer (it failed to load, its
 * renderer died, it sits hidden behind the player), native screens had no way to the server and went
 * dark with it. So once the web app has answered, the TV also keeps a native token (POST
 * /auth/native-token): bound to the same server session, so a sign-out, a revoke, a profile switch or
 * a hand-over ends it with that session; rotating like a refresh token on a counter of its own, so the
 * web app's refresh token never notices it. Native screens use it only when the page does not answer.
 */

/** The server session a token names, read without verifying it: its `sid` and hand-over generation `sg` (absent is 0). */
data class ServerSession(val sid: String, val generation: Long)

fun tokenServerSession(token: String?): ServerSession? {
    val body = token?.split('.')?.takeIf { it.size == 3 }?.get(1) ?: return null
    val json = runCatching { String(Base64.getUrlDecoder().decode(body.trimEnd('='))) }.getOrNull() ?: return null
    val claims = runCatching { StreamHubJson.parseToJsonElement(json) }.getOrNull() as? JsonObject ?: return null
    val sid = (claims["sid"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() } ?: return null
    val sg = claims["sg"]?.let { (it as? JsonPrimitive)?.takeIf { p -> !p.isString }?.longOrNull ?: return null } ?: 0L
    return ServerSession(sid, sg)
}

/** Whether [native] belongs to the same server session as [access]. */
fun sameServerSession(native: String?, access: String?): Boolean {
    val n = tokenServerSession(native) ?: return false
    return n == tokenServerSession(access)
}

/** The native token to keep after the web app answered [access]: the same server session's, or none. */
fun nativeTokenAfter(current: String?, access: String): String? = current?.takeIf { sameServerSession(it, access) }

/** Whether the TV should mint a native token for [s]: the web app holds the session and the TV has none for it. */
fun nativeTokenDue(s: Session): Boolean =
    s.webOwned && !s.serverUrl.isNullOrBlank() && s.profile != null &&
        tokenServerSession(s.accessToken) != null && !sameServerSession(s.nativeToken, s.accessToken)

/** Whether a native token minted from [owner]'s access token may be stored over [current]. */
fun canAdoptNativeToken(owner: Session, current: Session, native: String): Boolean =
    current.webOwned && owner.serverUrl == current.serverUrl && plausibleToken(native) &&
        sameServerSession(native, current.accessToken)

/**
 * Whether a renewal made with [expected]'s native token may be stored over [current]: the web app still
 * holds the session, it is the same server and person, and the presented native token is still the stored
 * one (no newer renewal, and no switch in the web app that dropped it).
 */
fun canApplyNativeRenewal(expected: Session, current: Session, tokens: NativeTokens): Boolean =
    current.webOwned && expected.serverUrl == current.serverUrl && !expected.nativeToken.isNullOrBlank() &&
        expected.nativeToken == current.nativeToken && current.profile?.id == tokens.profile.id &&
        plausibleToken(tokens.accessToken) && plausibleToken(tokens.nativeToken) &&
        sameServerSession(tokens.nativeToken, tokens.accessToken) && sameServerSession(expected.nativeToken, tokens.nativeToken)

/** The stored access token, when it is the native session's, was not just refused and has [marginS] seconds left. */
fun storedAccessUsable(s: Session, rejected: String?, nowSeconds: Long, marginS: Long = NATIVE_RENEW_MARGIN_S): String? {
    val access = s.accessToken?.takeIf { it.isNotBlank() && it != rejected } ?: return null
    if (!sameServerSession(s.nativeToken, access)) return null
    return access.takeIf { (tokenSecondsLeft(it, nowSeconds) ?: 0) > marginS }
}

const val NATIVE_RENEW_MARGIN_S = 30L

/** The part of the session store the native credential needs; an interface so it is tested against a fake. */
interface NativeTokenStore {
    suspend fun current(): Session
    suspend fun adoptNativeToken(owner: Session, native: String): Boolean
    suspend fun saveNativeRenewal(expected: Session, tokens: NativeTokens): Boolean
    suspend fun dropNativeToken(expected: Session): Boolean
}

/**
 * Mints and renews the TV's native token. Its calls carry their own credential, so they go through a
 * client without the bearer plugin (which would ask the web app, the thing this is the way around).
 */
@Singleton
class NativeCredential internal constructor(
    private val store: NativeTokenStore,
    private val client: HttpClient,
    private val now: () -> Long,
) {
    @Inject constructor(store: SessionStore, @BareHttp client: HttpClient) :
        this(store, client, { System.currentTimeMillis() / 1000 })

    /** One mint or renewal at a time: two renewals with one token would make the second a replay. */
    private val lock = Mutex()

    /**
     * After the web app answered: makes sure this session has a native token. Best effort; nothing
     * changes for the web app when it fails, and the next answer tries again.
     */
    suspend fun ensure() = lock.withLock<Unit> {
        val s = store.current()
        if (!nativeTokenDue(s)) return@withLock
        val base = s.apiBase ?: return@withLock
        val access = s.accessToken ?: return@withLock
        val response = client.post("$base/auth/native-token") { header(HttpHeaders.Authorization, "Bearer $access") }
        if (!response.status.isSuccess()) return@withLock
        store.adoptNativeToken(s, response.body<NativeTokenResponse>().nativeToken)
    }

    /**
     * An access token without the web app: the stored one while it is good and was not [rejected],
     * otherwise a renewed one. Null when the TV has no native token or the server refused it (the
     * token is then dropped: the session ended, or a copy was replayed). A network failure is thrown,
     * as for any request, and leaves everything stored as it was.
     */
    suspend fun accessToken(rejected: String?): String? = lock.withLock {
        val s = store.current()
        if (!s.webOwned || s.nativeToken.isNullOrBlank()) return@withLock null
        storedAccessUsable(s, rejected, now())?.let { return@withLock it }
        renewLocked(s)
    }

    /** Renews now, whatever is stored: a round trip that says the server answers and the session is live. */
    suspend fun renew(): String? = lock.withLock {
        val s = store.current()
        if (!s.webOwned || s.nativeToken.isNullOrBlank()) return@withLock null
        renewLocked(s)
    }

    private suspend fun renewLocked(s: Session): String? {
        val base = s.apiBase ?: return null
        val native = s.nativeToken ?: return null
        val response = client.post("$base/auth/native-refresh") {
            contentType(ContentType.Application.Json)
            setBody(NativeRefreshRequest(native))
        }
        if (response.status == HttpStatusCode.Unauthorized) { store.dropNativeToken(s); return null }
        if (!response.status.isSuccess()) return null
        val tokens = response.body<NativeTokens>()
        return if (store.saveNativeRenewal(s, tokens)) tokens.accessToken else null
    }
}

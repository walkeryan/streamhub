package com.streamhub.tv.core.data.auth

import com.streamhub.tv.core.data.api.createBareHttpClient
import com.streamhub.tv.core.data.model.NativeTokens
import com.streamhub.tv.core.data.model.Profile
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.content.TextContent
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The TV's own sign-in: minted once the web app has answered, bound to the same server session, and
 * used by native screens only when the page does not answer. It rotates, so a renewal is stored only
 * over the native token it was made with.
 */
class NativeSessionTest {
    private val sam = Profile("p1", "Sam", languages = listOf("en"))
    private val alex = Profile("p2", "Alex", languages = listOf("en"))
    private val base = "http://192.0.2.10:8787"
    private val now = 1_800_000_000L
    private val json = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    private fun jwt(sid: String?, typ: String = "access", exp: Long = now + 900, extra: String = ""): String {
        val enc = Base64.getUrlEncoder().withoutPadding()
        val sidPart = if (sid == null) "" else ""","sid":"$sid""""
        val body = """{"sub":"p1","typ":"$typ","exp":$exp$sidPart$extra}"""
        return enc.encodeToString("""{"alg":"HS256"}""".toByteArray()) + "." + enc.encodeToString(body.toByteArray()) + ".sig"
    }

    private fun web(access: String?, native: String? = null, profile: Profile = sam) =
        Session(base, access, null, profile, "g1", webOwned = true, nativeToken = native)

    // ---- Which session a token names ------------------------------------------------------------

    @Test fun aTokenNamesItsServerSessionAndHandOver() {
        assertEquals(ServerSession("s1", 0), tokenServerSession(jwt("s1")))
        assertEquals(ServerSession("s1", 3), tokenServerSession(jwt("s1", extra = ""","sg":3""")))
        assertNull("no sid", tokenServerSession(jwt(null)))
        assertNull("a blank sid", tokenServerSession(jwt("")))
        assertNull("junk generation", tokenServerSession(jwt("s1", extra = ""","sg":"3"""")))
        assertNull(tokenServerSession("not-a-jwt"))
        assertNull(tokenServerSession(null))
        assertTrue(sameServerSession(jwt("s1", "native"), jwt("s1")))
        assertFalse("another session", sameServerSession(jwt("s1", "native"), jwt("s2")))
        assertFalse("another hand-over", sameServerSession(jwt("s1", "native"), jwt("s1", extra = ""","sg":1""")))
        assertFalse(sameServerSession(null, jwt("s1")))
    }

    @Test fun aNativeTokenIsDueOncePerServerSessionTheWebAppHolds() {
        assertTrue(nativeTokenDue(web(jwt("s1"))))
        assertFalse("already has one", nativeTokenDue(web(jwt("s1"), jwt("s1", "native"))))
        assertTrue("a switch in the web app: another session", nativeTokenDue(web(jwt("s2"), jwt("s1", "native"))))
        assertFalse("the TV holds its own pair", nativeTokenDue(Session(base, jwt("s1"), "R1", sam, "g1")))
        assertFalse("no person", nativeTokenDue(web(jwt("s1")).copy(profile = null)))
        assertFalse("an unreadable access token", nativeTokenDue(web("opaque-token")))
    }

    @Test fun aSwitchInTheWebAppDropsTheOldSessionsNativeToken() {
        val native = jwt("s1", "native")
        assertEquals(native, nativeTokenAfter(native, jwt("s1")))
        assertNull(nativeTokenAfter(native, jwt("s2")))
        assertNull(nativeTokenAfter(null, jwt("s1")))
    }

    @Test fun theStoredAccessTokenIsUsedWhileGoodAndNotRefused() {
        val access = jwt("s1")
        val s = web(access, jwt("s1", "native"))
        assertEquals(access, storedAccessUsable(s, null, now))
        assertNull("just refused", storedAccessUsable(s, access, now))
        assertNull("about to expire", storedAccessUsable(web(jwt("s1", exp = now + 10), jwt("s1", "native")), null, now))
        assertNull("another session's", storedAccessUsable(web(jwt("s2"), jwt("s1", "native")), null, now))
    }

    @Test fun aRenewalIsStoredOnlyOverTheTokenItWasMadeWith() {
        val n1 = jwt("s1", "native", extra = ""","ns":1""")
        val tokens = NativeTokens(jwt("s1"), jwt("s1", "native", extra = ""","ns":2"""), sam)
        val expected = web(jwt("s1"), n1)
        assertTrue(canApplyNativeRenewal(expected, expected, tokens))
        assertFalse("a newer renewal is stored", canApplyNativeRenewal(expected, expected.copy(nativeToken = tokens.nativeToken), tokens))
        assertFalse("dropped meanwhile", canApplyNativeRenewal(expected, expected.copy(nativeToken = null), tokens))
        assertFalse("someone else in the web app now", canApplyNativeRenewal(expected, expected.copy(profile = alex), tokens))
        assertFalse("signed out", canApplyNativeRenewal(expected, expected.copy(webOwned = false), tokens))
        assertFalse("another server", canApplyNativeRenewal(expected, expected.copy(serverUrl = "http://192.0.2.99:8787"), tokens))
        assertFalse("an answer for another session", canApplyNativeRenewal(expected, expected, tokens.copy(accessToken = jwt("s2"), nativeToken = jwt("s2", "native"))))
        assertTrue(canAdoptNativeToken(expected, expected.copy(nativeToken = null), jwt("s1", "native")))
        assertFalse("the web app moved on", canAdoptNativeToken(expected, expected.copy(accessToken = jwt("s2")), jwt("s1", "native")))
    }

    // ---- Minting and renewing against a fake server -----------------------------------------------

    private class Store(var session: Session) : NativeTokenStore {
        override suspend fun current(): Session = session
        override suspend fun adoptNativeToken(owner: Session, native: String): Boolean {
            if (!canAdoptNativeToken(owner, session, native)) return false
            session = session.copy(nativeToken = native); return true
        }
        override suspend fun saveNativeRenewal(expected: Session, tokens: NativeTokens): Boolean {
            if (!canApplyNativeRenewal(expected, session, tokens)) return false
            session = session.copy(accessToken = tokens.accessToken, nativeToken = tokens.nativeToken, profile = tokens.profile); return true
        }
        override suspend fun dropNativeToken(expected: Session): Boolean {
            if (expected.nativeToken == null || session.nativeToken != expected.nativeToken) return false
            session = session.copy(nativeToken = null); return true
        }
    }

    @Test fun theFirstAnswerOfTheWebAppMintsANativeToken() = runTest {
        val access = jwt("s1")
        val native = jwt("s1", "native", exp = now + 86_400, extra = ""","ns":1""")
        val store = Store(web(access))
        val seen = mutableListOf<String>()
        val engine = MockEngine { request ->
            seen += request.url.encodedPath
            assertEquals("Bearer $access", request.headers[HttpHeaders.Authorization])
            respond("""{"native_token":"$native"}""", HttpStatusCode.OK, json)
        }
        val credential = NativeCredential(store, createBareHttpClient(engine)) { now }
        credential.ensure()
        assertEquals(native, store.session.nativeToken)
        credential.ensure()
        assertEquals("once per server session", listOf("/api/v1/auth/native-token"), seen)
    }

    @Test fun withoutThePageTheStoredTokenIsUsedThenRenewed() = runTest {
        val n1 = jwt("s1", "native", exp = now + 86_400, extra = ""","ns":1""")
        val a2 = jwt("s1", exp = now + 900, extra = ""","jti":"a2"""")
        val n2 = jwt("s1", "native", exp = now + 86_400, extra = ""","ns":2""")
        val stored = jwt("s1")
        val store = Store(web(stored, n1))
        val bodies = mutableListOf<String>()
        val engine = MockEngine { request ->
            assertEquals("/api/v1/auth/native-refresh", request.url.encodedPath)
            assertNull("the native token goes in the body only", request.headers[HttpHeaders.Authorization])
            bodies += (request.body as TextContent).text
            respond("""{"access_token":"$a2","native_token":"$n2","profile":{"id":"p1","name":"Sam"}}""", HttpStatusCode.OK, json)
        }
        val credential = NativeCredential(store, createBareHttpClient(engine)) { now }
        assertEquals("still good: no request", stored, credential.accessToken(null))
        assertTrue(bodies.isEmpty())
        assertEquals(a2, credential.accessToken(rejected = stored))
        assertEquals(listOf("""{"native_token":"$n1"}"""), bodies)
        assertEquals(n2, store.session.nativeToken)
        assertEquals(a2, store.session.accessToken)
    }

    @Test fun aRefusedNativeTokenIsDroppedAndNothingElseChanges() = runTest {
        val n1 = jwt("s1", "native", extra = ""","ns":1""")
        val store = Store(web(jwt("s1"), n1))
        val engine = MockEngine { respond("""{"code":"native_revoked","message":"ended"}""", HttpStatusCode.Unauthorized, json) }
        val credential = NativeCredential(store, createBareHttpClient(engine)) { now }
        assertNull(credential.renew())
        assertNull(store.session.nativeToken)
        assertTrue("the web app still holds the session", store.session.webOwned)
        assertNull("nothing to renew with now", credential.accessToken(rejected = "x"))
    }

    @Test fun aNetworkFailureKeepsEverythingStored() = runTest {
        val n1 = jwt("s1", "native", extra = ""","ns":1""")
        val before = web(jwt("s1"), n1)
        val store = Store(before)
        val engine = MockEngine { throw IOException("no route") }
        val credential = NativeCredential(store, createBareHttpClient(engine)) { now }
        try { credential.renew(); fail("a network failure is the caller's to see") } catch (_: IOException) { }
        assertEquals(before, store.session)
    }

    @Test fun nothingWithoutAWebOwnedSessionOrANativeToken() = runTest {
        val engine = MockEngine { throw AssertionError("no request") }
        val client = createBareHttpClient(engine)
        assertNull(NativeCredential(Store(web(jwt("s1"))), client) { now }.accessToken(null))
        assertNull(NativeCredential(Store(Session(base, jwt("s1"), "R1", sam, "g1", nativeToken = jwt("s1", "native"))), client) { now }.renew())
    }
}

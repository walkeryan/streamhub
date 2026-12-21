package com.streamhub.tv.core.data.repo

import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Video goes to a direct address only after it has proved to be the paired server; otherwise nothing changes. */
class DirectRouteTest {
    private val key = "ab".repeat(32)
    private val server = "https://hub.example.com"
    private val home = "http://192.168.1.10:8787"
    private var clock = 0L
    private val probed = mutableListOf<String>()
    private val pins = mutableListOf<String?>()
    private val pin = "98883d22a7af199f9b7a71770ae140a150db7addd9a8e1fc57394edcb1798222"

    @After fun reset() { DirectStreams.route = null; DirectStreams.onFailure = null }

    private fun route(
        direct: List<String>?,
        serverUrl: String? = server,
        httpsPort: Int? = null,
        certSha256: String? = null,
        answers: (String, String) -> String?,
    ) = kotlinx.coroutines.test.TestScope().let { scope ->
        DirectRoute(
            { direct?.let { Told(it, key, httpsPort, certSha256) } },
            { serverUrl },
            { origin, nonce, pin -> probed += origin; pins += pin; answers(origin, nonce) },
            { clock },
            scope,
        )
    }

    @Test fun `only stream addresses of the paired server move`() {
        val r = DirectStream(server, home)
        assertEquals("$home/api/v1/stream/tok/index.m3u8?lease_id=1", directUrl("$server/api/v1/stream/tok/index.m3u8?lease_id=1", r))
        assertEquals("$server/api/v1/images/x", directUrl("$server/api/v1/images/x", r))
        assertEquals("https://provider.example/api/v1/stream/tok", directUrl("https://provider.example/api/v1/stream/tok", r))
        assertEquals("$server.evil.test/api/v1/stream/tok", directUrl("$server.evil.test/api/v1/stream/tok", r))
    }

    @Test fun `the probe answer is the hub's`() {
        // hmac.new(bytes.fromhex("ab"*32), b"0123456789abcdef", sha256).hexdigest()
        assertEquals(64, probeAnswer(key, "0123456789abcdef")?.length)
        assertEquals(probeAnswer(key, "0123456789abcdef"), probeAnswer(key, "0123456789abcdef"))
        assertNull(probeAnswer("not hex", "0123456789abcdef"))
    }

    @Test fun `the first address that proves itself is used`() = runTest {
        val r = route(listOf("http://10.9.9.9:8787", "$home/")) { origin, nonce -> if (origin == home) probeAnswer(key, nonce) else null }
        r.refresh()
        assertEquals(DirectStream(server, home), DirectStreams.route)
        assertEquals(listOf("http://10.9.9.9:8787", home), probed)
        assertEquals("$home/api/v1/stream/t", DirectStreams.rewrite("$server/api/v1/stream/t"))
    }

    @Test fun `an address that answers wrongly is some other machine`() = runTest {
        route(listOf(home)) { _, _ -> "00".repeat(32) }.refresh()
        assertNull(DirectStreams.route)
        assertEquals("$server/api/v1/stream/t", DirectStreams.rewrite("$server/api/v1/stream/t"))
    }

    @Test fun `no addresses, an older server or no server leave playback as it was`() = runTest {
        route(emptyList()) { _, n -> probeAnswer(key, n) }.refresh(); assertNull(DirectStreams.route)
        route(null) { _, n -> probeAnswer(key, n) }.refresh(); assertNull(DirectStreams.route)
        route(listOf(home), serverUrl = null) { _, n -> probeAnswer(key, n) }.refresh(); assertNull(DirectStreams.route)
        // The paired address itself is not a detour.
        route(listOf(server)) { _, n -> probeAnswer(key, n) }.refresh(); assertNull(DirectStreams.route)
        assertEquals(emptyList<String>(), probed)
    }

    @Test fun `a failed fetch drops the address and clear forgets it`() = runTest {
        val r = route(listOf(home)) { _, n -> probeAnswer(key, n) }
        r.refresh()
        val used = DirectStreams.route!!
        DirectStreams.failed(used)
        assertNull(DirectStreams.route)
        r.refresh()
        assertEquals(used, DirectStreams.route)
        r.clear()
        assertNull(DirectStreams.route)
    }

    @Test fun `the pinned HTTPS route is tried first, on the hosts the hub can be reached at`() {
        val told = Told(listOf(home, "http://[fd00::2]:8787"), key, 8788, pin.uppercase())
        assertEquals(
            listOf("https://192.168.1.10:8788" to pin, "https://[fd00::2]:8788" to pin, home to null, "http://[fd00::2]:8787" to null),
            candidates(server, told),
        )
        // Paired over plain HTTP at home: the paired host has the route too. Over HTTPS (a tunnel) it is not tried.
        assertEquals(
            listOf("https://192.168.1.10:8788" to pin),
            candidates(home, Told(emptyList(), key, 8788, pin)),
        )
        assertEquals(emptyList<Pair<String, String?>>(), candidates(server, Told(emptyList(), key, 8788, pin)))
    }

    @Test fun `without a usable port and pin only the plain addresses are tried`() {
        for ((port, sha) in listOf(null to pin, 8788 to null, 0 to pin, 70000 to pin, 8788 to "abc", 8788 to "zz".repeat(32))) {
            assertEquals(listOf(home to null), candidates(server, Told(listOf(home), key, port, sha)))
        }
    }

    @Test fun `the pinned route is used once it proves itself, and carries its pin`() = runTest {
        val r = route(listOf(home), httpsPort = 8788, certSha256 = pin) { _, nonce -> probeAnswer(key, nonce) }
        r.refresh()
        assertEquals(DirectStream(server, "https://192.168.1.10:8788", pin), DirectStreams.route)
        assertEquals(listOf("https://192.168.1.10:8788"), probed)
        assertEquals(listOf<String?>(pin), pins)
        assertEquals("https://192.168.1.10:8788/api/v1/stream/t", DirectStreams.rewrite("$server/api/v1/stream/t"))
    }

    @Test fun `a pinned route that does not answer falls back to the plain address`() = runTest {
        route(listOf(home), httpsPort = 8788, certSha256 = pin) { origin, nonce -> if (origin == home) probeAnswer(key, nonce) else null }.refresh()
        assertEquals(DirectStream(server, home), DirectStreams.route)
        assertEquals(listOf("https://192.168.1.10:8788", home), probed)
        assertEquals(listOf(pin, null), pins)
    }

    @Test fun `a stream on the direct address maps back to the paired server`() {
        val r = DirectStream(server, "https://192.168.1.10:8788", pin)
        assertEquals("$server/api/v1/stream/t/seg/1.ts", serverUrl("https://192.168.1.10:8788/api/v1/stream/t/seg/1.ts", r))
        assertEquals(null, serverUrl("https://192.168.1.10:8788/api/v1/images/x", r))
        assertEquals(null, serverUrl("$server/api/v1/stream/t", r))
    }
}

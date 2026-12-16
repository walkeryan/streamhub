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

    @After fun reset() { DirectStreams.route = null; DirectStreams.onFailure = null }

    private fun route(direct: List<String>?, serverUrl: String? = server, answers: (String, String) -> String?) =
        kotlinx.coroutines.test.TestScope().let { scope ->
            DirectRoute({ direct?.let { it to key } }, { serverUrl }, { origin, nonce -> probed += origin; answers(origin, nonce) }, { clock }, scope)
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
}

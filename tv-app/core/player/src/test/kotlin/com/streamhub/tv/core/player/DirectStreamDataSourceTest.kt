package com.streamhub.tv.core.player

import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.streamhub.tv.core.data.repo.DirectStream
import com.streamhub.tv.core.data.repo.DirectStreams
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** The hub's streams are fetched from its direct address; one that stops connecting costs a retry, not the film. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@androidx.annotation.OptIn(UnstableApi::class)
class DirectStreamDataSourceTest {
    private val server = "https://hub.example.com"
    private val home = "http://192.168.1.10:8787"
    private val route = DirectStream(server, home)

    /** Records what was opened; [fail] decides which addresses throw, and what. */
    private class Upstream(val fail: (String) -> IOException?) : DataSource {
        val opened = mutableListOf<String>()
        var closed = 0
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long { opened += dataSpec.uri.toString(); fail(dataSpec.uri.toString())?.let { throw it }; return 7 }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
        override fun getUri(): Uri? = opened.lastOrNull()?.let(Uri::parse)
        override fun close() { closed++ }
    }

    private fun spec(url: String) = DataSpec.Builder().setUri(url).setPosition(1234).build()

    @After fun reset() { DirectStreams.route = null; DirectStreams.onFailure = null }

    @Test fun `without a direct address everything is fetched as it is`() {
        val up = Upstream { null }
        assertEquals(7, DirectStreamDataSource(up).open(spec("$server/api/v1/stream/t/index.m3u8")))
        assertEquals(listOf("$server/api/v1/stream/t/index.m3u8"), up.opened)
    }

    @Test fun `a stream is fetched from the direct address, with the same request`() {
        DirectStreams.route = route
        val up = Upstream { null }
        DirectStreamDataSource(up).open(spec("$server/api/v1/stream/t/seg/3.ts?x=1"))
        DirectStreamDataSource(up).open(spec("https://provider.example/live/1.ts"))
        assertEquals(listOf("$home/api/v1/stream/t/seg/3.ts?x=1", "https://provider.example/live/1.ts"), up.opened)
    }

    @Test fun `a direct address that does not connect falls back at once and is dropped`() {
        DirectStreams.route = route
        var told: DirectStream? = null
        DirectStreams.onFailure = { told = it }
        val up = Upstream { if (it.startsWith(home)) IOException("unreachable") else null }
        assertEquals(7, DirectStreamDataSource(up).open(spec("$server/api/v1/stream/t")))
        assertEquals(listOf("$home/api/v1/stream/t", "$server/api/v1/stream/t"), up.opened)
        assertEquals(1, up.closed)
        assertNull(DirectStreams.route)
        assertEquals(route, told)
    }

    @Test fun `the hub's own refusal is passed on, not retried elsewhere`() {
        DirectStreams.route = route
        val refusal = HttpDataSource.InvalidResponseCodeException(403, "Forbidden", null, emptyMap(), spec("$home/api/v1/stream/t"), ByteArray(0))
        val up = Upstream { refusal }
        assertThrows(HttpDataSource.InvalidResponseCodeException::class.java) { DirectStreamDataSource(up).open(spec("$server/api/v1/stream/t")) }
        assertEquals(listOf("$home/api/v1/stream/t"), up.opened)
        assertEquals(route, DirectStreams.route)
    }

    private val homeTls = "https://192.168.1.10:8788"
    private val pin = "98883d22a7af199f9b7a71770ae140a150db7addd9a8e1fc57394edcb1798222"
    private val pinnedRoute = DirectStream(server, homeTls, pin)

    @Test fun `the pinned route is fetched with its own source, segments it names too`() {
        DirectStreams.route = pinnedRoute
        val up = Upstream { null }
        val tls = Upstream { null }
        val pins = mutableListOf<String>()
        val source = DirectStreamDataSource(up) { pins += it; tls }
        source.open(spec("$server/api/v1/stream/t/index.m3u8"))
        assertEquals("$homeTls/api/v1/stream/t/index.m3u8", source.uri.toString())
        source.open(spec("$homeTls/api/v1/stream/t/seg/1.ts"))
        source.open(spec("https://provider.example/live/1.ts"))
        assertEquals(listOf("$homeTls/api/v1/stream/t/index.m3u8", "$homeTls/api/v1/stream/t/seg/1.ts"), tls.opened)
        assertEquals(listOf("https://provider.example/live/1.ts"), up.opened)
        // One pinned source for the route, made for its pin.
        assertEquals(listOf(pin), pins)
    }

    @Test fun `a pinned route that fails sends the request to the paired server`() {
        DirectStreams.route = pinnedRoute
        val up = Upstream { null }
        val tls = Upstream { IOException("handshake refused") }
        val source = DirectStreamDataSource(up) { tls }
        assertEquals(7, source.open(spec("$homeTls/api/v1/stream/t/seg/2.ts")))
        assertEquals(listOf("$homeTls/api/v1/stream/t/seg/2.ts"), tls.opened)
        assertEquals(listOf("$server/api/v1/stream/t/seg/2.ts"), up.opened)
        assertEquals(1, tls.closed)
        assertNull(DirectStreams.route)
    }
}

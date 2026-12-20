package com.streamhub.tv.core.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import com.streamhub.tv.core.data.repo.PinnedTls
import java.io.IOException
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Fetches from the hub's pinned HTTPS home route: an HTTP source like the player's own, whose connections
 * complete only with the certificate the hub reported (see [PinnedTls]). Media3's DefaultHttpDataSource has
 * no way to set a connection's trust, hence this small one; [DirectStreamDataSource] uses it for that route
 * and nothing else. A redirect is followed only within the route; one that leaves it is a failed connection,
 * so the request goes to the paired server instead.
 */
@OptIn(UnstableApi::class)
internal class PinnedHttpDataSource(
    pin: String,
    private val userAgent: String = StreamHubPlayer.DEFAULT_UA,
) : BaseDataSource(/* isNetwork = */ true) {
    private val sockets = PinnedTls.socketFactory(pin)
    private val names = PinnedTls.hostnameVerifier(pin)
    private var connection: HttpsURLConnection? = null
    private var input: InputStream? = null
    private var spec: DataSpec? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        transferInitializing(dataSpec)
        try {
            var url = URL(dataSpec.uri.toString())
            for (hop in 0..MAX_REDIRECTS) {
                val c = connect(url, dataSpec)
                connection = c
                val code = c.responseCode
                if (code in 300..399 && code != 304) {
                    val next = c.getHeaderField("Location")?.let { runCatching { URL(url, it) }.getOrNull() }
                    closeConnection()
                    if (next == null || !sameOrigin(next, url)) throw IOException("redirected away from the pinned route")
                    url = next
                    continue
                }
                return started(c, code, dataSpec)
            }
            throw IOException("too many redirects")
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            throw e
        } catch (e: IOException) {
            closeConnection()
            throw HttpDataSource.HttpDataSourceException.createForIOException(e, dataSpec, HttpDataSource.HttpDataSourceException.TYPE_OPEN)
        }
    }

    private fun connect(url: URL, dataSpec: DataSpec): HttpsURLConnection {
        val c = url.openConnection() as? HttpsURLConnection ?: throw IOException("the pinned route is HTTPS only")
        c.sslSocketFactory = sockets
        c.hostnameVerifier = names
        c.connectTimeout = CONNECT_TIMEOUT_MS
        c.readTimeout = LoadingPolicy.READ_TIMEOUT_MS
        c.instanceFollowRedirects = false
        c.useCaches = false
        c.setRequestProperty("User-Agent", userAgent)
        dataSpec.httpRequestHeaders.forEach { (name, value) -> c.setRequestProperty(name, value) }
        HttpUtil.buildRangeRequestHeader(dataSpec.position, dataSpec.length)?.let { c.setRequestProperty("Range", it) }
        c.setRequestProperty("Accept-Encoding", "identity")
        c.requestMethod = dataSpec.httpMethodString
        val body = dataSpec.httpBody
        if (body != null) {
            c.doOutput = true
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
        } else {
            c.connect()
        }
        return c
    }

    private fun started(c: HttpsURLConnection, code: Int, dataSpec: DataSpec): Long {
        if (code == 416 && dataSpec.position > 0 && HttpUtil.getDocumentSize(c.getHeaderField("Content-Range")) == dataSpec.position) {
            // Asked from the very end of the file: there is nothing more, which is not an error.
            closeConnection()
            opened = true
            remaining = 0
            transferStarted(dataSpec)
            return if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else 0
        }
        if (code !in 200..299) {
            val message = runCatching { c.responseMessage }.getOrNull()
            val headers = c.headerFields.filterKeys { it != null }
            val body = runCatching { c.errorStream?.use { it.readBytes() } }.getOrNull() ?: ByteArray(0)
            closeConnection()
            throw HttpDataSource.InvalidResponseCodeException(code, message, null, headers, dataSpec, body)
        }
        // A server that ignored the range answers from the start: skip to where we were asked to begin.
        val skip = if (code == 200 && dataSpec.position != 0L) dataSpec.position else 0L
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else {
            val total = HttpUtil.getContentLength(c.getHeaderField("Content-Length"), c.getHeaderField("Content-Range"))
            if (total != C.LENGTH_UNSET.toLong()) total - skip else C.LENGTH_UNSET.toLong()
        }
        val stream = c.inputStream
        input = stream
        opened = true
        transferStarted(dataSpec)
        var left = skip
        while (left > 0) {
            val n = stream.skip(left)
            if (n > 0) { left -= n; continue }
            if (stream.read() < 0) throw IOException("the stream ended before the position asked for")
            left--
        }
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val stream = input ?: return C.RESULT_END_OF_INPUT
        val want = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
        val n = try {
            stream.read(buffer, offset, want)
        } catch (e: IOException) {
            throw HttpDataSource.HttpDataSourceException.createForIOException(e, spec ?: DataSpec(Uri.EMPTY), HttpDataSource.HttpDataSourceException.TYPE_READ)
        }
        if (n < 0) return C.RESULT_END_OF_INPUT
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = connection?.url?.let { Uri.parse(it.toString()) } ?: spec?.uri

    override fun getResponseHeaders(): Map<String, List<String>> =
        connection?.let { c -> runCatching { c.headerFields.filterKeys { it != null } }.getOrNull() } ?: emptyMap()

    override fun close() {
        closeConnection()
        if (opened) {
            opened = false
            transferEnded()
        }
        remaining = C.LENGTH_UNSET.toLong()
    }

    private fun closeConnection() {
        runCatching { input?.close() }
        input = null
        connection?.disconnect()
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val MAX_REDIRECTS = 5

        fun sameOrigin(a: URL, b: URL): Boolean =
            a.protocol.equals(b.protocol, ignoreCase = true) && a.host.equals(b.host, ignoreCase = true) &&
                (if (a.port == -1) a.defaultPort else a.port) == (if (b.port == -1) b.defaultPort else b.port)
    }
}

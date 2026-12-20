package com.streamhub.tv.core.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.streamhub.tv.core.data.repo.DirectStreams
import java.io.IOException

/**
 * Fetches the hub's streams from its direct address (see [DirectStreams]) and everything else as it
 * is. A direct address that does not connect is given up at once: the same request is made to the
 * paired server, so the viewer sees at most a short wait, and later requests go there until the
 * address has proved itself again. An answer from the hub, a refusal included, is the hub's answer
 * whichever address gave it and is passed on untouched.
 */
@OptIn(UnstableApi::class)
internal class DirectStreamDataSource(private val upstream: DataSource) : DataSource {
    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = DirectStreamDataSource(upstream.createDataSource())
    }

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        val route = DirectStreams.route ?: return upstream.open(dataSpec)
        val original = dataSpec.uri.toString()
        val direct = com.streamhub.tv.core.data.repo.directUrl(original, route)
        if (direct == original) return upstream.open(dataSpec)
        try {
            return upstream.open(dataSpec.withUri(Uri.parse(direct)))
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            throw e
        } catch (e: IOException) {
            runCatching { upstream.close() }
            DirectStreams.failed(route)
            return upstream.open(dataSpec)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = upstream.read(buffer, offset, length)
    override fun getUri(): Uri? = upstream.uri
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders
    override fun close() = upstream.close()
}

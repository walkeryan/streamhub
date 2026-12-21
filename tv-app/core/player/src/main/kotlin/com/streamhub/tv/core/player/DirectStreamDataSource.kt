package com.streamhub.tv.core.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import com.streamhub.tv.core.data.repo.DirectStreams
import com.streamhub.tv.core.data.repo.serverUrl
import java.io.IOException

/**
 * Fetches the hub's streams from its direct address (see [DirectStreams]) and everything else as it
 * is. A direct address that does not connect is given up at once: the same request is made to the
 * paired server, so the viewer sees at most a short wait, and later requests go there until the
 * address has proved itself again. An answer from the hub, a refusal included, is the hub's answer
 * whichever address gave it and is passed on untouched.
 *
 * The hub's pinned HTTPS home route (a route with a pin) is fetched through [pinned], which trusts only
 * the pinned certificate; the player's own HTTP source would refuse it. A playlist fetched there names
 * its segments on that route, so those go through [pinned] as well, and back to the paired server if the
 * route stops answering.
 */
@OptIn(UnstableApi::class)
internal class DirectStreamDataSource(
    private val upstream: DataSource,
    private val pinned: (pin: String) -> DataSource = { PinnedHttpDataSource(it) },
) : DataSource {
    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = DirectStreamDataSource(upstream.createDataSource())
    }

    private val listeners = mutableListOf<TransferListener>()
    private var pinnedSource: Pair<String, DataSource>? = null
    private var current: DataSource = upstream

    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        upstream.addTransferListener(transferListener)
        pinnedSource?.second?.addTransferListener(transferListener)
    }

    private fun pinnedFor(pin: String): DataSource =
        pinnedSource?.takeIf { it.first == pin }?.second
            ?: pinned(pin).also { source -> listeners.forEach(source::addTransferListener); pinnedSource = pin to source }

    private fun openWith(source: DataSource, dataSpec: DataSpec): Long {
        current = source
        return source.open(dataSpec)
    }

    override fun open(dataSpec: DataSpec): Long {
        val route = DirectStreams.route ?: return openWith(upstream, dataSpec)
        val original = dataSpec.uri.toString()
        val pin = route.pin
        // Only on the pinned route: a stream address already on it belongs to the paired server too.
        val onServer = if (pin != null) serverUrl(original, route) ?: original else original
        val direct = com.streamhub.tv.core.data.repo.directUrl(onServer, route)
        if (direct == onServer) return openWith(upstream, dataSpec)
        val via = if (pin != null) pinnedFor(pin) else upstream
        try {
            return openWith(via, dataSpec.withUri(Uri.parse(direct)))
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            throw e
        } catch (e: IOException) {
            runCatching { via.close() }
            DirectStreams.failed(route)
            return openWith(upstream, if (onServer == original) dataSpec else dataSpec.withUri(Uri.parse(onServer)))
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = current.read(buffer, offset, length)
    override fun getUri(): Uri? = current.uri
    override fun getResponseHeaders(): Map<String, List<String>> = current.responseHeaders
    override fun close() = current.close()
}

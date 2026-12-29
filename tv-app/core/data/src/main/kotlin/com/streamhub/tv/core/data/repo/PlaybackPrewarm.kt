package com.streamhub.tv.core.data.repo

import com.streamhub.tv.core.data.api.StreamHubApi
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.model.PlaybackOptions
import com.streamhub.tv.core.data.model.PlaybackRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Prepare-on-focus: when a title (or a Continue Watching tile) gets focus, what Play is going to ask
 * first is asked now, so the press itself has one round trip less.
 *
 * What may be asked early is decided by what `POST /playback/resolve` does on the hub: it admits the
 * stream against the person's stream limit (and makes this device's previous stream give way), opens
 * a progress session for the edition (the play is counted), asks the source for its stream and issues
 * the stream token. None of that may happen for a title that was only looked at, so the resolve is
 * never made early. `GET /playback/options` is the step before it: which copies the title has and
 * which one plays (the automatic variant, see [audioPlaybackAttempt]). It only reads (a file whose
 * source lists no audio is probed once, and the hub never takes a viewer's connection for that), so
 * it is the part prepared here: fetched in the background, kept for [TTL_MS], and answered from here
 * when Play asks within that time. The request also opens the connection to the hub, which the resolve
 * then reuses.
 *
 * Keyed by the person and session it was asked for: an answer is never used for anybody else, and a
 * switch of person clears everything ([clear]). Only titles are prepared (`tmdb:`, `lib:`): channels,
 * recordings and catch-up start differently, and a request that already names its copy has nothing to ask.
 */
@Singleton
class PlaybackPrewarm internal constructor(
    private val fetch: suspend (id: String, sourceId: String?) -> PlaybackOptions,
    private val owner: suspend () -> Any,
    private val clock: () -> Long,
    private val scope: CoroutineScope,
) {
    @Inject constructor(api: StreamHubApi, sessions: SessionStore) : this(
        fetch = { id, source -> api.playbackOptions(id, source) },
        owner = { sessions.current().let { it.catalogScope() to it.generation } },
        clock = { System.nanoTime() / 1_000_000 },
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.streamhub.tv.core.data.crash.BackgroundFailures),
    )

    private data class Key(val owner: Any, val id: String, val sourceId: String?)
    private class Entry(val answer: CompletableDeferred<PlaybackOptions>, val at: Long)

    private val entries = LinkedHashMap<Key, Entry>()
    private var latest: Job? = null

    /** Whether [request] is one whose options are asked before its resolve (and so worth preparing). */
    fun prewarmable(request: PlaybackRequest): Boolean =
        request.variantId == null && request.catchupProgrammeId == null && request.rewindAt == null &&
            (request.id.startsWith("tmdb:") || request.id.startsWith("lib:"))

    /**
     * Starts fetching [request]'s options in the background; false when there is nothing to prepare.
     * A newer prepare supersedes an older one still under way (focus moved on): only the latest is kept going.
     */
    fun prepare(request: PlaybackRequest): Boolean {
        if (!prewarmable(request)) return false
        val previous = latest
        latest = scope.launch {
            val key = Key(owner(), request.id, request.sourceId)
            val (entry, mine) = synchronized(entries) {
                fresh(key)?.let { return@launch }
                val e = Entry(CompletableDeferred(), clock())
                put(key, e)
                e to true
            }
            if (mine) previous?.takeIf { it.isActive }?.cancel()
            run(key, entry)
        }
        return true
    }

    /**
     * The options for [id], for Play: a prepared answer of this person's when it is fresh (or still on
     * its way: it is waited for rather than asked twice), else asked now.
     */
    suspend fun options(id: String, sourceId: String?): PlaybackOptions {
        val key = Key(owner(), id, sourceId)
        val waiting = synchronized(entries) { fresh(key) }
        if (waiting != null) {
            try { return waiting.answer.await().also { hits++ } }
            catch (e: CancellationException) { if (!waiting.answer.isCancelled) throw e }
            catch (_: Exception) { /* the prepared ask failed: asked again below */ }
        }
        misses++
        return fetch(id, sourceId)
    }

    /** Answers served from a prepare, and asked at Play (for tests and the launch log). */
    @Volatile var hits = 0
        private set
    @Volatile var misses = 0
        private set

    fun clear() { synchronized(entries) { entries.values.forEach { it.answer.cancel() }; entries.clear() }; latest?.cancel() }

    private suspend fun run(key: Key, entry: Entry) {
        try { entry.answer.complete(fetch(key.id, key.sourceId)) }
        catch (e: CancellationException) { entry.answer.cancel(); synchronized(entries) { if (entries[key] === entry) entries.remove(key) }; throw e }
        catch (e: Exception) { entry.answer.completeExceptionally(e); synchronized(entries) { if (entries[key] === entry) entries.remove(key) } }
    }

    /** Under the lock: the entry for [key] when it is young enough and not given up. */
    private fun fresh(key: Key): Entry? {
        val e = entries[key] ?: return null
        if (clock() - e.at > TTL_MS || e.answer.isCancelled) { entries.remove(key); return null }
        return e
    }

    private fun put(key: Key, e: Entry) {
        entries[key] = e
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
    }

    companion object {
        /** How long a prepared answer is used: long enough for a press after a look, short enough that a new copy or an audio change shows. */
        const val TTL_MS = 60_000L
        const val MAX_ENTRIES = 12
    }
}

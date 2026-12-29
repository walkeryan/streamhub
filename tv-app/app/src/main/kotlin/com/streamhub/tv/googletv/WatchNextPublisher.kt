package com.streamhub.tv.googletv

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.tvprovider.media.tv.PreviewChannelHelper
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import com.streamhub.tv.core.data.auth.Session
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.auth.ShellEntry
import com.streamhub.tv.core.data.auth.shellEntry
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.feature.browse.BrowseRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the TV launcher's Watch Next row in step with the current person's Continue Watching (the hub's
 * Home row `continue_watching`, read through [BrowseRepository] like native Home reads it).
 *
 * - [refreshSoon]: after the player closes (its last position has reached the hub by then) and when
 *   the web app has started for a person. Entries are inserted, updated or removed ([watchNextPlan]).
 * - [follow]: a sign-out, or a switch to another person or server, clears every program of this app
 *   at once, before the next person's are written.
 *
 * Which programs are this app's is kept in a small preferences file (program id by hub id, and whose
 * they are), as the TV provider's guide suggests. Only TVs (leanback) on Android 8.0+ have the row;
 * everywhere else this does nothing. A failure leaves the row as it was: it is a convenience, never
 * an error anyone sees.
 */
@Singleton
class WatchNextPublisher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessions: SessionStore,
    private val browse: BrowseRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + com.streamhub.tv.core.data.crash.BackgroundFailures)
    private val lock = Mutex()
    private var pending: Job? = null
    private val prefs by lazy { context.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val helper by lazy { PreviewChannelHelper(context) }

    val supported: Boolean by lazy {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)
    }

    /** Reads Continue Watching again after [delayMs] and publishes it; a newer call replaces a waiting one. */
    fun refreshSoon(delayMs: Long = 0) {
        if (!supported) return
        pending?.cancel()
        pending = scope.launch {
            if (delayMs > 0) delay(delayMs)
            refresh()
        }
    }

    /** Clears the row whenever whose it is changes (sign-out, another person, another server). Runs for as long as [scope] does. */
    fun follow(scope: CoroutineScope) {
        if (!supported) return
        scope.launch {
            sessions.session.map(::ownerOf).distinctUntilChanged().collect { owner ->
                this@WatchNextPublisher.scope.launch { lock.withLock { clearUnlessOwnedBy(owner) } }
            }
        }
    }

    private suspend fun refresh() = lock.withLock {
        val session = sessions.current()
        val owner = ownerOf(session)
        clearUnlessOwnedBy(owner)
        if (owner == null) return@withLock
        val home = try { browse.home() } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.i(TAG, "Continue Watching not read: ${e.javaClass.simpleName}"); return@withLock
        }
        // A switch while Home was read: that person's row is written by their own refresh.
        if (ownerOf(sessions.current()) != owner) return@withLock
        val details = HashMap<String, TitleDetail>()
        for (id in needsDetail(home)) {
            val detail = browse.cachedTitle(id) ?: try { browse.title(id) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            if (detail != null) details[id] = detail
        }
        publish(owner, watchNextEntries(home, session.serverUrl, System.currentTimeMillis(), details))
    }

    private fun publish(owner: String, wanted: List<WatchNextEntry>) {
        val stored = load()
        val published = stored.programs.mapNotNull { (id, programId) ->
            // A program the launcher no longer has (cleared data, a removed row) is written again.
            val program = runCatching { helper.getWatchNextProgram(programId) }.getOrNull() ?: return@mapNotNull null
            id to PublishedProgram(programId, dismissed = !program.isBrowsable)
        }.toMap()
        val plan = watchNextPlan(published, wanted)
        plan.remove.forEach(::delete)
        val now = LinkedHashMap(plan.keep)
        for ((programId, entry) in plan.update) {
            if (runCatching { helper.updateWatchNextProgram(program(entry), programId) }.isSuccess) now[entry.id] = programId
        }
        for (entry in plan.insert) {
            val programId = runCatching { helper.publishWatchNextProgram(program(entry)) }
                .onFailure { Log.i(TAG, "Watch Next program not written: ${it.javaClass.simpleName}") }
                .getOrNull()
            if (programId != null && programId > 0) now[entry.id] = programId
        }
        save(Stored(owner, now))
    }

    /** Takes every program of this app off the row unless they are [owner]'s. */
    private fun clearUnlessOwnedBy(owner: String?) {
        val stored = load()
        if (stored.owner == owner) return
        stored.programs.values.forEach(::delete)
        save(Stored(owner, emptyMap()))
    }

    private fun delete(programId: Long) {
        runCatching { context.contentResolver.delete(TvContractCompat.buildWatchNextProgramUri(programId), null, null) }
    }

    private fun program(entry: WatchNextEntry): WatchNextProgram = watchNextProgram(entry, context.packageName)

    private fun ownerOf(s: Session): String? = watchNextOwner(s.serverUrl, s.profile?.id, shellEntry(s) != ShellEntry.Pair)

    // ---- What this app has in the row ------------------------------------------------------------

    private data class Stored(val owner: String?, val programs: Map<String, Long>)

    private fun load(): Stored {
        val programs = runCatching {
            val json = JSONObject(prefs.getString(KEY_PROGRAMS, null) ?: "{}")
            json.keys().asSequence().associateWith { json.getLong(it) }
        }.getOrDefault(emptyMap())
        return Stored(prefs.getString(KEY_OWNER, null), programs)
    }

    private fun save(stored: Stored) {
        val json = JSONObject().apply { stored.programs.forEach { (id, programId) -> put(id, programId) } }
        prefs.edit().putString(KEY_OWNER, stored.owner).putString(KEY_PROGRAMS, json.toString()).apply()
    }

    private companion object {
        const val TAG = "StreamHubWatchNext"
        const val PREFS = "watch_next"
        const val KEY_OWNER = "owner"
        const val KEY_PROGRAMS = "programs"
    }
}

/**
 * [entry] as a Watch Next program of this app ([packageName]). Its intent opens the deep link in this
 * app only, so a debug and a release build side by side each open their own.
 */
fun watchNextProgram(entry: WatchNextEntry, packageName: String): WatchNextProgram {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(entry.link)).setPackage(packageName)
    val builder = WatchNextProgram.Builder()
        .setWatchNextType(
            if (entry.kind == WatchNextKind.Next) TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT
            else TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE,
        )
        .setLastEngagementTimeUtcMillis(entry.engagedAtMs)
        .setType(programType(entry.mediaKind))
        .setTitle(entry.title)
        .setInternalProviderId(entry.id)
        .setIntentUri(Uri.parse(intent.toUri(Intent.URI_INTENT_SCHEME)))
    entry.episodeTitle?.let { builder.setEpisodeTitle(it) }
    entry.season?.let { builder.setSeasonNumber(it) }
    entry.episode?.let { builder.setEpisodeNumber(it) }
    entry.art?.let {
        builder.setPosterArtUri(Uri.parse(it))
        builder.setPosterArtAspectRatio(
            if (entry.wideArt) TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9 else TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_2_3,
        )
    }
    entry.durationMs?.let { builder.setDurationMillis(it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
    entry.positionMs?.let { builder.setLastPlaybackPositionMillis(it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()) }
    return builder.build()
}

private fun programType(kind: MediaKind): Int = when (kind) {
    MediaKind.EPISODE -> TvContractCompat.PreviewProgramColumns.TYPE_TV_EPISODE
    MediaKind.SHOW, MediaKind.SERIES -> TvContractCompat.PreviewProgramColumns.TYPE_TV_SERIES
    MediaKind.MOVIE, MediaKind.VOD -> TvContractCompat.PreviewProgramColumns.TYPE_MOVIE
    else -> TvContractCompat.PreviewProgramColumns.TYPE_CLIP
}

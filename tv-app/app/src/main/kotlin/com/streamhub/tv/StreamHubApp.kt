package com.streamhub.tv

import android.app.ActivityManager
import android.app.Application
import android.os.Build
import com.streamhub.tv.core.data.crash.CrashReports
import com.streamhub.tv.shell.exitIsThisBuilds
import com.streamhub.tv.shell.exitReasonToReport
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.disk.directory
import coil3.memory.MemoryCache
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.crossfade
import com.streamhub.tv.core.data.model.PlaybackDeviceProfile
import dagger.hilt.android.HiltAndroidApp
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO

@HiltAndroidApp
class StreamHubApp : Application(), SingletonImageLoader.Factory {

    override fun onCreate() {
        super.onCreate()
        // First of all: from here on a crash leaves a short report in the app's own storage, sent to
        // the server on the next start (CrashReports.kt). The app still ends the way Android expects.
        CrashReports.install(
            filesDir.resolve("crash"), BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
            device = "${Build.MANUFACTURER} ${Build.MODEL}", android = Build.VERSION.SDK_INT,
        )
        Thread({ runCatching { recordLastExit() } }, "last-exit").start()
        // What this TV decodes goes with every request for a file, so the hub can say up front
        // what of it would not play. Read off the main thread: the codec list can take a moment.
        Thread({ PlaybackDeviceProfile.current = DeviceCapabilities.playbackDevice(this) }, "device-profile").start()
    }

    /**
     * How Android says the app ended last time, for the endings no exception handler sees: a crash in
     * native code (the WebView, a codec), an app that stopped answering, or memory running out while
     * the app was in front. Android 11 and later keep this; each ending is reported once.
     */
    private fun recordLastExit() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val manager = getSystemService(ActivityManager::class.java) ?: return
        val prefs = getSharedPreferences("crash_reports", MODE_PRIVATE)
        val seen = prefs.getLong("last_exit_ms", 0L)
        val all = manager.getHistoricalProcessExitReasons(null, 0, 5)
        if (all.isEmpty()) return
        // When this build was installed. Unknown (0): nothing is held back.
        val installed = runCatching { packageManager.getPackageInfo(packageName, 0).lastUpdateTime }.getOrDefault(0L)
        val exits = all.filter { exitIsThisBuilds(it.timestamp, reportedUpToMs = seen, installedAtMs = installed) }
        // Every ending seen is marked as seen, also those of an earlier build that are not reported.
        prefs.edit().putLong("last_exit_ms", maxOf(seen, all.maxOf { it.timestamp })).apply()
        exits.sortedBy { it.timestamp }.forEach { exit ->
            val name = exitReasonToReport(exit.reason, inFront = exit.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) ?: return@forEach
            CrashReports.recordExit(name, exit.description, exit.timestamp)
        }
    }

    /**
     * Coil 3 image loader: memory cache capped at 15 % of the app heap (2 GB sticks), 128 MB disk
     * cache, its own CIO client (artwork comes from TMDB/Plex/IPTV logo hosts; no bearer token).
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components { add(KtorNetworkFetcherFactory(httpClient = { HttpClient(CIO) })) }
            .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.15).build() }
            .diskCache { DiskCache.Builder().directory(cacheDir.resolve("img")).maxSizeBytes(128L * 1024 * 1024).build() }
            .crossfade(true)
            .build()
}

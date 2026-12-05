package com.streamhub.tv.bench

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.streamhub.tv.PlayerActivity
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.model.AuthTokens
import com.streamhub.tv.core.data.model.PlaybackRequest
import com.streamhub.tv.core.data.model.Profile
import com.streamhub.tv.core.data.perf.LaunchTimeline
import com.streamhub.tv.core.data.repo.PlayEvent
import com.streamhub.tv.core.data.repo.PlaybackCoordinator
import com.streamhub.tv.shell.NativePlayer
import com.streamhub.tv.shell.PlayerLink
import com.streamhub.tv.shell.preloadPlayer
import com.streamhub.tv.core.player.PlayerFactory
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Debug builds only. Measures Play → first frame on an emulator or a TV without the web app: it signs
 * the TV in to a stand-in hub (`server`), then presses Play [runs] times through the same
 * PlaybackCoordinator path the shell's bridge uses, opening the player exactly as MainActivity does,
 * and closes it a few seconds after each first frame. Every run logs one LaunchTimeline line:
 *
 *     adb shell am start -n com.streamhub.tv.debug/com.streamhub.tv.bench.LaunchBenchActivity \
 *       --es server http://10.0.2.2:8799 --es id lib:bench:1 --ei runs 5 [--el prepare_ms 800] [--ez warm false]
 *     adb logcat -s StreamHubLaunch
 *
 * The web app's token round trip (ShellViewModel.play) is not part of it: there is no web app here.
 */
@AndroidEntryPoint
class LaunchBenchActivity : ComponentActivity() {
    @Inject lateinit var sessions: SessionStore
    @Inject lateinit var coordinator: PlaybackCoordinator
    @Inject lateinit var playerFactory: PlayerFactory

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val server = intent.getStringExtra("server") ?: return finish()
        val id = intent.getStringExtra("id") ?: "lib:bench:1"
        val runs = intent.getIntExtra("runs", 5)
        val gapMs = intent.getLongExtra("gap_ms", 4_000)
        // >0: the title "gets focus" this long before Play is pressed (the bridge's prepare()), as in the web app.
        val prepareMs = intent.getLongExtra("prepare_ms", 0)
        // As MainActivity once the page is up (it does so 4 s after start).
        if (intent.getBooleanExtra("warm", true)) playerFactory.warm()
        lifecycleScope.launch {
            sessions.setServerUrl(server)
            sessions.saveTokens(AuthTokens("bench-access-token-0001", "bench-refresh-token-0001", Profile("bench", "Bench")))
            launch {
                coordinator.events.collect { e ->
                    when (e) {
                        is PlayEvent.StartPlayer -> open(e.key)
                        is PlayEvent.Error -> Log.w(LaunchTimeline.TAG, "bench error: ${e.error}")
                        else -> Log.w(LaunchTimeline.TAG, "bench event: $e")
                    }
                }
            }
            delay(1_500)
            repeat(runs) { n ->
                if (prepareMs > 0) { coordinator.prepare(PlaybackRequest(id)); playerFactory.warm(); delay(prepareMs) }
                LaunchTimeline.begin("bench#${n + 1}${if (prepareMs > 0) " prepared" else ""} $id")
                coordinator.playFromShell(PlaybackRequest(id))
                withTimeoutOrNull(30_000) { while (LaunchTimeline.elapsed() != null) delay(20) }
                delay(gapMs)
                PlayerLink.closeOpenPlayer()
                withTimeoutOrNull(10_000) { PlayerLink.state.first { it == NativePlayer.None } }
                delay(1_500)
            }
            Log.i(LaunchTimeline.TAG, "bench done")
        }
    }

    /** As MainActivity.openPlayer. */
    private fun open(key: String) {
        PlayerLink.closeOpenPlayer()
        preloadPlayer(coordinator, playerFactory, key)
        LaunchTimeline.mark("start_activity")
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_KEY, key))
    }
}

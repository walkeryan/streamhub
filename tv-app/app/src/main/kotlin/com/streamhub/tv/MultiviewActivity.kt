package com.streamhub.tv

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.auth.ShellEntry
import com.streamhub.tv.core.data.auth.shellEntry
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.repo.PlaybackCoordinator
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.feature.player.MultiviewHandoff
import com.streamhub.tv.feature.player.MultiviewScreen
import com.streamhub.tv.feature.player.MultiviewViewModel
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Two live channels at once (two games), one of them heard: [MultiviewScreen] as an activity over the
 * shell. [PlayerActivity] opens it from a live channel's "Two channels" button, leaving the channel and
 * its list in [MultiviewHandoff], and closes itself.
 *
 * It ends in one of two ways. Closed (Back, "Close both"): the shell is where it was. "Watch only this
 * channel": both streams are given back first, then the channel is played the ordinary way, through the
 * coordinator, and the shell opens the player for it as for any press of Play.
 */
@AndroidEntryPoint
class MultiviewActivity : ComponentActivity() {
    @Inject lateinit var themes: ThemeRepository
    @Inject lateinit var sessions: SessionStore
    @Inject lateinit var coordinator: PlaybackCoordinator

    private val vm: MultiviewViewModel by viewModels()
    private var leaving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val start = MultiviewHandoff.start
        MultiviewHandoff.start = null
        // Nothing handed over and nothing kept (the process was restarted underneath): there is nothing to show.
        if (start != null) vm.begin(start) else if (vm.state.value.selected.all { it == null }) { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            val selected by themes.selectedThemeId.collectAsStateWithLifecycle(ThemeRepository.DEFAULT_THEME)
            StreamHubTheme(tokens = themes.tokens(selected)) {
                MultiviewScreen(onExit = ::close, onWatchOnly = ::watchOnly, vm = vm)
            }
        }
        // Signed out meanwhile: nothing here can play.
        lifecycleScope.launch { sessions.session.first { shellEntry(it) == ShellEntry.Pair }; close() }
    }

    private fun watchOnly(channel: Channel) {
        if (leaving) return
        leaving = true
        lifecycleScope.launch {
            vm.stopAndWait()
            coordinator.play(channel.id, channel.sourceId)
            finish()
        }
    }

    private fun close() {
        if (leaving) return
        leaving = true
        finish()
    }
}

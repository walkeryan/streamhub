package com.streamhub.tv

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.streamhub.tv.core.data.auth.SessionStore
import com.streamhub.tv.core.data.auth.ShellEntry
import com.streamhub.tv.core.data.auth.shellEntry
import com.streamhub.tv.core.data.repo.DeviceSignals
import com.streamhub.tv.core.data.repo.PlaybackCoordinator
import com.streamhub.tv.core.ui.components.DeviceKind
import com.streamhub.tv.core.ui.components.OwnerMessageBanner
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.feature.player.MultiviewHandoff
import com.streamhub.tv.feature.player.MultiviewScreen
import com.streamhub.tv.feature.player.MultiviewViewModel
import com.streamhub.tv.feature.player.PaneTitle
import com.streamhub.tv.shell.asksOwnerInbox
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Two pictures at once (two games, or a game beside a film), one of them heard: [MultiviewScreen] as an
 * activity over the shell. MainActivity opens it with the pair in [MultiviewHandoff], once the viewer
 * has played a second title while a [com.streamhub.tv.feature.player.MultiviewPick] was waiting.
 *
 * It ends in one of three ways. Closed (Back, "Close both"): the shell is where it was. "Watch only
 * this": both streams are given back first, then the title is played the ordinary way, through the
 * coordinator, and the shell opens the player for it as for any press of Play. "Change this one": both
 * are given back and the shell is left with a pick waiting, so the viewer browses for the replacement.
 */
@AndroidEntryPoint
class MultiviewActivity : ComponentActivity() {
    @Inject lateinit var themes: ThemeRepository
    @Inject lateinit var sessions: SessionStore
    @Inject lateinit var coordinator: PlaybackCoordinator
    @Inject lateinit var signals: DeviceSignals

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
                MultiviewScreen(onExit = ::close, onWatchOnly = ::watchOnly, onChange = ::change, vm = vm)
                // A message from the owner, over both pictures. It takes no focus.
                val ownerMessage by signals.message.collectAsStateWithLifecycle()
                OwnerMessageBanner(ownerMessage?.fromName, ownerMessage?.text)
            }
        }
        // The owner's messages and stops are asked for while this screen is on show.
        if (asksOwnerInbox(DeviceKind.of(this, resources.configuration.smallestScreenWidthDp))) lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { signals.watch() } }
        // Signed out meanwhile: nothing here can play.
        lifecycleScope.launch { sessions.session.first { shellEntry(it) == ShellEntry.Pair }; close() }
    }

    private fun change(pane: Int) {
        if (leaving) return
        leaving = true
        lifecycleScope.launch {
            vm.pickFor(pane)?.let { MultiviewHandoff.pick.value = it }
            finish()
        }
    }

    private fun watchOnly(channel: PaneTitle) {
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

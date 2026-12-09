package com.streamhub.tv.feature.player

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The control row's round buttons under a finger and under the remote: on a phone or a tablet a tap
 * on one is that button's, although the timeline's tall box (it holds the scrub preview) reaches up
 * behind the row; on a TV the D-pad walks the row of a live channel and of an episode end to end.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class PlayerControlsTouchTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val calls = mutableListOf<String>()
    private fun log(name: String): () -> Unit = { calls += name }

    private val channel = ControlsModel(
        kicker = "102 · Northline News", title = "Evening Report", positionMs = 540_000, bufferedMs = 540_000, durationMs = 540_000,
        seeking = false, thumbnailUrl = null, markers = emptyList(), playing = true, seekable = true, episodeButtons = false,
        hasPrevious = false, hasNext = false, audioLabel = "English", subtitleLabel = "Off", watched = true,
    )
    private val episode = channel.copy(kicker = "Garden Stories · Season 2 · Episode 1", title = "Episode 1", positionMs = 60_000, durationMs = 3_000_000, watched = false, episodeButtons = true, hasPrevious = true, hasNext = true)

    private fun actions(live: Boolean) = ControlsActions(
        onClose = {}, onScrub = { calls += "scrub" }, onTogglePlay = log("toggle"), onBack10 = {}, onForward30 = {},
        onPrevious = log("previous"), onNext = log("next"), onAudio = {}, onSubtitles = log("subtitles"),
        onWatchTogether = null, onMinimise = null, onSettings = log("settings"),
        onLive = if (live) log("live") else null, onChannels = if (live) log("channels") else null,
    )

    private fun show(model: ControlsModel, live: Boolean, keyboard: Boolean) {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(!keyboard)
        rule.setContent {
            val input = LocalInputModeManager.current
            if (keyboard) LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            StreamHubTheme(tokens = Tokens.themes.getValue("midnight")) {
                Box(Modifier.fillMaxSize()) { VodControls(model, actions(live), ControlsFocus.Timeline, ControlsLinks(), remember { FocusRequester() }) }
            }
        }
        rule.waitForIdle()
    }

    private fun press(key: Key) { rule.onRoot().performKeyInput { pressKey(key) }; rule.waitForIdle() }

    @Test fun aTapOnEachLiveButtonIsThatButtons() {
        show(channel, live = true, keyboard = false)
        listOf("Channels" to "channels", "Live" to "live", "Subtitles · Off" to "subtitles", "Settings" to "settings").forEach { (label, call) ->
            calls.clear()
            rule.onNodeWithContentDescription(label).performClick()
            rule.runOnIdle { assertEquals("a tap on $label", listOf(call), calls) }
        }
    }

    @Test fun aTapOnEachEpisodeButtonIsThatButtons() {
        show(episode, live = false, keyboard = false)
        listOf("Previous episode" to "previous", "Next episode" to "next", "Subtitles · Off" to "subtitles", "Settings" to "settings").forEach { (label, call) ->
            calls.clear()
            rule.onNodeWithContentDescription(label).performClick()
            rule.runOnIdle { assertEquals("a tap on $label", listOf(call), calls) }
        }
    }

    @Test fun aTapOnTheTimelineStillPlaysAndPauses() {
        show(episode, live = false, keyboard = false)
        rule.onNodeWithContentDescription("Timeline", substring = true).performClick()
        rule.runOnIdle { assertEquals(listOf("toggle"), calls) }
    }

    @Test fun theDpadWalksTheLiveRowAndComesBackToTheTimeline() {
        show(channel, live = true, keyboard = true)
        rule.onNodeWithContentDescription("Timeline, Live").assertIsFocused()
        press(Key.DirectionUp); rule.onNodeWithContentDescription("Subtitles · Off").assertIsFocused()
        press(Key.DirectionLeft); rule.onNodeWithContentDescription("Live").assertIsFocused()
        press(Key.DirectionLeft); rule.onNodeWithContentDescription("Channels").assertIsFocused()
        // The row's ends hold: nothing lies beyond them.
        press(Key.DirectionLeft); rule.onNodeWithContentDescription("Channels").assertIsFocused()
        press(Key.DirectionCenter); assertEquals(listOf("channels"), calls)
        press(Key.DirectionRight); press(Key.DirectionRight); press(Key.DirectionRight)
        rule.onNodeWithContentDescription("Settings").assertIsFocused()
        press(Key.DirectionRight); rule.onNodeWithContentDescription("Settings").assertIsFocused()
        press(Key.DirectionDown); rule.onNodeWithContentDescription("Timeline, Live").assertIsFocused()
        // OK on the timeline is pause: what a live channel could not do before the row came up for it.
        press(Key.DirectionCenter); assertEquals(listOf("channels", "toggle"), calls)
    }

    @Test fun theDpadWalksAnEpisodesRowEndToEnd() {
        show(episode, live = false, keyboard = true)
        press(Key.DirectionUp); rule.onNodeWithContentDescription("Subtitles · Off").assertIsFocused()
        press(Key.DirectionLeft); rule.onNodeWithContentDescription("Next episode").assertIsFocused()
        press(Key.DirectionLeft); rule.onNodeWithContentDescription("Previous episode").assertIsFocused()
        press(Key.DirectionRight); press(Key.DirectionRight); press(Key.DirectionRight)
        rule.onNodeWithContentDescription("Settings").assertIsFocused()
    }

    /** The focused button's pill ends at the safe margin and its neighbours make room: none overlap. */
    @Test fun aFocusedPillStaysInsideTheSafeAreaAndClearOfItsNeighbours() {
        show(channel, live = true, keyboard = true)
        press(Key.DirectionUp)
        rule.mainClock.advanceTimeBy(1_000)
        val labels = listOf("Channels", "Live", "Subtitles · Off", "Settings")
        val boxes = labels.map { rule.onNodeWithContentDescription(it).getUnclippedBoundsInRoot() }
        boxes.zipWithNext().forEachIndexed { i, (a, b) -> assertTrue("${labels[i]} ends before ${labels[i + 1]} starts", a.right <= b.left) }
        assertTrue("the pill is wider than the round button", boxes[2].right - boxes[2].left > boxes[0].right - boxes[0].left)
        assertTrue("inside the right safe margin", boxes.last().right <= rule.onRoot().getUnclippedBoundsInRoot().right - Tokens.Canvas.SafeMarginX)
    }
}

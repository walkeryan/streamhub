package com.streamhub.tv.feature.player

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The post-play screen as a remote reaches it: where focus starts, what stops the countdown, what OK plays. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class PostPlayScreenUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Before fun remote() = InstrumentationRegistry.getInstrumentation().setInTouchMode(false)

    private val played = mutableListOf<String>()
    private var replays = 0
    private var backs = 0
    private var interactions = 0

    private fun tv(model: PostPlayModel, content: @Composable () -> Unit = {}) = rule.setContent {
        val inputMode = LocalInputModeManager.current
        LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
        StreamHubTheme(tokens = Tokens.themes.getValue("midnight")) {
            Box(Modifier.fillMaxSize()) {
                PostPlayScreen(model, onPlay = { t: Tile -> played += t.id }, onReplay = { replays++ }, onBackToTitle = { backs++ }, onInteract = { interactions++ })
                content()
            }
        }
    }

    private fun press(key: Key, times: Int = 1) = repeat(times) { rule.onRoot().performKeyInput { pressKey(key) }; rule.waitForIdle() }

    @Test fun focusStartsOnPlayNowAndOpeningDoesNotStopTheCountdown() {
        tv(PostPlayFixtures.model(secondsLeft = 8, ended = true))
        rule.onNodeWithContentDescription("Play now").assertIsFocused()
        rule.onNodeWithText("UP NEXT").assertIsDisplayed()
        rule.onNodeWithText("Plays in 8 s").assertIsDisplayed()
        rule.onNodeWithText("The Lighthouse Keeper").assertIsDisplayed()
        assertEquals(0, interactions)
        press(Key.Enter)
        assertEquals(listOf("lib:demo:film:1"), played)
    }

    @Test fun movingAroundStopsTheCountdownAndReachesReplayBackAndTheCards() {
        tv(PostPlayFixtures.model(secondsLeft = 8, ended = true))
        press(Key.DirectionRight)
        rule.onNodeWithContentDescription("Replay").assertIsFocused()
        assertEquals(1, interactions)
        press(Key.Enter); assertEquals(1, replays)
        press(Key.DirectionRight)
        rule.onNodeWithContentDescription("Back to title").assertIsFocused()
        press(Key.Enter); assertEquals(1, backs)
        press(Key.DirectionDown)
        rule.onNodeWithText("More like this").assertIsDisplayed()
        press(Key.Enter)
        assertEquals(1, played.size)
        assert(played.single().startsWith("lib:demo:film:")) { played.toString() }
        assert(rule.onAllNodesWithTag("post-play-card").fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun withoutAnUpNextTitleFocusStartsOnTheFirstCard() {
        tv(PostPlayFixtures.model(upNext = false, more = 3))
        rule.onNodeWithContentDescription("The Lighthouse Keeper, 2022").assertIsFocused()
        rule.onNodeWithText("CREDITS").assertIsDisplayed()
        press(Key.Enter)
        assertEquals(listOf("lib:demo:film:1"), played)
    }

    @Test fun withNothingLikeItBackToTitleHasFocusAndTheCountdownSaysWhereItGoes() {
        tv(PostPlayFixtures.model(upNext = false, more = 0, secondsLeft = 6, ended = true, countdownPlays = false))
        rule.onNodeWithContentDescription("Back to title").assertIsFocused()
        rule.onNodeWithText("FINISHED").assertIsDisplayed()
        rule.onNodeWithTag("post-play-countdown").assertIsDisplayed()
        rule.onNodeWithText("Back to the title in 6 s").assertIsDisplayed()
        press(Key.Enter)
        assertEquals(1, backs)
    }

    @Test fun whileRecommendationsLoadTheScreenSaysSo() {
        tv(PostPlayFixtures.model(upNext = false, more = 0, loading = true))
        rule.onNodeWithText("Finding more like this…").assertIsDisplayed()
    }
}

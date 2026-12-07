package com.streamhub.tv.core.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The first screen a new TV shows. "I accept" waits three seconds; once it can be pressed it has
 * focus, so OK on the remote accepts without an arrow press first, and never lands on Exit.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class DisclaimerFocusTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun okAcceptsOnceTheCountdownIsOver() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        var accepted = 0
        var exited = 0
        rule.mainClock.autoAdvance = false
        rule.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            StreamHubTheme(tokens = Tokens.themes.getValue("midnight")) {
                DisclaimerGate("Fictional notice.", "1.0", onAccept = { accepted++ }, onExit = { exited++ })
            }
        }
        rule.mainClock.advanceTimeBy(500)
        // During the wait OK does nothing: not accept, and not Exit either.
        rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        rule.mainClock.advanceTimeBy(100)
        assertEquals(0 to 0, accepted to exited)
        rule.mainClock.advanceTimeBy(3_500)
        rule.onNodeWithText("I accept").assertIsFocused()
        rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        rule.mainClock.advanceTimeBy(100)
        assertEquals(1 to 0, accepted to exited)
    }
}

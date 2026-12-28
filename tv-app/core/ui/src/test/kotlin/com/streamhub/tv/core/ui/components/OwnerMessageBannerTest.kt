package com.streamhub.tv.core.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.click
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A message from the owner is drawn over the screen and takes nothing from it: not focus, not a key, not a touch. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class OwnerMessageBannerTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun theSenderIsNamedOrCalledTheOwner() {
        assertEquals("Message from Ryan", ownerMessageTitle("Ryan"))
        assertEquals("Message from the owner", ownerMessageTitle(null))
        assertEquals("Message from the owner", ownerMessageTitle("  "))
    }

    private var pressed = 0
    private var touched = 0
    private var text by mutableStateOf<String?>(null)
    private val focus = FocusRequester()

    private fun show(under: Boolean = true) {
        rule.setContent {
            val input = LocalInputModeManager.current
            LaunchedEffect(Unit) { input.requestInputMode(InputMode.Keyboard) }
            StreamHubTheme(tokens = Tokens.themes.getValue("midnight")) {
                Box(Modifier.fillMaxSize()) {
                    // Stands for the player: it holds focus and reacts to OK. The second box lies where the banner is drawn.
                    Box(Modifier.align(Alignment.Center).size(200.dp).testTag("player").focusRequester(focus).clickable { pressed++ })
                    if (under) Box(Modifier.align(Alignment.TopCenter).size(600.dp, 120.dp).testTag("under").clickable { touched++ })
                    OwnerMessageBanner("Ryan", text)
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun theScreenUnderItKeepsFocusAndKeys() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        show()
        rule.runOnIdle { focus.requestFocus() }
        rule.onNodeWithTag("player").assertIsFocused()
        rule.onNodeWithTag(OWNER_MESSAGE_TAG).assertDoesNotExist()

        text = "Dinner in 5 minutes"
        rule.waitForIdle()
        rule.onNodeWithText("Message from Ryan").assertExists()
        rule.onNodeWithText("Dinner in 5 minutes").assertExists()
        rule.onNodeWithTag("player").assertIsFocused()
        rule.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        assertEquals("OK still reaches the screen under the banner", 1, pressed)
        // The arrows find nothing to move to in the banner.
        rule.onRoot().performKeyInput { pressKey(Key.DirectionUp) }
        rule.waitForIdle()
        rule.onNodeWithTag(OWNER_MESSAGE_TAG).assertExists()
        rule.onNodeWithTag("under").assertIsFocused()

        text = null
        rule.waitForIdle()
        rule.onNodeWithTag(OWNER_MESSAGE_TAG).assertDoesNotExist()
        rule.onNodeWithTag("under").assertIsFocused()
    }

    /**
     * On the player screen nothing lies above the controls, so a banner that could take focus would be
     * where Up goes. Here the banner is the only thing above: Up must leave focus where it is, and
     * nothing in the banner may be focusable at all.
     */
    @Test fun nothingInTheBannerCanTakeFocus() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        text = "Dinner in 5 minutes"
        show(under = false)
        rule.runOnIdle { focus.requestFocus() }
        rule.onNodeWithTag(OWNER_MESSAGE_TAG).assertExists()
        rule.onNodeWithTag("player").assertIsFocused()
        for (key in listOf(Key.DirectionUp, Key.DirectionLeft, Key.DirectionRight, Key.DirectionDown, Key.Tab)) {
            rule.onRoot().performKeyInput { pressKey(key) }
            rule.waitForIdle()
            rule.onNodeWithTag("player").assertIsFocused()
        }
        // The player is the one thing on this screen that can hold focus.
        val focusable = SemanticsMatcher.keyIsDefined(SemanticsProperties.Focused)
        rule.onAllNodes(focusable, useUnmergedTree = true).assertCountEquals(1)
        rule.onNode(hasTestTag(OWNER_MESSAGE_TAG), useUnmergedTree = true).assert(focusable.not())
    }

    @Test fun aTouchOnItGoesToWhatIsUnderIt() {
        text = "Dinner in 5 minutes"
        show()
        rule.onNodeWithTag(OWNER_MESSAGE_TAG).performTouchInput { click() }
        rule.waitForIdle()
        assertEquals(1, touched)
    }
}

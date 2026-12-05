package com.streamhub.tv.shell

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The native receiver's prompt with the remote: focus starts on Decline, Left then OK allows. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi", application = Application::class)
class ReceiverDialogsTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val choices = mutableListOf<Boolean>()

    private fun show() {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        rule.setContent {
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                PendingCastCard(ReceiverUi(enabled = true, pending = true, controllerName = "Alex's phone"), onAccept = { choices += true }, onDecline = { choices += false })
            }
        }
        rule.waitForIdle()
    }

    private fun press(key: Key) { rule.onNode(isFocused()).performKeyInput { pressKey(key) }; rule.waitForIdle() }

    @Test fun focusStartsOnDeclineSoAStrayPressLetsNobodyIn() {
        show()
        rule.onNodeWithText("Alex's phone wants to choose and control playback on this TV.").assertExists()
        rule.onNodeWithTag("cast-decline").assertIsFocused()
        press(Key.DirectionCenter)
        assertEquals(listOf(false), choices)
    }

    @Test fun leftThenOkAllowsThePhone() {
        show()
        press(Key.DirectionLeft)
        rule.onNodeWithTag("cast-allow").assertIsFocused()
        press(Key.DirectionCenter)
        assertEquals(listOf(true), choices)
    }
}

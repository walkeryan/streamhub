package com.streamhub.tv.feature.browse.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import com.streamhub.tv.feature.browse.BrowseAccess
import com.streamhub.tv.feature.browse.BrowseActions
import com.streamhub.tv.feature.browse.FocusMemory
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * Settings with the remote: it opens on the open section's name in the list; Up and Down move along
 * the list and the pane follows; Right goes into the pane, and Left or Back from the pane comes back to
 * the open section's name, never to the one beside the row.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class SettingsFocusTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val fake = FakeAccount()
    private val owner = BrowseAccess("Alex", permissions = setOf("users.manage", "sources.manage", "system.manage"), admin = true, owner = true)
    private val actions = BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}, openSwitchProfile = {})

    private fun show(start: SettingsSection) {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        val vm = SettingsViewModel(fake)
        rule.setContent {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard); vm.start() }
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                Box(Modifier.size(960.dp, 540.dp)) {
                    val state by vm.state.collectAsState()
                    SettingsContent(state, vm, start, owner, actions, FocusMemory(), adminPanes = { _, _ -> SettingsGroup("Users") { SettingsNote("Drawn by the Users screen's own tests.") } })
                }
            }
        }
        settle(1_200)
    }

    private fun settle(ms: Long = 600) {
        repeat(4) { rule.waitForIdle(); ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS) }
        rule.waitForIdle()
    }
    private fun focused(): SemanticsNodeInteraction = rule.onNode(isFocused())
    private fun press(key: Key) { focused().performKeyInput { pressKey(key) }; settle(300) }
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; settle(300) }
    private fun paneShows(label: String) =
        assertTrue("the pane shows $label", rule.onAllNodes(hasText(label) and hasAnyAncestor(hasTestTag("settings:pane"))).fetchSemanticsNodes().isNotEmpty())
    private fun focusIsInThePane() = rule.onNode(isFocused() and hasAnyAncestor(hasTestTag("settings:pane"))).assertExists()

    @Test fun opensOnTheStartSectionsName() {
        show(SettingsSection.Appearance)
        rule.onNodeWithTag("settings:section:appearance").assertIsFocused()
        paneShows("Appearance")
    }

    @Test fun downMovesAlongTheListAndThePaneFollows() {
        show(SettingsSection.Appearance)
        press(Key.DirectionDown)
        rule.onNodeWithTag("settings:section:languages").assertIsFocused()
        paneShows("Languages")
        press(Key.DirectionUp)
        rule.onNodeWithTag("settings:section:appearance").assertIsFocused()
        paneShows("Appearance")
    }

    @Test fun rightGoesIntoThePaneAndLeftComesBackToTheOpenSection() {
        show(SettingsSection.Profile)
        rule.onNodeWithTag("settings:section:profiles").assertIsFocused()
        press(Key.DirectionRight)
        focusIsInThePane()
        // Down a few rows: Left still reaches the open section's name, not the one beside the row.
        repeat(3) { press(Key.DirectionDown) }
        focusIsInThePane()
        press(Key.DirectionLeft)
        rule.onNodeWithTag("settings:section:profiles").assertIsFocused()
        paneShows("Profile")
    }

    @Test fun backFromThePaneReturnsToTheList() {
        show(SettingsSection.Profile)
        press(Key.DirectionRight)
        focusIsInThePane()
        back()
        rule.onNodeWithTag("settings:section:profiles").assertIsFocused()
    }
}

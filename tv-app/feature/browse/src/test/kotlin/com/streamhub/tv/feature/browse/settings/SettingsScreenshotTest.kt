package com.streamhub.tv.feature.browse.settings

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.streamhub.tv.core.data.model.AuthConfig
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import com.streamhub.tv.feature.browse.BrowseAccess
import com.streamhub.tv.feature.browse.BrowseActions
import com.streamhub.tv.feature.browse.FocusMemory
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Native Settings at the TV's size, for review against the web app's: with
 * `-Pstreamhub.screenshots=<dir>` writes `settings-<name>.png`, one per section and drawer. The hub
 * is [FakeAccount]; drawers are opened by selecting the row that opens them.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class SettingsScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val out = System.getProperty("streamhub.screenshots").orEmpty()
    private val fake = FakeAccount()
    private val owner = BrowseAccess("Alex", permissions = setOf("users.manage", "sources.manage", "system.manage"), admin = true, owner = true)
    private val actions = BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}, openSwitchProfile = {})

    private fun settle(ms: Long = 800) {
        repeat(4) { rule.waitForIdle(); ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS) }
        rule.waitForIdle()
    }

    private fun show(section: SettingsSection, access: BrowseAccess = owner) {
        assumeTrue("screenshots only when -Pstreamhub.screenshots is given", out.isNotBlank())
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        val vm = SettingsViewModel(fake)
        rule.setContent {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard); vm.start() }
            CompositionLocalProvider(LocalInspectionMode provides true) {
                StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                    Box(Modifier.size(960.dp, 540.dp)) {
                        val state by vm.state.collectAsState()
                        SettingsContent(state, vm, section, access, actions, FocusMemory(), adminPanes = { _, _ -> SettingsGroup("Users") { SettingsNote("Drawn by the Users screen's own tests.") } })
                    }
                }
            }
        }
        settle(1_200)
    }

    private fun click(tag: String, index: Int = 0) {
        rule.onAllNodesWithTag(tag)[index].performScrollTo().performClick()
        settle(800)
    }

    private fun save(name: String) {
        val view = rule.activity.window.decorView
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        File(out).mkdirs()
        File(out, "settings-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun profile() { show(SettingsSection.Profile); save("profile") }
    @Test fun profileLower() { show(SettingsSection.Profile); rule.onNodeWithTag("settings:idle").performScrollTo(); settle(); save("profile-lower") }
    @Test fun nameDrawer() { show(SettingsSection.Profile); click("settings:name"); save("drawer-name") }
    @Test fun secretDrawer() { show(SettingsSection.Profile); click("settings:secret"); save("drawer-secret") }
    @Test fun idleDrawer() { show(SettingsSection.Profile); click("settings:idle"); save("drawer-idle") }
    @Test fun profileWithContentControls() {
        fake.config = AuthConfig(googleEnabled = true, contentPolicyEnabled = true, ownerPinConfigured = true)
        show(SettingsSection.Profile); save("profile-content-controls")
    }
    @Test fun devices() { show(SettingsSection.Devices); save("devices") }
    @Test fun deviceDrawer() { show(SettingsSection.Devices); click("settings:device"); save("drawer-device") }
    @Test fun appearance() { show(SettingsSection.Appearance); save("appearance") }
    @Test fun appearanceCaptions() { show(SettingsSection.Appearance); rule.onNodeWithTag("settings:captions-save").performScrollTo(); settle(); save("appearance-captions") }
    @Test fun languages() { show(SettingsSection.Languages); save("languages") }
    @Test fun rows() { show(SettingsSection.Rows); save("rows") }
    @Test fun rowsHome() { show(SettingsSection.Rows); rule.onAllNodesWithTag("settings:row")[0].performScrollTo(); settle(); save("rows-home") }
    @Test fun playback() { show(SettingsSection.Playback); save("playback") }
    @Test fun playbackServer() { show(SettingsSection.Playback); rule.onNodeWithTag("settings:reqmgr").performScrollTo(); settle(); save("playback-server") }
    @Test fun requestManagerDrawer() { show(SettingsSection.Playback); click("settings:reqmgr"); save("drawer-request-manager") }
    @Test fun services() { show(SettingsSection.Services); save("services") }
    @Test fun parental() { show(SettingsSection.Parental); save("parental") }
    @Test fun parentalPolicy() {
        fake.config = AuthConfig(contentPolicyEnabled = true, ownerPinConfigured = true)
        show(SettingsSection.Parental); save("parental-policy")
    }
    @Test fun analysis() { show(SettingsSection.Analysis); save("analysis") }
    @Test fun about() { show(SettingsSection.About); save("about") }
    @Test fun controls() { show(SettingsSection.Controls); save("controls") }
    @Test fun viewer() { show(SettingsSection.Profile, BrowseAccess("Sam")); save("viewer") }
}

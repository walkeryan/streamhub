package com.streamhub.tv.shell

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.streamhub.tv.core.ui.components.DeviceKind
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The shell's native screens a phone or tablet can see (the web app draws everything else there), at
 * a Galaxy Z Fold's cover screen upright and turned, and its inner screen:
 * `./gradlew :app:testDebugUnitTest --tests '*TouchShellScreenshotTest*' -Pstreamhub.screenshots=<dir>`.
 * The TV's own shots stay in ShellScreenshotTest, unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class TouchShellScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @androidx.compose.runtime.Composable private fun unreachable() = UnreachableScreen("http://streamhub.example:8787", onRetry = {}, onChangeServer = {}, onSettings = {}, kind = DeviceKind.Phone)
    @androidx.compose.runtime.Composable private fun settings() = TvSettingsContent(
        TvSettingsState(serverUrl = "http://streamhub.example:8787"),
        appVersion = "1.10.0", onBack = {}, onChangeServer = {}, onSignOut = {}, onInstall = {}, onCheck = {}, kind = DeviceKind.Phone,
    )

    @Config(qualifiers = "w344dp-h882dp-port-xxhdpi")
    @Test fun phonePortraitUnreachable() = rule.shoot("touch-phone-portrait-unreachable") { unreachable() }

    @Config(qualifiers = "w344dp-h882dp-port-xxhdpi")
    @Test fun phonePortraitSettings() = rule.shoot("touch-phone-portrait-settings") { settings() }

    @Config(qualifiers = "w882dp-h344dp-land-xxhdpi")
    @Test fun phoneLandscapeSettings() = rule.shoot("touch-phone-landscape-settings") { settings() }

    @Config(qualifiers = "w882dp-h1104dp-port-xhdpi")
    @Test fun foldInnerUnreachable() = rule.shoot("touch-fold-inner-unreachable") { unreachable() }
}

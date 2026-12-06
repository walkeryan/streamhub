package com.streamhub.tv.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.streamhub.tv.core.ui.components.ButtonStyle
import com.streamhub.tv.core.ui.components.GlassIcons
import com.streamhub.tv.core.ui.components.ShButton
import com.streamhub.tv.feature.browse.settings.SettingsButtons
import com.streamhub.tv.feature.browse.settings.SettingsGroup
import com.streamhub.tv.feature.browse.settings.SettingsNote
import com.streamhub.tv.feature.browse.settings.ToggleRow

/**
 * Settings → This TV: what belongs to this TV rather than to the profile (the server it uses, signing
 * it out, native browsing, the app's version and updates, phone control), drawn in the native
 * Settings pane. The same calls as [TvSettingsScreen], which stays for the shell's error screens.
 */
@Composable
fun ThisTvPane(
    appVersion: String,
    onChangeServer: () -> Unit,
    onSignOut: () -> Unit,
    nativeBrowse: Boolean?,
    onNativeBrowse: (Boolean) -> Unit,
    onPhoneControl: () -> Unit,
    vm: TvSettingsViewModel = hiltViewModel(),
) {
    val s by vm.state.collectAsStateWithLifecycle()
    ThisTvContent(s, appVersion, onChangeServer, onSignOut, vm::installUpdate, vm::checkForUpdate, nativeBrowse, onNativeBrowse, onPhoneControl)
}

@Composable
internal fun ThisTvContent(
    s: TvSettingsState,
    appVersion: String,
    onChangeServer: () -> Unit,
    onSignOut: () -> Unit,
    onInstall: () -> Unit,
    onCheck: () -> Unit,
    nativeBrowse: Boolean?,
    onNativeBrowse: (Boolean) -> Unit,
    onPhoneControl: () -> Unit,
) {
    SettingsGroup("Server", note = s.serverUrl ?: "No server set") {
        SettingsButtons {
            ShButton("Change server", onChangeServer, Modifier.testTag("tv:change-server"))
            ShButton("Sign out of this TV", onSignOut, icon = GlassIcons.Leave, style = ButtonStyle.Danger)
        }
    }
    if (nativeBrowse != null) SettingsGroup("Browsing") {
        ToggleRow("Native browsing", nativeBrowse, onNativeBrowse, Modifier.testTag("tv:native-browse"),
            hint = if (nativeBrowse) "Home, title pages, libraries and Settings are drawn by the TV itself; other screens open the web app."
            else "Every screen is the web app. Native browsing draws Home, title pages and libraries on the TV, faster.")
    }
    SettingsGroup("App version", note = "StreamHub for Android TV $appVersion") {
        s.updateStatus?.let { SettingsNote(it) }
        SettingsButtons {
            val update = s.update
            if (update != null) ShButton("Install ${update.versionName}", onInstall, enabled = !s.updateBusy, icon = GlassIcons.Download, style = ButtonStyle.Primary)
            ShButton(if (s.checking) "Checking…" else "Check for updates", onCheck, enabled = !s.checking && !s.updateBusy)
        }
    }
    SettingsGroup("Phone control", note = "Allow a phone using this profile to request control of this TV. You approve each new connection.") {
        SettingsButtons { ShButton("Phone control", onPhoneControl) }
    }
}

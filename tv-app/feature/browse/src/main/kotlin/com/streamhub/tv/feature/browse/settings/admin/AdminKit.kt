package com.streamhub.tv.feature.browse.settings.admin

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.streamhub.tv.core.ui.components.QrTile
import com.streamhub.tv.core.ui.theme.LocalThemeTokens
import com.streamhub.tv.feature.browse.PanelNote
import com.streamhub.tv.feature.browse.PanelRow
import com.streamhub.tv.feature.browse.settings.SettingRow
import com.streamhub.tv.feature.browse.settings.SettingsGroup
import com.streamhub.tv.feature.browse.settings.SettingsNote
import com.streamhub.tv.feature.browse.settings.SideDrawer

/*
 * Small pieces Users and Sources share, built from the Settings kit.
 */

/** A failed read: the hub's words, and a row to try again. */
@Composable
internal fun LoadFailed(title: String, message: String, retry: () -> Unit, memoryKey: String = "retry:$title") {
    SettingsGroup(title) {
        SettingsNote(message, error = true)
        SettingRow("Try again", retry, memoryKey = memoryKey)
    }
}

/** A line in the danger colour inside a drawer. */
@Composable
internal fun PanelError(text: String) = PanelNote(text, color = LocalThemeTokens.current.danger)

/**
 * A link shown once, in a drawer: what it is for, the address as text, and a QR code a phone can
 * scan (a TV has no clipboard). Done takes focus.
 */
@Composable
internal fun LinkDrawer(link: ShownLink, onDismiss: () -> Unit) {
    SideDrawer(link.title, onDismiss, width = 380.dp) { first ->
        PanelNote(link.text)
        Box(Modifier.fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) { QrTile(link.url, size = 176.dp) }
        Text(link.url, color = androidx.compose.ui.graphics.Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, lineHeight = 18.sp,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
        PanelNote("Scan the code with a phone, or type the address on the device they will use.")
        PanelRow("Done", onDismiss, Modifier.focusRequester(first))
    }
}

/** The next of [choices] after [current], round to the first: a value set by pressing OK on its row. */
internal fun <T> cycle(choices: List<T>, current: T): T = choices[(choices.indexOf(current) + 1).mod(choices.size)]

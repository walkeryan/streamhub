package com.streamhub.tv.shell

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.streamhub.tv.core.ui.components.ButtonStyle
import com.streamhub.tv.core.ui.components.DialogText
import com.streamhub.tv.core.ui.components.DialogTitle
import com.streamhub.tv.core.ui.components.GlassIcons
import com.streamhub.tv.core.ui.components.GlassPanel
import com.streamhub.tv.core.ui.components.ShButton

/**
 * A phone asks to control this TV. Focus opens on Decline, not on Allow: a stray press on the remote
 * must not let a phone in (as the web app's receiver). Back declines.
 */
@Composable
fun PendingCastDialog(ui: ReceiverUi, onAccept: () -> Unit, onDecline: () -> Unit) {
    Dialog(onDismissRequest = { if (!ui.deciding) onDecline() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        PendingCastCard(ui, onAccept, onDecline)
    }
}

@Composable
internal fun PendingCastCard(ui: ReceiverUi, onAccept: () -> Unit, onDecline: () -> Unit) {
    val decline = remember { FocusRequester() }
    GlassPanel(Modifier.width(600.dp).testTag("cast-pending")) {
        DialogTitle("Allow this phone to control the TV?")
        DialogText("${ui.controllerName?.takeIf { it.isNotBlank() } ?: "A phone"} wants to choose and control playback on this TV.")
        ui.error?.let { DialogText(it, fontSize = 16.sp) }
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            ShButton("Allow connection", onAccept, Modifier.testTag("cast-allow"), enabled = !ui.deciding, style = ButtonStyle.Primary)
            ShButton("Decline", onDecline, Modifier.focusRequester(decline).testTag("cast-decline"), enabled = !ui.deciding)
        }
    }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { decline.requestFocus() } }
}

/** Phone control for this TV: allow phones using this profile to ask for control; who is in control; remove them. */
@Composable
fun PhoneControlDialog(ui: ReceiverUi, enabled: Boolean, onToggle: (Boolean) -> Unit, onRemove: () -> Unit, onClose: () -> Unit) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        PhoneControlCard(ui, enabled, onToggle, onRemove, onClose)
    }
}

@Composable
internal fun PhoneControlCard(ui: ReceiverUi, enabled: Boolean, onToggle: (Boolean) -> Unit, onRemove: () -> Unit, onClose: () -> Unit) {
    val first = remember { FocusRequester() }
    GlassPanel(Modifier.width(640.dp).testTag("phone-control")) {
        DialogTitle("Phone control")
        DialogText("Allow a phone using this profile to request control of this TV. Each new connection needs your approval.")
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            ShButton("Allow phone control", { onToggle(true) }, Modifier.focusRequester(first).testTag("phone-on"), icon = if (enabled) GlassIcons.Check else null, style = if (enabled) ButtonStyle.Primary else ButtonStyle.Secondary)
            ShButton("Do not allow", { onToggle(false) }, Modifier.testTag("phone-off"), icon = if (!enabled) GlassIcons.Check else null, style = if (!enabled) ButtonStyle.Primary else ButtonStyle.Secondary)
        }
        if (enabled) DialogText(ui.controllerName?.takeIf { ui.connected }?.let { "Controlled by $it" } ?: "Available to phones using this profile.", fontSize = 16.sp)
        ui.error?.let { DialogText(it, fontSize = 16.sp) }
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            ShButton("Close", onClose, Modifier.testTag("phone-close"))
            if (ui.connected) ShButton("Remove controller", onRemove, Modifier.testTag("phone-remove"), enabled = !ui.deciding, style = ButtonStyle.Danger)
        }
    }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
}

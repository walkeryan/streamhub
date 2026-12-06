package com.streamhub.tv.feature.browse

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.launch

/**
 * Live TV's, Sports' and Recordings' side panels: the shared [SidePanel] (the library's look) over a
 * dimmed page. [first] takes focus when it opens and whenever [focusKey] changes. Back closes it; Left
 * does too unless the panel holds a text field ([leftCloses] false, so Left moves the cursor).
 */
@Composable
internal fun SideDrawer(
    title: String,
    onClose: () -> Unit,
    first: FocusRequester,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    width: Dp = 340.dp,
    tag: String = "drawer",
    leftCloses: Boolean = true,
    focusKey: Any? = Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(modifier.fillMaxSize().background(Color(0x66000000)).testTag("$tag:veil"), contentAlignment = Alignment.CenterEnd) {
        SidePanel(title, onClose, tag = tag, subtitle = subtitle, width = width, leftCloses = leftCloses, focusKey = null) { content() }
    }
    LaunchedEffect(focusKey) { withFrameNanos { }; withFrameNanos { }; first.requestFocusSafely() }
}

@Composable
internal fun DrawerSection(label: String) = PanelSection(label)

@Composable
internal fun DrawerNote(text: String, color: Color? = null, modifier: Modifier = Modifier) =
    PanelNote(text, modifier, color ?: Look.Dim)

/**
 * Focus back to where it was on the page, once a panel that traps it has gone (asked at once, the
 * panel would still refuse to let it out).
 */
@Composable
internal fun rememberRestore(memory: FocusMemory): () -> Unit {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    return remember(memory) {
        {
            // What had focus before the panel: the page may hand focus to its first item meanwhile.
            val key = memory.last
            scope.launch { withFrameNanos { }; withFrameNanos { }; if (key == null || !memory.request(key)) memory.restore() }
            Unit
        }
    }
}

/** A thin line between a panel's groups. */
@Composable
internal fun DrawerDivider() {
    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp).height(1.dp).background(Color.White.copy(alpha = 0.1f)))
}

/** One choice of several (a tick says which is in force). */
@Composable
internal fun DrawerChoice(label: String, checked: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, detail: String? = null, enabled: Boolean = true) =
    PanelRow(label, onClick, modifier, detail = detail, checkable = true, checked = checked, enabled = enabled)

/** An action row; [danger] ones are red. */
@Composable
internal fun DrawerAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, detail: String? = null, enabled: Boolean = true, danger: Boolean = false, chevron: Boolean = false) =
    PanelRow(label, onClick, modifier, detail = detail, enabled = enabled, danger = danger, chevron = chevron)

/** A switch row: the tick and the word both say it. */
@Composable
internal fun DrawerToggle(label: String, on: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) =
    PanelRow(label, onClick, modifier, detail = if (on) "On" else "Off", checkable = true, checked = on, enabled = enabled)

/**
 * A question asked over the page (delete, restore): its title and words, then the choices in a row,
 * the safe one first. Back is the safe one.
 */
@Composable
internal fun ConfirmDialog(
    title: String,
    body: String,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismiss: String = "Cancel",
    tag: String = "confirm",
) {
    val first = remember { FocusRequester() }
    BackHandler { onDismiss() }
    Box(Modifier.fillMaxSize().background(Color(0x99000000)).testTag(tag), contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(400.dp).shadow(24.dp, RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp)).background(Look.Panel)
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(18.dp))
                .focusProperties { onExit = { cancelFocusChange() } }.focusGroup()
                .padding(22.dp),
        ) {
            Text(title, style = Look.Heading, maxLines = 2, overflow = Look.Ellipsis)
            Text(body, style = Look.Body, modifier = Modifier.padding(top = 8.dp))
            Row(Modifier.padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                GlassChip(dismiss, onDismiss, Modifier.focusRequester(first).testTag("$tag:dismiss"))
                GlassChip(confirm, onConfirm, Modifier.testTag("$tag:ok"))
            }
        }
    }
    LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocusSafely() }
}

/** A short message that goes away by itself (what the web app's toasts say). */
@Composable
internal fun Toast(text: String?, modifier: Modifier = Modifier) {
    if (text == null) return
    Box(modifier.fillMaxSize().padding(bottom = 26.dp), contentAlignment = Alignment.BottomCenter) {
        Text(text, style = Look.Caption.copy(fontSize = 13.sp, color = Look.Ink), modifier = Modifier.clip(RoundedCornerShape(18.dp)).background(Color.White).padding(horizontal = 16.dp, vertical = 8.dp).testTag("toast"))
    }
}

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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.streamhub.tv.core.ui.components.GlassRow
import com.streamhub.tv.core.ui.components.LocalPillRows
import com.streamhub.tv.core.ui.components.OnOffPill
import com.streamhub.tv.core.ui.theme.LocalThemeTokens
import com.streamhub.tv.core.ui.theme.glass

/** The side panel's card, as the player's settings drawer draws it: near-black, a little see-through. */
private val DrawerInk = Color(0xF20D0E12)

/**
 * A side panel at the right edge in the player's settings-drawer look (SettingsDrawer.kt): a heading,
 * then rows that are white pills on focus. Focus cannot leave it by the D-pad; Back (or [onClose])
 * closes it, and the opener takes focus back. [first] takes focus when it opens.
 */
@Composable
internal fun SideDrawer(
    title: String,
    onClose: () -> Unit,
    first: FocusRequester,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    width: Dp = 420.dp,
    tag: String = "drawer",
    content: @Composable ColumnScope.() -> Unit,
) {
    BackHandler { onClose() }
    Box(modifier.fillMaxSize().background(Color(0x66000000)).testTag("$tag:veil")) {
        CompositionLocalProvider(LocalPillRows provides true) {
            Column(
                Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(width).padding(top = 18.dp, bottom = 18.dp, end = 18.dp)
                    .shadow(24.dp, RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp)).background(DrawerInk)
                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(18.dp))
                    .focusProperties { onExit = { cancelFocusChange() } }
                    .focusGroup()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 22.dp)
                    .testTag(tag),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                DrawerHeading(title, subtitle)
                content()
            }
        }
    }
    LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocusSafely() }
}

/** The drawer's head: what it is about, then a line of facts. */
@Composable
internal fun DrawerHeading(title: String, facts: String?) {
    val g = glass
    Column(Modifier.padding(start = 10.dp, end = 8.dp, bottom = 10.dp)) {
        Text(title, color = g.text, fontSize = 22.sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        facts?.let { Text(it, color = g.muted, fontSize = 15.sp, lineHeight = 21.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp)) }
    }
}

/** A group's name inside a drawer. */
@Composable
internal fun DrawerSection(label: String) {
    val g = glass
    Text(label.uppercase(), color = g.dim, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.padding(start = 18.dp, top = 12.dp, bottom = 4.dp))
}

/** A line of explanation or an error inside a drawer. */
@Composable
internal fun DrawerNote(text: String, color: Color? = null, modifier: Modifier = Modifier) {
    val g = glass
    Text(text, color = color ?: g.muted, fontSize = 14.sp, lineHeight = 19.sp, modifier = modifier.padding(horizontal = 18.dp, vertical = 4.dp))
}

/** A thin line between a drawer's groups. */
@Composable
internal fun DrawerDivider() {
    val g = glass
    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp).height(1.dp).background(g.line))
}

/** One choice of several (a tick says which is in force). */
@Composable
internal fun DrawerChoice(label: String, checked: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, detail: String? = null, enabled: Boolean = true) {
    GlassRow(label, onClick, modifier.fillMaxWidth(), detail = detail, checkable = true, checked = checked, enabled = enabled, height = 46.dp)
}

/** An action row. */
@Composable
internal fun DrawerAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, detail: String? = null, enabled: Boolean = true, danger: Boolean = false) {
    val t = LocalThemeTokens.current
    GlassRow(label, onClick, modifier.fillMaxWidth(), detail = detail, enabled = enabled, height = 46.dp,
        trailing = if (danger) { { Box(Modifier.padding(start = 8.dp).width(8.dp).height(8.dp).clip(RoundedCornerShape(4.dp)).background(t.danger)) } } else null)
}

/** A switch row: the knob and the word both say it. */
@Composable
internal fun DrawerToggle(label: String, on: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    GlassRow(label, onClick, modifier.fillMaxWidth(), enabled = enabled, height = 46.dp, trailing = { OnOffPill(on) })
}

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
    val g = glass
    BackHandler { onDismiss() }
    Box(Modifier.fillMaxSize().background(Color(0x99000000)).testTag(tag), contentAlignment = Alignment.Center) {
        Column(
            Modifier.width(460.dp).shadow(24.dp, RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp)).background(DrawerInk)
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(18.dp))
                .focusProperties { onExit = { cancelFocusChange() } }.focusGroup()
                .padding(26.dp),
        ) {
            Text(title, color = g.text, fontSize = 22.sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(body, color = g.muted, fontSize = 15.sp, lineHeight = 21.sp, modifier = Modifier.padding(top = 8.dp))
            Row(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                com.streamhub.tv.core.ui.components.ShButton(dismiss, onDismiss, Modifier.focusRequester(first).testTag("$tag:dismiss"))
                com.streamhub.tv.core.ui.components.ShButton(confirm, onConfirm, Modifier.testTag("$tag:ok"), style = com.streamhub.tv.core.ui.components.ButtonStyle.Danger)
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

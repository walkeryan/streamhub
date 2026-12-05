package com.streamhub.tv.feature.browse

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.streamhub.tv.core.ui.components.outerGlow

/** The red of a destructive action ("Remove from library"). */
internal val Danger = Color(0xFFFF6B5E)

/**
 * A side panel at the right edge of a browsing screen (Sort, Filter, a card's actions), in the
 * native menu's look: a near-black card, rows that turn into white pills on focus. While it shows,
 * focus stays inside it; Back closes it, and so does Left unless [leftCloses] is false (a sub-page
 * uses Left to go back instead: pass [onLeft]). [content] gets the requester of the row that should
 * take focus first; the panel focuses it when it opens.
 *
 * Callers put it last in a full-size Box (it aligns itself to the end) inside their own
 * AnimatedVisibility, and give focus back to the control that opened it in [onClose].
 */
@Composable
fun SidePanel(
    title: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    tag: String = "side-panel",
    subtitle: String? = null,
    width: Dp = 300.dp,
    leftCloses: Boolean = true,
    onLeft: (() -> Unit)? = null,
    /** A new value moves focus back onto [content]'s first row (a sub-page opened or closed). */
    focusKey: Any? = Unit,
    content: @Composable ColumnScope.(first: FocusRequester) -> Unit,
) {
    val first = remember { FocusRequester() }
    BackHandler { onClose() }
    Box(modifier.fillMaxHeight().width(width + 18.dp).padding(top = 14.dp, bottom = 14.dp, end = 18.dp)) {
        Column(
            Modifier.fillMaxHeight().width(width)
                // The panel is opaque, so an ordinary shadow cannot show through it.
                .shadow(24.dp, RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp)).background(Look.Panel)
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(18.dp))
                .testTag(tag)
                .onPreviewKeyEvent { e ->
                    if (e.key != Key.DirectionLeft) return@onPreviewKeyEvent false
                    when {
                        onLeft != null -> { if (e.type == KeyEventType.KeyDown) onLeft(); true }
                        leftCloses -> { if (e.type == KeyEventType.KeyDown) onClose(); true }
                        else -> false
                    }
                }
                // The D-pad cannot leave the panel; a screen moving focus back (the panel closing) can.
                .focusProperties { onExit = { if (requestedFocusDirection in TRAPPED) cancelFocusChange() } }
                .focusGroup()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(title, style = Look.Heading, maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.padding(start = 10.dp, bottom = if (subtitle == null) 10.dp else 2.dp))
            subtitle?.let { Text(it, style = Look.Small, maxLines = 2, overflow = Look.Ellipsis, modifier = Modifier.padding(start = 10.dp, bottom = 10.dp)) }
            content(first)
        }
    }
    LaunchedEffect(focusKey) { withFrameNanos { }; runCatching { first.requestFocus() } }
}

private val TRAPPED = setOf(FocusDirection.Up, FocusDirection.Down, FocusDirection.Left, FocusDirection.Right, FocusDirection.Next, FocusDirection.Previous)

/** A heading inside a [SidePanel] ("Direction", "Genre"). */
@Composable
fun PanelSection(label: String, modifier: Modifier = Modifier) {
    Text(label.uppercase(), style = Look.MenuHead, modifier = modifier.padding(start = 10.dp, top = 10.dp, bottom = 3.dp))
}

/** A line of text inside a [SidePanel]: a status ("Loading…") or a note. */
@Composable
fun PanelNote(text: String, modifier: Modifier = Modifier, color: Color = Look.Dim) {
    Text(text, style = Look.Small.copy(color = color, fontSize = 11.sp), modifier = modifier.padding(horizontal = 10.dp, vertical = 4.dp))
}

/**
 * A row of a [SidePanel]: an optional icon or tick, the label, a detail at the end (a count, the value
 * in force) and a chevron when it opens a page. [checked] draws a tick, so the choice in force is
 * never told by colour alone. Disabled rows are dimmed and skipped by the D-pad.
 */
@Composable
fun PanelRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    detail: String? = null,
    checkable: Boolean = false,
    checked: Boolean = false,
    chevron: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val base = if (danger) Danger else Color.White
    val ink = (if (focused) Look.Ink else base).copy(alpha = if (enabled) 1f else 0.45f)
    Row(
        modifier.fillMaxWidth().height(34.dp).clip(CircleShape)
            .background(if (focused) (if (danger) Danger.copy(alpha = 0.95f) else Color.White) else Color.Transparent)
            .clickable(source, null, enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label; if (checkable || checked) selected = checked }
            .testTag("panel:$label")
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (checkable || checked) {
            Box(Modifier.size(14.dp)) { if (checked) Image(Icons.Check, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(if (focused) Look.Ink else Look.Accent)) }
        }
        if (icon != null) Image(icon, null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(ink))
        Text(label, style = Look.Menu.copy(color = ink, fontSize = 13.sp), maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.weight(1f))
        if (detail != null) Text(detail, style = Look.Small.copy(color = if (focused) Look.Ink.copy(alpha = 0.7f) else Look.Dim, fontSize = 11.sp), maxLines = 1)
        if (chevron) Image(Icons.ChevronRight, null, Modifier.size(11.dp), colorFilter = ColorFilter.tint(ink))
    }
}

/**
 * A glass chip of a top bar ("Recently added", "A to Z", "Genre: Drama ✕"): see-through at rest, a
 * white pill with an accent glow on focus (drawn outside the edge, never a shadow under the glass).
 */
@Composable
fun GlassChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    trailing: ImageVector? = null,
    selected: Boolean = false,
    description: String = label,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val ink = if (focused) Look.Ink else Color.White
    Row(
        modifier.height(26.dp)
            .then(if (focused) Modifier.outerGlow(Look.Accent.copy(alpha = 0.55f), 8.dp, 13.dp) else Modifier)
            .clip(CircleShape)
            .background(if (focused) Color.White else if (selected) Color(0x40FFFFFF) else Color(0x24FFFFFF))
            .border(1.dp, if (focused) Color.Transparent else if (selected) Color.White.copy(alpha = 0.8f) else Color.White.copy(alpha = 0.16f), CircleShape)
            .clickable(source, null, onClick = onClick)
            .semantics { contentDescription = description }
            .testTag("chip:$label")
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (icon != null) Image(icon, null, Modifier.size(12.dp), colorFilter = ColorFilter.tint(ink))
        Text(label, style = Look.Tab.copy(color = ink, fontSize = 11.sp), maxLines = 1)
        if (trailing != null) Image(trailing, null, Modifier.size(10.dp), colorFilter = ColorFilter.tint(ink))
    }
}

/** Focus on [r] after the next frame (a panel closed and the control that opened it is back). */
internal suspend fun focusSoon(r: FocusRequester) { withFrameNanos { }; runCatching { r.requestFocus() } }

internal fun Modifier.requester(r: FocusRequester?): Modifier = if (r == null) this else focusRequester(r)

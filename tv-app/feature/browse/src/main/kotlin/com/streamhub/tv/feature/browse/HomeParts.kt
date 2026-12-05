package com.streamhub.tv.feature.browse

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.streamhub.tv.core.ui.components.GlassIcons
import kotlinx.coroutines.delay

/*
 * The pieces Home, For You, My List and Requests share: pill buttons, banners, the "See all" card,
 * the side panel (the player's drawer pattern), the empty state and the short message at the foot.
 */

/** A pill that turns white on focus (the menu's look); [primary] is white already. */
@Composable
internal fun PillButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    primary: Boolean = false,
    enabled: Boolean = true,
    selected: Boolean = false,
    description: String = label,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val fill = when {
        focused -> Color.White
        primary -> Color.White.copy(alpha = 0.9f)
        selected -> Color.White.copy(alpha = 0.22f)
        else -> Color.Black.copy(alpha = 0.28f)
    }
    val ink = if (focused || primary) Look.Ink else Color.White
    Row(
        modifier.height(32.dp).clip(CircleShape).background(fill)
            .border(1.dp, if (focused || primary) Color.Transparent else if (selected) Color.White.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.14f), CircleShape)
            .clickable(source, null, enabled = enabled, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        val alpha = if (enabled) 1f else 0.45f
        icon?.let { Image(it, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(ink.copy(alpha = alpha))) }
        Text(label, style = Look.Caption.copy(color = ink.copy(alpha = alpha), fontSize = Look.Tab.fontSize), maxLines = 1)
    }
}

/** The carousel's place among the featured titles. */
@Composable
internal fun Dots(count: Int, index: Int, modifier: Modifier = Modifier) {
    Row(modifier.testTag("hero-dots"), horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        repeat(count) { i ->
            Box(Modifier.size(if (i == index) 16.dp else 6.dp, 6.dp).clip(CircleShape).background(if (i == index) Color.White else Color.White.copy(alpha = 0.4f)))
        }
    }
}

/** A banner over Home's rows: a line to open, and its button (Dismiss, Join). */
@Composable
internal fun Banner(
    text: String,
    detail: String?,
    icon: ImageVector,
    action: String,
    actionIcon: ImageVector,
    onOpen: () -> Unit,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    openModifier: Modifier = Modifier,
    actionModifier: Modifier = Modifier,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Row(modifier.padding(start = Look.ContentStart, end = 48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            openModifier.weight(1f, fill = false).widthIn(max = 640.dp).height(34.dp).clip(RoundedCornerShape(10.dp))
                .background(if (focused) Color.White else Color.Black.copy(alpha = 0.34f))
                .clickable(source, null, onClick = onOpen)
                .semantics { contentDescription = text }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            val ink = if (focused) Look.Ink else Color.White
            Image(icon, null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(if (focused) ink else Look.Accent))
            Text(text, style = Look.Caption.copy(color = ink, fontSize = Look.Tab.fontSize), maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            detail?.let { Text("· $it", style = Look.Small.copy(color = if (focused) Look.Ink.copy(alpha = 0.7f) else Look.Muted), maxLines = 1, overflow = Look.Ellipsis) }
        }
        PillButton(action, onAction, actionModifier, icon = actionIcon)
    }
}

/** A row's last card: "See all", the size of the row's cards. */
@Composable
internal fun SeeAllCard(layout: CardLayout, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val (w, h) = layout.size()
    Box(
        modifier.size(w, h).clip(RoundedCornerShape(Look.CardRadius))
            .background(if (focused) Color.White else Color.White.copy(alpha = 0.1f))
            .border(1.dp, Color.White.copy(alpha = if (focused) 0f else 0.2f), RoundedCornerShape(Look.CardRadius))
            .clickable(source, null, onClick = onClick)
            .semantics { contentDescription = "See all" }
            .testTag("see-all"),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Image(GlassIcons.ChevronRight, null, Modifier.size(22.dp), colorFilter = ColorFilter.tint(if (focused) Look.Ink else Color.White))
            Text("See all", style = Look.Caption.copy(color = if (focused) Look.Ink else Color.White))
        }
    }
}

/** A screen with nothing on it yet: what it is for, and the way to fill it. */
@Composable
internal fun EmptyState(title: String, hint: String, action: String?, onAction: () -> Unit, modifier: Modifier = Modifier, actionModifier: Modifier = Modifier) {
    Column(modifier.padding(start = Look.ContentStart + 6.dp, top = 12.dp).widthIn(max = 520.dp).testTag("empty"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = Look.Heading)
        Text(hint, style = Look.Body)
        if (action != null) PillButton(action, onAction, actionModifier.padding(top = 6.dp), icon = Icons.Plus, primary = true)
    }
}

/**
 * A side panel on the right over the washed-out page (the player's settings drawer): a title, then
 * its controls. Focus stays in it; Back closes it and [onClose] puts focus back where it was.
 */
@Composable
internal fun SidePanel(
    title: String,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    width: Dp = 380.dp,
    content: @Composable ColumnScope.(first: FocusRequester) -> Unit,
) {
    val first = remember { FocusRequester() }
    BackHandler { onClose() }
    Box(modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)).testTag("panel")) {
        Column(
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(width).padding(top = 18.dp, bottom = 18.dp, end = 18.dp)
                .shadow(24.dp, RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp)).background(Look.Panel)
                .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(18.dp))
                .focusProperties { onExit = { cancelFocusChange() } }
                .verticalScroll(rememberScrollState()).padding(horizontal = 22.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(title, style = Look.Heading, maxLines = 2, overflow = Look.Ellipsis)
            subtitle?.let { Text(it, style = Look.Body, maxLines = 4, overflow = Look.Ellipsis) }
            content(first)
        }
    }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
}

/** A full-width row of a side panel. */
@Composable
internal fun PanelItem(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, icon: ImageVector? = null) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Row(
        modifier.fillMaxWidth().height(36.dp).clip(CircleShape).background(if (focused) Color.White else Color.Transparent)
            .clickable(source, null, enabled = enabled, onClick = onClick).semantics { contentDescription = label }.testTag("panel:$label")
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val ink = (if (focused) Look.Ink else Color.White).copy(alpha = if (enabled) 1f else 0.5f)
        icon?.let { Image(it, null, Modifier.size(15.dp), colorFilter = ColorFilter.tint(ink)) }
        Text(label, style = Look.Menu.copy(color = ink), maxLines = 1, overflow = Look.Ellipsis)
    }
}

/** The short message at the foot of a screen; it goes after a few seconds. */
@Composable
internal fun BoxScope.ToastHost(toast: Toast?) {
    var shown by remember { mutableStateOf<Toast?>(null) }
    LaunchedEffect(toast) { if (toast != null) { shown = toast; delay(3_500); shown = null } }
    AnimatedVisibility(shown != null, Modifier.align(Alignment.BottomCenter).padding(bottom = 28.dp), enter = fadeIn(tween(150)), exit = fadeOut(tween(200))) {
        Text(
            shown?.text.orEmpty(), style = Look.Caption.copy(fontSize = Look.Tab.fontSize), textAlign = TextAlign.Center, maxLines = 2,
            modifier = Modifier.widthIn(max = 520.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xF01B1E26)).padding(horizontal = 16.dp, vertical = 9.dp).testTag("toast"),
        )
    }
}

/**
 * The remote's ways to ask for a card's actions: the Menu key, or OK held down. [onMenu] answers
 * whether it opened something; the OK that follows a hold is not also a press.
 * TODO(feat/tv-library-parity): the shared card menu replaces the row-specific sheets this opens.
 */
internal fun Modifier.cardMenuKeys(onMenu: () -> Boolean): Modifier = composed {
    var held by remember { mutableStateOf(false) }
    onPreviewKeyEvent { e ->
        val ok = e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
        when {
            e.key == Key.Menu -> if (e.type == KeyEventType.KeyDown) onMenu() else false
            ok && e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount > 0 -> { if (!held) held = onMenu(); held }
            ok && e.type == KeyEventType.KeyUp && held -> { held = false; true }
            else -> false
        }
    }
}

/** Focus moved off a group of controls for good: [onLeave] runs once. */
internal fun Modifier.onFocusLeft(onLeave: () -> Unit): Modifier = composed {
    var had by remember { mutableStateOf(false) }
    onFocusChanged { if (it.hasFocus) had = true else if (had) { had = false; onLeave() } }
}

/** A line of facts under a heading ("12 items"). */
@Composable
internal fun Count(text: String, modifier: Modifier = Modifier) = Text(text, style = Look.Small.copy(color = Look.Muted), modifier = modifier)

/** Space before the first focusable of a panel's body. */
@Composable
internal fun PanelGap() = Box(Modifier.height(4.dp).heightIn(min = 4.dp))

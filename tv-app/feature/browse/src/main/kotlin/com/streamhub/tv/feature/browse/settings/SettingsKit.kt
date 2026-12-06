package com.streamhub.tv.feature.browse.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusGroup
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.focus.focusProperties
import com.streamhub.tv.feature.browse.FocusMemory
import com.streamhub.tv.feature.browse.PanelNote
import com.streamhub.tv.feature.browse.PanelRow
import com.streamhub.tv.feature.browse.SidePanel
import com.streamhub.tv.feature.browse.remembered
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import com.streamhub.tv.core.ui.components.ButtonStyle
import com.streamhub.tv.core.ui.components.DialogText
import com.streamhub.tv.core.ui.components.DialogTitle
import com.streamhub.tv.core.ui.components.GlassButton
import com.streamhub.tv.core.ui.components.GlassIcons
import com.streamhub.tv.core.ui.components.GlassPanel
import com.streamhub.tv.core.ui.components.GlassRow
import com.streamhub.tv.core.ui.components.GroupLabel
import com.streamhub.tv.core.ui.components.LocalPillRows
import com.streamhub.tv.core.ui.components.OnOffPill
import com.streamhub.tv.core.ui.components.ShButton
import com.streamhub.tv.core.ui.components.ShTextField
import com.streamhub.tv.core.ui.theme.LocalThemeTokens
import com.streamhub.tv.core.ui.theme.glass

/*
 * The pieces every Settings section is made of, in the glass look of the player's side panel: rows
 * are white pills on focus, choices open in a drawer on the right, and lists that can be reordered
 * have Move up / Move down at the end of each row. Sections (this package and settings.admin) build
 * only from these, so the whole of Settings reads as one screen.
 */

/** A titled block of a section: a heading, an optional line under it, then its rows. */
@Composable
fun SettingsGroup(
    title: String,
    modifier: Modifier = Modifier,
    note: String? = null,
    meta: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val g = glass
    CompositionLocalProvider(LocalPillRows provides true) {
        GlassPanel(
            modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            padding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = g.text, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                meta?.let { Text(it, color = g.dim, fontSize = 14.sp, maxLines = 1) }
            }
            note?.let { SettingsNote(it) }
            content()
        }
    }
}

/** A line of explanation in a group; [error] says it in the theme's danger colour. */
@Composable
fun SettingsNote(text: String, modifier: Modifier = Modifier, error: Boolean = false, maxLines: Int = 6) {
    val t = LocalThemeTokens.current
    Text(
        text, modifier.padding(horizontal = 8.dp, vertical = 4.dp), color = if (error) t.danger else glass.muted,
        fontSize = 14.sp, lineHeight = 20.sp, maxLines = maxLines, overflow = TextOverflow.Ellipsis,
    )
}

/** A small caption inside a group, above a run of rows ("Theme", "Captions"). */
@Composable
fun SettingsLabel(text: String, modifier: Modifier = Modifier) {
    GroupLabel(text, modifier.padding(start = 10.dp, top = 10.dp, bottom = 4.dp))
}

/** A row that does something: its label, what is in force at the end, an optional tick in front. */
@Composable
fun SettingRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
    enabled: Boolean = true,
    checkable: Boolean = false,
    checked: Boolean = false,
    height: Dp = 46.dp,
    trailing: (@Composable () -> Unit)? = null,
    /** Its key in the screen's focus memory, unique in the pane (the label unless rows share one). */
    memoryKey: String = label,
) {
    CompositionLocalProvider(LocalPillRows provides true) {
        GlassRow(label, onClick, modifier.fillMaxWidth().remembered(LocalSettingsMemory.current, "row:$memoryKey"), detail = detail, checkable = checkable, checked = checked, enabled = enabled, height = height, trailing = trailing)
    }
}

/** A row that opens a choice in a drawer: what is chosen now, and the chevron that says there is more. */
@Composable
fun ChoiceRow(label: String, value: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val g = glass
    SettingRow(label, onClick, modifier, detail = value, enabled = enabled, trailing = {
        Image(GlassIcons.ChevronRight, null, Modifier.padding(start = 8.dp).size(16.dp), colorFilter = ColorFilter.tint(g.dim))
    })
}

/** An on/off row: OK flips it. The switch says the state by its knob's side, not by colour alone. */
@Composable
fun ToggleRow(label: String, on: Boolean, onToggle: (Boolean) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, hint: String? = null) {
    SettingRow(label, { onToggle(!on) }, modifier, enabled = enabled, trailing = { OnOffPill(on) })
    hint?.let { SettingsNote(it, Modifier.padding(start = 10.dp)) }
}

/** Text buttons side by side under a group's rows, wrapping onto a second line when they do not fit. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsButtons(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    FlowRow(
        modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) { content() }
}

/** A small pill beside a name: "This device", "Shared", "Linked". [good] tints it in the success colour. */
@Composable
fun SettingsPill(text: String, good: Boolean = false, warn: Boolean = false) {
    val t = LocalThemeTokens.current
    val g = glass
    val tint = when { good -> t.success; warn -> t.danger; else -> g.muted }
    Box(
        Modifier.padding(start = 8.dp).clip(RoundedCornerShape(10.dp)).background(tint.copy(alpha = 0.16f))
            .border(1.dp, tint.copy(alpha = 0.5f), RoundedCornerShape(10.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
    ) { Text(text, color = tint, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
}

/**
 * One entry of a list that can be reordered: its name and a line under it, then Move up, Move down
 * and any [extra] buttons at the end. The buttons line up from row to row, so Up and Down on the
 * remote walk one column. Disabled ends (the first row's Move up) are skipped.
 */
@Composable
fun ReorderRow(
    title: String,
    canUp: Boolean,
    canDown: Boolean,
    onUp: () -> Unit,
    onDown: () -> Unit,
    modifier: Modifier = Modifier,
    meta: String? = null,
    dimmed: Boolean = false,
    upModifier: Modifier = Modifier,
    extra: @Composable () -> Unit = {},
) {
    val g = glass
    Row(modifier.fillMaxWidth().height(54.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (dimmed) g.dim else g.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            meta?.let { Text(it, color = g.dim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            GlassButton(com.streamhub.tv.feature.browse.Icons.ChevronUp, "Move $title up", onUp, upModifier, size = 36.dp, enabled = canUp)
            GlassButton(GlassIcons.ChevronDown, "Move $title down", onDown, size = 36.dp, enabled = canDown)
            extra()
        }
    }
}

/** A compact text pill for the end of a [ReorderRow] ("Shown" / "Hidden", "Remove"). */
@Composable
fun RowPillButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, pressed: Boolean = false, danger: Boolean = false) {
    ShButton(text, onClick, modifier.width(112.dp), style = if (danger) ButtonStyle.Danger else if (pressed) ButtonStyle.Primary else ButtonStyle.Secondary)
}

/** A progress bar: [share] of it filled with the accent; [off] greys it. */
@Composable
fun SettingsBar(share: Float, modifier: Modifier = Modifier, off: Boolean = false) {
    val t = LocalThemeTokens.current
    val g = glass
    Box(modifier.fillMaxWidth().height(8.dp).clip(CircleShape).background(g.fillBottom)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(share.coerceIn(0f, 1f)).clip(CircleShape).background(if (off) g.dim else t.accent))
    }
}

/** Puts focus on [target] once it is drawn. */
@Composable
fun FocusOnShow(target: FocusRequester, key: Any? = Unit) {
    LaunchedEffect(key) { withFrameNanos { }; runCatching { target.requestFocus() } }
}

// ---- Drawers and dialogs -------------------------------------------------------------------------

/**
 * Where the open section's drawers and questions are drawn: over the whole Settings screen, last in
 * its Box, so they cover the list and the pane (and show in screenshots, which a Dialog would not).
 * One at a time; when it goes, focus returns to the row that opened it (the screen's [FocusMemory]).
 */
@Stable
class SettingsOverlayHost {
    private var owner: Any? by mutableStateOf(null)
    internal var content: (@Composable BoxScope.() -> Unit)? by mutableStateOf(null)
        private set
    val showing: Boolean get() = content != null

    internal fun show(token: Any, c: @Composable BoxScope.() -> Unit) { owner = token; content = c }
    internal fun hide(token: Any) { if (owner === token) { owner = null; content = null } }
}

val LocalSettingsOverlay = staticCompositionLocalOf<SettingsOverlayHost?> { null }

/** The Settings screen's focus memory: rows register in it so focus comes back to them after a drawer. */
val LocalSettingsMemory = staticCompositionLocalOf<FocusMemory?> { null }

/** Draws [content] over the Settings screen while this is in composition (in a Dialog when there is no screen). */
@Composable
fun SettingsOverlay(content: @Composable BoxScope.() -> Unit) {
    val host = LocalSettingsOverlay.current
    val latest = rememberUpdatedState(content)
    if (host == null) {
        Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            Box(Modifier.fillMaxSize()) { latest.value(this) }
        }
        return
    }
    val token = remember { Any() }
    DisposableEffect(host, token) {
        host.show(token) { latest.value(this) }
        onDispose { host.hide(token) }
    }
}

/** The host's layer: put last in the screen's full-size Box. Gives focus back once it closes. */
@Composable
fun SettingsOverlayLayer(host: SettingsOverlayHost, memory: FocusMemory?) {
    val c = host.content
    if (c != null) Box(Modifier.fillMaxSize()) { c() }
    var had by remember { mutableStateOf(false) }
    LaunchedEffect(c == null) {
        if (c != null) { had = true; return@LaunchedEffect }
        if (had) { had = false; withFrameNanos { }; memory?.restore() }
    }
}

/**
 * A side drawer at the right edge, as the browsing screens' [SidePanel]: Back (and Left, unless
 * [leftCloses] is false) closes it; focus stays inside and starts on the row given the requester.
 */
@Composable
fun SideDrawer(
    title: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    width: Dp = 340.dp,
    leftCloses: Boolean = true,
    focusKey: Any? = Unit,
    content: @Composable ColumnScope.(first: FocusRequester) -> Unit,
) {
    SettingsOverlay {
        // The screen behind steps back, so the drawer reads as the only thing in front.
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)))
        SidePanel(
            title, onDismiss, Modifier.align(Alignment.CenterEnd), tag = "settings:drawer", subtitle = subtitle,
            width = width, leftCloses = leftCloses, focusKey = focusKey, content = content,
        )
    }
}

/** One option of a picker. */
data class PickOption<T>(val value: T, val label: String, val detail: String? = null)

/**
 * A choice among a few, in a drawer: the one in force is ticked and takes focus. Choosing closes it
 * unless [multi] (then each row toggles, and Back or Done closes).
 */
@Composable
fun <T> PickerDrawer(
    title: String,
    options: List<PickOption<T>>,
    selected: Set<T>,
    onPick: (T) -> Unit,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    multi: Boolean = false,
) {
    SideDrawer(title, onDismiss, subtitle) { first ->
        val start = options.indexOfFirst { it.value in selected }.coerceAtLeast(0)
        options.forEachIndexed { i, o ->
            PanelRow(o.label, { onPick(o.value); if (!multi) onDismiss() }, if (i == start) Modifier.focusRequester(first) else Modifier,
                detail = o.detail, checkable = true, checked = o.value in selected)
        }
        if (multi) PanelRow("Done", onDismiss)
    }
}

/**
 * Typing a value, in a drawer: the field (OK opens the TV's keyboard), what is wrong with it, and
 * Save / Cancel. [problem] checks it before it is sent; [error] is what the server answered.
 */
@Composable
fun TextEntryDrawer(
    title: String,
    label: String,
    initial: String,
    onSubmit: (String) -> Unit,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    placeholder: String = "",
    password: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
    confirmLabel: String = "Save",
    busy: Boolean = false,
    error: String? = null,
    problem: (String) -> String? = { null },
    allowEmpty: Boolean = false,
) {
    var value by remember { mutableStateOf(initial) }
    var shown by remember { mutableStateOf<String?>(null) }
    fun submit() {
        val p = problem(value)
        if (p != null) { shown = p; return }
        if (value.isBlank() && !allowEmpty) return
        onSubmit(value)
    }
    SideDrawer(title, onDismiss, subtitle, width = 380.dp, leftCloses = false) { first ->
        TextEntryBody(value, { value = it; shown = null }, label, first, placeholder, password, keyboardType, ::submit)
        (shown ?: error)?.let { PanelNote(it, color = LocalThemeTokens.current.danger) }
        PanelRow(if (busy) "Saving…" else confirmLabel, ::submit, enabled = !busy && (allowEmpty || value.isNotBlank()))
        PanelRow("Cancel", onDismiss)
    }
}

@Composable
internal fun TextEntryBody(
    value: String, onValue: (String) -> Unit, label: String, field: FocusRequester,
    placeholder: String = "", password: Boolean = false, keyboardType: KeyboardType = KeyboardType.Text, onDone: () -> Unit = {},
) {
    ShTextField(value, onValue, label, Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp).focusRequester(field), placeholder = placeholder,
        password = password, keyboardType = keyboardType, imeAction = androidx.compose.ui.text.input.ImeAction.Done, onImeAction = onDone)
}

/** A question that needs an answer before something is changed or removed. Focus starts on the safe choice. */
@Composable
fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    danger: Boolean = false,
    cancelLabel: String = "Cancel",
    busy: Boolean = false,
    extra: String? = null,
) {
    SettingsOverlay {
        val keep = remember { FocusRequester() }
        BackHandler { if (!busy) onDismiss() }
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)), contentAlignment = Alignment.Center) {
            Box(Modifier.focusProperties { onExit = { cancelFocusChange() } }.focusGroup()) {
                ConfirmCard(title, text, confirmLabel, onConfirm, onDismiss, danger, cancelLabel, busy, extra, keep)
            }
        }
        FocusOnShow(keep)
    }
}

@Composable
internal fun ConfirmCard(
    title: String, text: String, confirmLabel: String, onConfirm: () -> Unit, onDismiss: () -> Unit,
    danger: Boolean = false, cancelLabel: String = "Cancel", busy: Boolean = false, extra: String? = null,
    keep: FocusRequester = remember { FocusRequester() },
) {
    GlassPanel(Modifier.width(560.dp).testTag("settings:confirm")) {
        DialogTitle(title)
        DialogText(text)
        extra?.let { DialogText(it, fontSize = 15.sp) }
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            ShButton(cancelLabel, onDismiss, Modifier.focusRequester(keep), enabled = !busy)
            ShButton(if (busy) "Working…" else confirmLabel, onConfirm, enabled = !busy, style = if (danger) ButtonStyle.Danger else ButtonStyle.Primary)
        }
    }
}

/** A round face: the person's picture is not loaded here, their initial stands in. */
@Composable
fun InitialFace(name: String, size: Dp, modifier: Modifier = Modifier) {
    val t = LocalThemeTokens.current
    Box(modifier.size(size).clip(CircleShape).background(t.accent), contentAlignment = Alignment.Center) {
        Text(name.trim().take(1).uppercase().ifEmpty { "?" }, color = t.accentText, fontSize = (size.value * 0.42f).sp, fontWeight = FontWeight.Bold)
    }
}

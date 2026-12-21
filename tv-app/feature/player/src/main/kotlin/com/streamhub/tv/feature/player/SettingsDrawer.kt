package com.streamhub.tv.feature.player

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import com.streamhub.tv.core.ui.components.LocalPillRows
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.room.RoomCode
import com.streamhub.tv.core.player.TrackOption
import com.streamhub.tv.core.ui.components.DialogText
import com.streamhub.tv.core.ui.components.DialogTitle
import com.streamhub.tv.core.ui.components.ShButton
import com.streamhub.tv.core.ui.components.GlassIcons
import com.streamhub.tv.core.ui.components.GlassPanel
import com.streamhub.tv.core.ui.components.GlassRow
import com.streamhub.tv.core.ui.components.GroupLabel
import com.streamhub.tv.core.ui.components.OnOffPill
import com.streamhub.tv.core.ui.focus.FocusSurface
import com.streamhub.tv.core.ui.theme.LocalThemeTokens
import com.streamhub.tv.core.ui.theme.Tokens
import kotlinx.coroutines.launch
import com.streamhub.tv.core.ui.theme.glass

/**
 * One place this title can be watched from, as the Source page lists it. A copy StreamHub plays
 * itself is named by its [id], the playback option's variant; a copy in another app (Netflix and the
 * like) by its source id, and choosing it leaves StreamHub for that app.
 */
/** The side panel's card: near-black, a little see-through so the picture is still felt behind it. */
private val PanelInk = Color(0xF20D0E12)

internal data class SourceChoice(
    val id: String,
    /** The source's name: "Plex", "Living room Jellyfin", "Netflix". */
    val label: String,
    /** What tells two copies apart: "4K HDR", "1080p · English", "Included with your plan". */
    val detail: String? = null,
    val otherApp: Boolean = false,
    /** The copy on screen now. */
    val current: Boolean = false,
    /** The source it belongs to; for another app's copy, the same as [id]. */
    val sourceId: String = id,
)

/** Everything the player's settings drawer shows (see [PlayerMenu], which fills it from the screen's state). */
internal data class SettingsModel(
    /** What is playing, as the drawer's heading says it ("Garden Stories · S2 E1"); null leaves the heading out. */
    val nowTitle: String? = null,
    /** How it reaches this TV, under the heading: source, picture and sound ("Plex · 4K HDR · 5.1"). */
    val nowFacts: String? = null,
    /** The watch room this playback is in; null outside a room. */
    val roomCode: String? = null,
    val roomMembers: Int = 0,
    val roomLocked: Boolean = false,
    val roomHost: Boolean = false,
    /** A live channel outside a room: buffered rewind / archive and Go Live. */
    val channel: Boolean = false,
    val watchingLive: Boolean = false,
    val bufferedSeconds: Int? = null,
    val rewindError: String? = null,
    val bufferError: String? = null,
    /**
     * Where else this title plays: the copies StreamHub has and the streaming apps the household
     * turned on. Fewer than two hides Source (there is nothing to switch to).
     */
    val sources: List<SourceChoice> = emptyList(),
    /** A switch of source is under way: the rows wait for it. */
    val sourceSwitching: Boolean = false,
    val audioNotice: String? = null,
    val audioBlocked: Boolean = false,
    val trackMessage: String? = null,
    val audioTracks: List<TrackOption> = emptyList(),
    val textTracks: List<TrackOption> = emptyList(),
    val subtitlesOff: Boolean = true,
    /** A converted stream's picture subtitles (Blu-ray, DVD), which the server draws into the picture. */
    val pictureSubtitles: List<PictureChoice> = emptyList(),
    /** The one drawn in now, by its number; null when none is. */
    val burnedSubtitle: Int? = null,
    /** The Quality rows (see [QualityPolicy.rows]); empty hides the section: a channel, a room, a title with no lower quality. */
    val quality: List<QualityRow> = emptyList(),
    val qualityNote: String? = null,
    /** The profile's "Autoplay next episode"; null hides it (nothing comes next). */
    val autoplay: Boolean? = null,
    /** The profile's "Back shrinks to mini player"; null hides it (this player cannot minimise). */
    val backMinimises: Boolean? = null,
    /** "Mini player": shrink into picture-in-picture (the overlay no longer has its own button). */
    val miniPlayer: Boolean = false,
    /** This TV's "Match frame rate" and "Match resolution"; null hides them (nothing with a picture plays). */
    val matchFrameRate: Boolean? = null,
    val matchResolution: Boolean? = null,
    val aspectLabel: String = "",
    val sleepOptions: List<Int?> = emptyList(),
    val sleepMinutes: Int? = null,
    val watchTogether: Boolean = false,
    val canRetry: Boolean = false,
    val recording: Boolean = false,
    val canSaveScene: Boolean = false,
    /** The row that opens the card of what is on ("About this title", "About this channel"); null hides it (nothing is loaded). */
    val aboutLabel: String? = null,
)

internal class SettingsActions(
    val onToggleRoomLock: () -> Unit = {},
    val onInvite: () -> Unit = {},
    val onLeaveRoom: () -> Unit = {},
    val onRoomControls: () -> Unit = {},
    val onRewind: () -> Unit = {},
    val onGoLive: () -> Unit = {},
    /** A copy on the Source page was chosen: StreamHub's own plays here from where this one is; another app's opens that app. */
    val onSource: (SourceChoice) -> Unit = {},
    /** An audio track was chosen; [opener] is its row, for focus to come back to after a confirmation. */
    val onAudio: (TrackOption, FocusRequester) -> Unit = { _, _ -> },
    val onSubtitlesOff: () -> Unit = {},
    val onSubtitle: (TrackOption) -> Unit = {},
    /** A picture subtitle was chosen to be drawn into the picture (null: none). */
    val onBurn: (Int?) -> Unit = {},
    val onQuality: (QualityRow) -> Unit = {},
    val onToggleAutoplay: () -> Unit = {},
    val onToggleBackMinimises: () -> Unit = {},
    val onToggleMatchFrameRate: () -> Unit = {},
    val onToggleMatchResolution: () -> Unit = {},
    val onMiniPlayer: () -> Unit = {},
    val onAspect: () -> Unit = {},
    val onSleep: (Int?) -> Unit = {},
    val onWatchTogether: () -> Unit = {},
    val onAbout: () -> Unit = {},
    val onStreamInfo: () -> Unit = {},
    val onReport: () -> Unit = {},
    val onSaveScene: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onClose: () -> Unit = {},
)

/** A picture subtitle on the Subtitles page: its number in the file, and its row's wording. */
internal data class PictureChoice(val number: Int, val label: String)

/** The drawer's pages: the menu, and the lists its rows open. */
internal enum class DrawerPage { Menu, Source, Audio, Subtitles, Quality, Sleep }

/**
 * Back as the drawer answers it. The player's own key handling asks [handler] first while the
 * drawer is open: on a page, Back returns to the menu (true); on the menu it is not the drawer's
 * (false), and the player closes the drawer as before.
 */
internal class DrawerBack { var handler: (() -> Boolean)? = null }

/**
 * The player's settings drawer in the glass look: a sheet at the right edge with what is playing
 * at its head, then a short menu. Each row says what is in force ("Audio · English 5.1"), so the
 * drawer answers "what am I watching and how" without opening anything; a row with choices opens
 * them as a page of their own (Left or Back returns to the menu, on the row that opened it).
 * Toggles, the aspect and the one-off actions act in place.
 *
 * [first] takes the menu's first focus: the room's first action in a room, the archive on a
 * channel, else the menu's first row. [streamInfoOpener] and [inviteOpener] are where focus
 * returns when their dialogs close; [aboutOpener] is the "About this title" row, which takes focus
 * when the drawer comes back after its card.
 */
@Composable
internal fun SettingsDrawer(
    m: SettingsModel,
    a: SettingsActions,
    first: FocusRequester,
    streamInfoOpener: FocusRequester,
    inviteOpener: FocusRequester,
    modifier: Modifier = Modifier,
    aboutOpener: FocusRequester = remember { FocusRequester() },
    back: DrawerBack = remember { DrawerBack() },
    startPage: DrawerPage = DrawerPage.Menu,
) {
    var shortcutsOpen by remember { mutableStateOf(false) }
    val shortcutsOpener = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    var page by remember { mutableStateOf(startPage) }
    /** The page last left, so the menu comes back with focus on the row that opened it. */
    var cameFrom by remember { mutableStateOf<DrawerPage?>(null) }
    val openers = remember { DrawerPage.entries.associateWith { FocusRequester() } }
    fun open(p: DrawerPage) { cameFrom = null; page = p }
    fun backToMenu(): Boolean {
        if (page == DrawerPage.Menu) return false
        cameFrom = page; page = DrawerPage.Menu
        return true
    }
    back.handler = ::backToMenu

    // The side panel: a plain near-black card on the right, rows as white pills on focus (LocalPillRows).
    CompositionLocalProvider(LocalPillRows provides true) {
    Column(
        modifier.fillMaxHeight().width(440.dp).padding(top = 18.dp, bottom = 18.dp, end = 18.dp)
            .shadow(24.dp, RoundedCornerShape(18.dp))
            .clip(RoundedCornerShape(18.dp))
            .background(PanelInk)
            .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(18.dp)),
        verticalArrangement = Arrangement.Top,
    ) {
        // Shared axis: a page slides in from the right and back out to it, the menu the other way.
        AnimatedContent(
            targetState = page,
            transitionSpec = {
                val forward = targetState != DrawerPage.Menu
                val dir = if (forward) 1 else -1
                (slideInHorizontally(tween(PAGE_MS)) { dir * it / 6 } + fadeIn(tween(PAGE_MS)))
                    .togetherWith(slideOutHorizontally(tween(PAGE_MS)) { -dir * it / 6 } + fadeOut(tween(PAGE_MS / 2)))
            },
            label = "drawer-page",
        ) { shown ->
            val body = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = Tokens.Canvas.SafeMarginY - 6.dp)
                // Left on a page is the way back, as on the TV's own settings; the menu leaves Left alone.
                .onPreviewKeyEvent { e ->
                    if (shown == DrawerPage.Menu || e.key != Key.DirectionLeft) false
                    else { if (e.type == KeyEventType.KeyDown) backToMenu(); true }
                }
            Column(body, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                when (shown) {
                    DrawerPage.Menu -> Menu(m, a, first, openers, ::open, streamInfoOpener, inviteOpener, aboutOpener, shortcutsOpener) { shortcutsOpen = true }
                    DrawerPage.Source -> SourcePage(m, a, ::backToMenu)
                    DrawerPage.Audio -> AudioPage(m, a, ::backToMenu)
                    DrawerPage.Subtitles -> SubtitlesPage(m, a, ::backToMenu)
                    DrawerPage.Quality -> QualityPage(m, a, ::backToMenu)
                    DrawerPage.Sleep -> SleepPage(m, a, ::backToMenu)
                }
            }
            if (shown == DrawerPage.Menu) LaunchedEffect(Unit) {
                // Back from a page lands on the row that opened it. The first opening is PlayerMenu's to focus.
                val from = cameFrom ?: return@LaunchedEffect
                withFrameNanos { }
                runCatching { openers.getValue(from).requestFocus() }.onFailure { runCatching { first.requestFocus() } }
            }
        }
    }
    }
    if (shortcutsOpen) {
        RemoteShortcutDialog(m.channel, m.roomCode != null) {
            shortcutsOpen = false
            scope.launch { withFrameNanos { }; runCatching { shortcutsOpener.requestFocus() } }
        }
    }
}

@Composable
private fun Menu(
    m: SettingsModel,
    a: SettingsActions,
    first: FocusRequester,
    openers: Map<DrawerPage, FocusRequester>,
    open: (DrawerPage) -> Unit,
    streamInfoOpener: FocusRequester,
    inviteOpener: FocusRequester,
    aboutOpener: FocusRequester,
    shortcutsOpener: FocusRequester,
    onShortcuts: () -> Unit,
) {
    val t = LocalThemeTokens.current
    val g = glass
    val inRoom = m.roomCode != null
    val row = Modifier.fillMaxWidth()
    // The menu's first row takes [first] unless a room or channel section above it does.
    var firstTaken = m.channel || inRoom
    fun firstHere(): Modifier = if (firstTaken) Modifier else { firstTaken = true; Modifier.focusRequester(first) }

    NowPlaying(m.nowTitle ?: "Settings", m.nowFacts)

    if (inRoom) {
        Section("Watch room")
        Column(Modifier.padding(start = 14.dp, bottom = 6.dp)) {
            Text(RoomCode.display(m.roomCode.orEmpty()), color = t.accent, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 2.sp)
            Text(
                (if (m.roomMembers == 1) "1 person watching" else "${m.roomMembers} people watching") +
                    if (m.roomLocked) " · only the host controls playback" else "",
                color = g.muted, fontSize = 15.sp, lineHeight = 21.sp, maxLines = 2,
            )
        }
        GlassRow("Room queue and host", a.onRoomControls, row, icon = GlassIcons.People)
        if (m.roomHost) {
            GlassRow(
                if (m.roomLocked) "Let everyone control playback" else "Only I control playback", a.onToggleRoomLock,
                row.focusRequester(first), icon = if (m.roomLocked) GlassIcons.Unlock else GlassIcons.Lock,
            )
            GlassRow("Invite people", a.onInvite, row.focusRequester(inviteOpener), icon = GlassIcons.People)
            GlassRow("Leave the room", a.onLeaveRoom, row, icon = GlassIcons.Leave)
        } else {
            GlassRow("Leave the room", a.onLeaveRoom, row.focusRequester(first), icon = GlassIcons.Leave)
            GlassRow("Invite people", a.onInvite, row.focusRequester(inviteOpener), icon = GlassIcons.People)
        }
        Divider()
    }
    if (m.channel) {
        GlassRow(if (m.watchingLive) "Playback timeline" else "Provider archive · unverified", a.onRewind, row.focusRequester(first), icon = GlassIcons.History)
        GlassRow("Go Live", a.onGoLive, row, icon = GlassIcons.Live)
        m.rewindError?.let { Note(it, t.danger) }
        m.bufferedSeconds?.let { Note("$it seconds retained · grows while watched") }
        m.bufferError?.let { Note(it, t.danger) }
        Divider()
    }

    // What is playing and how: each row names what is in force and opens its choices.
    if (m.sources.size > 1) {
        PageRow("Source", m.sources.firstOrNull { it.current }?.label ?: "Choose", GlassIcons.Source,
            row.focusRequester(openers.getValue(DrawerPage.Source)).then(firstHere())) { open(DrawerPage.Source) }
    }
    val audio = m.audioTracks.firstOrNull { it.selected }?.label ?: if (m.audioTracks.isEmpty()) "Unavailable" else "Choose"
    PageRow("Audio", audio, GlassIcons.Audio, row.focusRequester(openers.getValue(DrawerPage.Audio)).then(firstHere())) { open(DrawerPage.Audio) }
    // A blocked track is said on the menu too: it is why nothing is heard.
    if (m.audioBlocked) m.audioNotice?.let { Note(it, t.danger) }
    val burned = m.pictureSubtitles.firstOrNull { it.number == m.burnedSubtitle }?.label
    val subtitles = burned ?: if (m.subtitlesOff) "Off" else m.textTracks.firstOrNull { it.selected }?.label ?: "On"
    PageRow("Subtitles", subtitles, GlassIcons.Subtitles, row.focusRequester(openers.getValue(DrawerPage.Subtitles))) { open(DrawerPage.Subtitles) }
    if (m.quality.isNotEmpty()) {
        PageRow("Quality", m.quality.firstOrNull { it.checked }?.label ?: "Auto", GlassIcons.Settings,
            row.focusRequester(openers.getValue(DrawerPage.Quality))) { open(DrawerPage.Quality) }
    }
    // Aspect changes in place (each OK the next fit); its value lines up with the rows that open pages.
    GlassRow("Aspect", a.onAspect, row, icon = GlassIcons.Picture, detail = m.aspectLabel, trailing = { Box(Modifier.padding(start = 8.dp).size(18.dp)) })
    m.matchFrameRate?.let { on -> GlassRow("Match frame rate", a.onToggleMatchFrameRate, row, icon = GlassIcons.Picture, trailing = { OnOffPill(on) }) }
    m.matchResolution?.let { on -> GlassRow("Match resolution", a.onToggleMatchResolution, row, icon = GlassIcons.Picture, trailing = { OnOffPill(on) }) }
    if (m.sleepOptions.isNotEmpty()) {
        PageRow("Sleep timer", sleepLabel(m.sleepMinutes), GlassIcons.Timer, row.focusRequester(openers.getValue(DrawerPage.Sleep))) { open(DrawerPage.Sleep) }
    }
    // The profile's "Autoplay next episode" and "Back shrinks to mini player" (the web settings have the same switches).
    m.autoplay?.let { on -> GlassRow("Autoplay next episode", a.onToggleAutoplay, row, icon = GlassIcons.Next, trailing = { OnOffPill(on) }) }
    m.backMinimises?.let { on -> GlassRow("Back shrinks to mini player", a.onToggleBackMinimises, row, icon = GlassIcons.Minimise, trailing = { OnOffPill(on) }) }

    Divider()
    // A room for whatever is playing, with this TV as its host (the web player's "Watch together").
    if (m.watchTogether) GlassRow("Watch together", a.onWatchTogether, row, icon = GlassIcons.People)
    if (m.miniPlayer) GlassRow("Mini player", a.onMiniPlayer, row, icon = GlassIcons.Minimise)
    if (m.canSaveScene) GlassRow("Save a scene", a.onSaveScene, row, icon = GlassIcons.Download)
    if (m.recording) GlassRow("Report a recording issue", a.onReport, row, icon = GlassIcons.Info)
    // What is on, as a small card over the picture: box art, year, cast, a few lines of the story.
    m.aboutLabel?.let { GlassRow(it, a.onAbout, row.focusRequester(aboutOpener), icon = GlassIcons.Info) }
    GlassRow("Stream info", a.onStreamInfo, row.focusRequester(streamInfoOpener), icon = GlassIcons.Server)
    GlassRow("Controls and shortcuts", onShortcuts, row.focusRequester(shortcutsOpener), icon = GlassIcons.Info)
    if (m.canRetry) GlassRow("Retry stream", a.onRetry, row, icon = GlassIcons.Retry)
}

/** The drawer's head: what is playing, then how it gets here. */
@Composable
private fun NowPlaying(title: String, facts: String?) {
    val g = glass
    Column(Modifier.padding(start = 10.dp, end = 8.dp, bottom = 10.dp)) {
        Text(title, color = g.text, fontSize = 22.sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
        facts?.let { Text(it, color = g.muted, fontSize = 15.sp, lineHeight = 21.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp)) }
    }
}

/** A menu row that opens a page: its name, what is in force, and the chevron that says there is more. */
@Composable
private fun PageRow(label: String, value: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier, onClick: () -> Unit) {
    val g = glass
    GlassRow(label, onClick, modifier, icon = icon, detail = value, trailing = {
        Image(GlassIcons.ChevronRight, null, Modifier.padding(start = 8.dp).size(18.dp), colorFilter = ColorFilter.tint(g.dim))
    })
}

/**
 * A page's heading, which is also its way back: focusable, so the remote can reach it, and the row
 * focus starts below it. Left and Back do the same from anywhere on the page.
 */
@Composable
private fun PageHeading(title: String, onBack: () -> Boolean) {
    val t = LocalThemeTokens.current
    val g = glass
    FocusSurface(
        onClick = { onBack() },
        modifier = Modifier.fillMaxWidth().height(56.dp),
        shape = RoundedCornerShape(28.dp),
        containerColor = Color.Transparent,
        focusedContainerColor = Color.White,
        scaleOnFocus = false,
        glow = false,
        ringColor = Color.Transparent,
    ) { focused ->
        val ink = if (focused) PlayerPalette.Ink else g.text
        Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(GlassIcons.ChevronLeft, null, Modifier.size(24.dp), colorFilter = ColorFilter.tint(if (focused) ink else g.muted))
            Text(title, color = ink, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.padding(start = 8.dp))
        }
    }
    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp).height(1.dp).background(g.line))
}

/** Puts focus on [target] once the page is drawn. */
@Composable
private fun FocusOnShow(target: FocusRequester) {
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { target.requestFocus() } }
}

@Composable
private fun SourcePage(m: SettingsModel, a: SettingsActions, onBack: () -> Boolean) {
    PageHeading("Source", onBack)
    val here = m.sources.filterNot { it.otherApp }
    val apps = m.sources.filter { it.otherApp }
    val focus = remember { FocusRequester() }
    val start = here.firstOrNull { it.current } ?: here.firstOrNull() ?: apps.firstOrNull()
    if (here.isNotEmpty()) {
        Section("Play in StreamHub")
        here.forEach { s ->
            GlassRow(
                s.label, { if (!s.current) a.onSource(s) },
                Modifier.fillMaxWidth().then(if (s == start) Modifier.focusRequester(focus) else Modifier),
                detail = s.detail, checkable = true, checked = s.current, enabled = !m.sourceSwitching,
            )
        }
    }
    if (apps.isNotEmpty()) {
        Section("Open in another app")
        apps.forEach { s ->
            // The tick column is kept (empty) so the names line up with StreamHub's own copies above;
            // the arrow at the end says the choice leaves for another app.
            GlassRow(
                s.label, { a.onSource(s) },
                Modifier.fillMaxWidth().then(if (s == start) Modifier.focusRequester(focus) else Modifier),
                detail = s.detail, checkable = true, enabled = !m.sourceSwitching,
                trailing = { Image(GlassIcons.OpenApp, null, Modifier.padding(start = 10.dp).size(20.dp), colorFilter = ColorFilter.tint(glass.muted)) },
            )
        }
        Note("Playback stops here and the app opens.")
    }
    if (m.sourceSwitching) Note("Switching source…")
    if (start != null) FocusOnShow(focus)
}

@Composable
private fun AudioPage(m: SettingsModel, a: SettingsActions, onBack: () -> Boolean) {
    val t = LocalThemeTokens.current
    PageHeading("Audio", onBack)
    m.audioNotice?.let { Note(it, if (m.audioBlocked) t.danger else glass.muted) }
    m.trackMessage?.let { Note(it) }
    if (m.audioTracks.isEmpty()) Note("This stream doesn't say which audio tracks it has.")
    // Focus starts on the track playing, else the first one this TV can play (others are listed, disabled).
    val start = m.audioTracks.firstOrNull { it.selected && it.supported } ?: m.audioTracks.firstOrNull { it.supported }
    var startFocus: FocusRequester? = null
    m.audioTracks.forEach { tr ->
        val opener = remember(tr.revision, tr.groupIndex, tr.trackIndex) { FocusRequester() }
        if (tr == start) startFocus = opener
        val note = when {
            !tr.supported -> UNSUPPORTED_TRACK
            tr.language.isNullOrBlank() || tr.language.equals("und", true) -> " · language unverified"
            else -> ""
        }
        GlassRow(tr.label + note, { a.onAudio(tr, opener) }, Modifier.fillMaxWidth().focusRequester(opener),
            checkable = true, checked = tr.selected, enabled = tr.supported)
    }
    startFocus?.let { FocusOnShow(it) }
}

@Composable
private fun SubtitlesPage(m: SettingsModel, a: SettingsActions, onBack: () -> Boolean) {
    PageHeading("Subtitles", onBack)
    val off = remember { FocusRequester() }
    val on = remember { FocusRequester() }
    val burned = m.burnedSubtitle.takeIf { n -> m.pictureSubtitles.any { it.number == n } }
    val selected = m.textTracks.firstOrNull { it.selected && it.supported }.takeIf { !m.subtitlesOff && burned == null }
    GlassRow("Off", a.onSubtitlesOff, Modifier.fillMaxWidth().focusRequester(off), checkable = true, checked = m.subtitlesOff && burned == null)
    m.textTracks.forEach { tr ->
        GlassRow(
            tr.label + if (tr.supported) "" else UNSUPPORTED_TRACK, { a.onSubtitle(tr) },
            Modifier.fillMaxWidth().then(if (tr == selected) Modifier.focusRequester(on) else Modifier),
            checkable = true, checked = burned == null && !m.subtitlesOff && tr.selected, enabled = tr.supported,
        )
    }
    if (m.pictureSubtitles.isNotEmpty()) {
        Divider()
        Note("Drawn into the picture (takes a moment to start)")
        m.pictureSubtitles.forEach { p ->
            GlassRow(
                p.label, { a.onBurn(p.number) },
                Modifier.fillMaxWidth().then(if (p.number == burned) Modifier.focusRequester(on) else Modifier),
                checkable = true, checked = p.number == burned,
            )
        }
    }
    if (m.textTracks.isEmpty() && m.pictureSubtitles.isEmpty()) Note("This title has no subtitles.")
    FocusOnShow(if (selected != null || burned != null) on else off)
}

@Composable
private fun QualityPage(m: SettingsModel, a: SettingsActions, onBack: () -> Boolean) {
    PageHeading("Quality", onBack)
    val focus = remember { FocusRequester() }
    // Auto, the uncapped stream, then the sizes and rates below the file's, a tick on the one in force.
    val start = m.quality.firstOrNull { it.checked } ?: m.quality.firstOrNull()
    m.quality.forEach { q ->
        GlassRow(q.label, { a.onQuality(q) }, Modifier.fillMaxWidth().then(if (q == start) Modifier.focusRequester(focus) else Modifier),
            detail = q.detail, checkable = true, checked = q.checked)
    }
    m.qualityNote?.let { Note(it) }
    if (start != null) FocusOnShow(focus)
}

@Composable
private fun SleepPage(m: SettingsModel, a: SettingsActions, onBack: () -> Boolean) {
    PageHeading("Sleep timer", onBack)
    val focus = remember { FocusRequester() }
    val start = m.sleepOptions.firstOrNull { it == m.sleepMinutes } ?: m.sleepOptions.firstOrNull()
    m.sleepOptions.forEach { minutes ->
        GlassRow(sleepLabel(minutes), { a.onSleep(minutes) },
            Modifier.fillMaxWidth().then(if (minutes == start) Modifier.focusRequester(focus) else Modifier),
            checkable = true, checked = m.sleepMinutes == minutes)
    }
    Note("Playback pauses and the player closes when the time is up.")
    FocusOnShow(focus)
}

private fun sleepLabel(minutes: Int?): String = minutes?.let { "$it min" } ?: "Off"

private const val PAGE_MS = 180

@Composable
internal fun RemoteShortcutDialog(channel: Boolean, inRoom: Boolean, onClose: () -> Unit) {
    val closeFocus = remember { FocusRequester() }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        GlassPanel(Modifier.width(540.dp)) {
            DialogTitle("Controls and shortcuts")
            when {
                inRoom -> DialogText("Use the playback controls to play or pause together when the room allows it.")
                channel -> DialogText("Up or Down changes channel. OK brings up the controls, and OK again pauses or resumes. Channels opens the channel list. Left and Right seek ten seconds. Hold to scan. Select Live or seek to the right edge to rejoin the broadcast.")
                else -> DialogText("Left or Right skips 10 seconds. OK or Down opens the timeline and playback controls.")
            }
            DialogText("Hold OK or press Menu to open settings. Use the arrows to highlight a control and OK to choose it.")
            DialogText("Back closes the current panel. On a keyboard, press ? during playback to open this guide.")
            ShButton("Close", onClose, Modifier.padding(top = 10.dp).focusRequester(closeFocus))
        }
        LaunchedEffect(Unit) { withFrameNanos { }; runCatching { closeFocus.requestFocus() } }
    }
}

@Composable
private fun Section(label: String) {
    GroupLabel(label, Modifier.padding(start = 14.dp, top = 16.dp, bottom = 6.dp))
}

@Composable
private fun Note(text: String, color: Color = glass.muted) {
    Text(text, color = color, fontSize = 15.sp, lineHeight = 21.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 14.dp, end = 8.dp, bottom = 4.dp))
}

@Composable
private fun Divider() {
    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 12.dp).height(1.dp).background(glass.line))
}

@Composable
internal fun RoomQueueDialog(vm: PlayerViewModel, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var controls by remember { mutableStateOf<com.streamhub.tv.core.data.model.RoomControls?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var titles by remember { mutableStateOf<List<com.streamhub.tv.core.data.model.Tile>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    fun change(action: String, id: String = "") {
        if (busy) return
        busy = true
        scope.launch {
            try { controls = vm.roomControls(action, id); error = null }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Could not update the room." }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            try { if (!busy) controls = vm.roomControls() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { error = "Could not reach the room." }
            kotlinx.coroutines.delay(3500)
        }
    }
    LaunchedEffect(query) {
        titles = emptyList()
        if (query.trim().length >= 2) {
            kotlinx.coroutines.delay(300)
            try { titles = vm.roomSuggestions(query.trim()) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { error = "Search is unavailable." }
        }
    }
    Dialog(onDismissRequest = onClose) {
        GlassPanel(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            DialogTitle("Room queue and host")
            DialogText("Find a title to suggest")
            androidx.compose.foundation.text.BasicTextField(value = query, onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth().background(androidx.compose.ui.graphics.Color.DarkGray).padding(12.dp),
                textStyle = androidx.compose.ui.text.TextStyle(color = androidx.compose.ui.graphics.Color.White), singleLine = true)
            titles.forEach { ShButton("Suggest " + it.title, { change("suggest", it.id) }) }
            error?.let { DialogText(it) }
            controls?.let { state ->
                if (state.queue.isEmpty()) DialogText("The queue is empty.")
                state.queue.forEach { item ->
                    DialogText(item.title)
                    if (state.isHost) {
                        ShButton("Play for everyone", { change("advance", item.id) })
                        ShButton("Remove", { change("remove", item.id) })
                    }
                }
                if (state.isHost) state.members.filterNot { it.host }.forEach { other ->
                    ShButton(if (state.offeredTo == other.id) "Waiting for " + other.name else "Offer host to " + other.name,
                        { change("offer", other.id) })
                }
                if (state.offeredTo == state.memberId) {
                    DialogText("Take over as host?")
                    ShButton("Accept", { change("accept") })
                    ShButton("Decline", { change("decline") })
                }
            }
            ShButton("Done", onClose)
        }
    }
}

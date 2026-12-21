package com.streamhub.tv.feature.browse

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import coil3.compose.AsyncImage

sealed interface MenuTarget {
    data class Native(val dest: Dest) : MenuTarget
    data class Web(val route: String) : MenuTarget
    data object TvSettings : MenuTarget
    data object PhoneControl : MenuTarget
    /** "Who's watching?": the native picker when the shell offers one, else the web app's. */
    data object SwitchProfile : MenuTarget
}

@Immutable
data class MenuEntry(val id: String, val label: String, val icon: ImageVector, val target: MenuTarget, val section: String? = null)

/**
 * The menu, as the web app's rail lays it out (ds/NavRail.tsx): My List, Search, Home; Libraries;
 * On StreamHub. Entries the person may not use (GET /auth/me) are left out. Screens that are not
 * native yet open the web app at their route.
 */
fun menuEntries(access: BrowseAccess): List<MenuEntry> = buildList {
    add(MenuEntry("my-list", "My List", Icons.Bookmark, MenuTarget.Native(Dest.MyList())))
    add(MenuEntry("search", "Search", Icons.Search, MenuTarget.Native(Dest.Search)))
    add(MenuEntry("home", "Home", Icons.Home, MenuTarget.Native(Dest.Home())))
    add(MenuEntry("movies", "Movies", Icons.Film, MenuTarget.Native(Dest.Library("movies", "Movies")), "Libraries"))
    add(MenuEntry("shows", "TV Shows", Icons.Tv, MenuTarget.Native(Dest.Library("shows", "TV Shows")), "Libraries"))
    if (access.can("recordings.view")) add(MenuEntry("recordings", "Recordings", Icons.Record, MenuTarget.Native(Dest.Recordings), "Libraries"))
    if (access.can("watch.live")) add(MenuEntry("live", "Live TV", Icons.Live, MenuTarget.Native(Dest.Live), "On StreamHub"))
    if (access.can("watch.live")) add(MenuEntry("sports", "Sports", Icons.Trophy, MenuTarget.Native(Dest.Sports), "On StreamHub"))
    add(MenuEntry("for-you", "For You", Icons.Star, MenuTarget.Native(Dest.Home(HomeTab.ForYou)), "On StreamHub"))
    if (access.can("requests.create")) add(MenuEntry("requests", "Requests", Icons.List, MenuTarget.Native(Dest.Requests()), "On StreamHub"))
}

/** The profile row's submenu: who is watching, the household's settings, and this TV's own. */
fun profileEntries(access: BrowseAccess): List<MenuEntry> = buildList {
    if (access.shared) add(MenuEntry("switch", "Switch Profile", Icons.Users, MenuTarget.SwitchProfile))
    add(MenuEntry("profile", "Profile", Icons.People, MenuTarget.Native(Dest.Settings("profiles"))))
    if (access.can("sources.manage")) add(MenuEntry("sources", "Sources", Icons.Source, MenuTarget.Native(Dest.Settings("sources"))))
    if (access.can("users.manage")) add(MenuEntry("users", "Users", Icons.Users, MenuTarget.Native(Dest.Settings("users"))))
    add(MenuEntry("settings", "Settings", Icons.Settings, MenuTarget.Native(Dest.Settings())))
    add(MenuEntry("phone", "Phone control", Icons.Phone, MenuTarget.PhoneControl))
    add(MenuEntry("tv-settings", "TV settings", Icons.Tv, MenuTarget.Native(Dest.Settings("tv"))))
}

/** The entry for where the person is: the menu opens with focus on it. */
internal fun currentEntryId(d: Dest): String = when (d) {
    is Dest.Home -> if (d.tab == HomeTab.ForYou) "for-you" else "home"
    is Dest.Library -> d.section
    Dest.Search -> "search"
    Dest.Live -> "live"
    Dest.Sports -> "sports"
    Dest.Recordings -> "recordings"
    is Dest.Settings -> when (d.section) { "profiles" -> "profile"; "sources" -> "sources"; "users" -> "users"; "tv" -> "tv-settings"; else -> "settings" }
    is Dest.MyList -> "my-list"
    is Dest.Requests -> "requests"
    else -> "home"
}

/**
 * Slim: the profile's face, Search, Home and the menu icon, centred down the left edge. Focus moving
 * onto any of them opens the full menu (a near-black panel) with focus on where the person is; Right
 * or Back closes it and focus goes back to the page.
 */
@Composable
internal fun NavRail(
    access: BrowseAccess,
    current: Dest,
    open: Boolean,
    /** False while a new screen takes focus: the rail cannot be focused then. */
    enabled: Boolean = true,
    onOpen: () -> Unit,
    onClose: () -> Unit,
    onChoose: (MenuEntry) -> Unit,
) {
    val entries = remember(access) { menuEntries(access) }
    val profile = remember(access) { profileEntries(access) }
    var sub by remember { mutableStateOf(false) }
    if (!open) sub = false
    val here = currentEntryId(current)

    // Slim column.
    Column(
        Modifier.width(Look.RailWidth).fillMaxHeight().testTag("rail")
            .focusProperties { canFocus = !open }
            .onFocusChanged { if (it.hasFocus && !open && enabled) onOpen() },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp, Alignment.CenterVertically),
    ) {
        if (!open) {
            SlimItem(Modifier.testTag("rail:profile").focusProperties { canFocus = enabled }, "Profile ${access.name}") { Avatar(access, 20.dp) }
            SlimItem(Modifier.testTag("rail:search").focusProperties { canFocus = enabled }, "Search") { Image(Icons.Search, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(it)) }
            SlimItem(Modifier.testTag("rail:home").focusProperties { canFocus = enabled }, "Home") { Image(Icons.Home, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(if (here == "home") Look.Accent else it)) }
            SlimItem(Modifier.testTag("rail:menu").focusProperties { canFocus = enabled }, "Menu") { Image(Icons.Menu, null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(it)) }
        }
    }

    AnimatedVisibility(open, enter = fadeIn(tween(120)) + slideInHorizontally(tween(160)) { -it / 8 }, exit = fadeOut(tween(100))) {
        val first = remember { FocusRequester() }
        val profileFocus = remember { FocusRequester() }
        val subFirst = remember { FocusRequester() }
        Row {
            Column(
                Modifier.padding(start = 18.dp, top = 17.dp, bottom = 17.dp).width(206.dp).fillMaxHeight()
                    .shadow(24.dp, RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp)).background(Look.Panel)
                    .verticalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 14.dp)
                    .testTag("menu")
                    // Bubbling, not preview: the profile row's own Right (open its submenu) comes first.
                    .onKeyEvent { e ->
                        if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionRight && !sub) { onClose(); true } else false
                    },
            ) {
                MenuItem("Profile ${access.name}", null, Modifier.focusRequester(profileFocus).testTag("menu:profile"), chevron = true, selected = sub, label = access.name,
                    leading = { Avatar(access, 24.dp) },
                    onKeyRight = { sub = true }) { sub = true }
                var section: String? = null
                entries.forEach { e ->
                    if (e.section != section) {
                        section = e.section
                        e.section?.let { SectionHead(it) }
                    }
                    MenuItem(e.label, e.icon, (if (e.id == here) Modifier.focusRequester(first) else Modifier).testTag("menu:${e.id}"), current = e.id == here) { onChoose(e) }
                }
            }
            if (sub) {
                Column(
                    Modifier.padding(start = 10.dp, top = 17.dp).width(186.dp)
                        .shadow(24.dp, RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp)).background(Look.Panel)
                        .padding(horizontal = 10.dp, vertical = 12.dp).testTag("menu:sub")
                        .onPreviewKeyEvent { e ->
                            if (e.type == KeyEventType.KeyDown && (e.key == Key.DirectionLeft || e.key == Key.Back)) { sub = false; runCatching { profileFocus.requestFocus() }; true } else false
                        },
                ) {
                    profile.forEachIndexed { i, e ->
                        MenuItem(e.label, e.icon, (if (i == 0) Modifier.focusRequester(subFirst) else Modifier).testTag("menu:${e.id}")) { onChoose(e) }
                    }
                }
                LaunchedEffect(Unit) { withFrameNanos { }; runCatching { subFirst.requestFocus() } }
            }
        }
        LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
    }
}

@Composable
private fun SlimItem(modifier: Modifier, label: String, content: @Composable (Color) -> Unit) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    Box(
        modifier.size(26.dp).clip(CircleShape).background(if (focused) Color.White else Color.Transparent)
            .clickable(source, null) {}.semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { content(if (focused) Look.Ink else Color.White.copy(alpha = 0.9f)) }
}

@Composable
private fun Avatar(access: BrowseAccess, size: androidx.compose.ui.unit.Dp) {
    Box(Modifier.size(size).clip(CircleShape).background(Color(0xFFE5322D)), contentAlignment = Alignment.Center) {
        if (access.avatar != null && access.avatar.startsWith("http")) AsyncImage(access.avatar, null, Modifier.size(size), contentScale = ContentScale.Crop)
        else Text(access.name.take(1).uppercase(), style = Look.Caption.copy(fontSize = (size.value * 0.5f).sp))
    }
}

@Composable
private fun SectionHead(label: String) {
    Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = Look.MenuHead)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f).height(1.dp).background(Color(0x38FFFFFF)))
    }
}

@Composable
private fun MenuItem(
    description: String,
    icon: ImageVector?,
    modifier: Modifier = Modifier,
    label: String = description,
    current: Boolean = false,
    selected: Boolean = false,
    chevron: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
    onKeyRight: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val source = remember { MutableInteractionSource() }
    val focused by source.collectIsFocusedAsState()
    val ink = if (focused) Look.Ink else Color.White
    Row(
        modifier.fillMaxWidth().height(33.dp).clip(CircleShape)
            .background(if (focused) Color.White else if (selected) Color(0x24FFFFFF) else Color.Transparent)
            .onPreviewKeyEvent { e -> if (onKeyRight != null && e.type == KeyEventType.KeyDown && e.key == Key.DirectionRight) { onKeyRight(); true } else false }
            .clickable(source, null, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (leading != null) leading()
        else if (icon != null) Image(icon, null, Modifier.size(16.dp), colorFilter = ColorFilter.tint(if (current && !focused) Look.Accent else ink))
        Text(label, style = Look.Menu.copy(color = ink), maxLines = 1, overflow = Look.Ellipsis, modifier = Modifier.weight(1f))
        if (chevron) Image(Icons.ChevronRight, null, Modifier.size(12.dp), colorFilter = ColorFilter.tint(ink))
    }
}

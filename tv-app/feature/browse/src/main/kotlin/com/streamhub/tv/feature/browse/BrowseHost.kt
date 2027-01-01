package com.streamhub.tv.feature.browse

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.hilt.navigation.compose.hiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.Tile

/** A native browsing screen. Everything else opens the web app at its route ([BrowseActions.openWeb]). */
sealed interface Dest {
    val key: String
    data class Home(val tab: HomeTab = HomeTab.Home) : Dest { override val key = "home" }
    data class Title(val id: String, val seed: Tile? = null) : Dest { override val key = "title:$id" }
    data class Person(val id: String?, val name: String) : Dest { override val key = "person:${id ?: name}" }
    data class Library(val section: String, val label: String) : Dest { override val key = "library:$section" }
    data object Search : Dest { override val key = "search" }
    data object Live : Dest { override val key = "live" }
    data object Sports : Dest { override val key = "sports" }
    data object Recordings : Dest { override val key = "recordings" }
    /** Settings, opened at [section] (a [com.streamhub.tv.feature.browse.settings.SettingsSection] key; null: Profile). */
    data class Settings(val section: String? = null) : Dest { override val key = "settings:${section.orEmpty()}" }
    data class MyList(val tab: MyListTab = MyListTab.Favorites) : Dest { override val key = "my-list" }
    data class Requests(val all: Boolean = false) : Dest { override val key = "requests" }
}

/** What native browsing hands back to the shell. */
@Immutable
class BrowseActions(
    /** Play [id] in the native player, exactly as the web app's bridge `play()` does. Null [startPositionMs] resumes. */
    val play: (id: String, startPositionMs: Long?) -> Unit,
    /** Show the web app at [route] (settings, requests, Live TV, …): a screen not native yet. */
    val openWeb: (route: String) -> Unit,
    val openTvSettings: () -> Unit,
    /** The native "Phone control" settings (the cast receiver). */
    val openPhoneControl: () -> Unit,
    val toggleFavorite: (tile: Tile, add: Boolean) -> Unit = { _, _ -> },
    /** Android's speech recognizer for Search's mic: true starts listening, false stops. Null: no mic. */
    val voice: ((Boolean) -> Unit)? = null,
    /**
     * Whether a guide preview may play now: nothing else plays (the full-screen or mini player) and
     * the app is in front. The screen adds its own checks (Live TV allowed, in front, not covered).
     */
    val previewAllowed: () -> Boolean = { true },
    /**
     * Play a request with more than an id (catch-up, a live buffer point, a recording) in the native
     * player. The shell wires it; without it only the id plays.
     */
    val playRequest: (request: com.streamhub.tv.core.data.model.PlaybackRequest, startPositionMs: Long?) -> Unit = { r, pos -> play(r.id, pos) },
    /** Native "Who's watching?" over browsing (a shared TV); null opens the web app's picker. */
    val openSwitchProfile: (() -> Unit)? = null,
    /** Signs this TV out (Devices: revoking this TV; Profile: "Sign out to switch profile"). */
    val signOut: () -> Unit = {},
    /** Settings changed the profile natively (name, theme, languages): the hidden web app reads it again. */
    val profileChanged: () -> Unit = {},
    /** Settings → This TV: the shell's own TV settings (server, native browsing, updates), drawn in the pane. */
    val thisTv: (@Composable () -> Unit)? = null,
)

/** Who is browsing and what they may use (GET /auth/me permissions), for the menu. */
@Immutable
data class BrowseAccess(
    val name: String,
    val avatar: String? = null,
    val permissions: Set<String> = emptySet(),
    val admin: Boolean = false,
    /** A household TV: "Switch Profile" opens "Who's watching?". */
    val shared: Boolean = false,
    /** The server lets this person stream Live TV (GET /auth/me limits.iptv): guide previews may play. */
    val liveTv: Boolean = true,
    /** The household's owner (GET /auth/me role.id "owner"): may take titles out of the library. */
    val owner: Boolean = false,
    /** This person sees only what has a rating (GET /auth/me limits.allow_unrated false): a guide without ratings shows them no channel. */
    val ratedOnly: Boolean = false,
) {
    fun can(permission: String) = permission in permissions
}

/**
 * What native browsing keeps while the web app is in front or the player plays: the back stack, which
 * item of each screen had focus, whether the menu is open. Held by the shell, outside the composition.
 */
class BrowseHostState(start: Dest = Dest.Home()) {
    val navigator = BrowseNavigator(start)
    private val memories = HashMap<String, FocusMemory>()
    val menuOpen = mutableStateOf(false)
    /** What the speech recognizer heard, for native Search while it is in front. */
    val voice = MutableStateFlow<VoiceInput>(VoiceInput.Idle)
    private var heardSeq = 0
    /** The speech recognizer's events, as the shell receives them. */
    fun listening() { voice.value = VoiceInput.Listening }
    fun heard(text: String, final: Boolean) { voice.value = if (final) VoiceInput.Final(text, ++heardSeq) else VoiceInput.Heard(text) }
    fun voiceFailed(reason: String?) { voice.value = VoiceInput.Failed(reason ?: "") }
    fun voiceIdle() { if (voice.value !is VoiceInput.Final) voice.value = VoiceInput.Idle }
    /** Native Search is the screen in front. */
    val searching: Boolean get() = navigator.current is Dest.Search
    /** Opens native Search (from Home, as the menu does). */
    fun openSearch() { menuOpen.value = false; if (navigator.current !is Dest.Search) { navigator.home(); navigator.push(Dest.Search) } }
    fun memoryOf(d: Dest): FocusMemory = memories.getOrPut(d.key) { FocusMemory() }
}

/** The back stack of native screens. */
class BrowseNavigator(start: Dest = Dest.Home()) {
    val stack: SnapshotStateList<Dest> = mutableStateListOf(start)
    val current: Dest get() = stack.last()
    fun push(d: Dest) { if (current.key != d.key) stack.add(d) }
    fun pop(): Boolean = if (stack.size > 1) { stack.removeAt(stack.lastIndex); true } else false
    fun home(tab: HomeTab? = null) {
        while (stack.size > 1) stack.removeAt(stack.lastIndex)
        if (current !is Dest.Home || tab != null && (current as Dest.Home).tab != tab) stack[0] = Dest.Home(tab ?: HomeTab.Home)
    }
}

/**
 * Native browsing: the slim icon rail at the left edge, the screen of the top of [navigator], and the
 * menu panel that opens over the washed-out page when focus moves onto the rail. Back closes the menu,
 * then goes back a screen; on Home with nothing to close it falls through to the shell (press twice to exit).
 */
@Composable
fun BrowseHost(
    actions: BrowseActions,
    access: BrowseAccess,
    modifier: Modifier = Modifier,
    state: BrowseHostState = remember { BrowseHostState() },
    refreshKey: Int = 0,
    /** Tests and previews: view models over this source instead of Hilt's. */
    source: BrowseSource? = null,
    /** Tests: the guide preview's player and resolve, with [source]. */
    preview: LivePreviewBackend? = null,
    /** Tests: Live TV's options, Sports and Recordings over this, with [source]. */
    liveTv: LiveTvSource? = null,
) {
    val navigator = state.navigator
    fun memoryOf(d: Dest) = state.memoryOf(d)
    // What a card's menu acts through: the tests' source, else the app's (the hub).
    val browseSource: BrowseSource = source ?: hiltViewModel<BrowseSourceHolder>().source
    var menuOpen by state.menuOpen
    var contentFocused by remember { mutableStateOf(false) }
    var settledKey by remember { mutableStateOf<String?>(null) }
    val saveable = rememberSaveableStateHolder()
    val current = navigator.current
    // Decided in the composition that swaps the screen, before the old item's focus is handed on.
    val settling = settledKey != current.key
    val openTile: (Tile) -> Unit = { t ->
        if (t.kind == MediaKind.CHANNEL) actions.play(t.id, null) else navigator.push(Dest.Title(t.id, t))
    }
    // A web route the hub hands out ("See all", Add a source): its native screen when there is one.
    val openRoute: (String) -> Unit = { path -> routeDest(path)?.let { navigator.push(it) } ?: actions.openWeb(path) }
    val closeMenu: () -> Unit = {
        menuOpen = false
        memoryOf(navigator.current).restore()
    }

    JankStatsHook(current.key)
    BackHandler(enabled = menuOpen) { closeMenu() }
    BackHandler(enabled = !menuOpen && navigator.stack.size > 1) {
        navigator.pop()
    }

    Box(modifier.fillMaxSize().background(Look.Page).testTag("browse")) {
        Box(Modifier.fillMaxSize().onFocusChanged { contentFocused = it.hasFocus }) { saveable.SaveableStateProvider(current.key) {
            val memory = memoryOf(current)
            when (current) {
                is Dest.Home -> HomeScreen(
                    vm("home", source) { HomeViewModel(it) }, vm("home-extras", source) { HomeExtrasViewModel(it, listsOf(it)) }, browseSource, access, memory, current.tab,
                    HomeCallbacks(
                        onTab = { navigator.stack[0] = Dest.Home(it) }, onOpen = openTile, onPlay = { actions.play(it.id, null) }, onRoute = openRoute,
                        onJoinRoom = { actions.openWeb("/room/$it?start=1") }, canRequest = access.can("requests.create"),
                    ),
                    refreshKey = refreshKey, active = !menuOpen,
                )
                is Dest.MyList -> MyListScreen(
                    vm(current.key, source) { MyListViewModel(it, listsOf(it)) }, current.tab, browseSource, access, memory, onOpen = openTile,
                    onTab = { navigator.stack[navigator.stack.lastIndex] = Dest.MyList(it) }, onBrowse = { navigator.push(Dest.Library("movies", "Movies")) },
                    refreshKey = refreshKey, active = !menuOpen,
                )
                is Dest.Requests -> RequestsScreen(
                    vm(current.key, source) { RequestsViewModel(listsOf(it)) }, current.all, memory, onTitle = { navigator.push(Dest.Title(it)) },
                    onScope = { navigator.stack[navigator.stack.lastIndex] = Dest.Requests(it) }, onSearch = { navigator.push(Dest.Search) },
                    mayRequest = access.can("requests.create"), active = !menuOpen,
                )
                is Dest.Title -> TitleScreen(
                    vm(current.key, source) { TitleViewModel(it) }, current.id, current.seed, memory, actions,
                    onOpen = openTile,
                    onPerson = { id, name -> navigator.push(Dest.Person(id, name)) },
                    onTitle = { id -> navigator.push(Dest.Title(id)) },
                    refreshKey = refreshKey,
                    active = !menuOpen,
                )
                is Dest.Person -> PersonScreen(vm(current.key, source) { PersonViewModel(it) }, current.id, current.name, memory, onOpen = { navigator.push(Dest.Title(it)) }, active = !menuOpen)
                is Dest.Library -> LibraryScreen(
                    vm(current.key, source) { LibraryViewModel(it) }, vm("${current.key}:discover", source) { DiscoverViewModel(it) },
                    browseSource, access, current.section, current.label, memory, onOpen = openTile, active = !menuOpen, refreshKey = refreshKey,
                )
                Dest.Search -> SearchScreen(
                    vm(current.key, source) { SearchViewModel(it) }, memory, state.voice, actions.voice,
                    onTitle = openTile,
                    onPerson = { id, name -> navigator.push(Dest.Person(id, name)) },
                    onChannel = { actions.play(it, null) },
                    active = !menuOpen,
                )
                is Dest.Settings -> com.streamhub.tv.feature.browse.settings.SettingsScreen(
                    com.streamhub.tv.feature.browse.settings.SettingsSection.of(current.section), access, actions, memory, active = !menuOpen,
                )
                Dest.Live -> {
                    val backend = preview ?: NoPreview
                    LiveScreen(
                        vm(current.key, source) { LiveViewModel(it, backend, liveTv ?: NoLiveTv) }, memory, actions,
                        previewAllowed = { access.liveTv && access.can("watch.live") && actions.previewAllowed() },
                        refreshKey = refreshKey,
                        active = !menuOpen,
                        ratedOnly = access.ratedOnly,
                    )
                }
                Dest.Sports -> SportsScreen(
                    vm(current.key, source) { SportsViewModel(liveTv ?: NoLiveTv) }, memory, actions,
                    onTitle = { navigator.push(Dest.Title(it)) },
                    onGuide = { navigator.home(); navigator.push(Dest.Live) },
                    refreshKey = refreshKey, active = !menuOpen,
                )
                Dest.Recordings -> RecordingsScreen(
                    vm(current.key, source) { RecordingsViewModel(liveTv ?: NoLiveTv) }, memory, actions,
                    onGuide = { navigator.home(); navigator.push(Dest.Live) },
                    refreshKey = refreshKey, active = !menuOpen,
                )
            }
        } }
        // The page washes out behind the open menu.
        AnimatedVisibility(menuOpen, enter = fadeIn(), exit = fadeOut()) { Box(Modifier.fillMaxSize().background(Look.Veil)) }
        NavRail(
            access = access,
            current = current,
            open = menuOpen,
            enabled = !settling,
            onOpen = { menuOpen = true },
            onClose = closeMenu,
            onChoose = { entry ->
                menuOpen = false
                when (val target = entry.target) {
                    is MenuTarget.Native -> {
                        if (target.dest is Dest.Home) navigator.home(target.dest.tab) else { navigator.home(); navigator.push(target.dest) }
                    }
                    is MenuTarget.Web -> actions.openWeb(target.route)
                    MenuTarget.TvSettings -> actions.openTvSettings()
                    MenuTarget.PhoneControl -> actions.openPhoneControl()
                    MenuTarget.SwitchProfile -> actions.openSwitchProfile?.invoke() ?: actions.openWeb("/?who=1")
                }
            },
        )
    }
    // While a newly shown screen takes focus (each screen's first focus), focus that Android hands on
    // from the item that just went away must not land on the rail and open the menu.
    LaunchedEffect(current.key) {
        for (frame in 0 until SETTLE_FRAMES) { withFrameNanos { }; if (contentFocused && frame > 1) break }
        settledKey = current.key
    }
}

/** Hands the app's [BrowseSource] to composables that act on their own (a card's menu). */
@dagger.hilt.android.lifecycle.HiltViewModel
class BrowseSourceHolder @javax.inject.Inject constructor(val source: BrowseSource) : androidx.lifecycle.ViewModel()

@Composable
private inline fun <reified T : androidx.lifecycle.ViewModel> vm(key: String, source: BrowseSource?, crossinline create: (BrowseSource) -> T): T =
    if (source == null) hiltViewModel(key = key)
    else androidx.lifecycle.viewmodel.compose.viewModel(key = key) { create(source) }

/** At most this many frames (about a second) for a new screen to take focus before the rail may take it. */
private const val SETTLE_FRAMES = 60

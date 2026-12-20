package com.streamhub.tv.feature.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.dp
import coil3.annotation.ExperimentalCoilApi
import coil3.asImage
import coil3.compose.AsyncImagePreviewHandler
import coil3.compose.LocalAsyncImagePreviewHandler
import com.streamhub.tv.core.data.model.PlaybackMarker
import com.streamhub.tv.core.data.model.UpNext
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Renders the revamped player's overlays at the TV's 1920×1080 (960×540 dp at xhdpi) into PNGs for
 * review against the approved mockup. Runs only when asked:
 * `./gradlew :feature:player:testDebugUnitTest --tests '*PlayerScreenshotTest*' -Pstreamhub.screenshots=<dir>`
 * (`-Pstreamhub.screenshotArt=<dir>` puts backdrop.jpg / ep2.jpg / ep4.jpg from there behind them).
 * Fictional titles only.
 */
@OptIn(ExperimentalCoilApi::class, ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class PlayerScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val out = System.getProperty("streamhub.screenshots").orEmpty()
    private val art = System.getProperty("streamhub.screenshotArt").orEmpty()

    private fun bitmap(name: String): Bitmap? = art.takeIf { it.isNotBlank() }?.let { File(it, name) }?.takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }

    private val next = UpNext("lib:demo:ep:202", "Episode 2", "S2 · E2", image = "art://ep2.jpg", durationMs = 3_000_000)

    private val model = ControlsModel(
        kicker = "Garden Stories · Season 2 · Episode 1",
        title = "Episode 1",
        positionMs = 1_902_000,
        bufferedMs = 2_300_000,
        durationMs = 3_000_000,
        seeking = false,
        thumbnailUrl = null,
        markers = listOf(PlaybackMarker("intro", 45_000, 120_000), PlaybackMarker("credits", 2_820_000, 3_000_000)),
        playing = true,
        seekable = true,
        episodeButtons = true,
        hasPrevious = true,
        hasNext = true,
        audioLabel = "English 5.1",
        subtitleLabel = "Off",
        meta = "50 minutes",
        badges = listOf("HDR", "4K"),
        clock = "5:31 PM",
        endsAt = "Ends at 5:49 PM",
        chapters = (0 until 6).map { ChapterItem("Chapter ${it + 1}", it * 500_000L, "art://thumb") },
    )

    private val actions = ControlsActions({}, {}, {}, {}, {}, {}, {}, {}, {}, onWatchTogether = {}, onMinimise = {}, onSettings = {}, onAbout = {})

    private fun shoot(name: String, keys: List<Key> = emptyList(), content: @Composable () -> Unit) {
        assumeTrue("screenshots only when -Pstreamhub.screenshots is given", out.isNotBlank())
        val backdrop = bitmap("backdrop.jpg")
        val images = mapOf("ep2" to bitmap("ep2.jpg"), "thumb" to bitmap("ep4.jpg"))
        rule.setContent {
            CompositionLocalProvider(
                LocalInspectionMode provides true,
                LocalAsyncImagePreviewHandler provides AsyncImagePreviewHandler { request ->
                    val key = if (request.data.toString().contains("ep2")) "ep2" else "thumb"
                    (images[key] ?: Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF2A3346.toInt()) }).asImage()
                },
            ) {
                StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                    Box(Modifier.fillMaxSize().background(Color(0xFF203020))) {
                        backdrop?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                        content()
                    }
                }
            }
        }
        rule.waitForIdle()
        // The remote's presses, to put focus where the picture needs it.
        if (keys.isNotEmpty()) {
            keys.forEach { k -> rule.onRoot().performKeyInput { pressKey(k) }; rule.waitForIdle() }
        }
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        // The window's own drawing, into a software canvas (Robolectric's native graphics).
        val view = rule.activity.window.decorView
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(image))
        File(out).mkdirs()
        File(out, "player-tv-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The controls with the Up next card (counting down) and Skip credits above the timeline, as mockup 3. */
    @Test fun controlsWithUpNextAndSkipCredits() = shoot("controls") {
        val timeline = remember { FocusRequester() }
        Box(Modifier.fillMaxSize()) {
            VodControls(model, actions, ControlsFocus.PlayPause, ControlsLinks(), timeline)
            Column(Modifier.align(Alignment.BottomEnd).padding(end = Tokens.Canvas.SafeMarginX, bottom = 185.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                UpNextCard(UpNextCardModel(next, secondsLeft = 8, progress = 0.2f), onPlay = {})
                SkipButton("Skip credits", onClick = {})
            }
        }
    }

    /** Seeking from the remote: the scrub thumbnail and time ride above the knob. */
    @Test fun scrubbingWithThumbnail() = shoot("scrub") {
        val timeline = remember { FocusRequester() }
        VodControls(model.copy(seeking = true, thumbnailUrl = "art://thumb", positionMs = 1_902_000), actions, ControlsFocus.Timeline, ControlsLinks(), timeline)
    }

    /** Controls hidden: Skip intro alone, bottom-right, where OK takes it. */
    @Test fun skipIntroWithControlsHidden() = shoot("skip-intro") {
        Box(Modifier.fillMaxSize()) {
            SkipButton("Skip intro", onClick = {}, Modifier.align(Alignment.BottomEnd).padding(end = Tokens.Canvas.SafeMarginX, bottom = 33.dp))
        }
    }

    /** Autoplay off: the card offers Play next and has no countdown. */
    @Test fun upNextWithAutoplayOff() = shoot("upnext-manual") {
        Box(Modifier.fillMaxSize()) {
            UpNextCard(UpNextCardModel(next, secondsLeft = null, progress = 0f), onPlay = {}, Modifier.align(Alignment.BottomEnd).padding(end = Tokens.Canvas.SafeMarginX, bottom = 33.dp))
        }
    }

    /** Down from the timeline: the Chapters row, on the chapter playing now. */
    @Test fun chapters() = shoot("chapters") {
        val timeline = remember { FocusRequester() }
        val state = remember { ChaptersState() }
        androidx.compose.runtime.LaunchedEffect(Unit) { androidx.compose.runtime.withFrameNanos { }; state.open = true }
        VodControls(model, actions, ControlsFocus.Timeline, ControlsLinks(), timeline, chapters = state)
    }

    /** Holding Right: the turning arrow and the run's total, mid-picture. */
    @Test fun skipIndicator() = shoot("skip-indicator") {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { SkipIndicator(90_000, 6) }
    }

    private val film = model.copy(kicker = null, title = "The Long Way Round", episodeButtons = false, chapters = emptyList(), meta = "2024 · 1 h 52 min")
    private val channel = ControlsModel(
        kicker = "102 · Northline News", title = "Evening Report", positionMs = 540_000, bufferedMs = 540_000, durationMs = 540_000,
        seeking = false, thumbnailUrl = null, markers = emptyList(), playing = true, seekable = true, episodeButtons = false,
        hasPrevious = false, hasNext = false, audioLabel = "English", subtitleLabel = "Off", clock = "5:31 PM", watched = true,
    )
    private val liveActions = ControlsActions({}, {}, {}, {}, {}, {}, {}, {}, {}, onWatchTogether = null, onMinimise = null, onSettings = {}, onLive = {}, onChannels = {})

    @Composable private fun Controls(model: ControlsModel, actions: ControlsActions) {
        val input = androidx.compose.ui.platform.LocalInputModeManager.current
        androidx.compose.runtime.LaunchedEffect(Unit) { input.requestInputMode(androidx.compose.ui.input.InputMode.Keyboard) }
        VodControls(model, actions, ControlsFocus.Timeline, ControlsLinks(), remember { FocusRequester() })
    }

    /** A live channel at the broadcast: Channels, Live, subtitles and settings above the watched timeline. */
    @Test fun liveControls() = shoot("live-controls") { Controls(channel, liveActions) }

    /** Up from the timeline lands on subtitles; Left twice is Channels, widened into its pill. */
    @Test fun liveChannelsFocused() = shoot("live-channels-focused", listOf(Key.DirectionUp, Key.DirectionLeft, Key.DirectionLeft)) { Controls(channel, liveActions) }

    @Test fun liveLiveFocused() = shoot("live-live-focused", listOf(Key.DirectionUp, Key.DirectionLeft)) { Controls(channel, liveActions) }

    /** Paused behind the broadcast, scrubbing: the time behind live rides above the knob. */
    @Test fun liveBehindLive() = shoot("live-behind") { Controls(channel.copy(positionMs = 395_000, playing = false, seeking = true), liveActions) }

    @Test fun liveBehindLiveNearTheEdge() = shoot("live-behind-edge") { Controls(channel.copy(positionMs = 500_000, seeking = true), liveActions) }

    /** The rightmost and the longest pills: settings at the safe margin, subtitles with a long track name. */
    @Test fun settingsFocused() = shoot("film-settings-focused", listOf(Key.DirectionUp, Key.DirectionRight)) { Controls(film, actions) }

    @Test fun subtitlesFocusedWithALongTrack() = shoot("episode-subtitles-focused", listOf(Key.DirectionUp)) { Controls(model.copy(subtitleLabel = "English (SDH)"), actions) }

    @Test fun previousEpisodeFocused() = shoot("episode-previous-focused", listOf(Key.DirectionUp, Key.DirectionLeft, Key.DirectionLeft, Key.DirectionLeft)) { Controls(model, actions) }

    /** Scrubbing in the last third of a title: the thumbnail comes up beside the round buttons. */
    @Test fun scrubbingNearTheEnd() = shoot("scrub-late") { Controls(model.copy(seeking = true, thumbnailUrl = "art://thumb", positionMs = 2_650_000), actions) }

    @Test fun scrubbingNearTheEndWithoutThumbnails() = shoot("scrub-late-plain") { Controls(film.copy(seeking = true, positionMs = 2_650_000), actions) }

    @Test fun stillWatching() = shoot("still-watching") {
        StillWatchingPanel(next, onContinue = {}, onBack = {})
    }
}

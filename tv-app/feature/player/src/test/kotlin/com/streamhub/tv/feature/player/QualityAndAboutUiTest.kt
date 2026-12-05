package com.streamhub.tv.feature.player

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import com.streamhub.tv.core.player.TrackOption
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Quality section and "About this title" as a remote reaches them: Up, Down and OK only.
 * Fictional titles and people.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class QualityAndAboutUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    // A TV is never in touch mode: without this the D-pad's first press only leaves touch mode.
    @Before fun remote() = InstrumentationRegistry.getInstrumentation().setInTouchMode(false)

    /** A 4K film on a TV that can have it in 4K: the whole ladder, twelve rows with Auto and the original. */
    private val film4k = QualitySource(3840, 2160, 60_000, "hdr10")
    private val film = SettingsModel(
        audioTracks = listOf(TrackOption("English 5.1", "en", 0, 0, selected = true)),
        quality = QualityPolicy.rows(QualityChoice.Auto, film4k, QualityPolicy.caps(film4k, fourK = true), inForce = null),
        qualityNote = QualityPolicy.CONVERTED_NOTE,
        aspectLabel = "Fit", aboutLabel = "About this title",
    )

    private fun tv(content: @Composable () -> Unit) = rule.setContent {
        val inputMode = LocalInputModeManager.current
        LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
        StreamHubTheme(tokens = Tokens.themes.getValue("midnight")) { Box(Modifier.fillMaxSize()) { content() } }
    }

    private fun press(key: Key, times: Int = 1) = repeat(times) { rule.onRoot().performKeyInput { pressKey(key) }; rule.waitForIdle() }

    @Test fun theMenuOpensOnAudioAndTheQualityPageReachesEveryRow() {
        val chosen = mutableListOf<QualityRow>()
        tv {
            val first = remember { FocusRequester() }
            SettingsDrawer(film, SettingsActions(onQuality = { chosen += it }), first, remember { FocusRequester() }, remember { FocusRequester() })
            LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocus() }
        }
        // The menu's rows say what is in force: the audio track, subtitles off, Auto quality.
        rule.onNodeWithText("Audio").assertIsFocused()
        rule.onNodeWithText("English 5.1").assertIsDisplayed()
        press(Key.DirectionDown); rule.onNodeWithText("Subtitles").assertIsFocused()
        press(Key.DirectionDown); rule.onNodeWithText("Quality").assertIsFocused()
        // OK opens the page, on the row in force.
        press(Key.DirectionCenter); rule.onNodeWithText("Auto").assertIsFocused()
        // Twelve rows are more than the drawer shows at once: each one scrolls into view as the remote reaches it.
        val rows = listOf("Original (4K)", "4K · 40 Mbps", "4K · 25 Mbps", "4K · 15 Mbps", "1080p · 20 Mbps", "1080p · 12 Mbps", "1080p · 8 Mbps", "1080p · 5 Mbps", "720p · 4 Mbps")
        for (label in rows) { press(Key.DirectionDown); rule.onNodeWithText(label).assertIsFocused().assertIsDisplayed() }
        press(Key.DirectionCenter)
        assertEquals(listOf(QualityChoice.Cap(720, 4_000)), chosen.map { it.choice })
        assertEquals("720p · 4 Mbps", chosen.single().label)
        // The focus stays on the row that was chosen, and the rest of the ladder is below it.
        rule.onNodeWithText("720p · 4 Mbps").assertIsFocused()
        press(Key.DirectionDown); rule.onNodeWithText("720p · 2.8 Mbps").assertIsFocused().assertIsDisplayed()
        press(Key.DirectionDown); rule.onNodeWithText("480p · 1.4 Mbps").assertIsFocused().assertIsDisplayed()
        // What a converted quality costs is said under the rows (scrolled to with them).
        rule.onNodeWithText(QualityPolicy.CONVERTED_NOTE).assertExists()
        // Left goes back to the menu, on the row that opened the page.
        press(Key.DirectionLeft); rule.onNodeWithText("Quality").assertIsFocused()
        rule.onNodeWithText("480p · 1.4 Mbps").assertDoesNotExist()
    }

    @Test fun aTitleWithoutLowerQualitiesHasNoQualityRow() {
        tv { SettingsDrawer(film.copy(quality = emptyList()), SettingsActions(), remember { FocusRequester() }, remember { FocusRequester() }, remember { FocusRequester() }) }
        rule.onNodeWithText("Quality").assertDoesNotExist()
        rule.onNodeWithText(QualityPolicy.CONVERTED_NOTE).assertDoesNotExist()
        rule.onNodeWithText("Auto").assertDoesNotExist()
    }

    @Test fun aboutThisTitleIsADrawerRowThatTakesFocusWhenTheDrawerComesBack() {
        var opened = 0
        val about = FocusRequester()
        tv { SettingsDrawer(film, SettingsActions(onAbout = { opened++ }), remember { FocusRequester() }, remember { FocusRequester() }, remember { FocusRequester() }, aboutOpener = about) }
        // As the player does when the card closes: focus goes to the row, which scrolls into view.
        rule.runOnIdle { about.requestFocus() }
        rule.onNodeWithText("About this title").assertIsFocused().assertIsDisplayed()
        press(Key.DirectionCenter)
        assertEquals(1, opened)
        // Its neighbours are a press away either side.
        press(Key.DirectionDown); rule.onNodeWithText("Stream info").assertIsFocused()
    }

    @Test fun theControlRowHasAnAboutButtonAndFocusReturnsToIt() {
        var opened = 0
        val model = ControlsModel(
            kicker = null, title = "The Long Film", positionMs = 60_000, bufferedMs = 90_000, durationMs = 6_000_000, seeking = false, thumbnailUrl = null,
            markers = emptyList(), playing = true, seekable = true, episodeButtons = false, hasPrevious = false, hasNext = false, audioLabel = "English", subtitleLabel = "Off",
        )
        val actions = ControlsActions({}, {}, {}, {}, {}, {}, {}, {}, {}, onWatchTogether = null, onMinimise = null, onSettings = {}, onAbout = { opened++ })
        tv { VodControls(model, actions, ControlsFocus.About, ControlsLinks(), remember { FocusRequester() }) }
        rule.onNodeWithContentDescription("About this title").assertIsFocused()
        press(Key.DirectionCenter)
        assertEquals(1, opened)
        // The other round buttons sit beside it, and Down goes to the timeline.
        press(Key.DirectionRight); rule.onNodeWithContentDescription("Subtitles · Off").assertIsFocused()
        press(Key.DirectionDown); rule.onNodeWithContentDescription("Timeline", substring = true).assertIsFocused()
    }

    @Test fun withoutAnAboutActionTheControlsOpenOnTheTimeline() {
        val model = ControlsModel(
            kicker = null, title = "The Long Film", positionMs = 60_000, bufferedMs = 90_000, durationMs = 6_000_000, seeking = false, thumbnailUrl = null,
            markers = emptyList(), playing = true, seekable = true, episodeButtons = false, hasPrevious = false, hasNext = false, audioLabel = "English", subtitleLabel = "Off",
        )
        val actions = ControlsActions({}, {}, {}, {}, {}, {}, {}, {}, {}, onWatchTogether = null, onMinimise = null, onSettings = {})
        tv { VodControls(model, actions, ControlsFocus.About, ControlsLinks(), remember { FocusRequester() }) }
        rule.onNodeWithContentDescription("About this title").assertDoesNotExist()
        rule.onNodeWithContentDescription("Timeline", substring = true).assertIsFocused()
        // Up reaches the round buttons, on subtitles.
        press(Key.DirectionUp); rule.onNodeWithContentDescription("Subtitles · Off").assertIsFocused()
    }

    @Test fun downOpensTheChaptersOnTheOnePlayingAndOkJumpsThere() {
        var jumped = -1L
        val model = ControlsModel(
            kicker = null, title = "The Long Film", positionMs = 700_000, bufferedMs = 90_000, durationMs = 6_000_000, seeking = false, thumbnailUrl = null,
            markers = emptyList(), playing = true, seekable = true, episodeButtons = false, hasPrevious = false, hasNext = false, audioLabel = "English", subtitleLabel = "Off",
            chapters = listOf(ChapterItem("Chapter 1", 0, null), ChapterItem("Chapter 2", 340_000, null), ChapterItem("Chapter 3", 635_000, null), ChapterItem("Chapter 4", 854_000, null)),
        )
        val actions = ControlsActions({}, {}, {}, {}, {}, {}, {}, {}, {}, onWatchTogether = null, onMinimise = null, onSettings = {}, onSeekTo = { jumped = it })
        tv { VodControls(model, actions, ControlsFocus.Timeline, ControlsLinks(), remember { FocusRequester() }) }
        rule.onNodeWithContentDescription("Down for chapters").assertExists()
        press(Key.DirectionDown); rule.onNodeWithContentDescription("Chapter 3, 10:35").assertIsFocused()
        press(Key.DirectionUp); rule.onNodeWithContentDescription("Timeline", substring = true).assertIsFocused()
        press(Key.DirectionDown); press(Key.DirectionRight); rule.onNodeWithContentDescription("Chapter 4, 14:14").assertIsFocused()
        press(Key.DirectionCenter)
        assertEquals(854_000L, jumped)
        rule.onNodeWithContentDescription("Timeline", substring = true).assertIsFocused()
    }

    @Test fun theSkipAmountReadsAsSecondsThenAsAClock() {
        assertEquals("+10s", skipAmount(10_000))
        assertEquals("−50s", skipAmount(-50_000))
        assertEquals("+1:30", skipAmount(90_000))
        assertEquals("−1:02:00", skipAmount(-3_720_000))
    }

    @Test fun theCardSaysWhatItKnowsAndLeavesOutWhatItDoesNot() {
        tv {
            AboutCard(AboutModel(
                title = "Harbour Lights", line = "S2 E4 · The Tide Turns", facts = listOf("2021", "TV-14", "46 min"),
                genres = "Drama", cast = "Ada Lin, Bo Park", overview = "The ferry is late.",
            ))
        }
        for (text in listOf("Harbour Lights", "S2 E4 · The Tide Turns", "2021 · TV-14 · 46 min", "Drama", "With Ada Lin, Bo Park", "The ferry is late.", "OK or Back to close")) {
            rule.onNodeWithText(text).assertIsDisplayed()
        }
        rule.onNodeWithText("Loading details…").assertDoesNotExist()
    }

    @Test fun aCardStillWaitingForItsDetailsShowsTheBasics() {
        tv { AboutCard(AboutModel(title = "The Long Film", facts = listOf("113 min"), loading = true)) }
        rule.onNodeWithText("The Long Film").assertIsDisplayed()
        rule.onNodeWithText("113 min").assertIsDisplayed()
        rule.onNodeWithText("Loading details…").assertIsDisplayed()
    }
}

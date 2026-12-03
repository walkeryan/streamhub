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
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import com.streamhub.tv.core.data.model.MediaInfo
import com.streamhub.tv.core.data.model.MediaInfoAudio
import com.streamhub.tv.core.data.model.MediaInfoVideo
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode
import com.streamhub.tv.core.data.model.PlaybackOption
import com.streamhub.tv.core.data.model.PlaybackOptions
import com.streamhub.tv.core.data.model.SourceBadge
import com.streamhub.tv.core.data.model.SourceType
import com.streamhub.tv.core.player.TrackOption
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The drawer's Source page and its way back, as a remote reaches them, and the labels the drawer
 * builds from the server's answers. Fictional titles and sources.
 */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class SourcePageUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Before fun remote() = InstrumentationRegistry.getInstrumentation().setInTouchMode(false)

    private val plex = SourceChoice("v-plex", "Plex", "4K HDR", current = true, sourceId = "plex")
    private val jelly = SourceChoice("v-jelly", "Jellyfin", "1080p", sourceId = "jelly")
    private val netflix = SourceChoice("netflix", "Netflix", "Included with your plan", otherApp = true)
    private val model = SettingsModel(
        nowTitle = "Garden Stories · S2 E1", nowFacts = "Plex · 4K HDR · 5.1",
        sources = listOf(plex, jelly, netflix),
        audioTracks = listOf(TrackOption("English 5.1", "en", 0, 0, selected = true)),
        aspectLabel = "Fit",
    )

    private fun tv(m: SettingsModel = model, a: SettingsActions = SettingsActions(), back: DrawerBack = DrawerBack(), content: @Composable () -> Unit = {}) = rule.setContent {
        val inputMode = LocalInputModeManager.current
        LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
        StreamHubTheme(tokens = Tokens.themes.getValue("midnight")) {
            Box(Modifier.fillMaxSize()) {
                val first = remember { FocusRequester() }
                SettingsDrawer(m, a, first, remember { FocusRequester() }, remember { FocusRequester() }, back = back)
                LaunchedEffect(Unit) { withFrameNanos { }; first.requestFocus() }
                content()
            }
        }
    }

    private fun press(key: Key, times: Int = 1) = repeat(times) { rule.onRoot().performKeyInput { pressKey(key) }; rule.waitForIdle() }

    @Test fun theHeadingSaysWhatIsPlayingAndSourceIsTheFirstRow() {
        tv()
        rule.onNodeWithText("Garden Stories · S2 E1").assertIsDisplayed()
        rule.onNodeWithText("Plex · 4K HDR · 5.1").assertIsDisplayed()
        rule.onNodeWithText("Source").assertIsFocused()
        // The row names the copy on screen.
        rule.onNodeWithText("Plex").assertIsDisplayed()
    }

    @Test fun theSourcePageOpensOnTheCopyPlayingAndOffersTheOthersAndTheApps() {
        val chosen = mutableListOf<SourceChoice>()
        tv(a = SettingsActions(onSource = { chosen += it }))
        press(Key.DirectionCenter)
        rule.onNodeWithText("PLAY IN STREAMHUB").assertIsDisplayed()
        rule.onNodeWithText("Plex").assertIsFocused()
        // Choosing the copy already on screen does nothing.
        press(Key.DirectionCenter); assertTrue(chosen.isEmpty())
        press(Key.DirectionDown); rule.onNodeWithText("Jellyfin").assertIsFocused()
        press(Key.DirectionCenter); assertEquals(listOf(jelly), chosen)
        press(Key.DirectionDown); rule.onNodeWithText("Netflix").assertIsFocused()
        rule.onNodeWithText("OPEN IN ANOTHER APP").assertIsDisplayed()
        press(Key.DirectionCenter); assertEquals(listOf(jelly, netflix), chosen)
    }

    @Test fun oneSourceHasNoSourceRowAndTheMenuStartsOnAudio() {
        tv(model.copy(sources = listOf(plex)))
        rule.onNodeWithText("Source").assertDoesNotExist()
        rule.onNodeWithText("Audio").assertIsFocused()
    }

    @Test fun backOnAPageReturnsToTheMenuAndOnTheMenuIsThePlayers() {
        val back = DrawerBack()
        tv(back = back)
        press(Key.DirectionDown); rule.onNodeWithText("Audio").assertIsFocused()
        press(Key.DirectionCenter); rule.onNodeWithText("English 5.1").assertIsFocused()
        // The player asks the drawer first: on a page it goes back, to the row that opened the page.
        var handled = false
        rule.runOnIdle { handled = back.handler?.invoke() == true }
        rule.waitForIdle()
        assertTrue(handled)
        rule.onNodeWithText("Audio").assertIsFocused()
        // On the menu Back is not the drawer's: the player closes it.
        rule.runOnIdle { handled = back.handler?.invoke() == true }
        assertFalse(handled)
    }

    @Test fun theSleepTimerIsAPageWithTheChoiceInForceTicked() {
        val set = mutableListOf<Int?>()
        tv(model.copy(sources = emptyList(), sleepOptions = listOf(null, 30, 60), sleepMinutes = 30), SettingsActions(onSleep = { set += it }))
        // Audio, Subtitles, Aspect, Sleep timer.
        press(Key.DirectionDown, 3); rule.onNodeWithText("Sleep timer").assertIsFocused()
        rule.onNodeWithText("30 min").assertIsDisplayed()
        press(Key.DirectionCenter); rule.onNodeWithText("30 min").assertIsFocused()
        press(Key.DirectionDown); press(Key.DirectionCenter)
        assertEquals(listOf<Int?>(60), set)
    }

    // The labels, from the server's answers.

    private fun descriptor(width: Int?, height: Int?, range: String? = null, channels: Int? = null) = PlaybackDescriptor(
        id = "lib:demo:film", mode = PlaybackMode.DIRECT, title = "The Long Film",
        mediaInfo = MediaInfo(sourceName = "Plex", video = MediaInfoVideo(width = width, height = height, dynamicRange = range), audio = MediaInfoAudio(channels = channels)),
    )

    @Test fun pictureSizesAreNamedAsPeopleSayThem() {
        assertEquals("4K", resolutionLabel(3840, 1600))
        assertEquals("4K", resolutionLabel(null, 2160))
        assertEquals("1080p", resolutionLabel(1920, 800))
        assertEquals("720p", resolutionLabel(1280, 536))
        assertEquals("SD", resolutionLabel(720, 480))
        assertNull(resolutionLabel(null, null))
    }

    @Test fun theFactsLineSaysSourcePictureAndSound() {
        assertEquals("Plex · 4K HDR · 5.1", drawerFacts(descriptor(3840, 2160, "hdr10", 6)))
        assertEquals("Jellyfin · 1080p · Stereo", drawerFacts(descriptor(1920, 1080, "sdr", 2), sourceName = "Jellyfin"))
        assertEquals("Plex", drawerFacts(descriptor(null, null)))
    }

    @Test fun sourceChoicesTickThePlayingCopyAndOfferOnlyStreamingApps() {
        val options = PlaybackOptions(
            id = "lib:demo:film", automaticVariantId = "v2",
            options = listOf(
                PlaybackOption("v1", "plex", "Plex", "Plex"),
                PlaybackOption("v2", "jelly", "Jellyfin", "Jellyfin"),
            ),
        )
        val sources = listOf(
            SourceBadge("plex", SourceType.PLEX, "Plex", playableInApp = true, kind = "library", quality = "4K HDR"),
            SourceBadge("netflix", SourceType.STREAMING_SERVICE, "Netflix", playableInApp = false, kind = "flatrate"),
            SourceBadge("store", SourceType.STREAMING_SERVICE, "Store", playableInApp = false, kind = "rent"),
        )
        val rows = sourceChoices(options, sources, current = "v1")
        assertEquals(listOf("Plex", "Jellyfin", "Netflix"), rows.map { it.label })
        assertEquals(listOf(true, false, false), rows.map { it.current })
        assertEquals("4K HDR", rows[0].detail)
        assertEquals("plex", rows[0].sourceId)
        assertTrue(rows[2].otherApp)
        // Without a variant of its own on screen, the automatic one is the one playing.
        assertEquals(listOf(false, true, false), sourceChoices(options, sources, current = null).map { it.current })
    }
}

package com.streamhub.tv.feature.browse

import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import com.streamhub.tv.core.data.model.PlaybackRequest
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * Live TV's panels, Sports and Recordings with the remote's keys: every panel opens from the D-pad,
 * takes focus, and gives it back to what opened it on Back.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class LiveTvFocusTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val played = mutableListOf<String>()
    private val requests = mutableListOf<PlaybackRequest>()
    private val source = FakeSource()
    private val live = FakeLiveTv()
    private val state = BrowseHostState()

    private fun show(dest: Dest) {
        state.navigator.push(dest)
        rule.setContent {
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                BrowseHost(
                    BrowseActions(
                        play = { id, _ -> played += id }, openWeb = {}, openTvSettings = {}, openPhoneControl = {},
                        playRequest = { r, _ -> requests += r },
                    ),
                    BrowseAccess("Alex", permissions = setOf("watch.live", "recordings.view")), state = state, source = source, preview = FakePreview(), liveTv = live,
                )
            }
        }
        settle(600)
    }

    private fun settle(ms: Long = 400) {
        repeat(4) { rule.waitForIdle(); ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS) }
        rule.waitForIdle()
    }
    private fun press(key: Key) { rule.onNode(isFocused()).performKeyInput { pressKey(key) }; settle(250) }
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; settle(300) }
    private fun focusedTag(): String = rule.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.config?.getOrElseNullable(SemanticsProperties.TestTag) { null }.orEmpty()
    /** Presses [key] until [tag] has focus (at most [max] times). */
    private fun pressUntil(key: Key, tag: String, max: Int = 24) {
        repeat(max) { if (focusedTag() == tag) return; press(key) }
        assertEquals(tag, focusedTag())
    }

    @Test fun optionsOpenFromTheToolbarAndTheLineupFromOptions() {
        show(Dest.Live)
        press(Key.DirectionUp)
        assertTrue(focusedTag().startsWith("livetab:"))
        pressUntil(Key.DirectionRight, "live:options")
        press(Key.DirectionCenter)
        rule.onNodeWithTag("live-options").assertExists()
        assertEquals("options:scheduled", focusedTag())
        pressUntil(Key.DirectionDown, "options:lineup")
        press(Key.DirectionCenter)
        rule.onNodeWithTag("lineup").assertExists()
        assertEquals("lineup:visible", focusedTag())
        press(Key.DirectionDown); press(Key.DirectionDown) // Hidden, then the first channel
        press(Key.DirectionCenter)
        press(Key.DirectionDown)
        assertEquals("lineup:down", focusedTag()) // the first channel cannot move up
        back()
        rule.onNodeWithTag("lineup").assertDoesNotExist()
        rule.onNodeWithTag("live-options").assertExists()
        back()
        rule.onNodeWithTag("live-options").assertDoesNotExist()
        rule.onNodeWithTag("live:options").assertIsFocused()
    }

    @Test fun menuOnTheGuideOpensWhatIsOnWithStartOverAndBackReturnsToTheGrid() {
        show(Dest.Live)
        rule.onNodeWithTag("guide:grid").assertIsFocused()
        press(Key.Menu)
        rule.onNodeWithTag("programme-details").assertExists()
        assertEquals("details:watch", focusedTag())
        rule.onNodeWithTag("details:start-over").assertExists()
        press(Key.DirectionDown)
        press(Key.DirectionCenter)
        assertEquals(1, requests.size)
        assertTrue(requests.single().bufferAt != null)
        rule.onNodeWithTag("programme-details").assertDoesNotExist()
    }

    @Test fun recordingOptionsOpenTheRecordPanel() {
        show(Dest.Live)
        press(Key.DirectionRight)
        press(Key.DirectionCenter)
        rule.onNodeWithTag("programme-details").assertExists()
        pressUntil(Key.DirectionDown, "details:more")
        press(Key.DirectionCenter)
        rule.onNodeWithTag("record").assertExists()
        assertEquals("record:once", focusedTag())
        press(Key.DirectionCenter)
        assertEquals(1, live.scheduled.size)
        rule.onNodeWithTag("record").assertDoesNotExist()
        rule.onNodeWithTag("guide:grid").assertIsFocused()
    }

    @Test fun sportsOpensOnLiveNowAndAGameOnTwoChannelsAsksWhich() {
        show(Dest.Sports)
        assertEquals("sports:tile:e1", focusedTag())
        press(Key.DirectionCenter)
        rule.onNodeWithTag("sports:picker").assertExists()
        assertEquals("sports:feed:ch:3", focusedTag())
        back()
        rule.onNodeWithTag("sports:picker").assertDoesNotExist()
        assertEquals("sports:tile:e1", focusedTag())
        press(Key.Menu)
        rule.onNodeWithTag("record").assertExists()
        assertEquals("sports:sheet:watch", focusedTag())
        back()
        assertEquals("sports:tile:e1", focusedTag())
        // Up reaches the day and the sport chips.
        press(Key.DirectionUp)
        assertTrue(focusedTag(), focusedTag().startsWith("chip:"))
    }

    @Test fun recordingsTabsRowsAndThePlan() {
        show(Dest.Recordings)
        settle(1_000)
        assertEquals("rec:tab:Upcoming", focusedTag())
        press(Key.DirectionDown)
        assertEquals("rec:r1:plan", focusedTag())
        press(Key.DirectionCenter)
        rule.onNodeWithTag("rec:review").assertExists()
        assertEquals("rec:review:close", focusedTag())
        back()
        assertEquals("rec:r1:plan", focusedTag())
        press(Key.DirectionUp)
        assertTrue(focusedTag().startsWith("rec:tab:"))
        pressUntil(Key.DirectionLeft, "rec:tab:Recorded", 3)
        press(Key.DirectionCenter)
        rule.onNodeWithTag("rec:row:r3").assertExists()
        repeat(4) { if (!focusedTag().startsWith("rec:r3:")) press(Key.DirectionDown) }
        pressUntil(Key.DirectionLeft, "rec:r3:play")
        press(Key.DirectionCenter)
        assertEquals(listOf("rec:r3"), played)
    }
}

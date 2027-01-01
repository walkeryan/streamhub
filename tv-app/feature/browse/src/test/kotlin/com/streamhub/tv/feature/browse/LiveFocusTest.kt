package com.streamhub.tv.feature.browse

import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasParent
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * The Live TV guide with the remote's keys: it opens on what the first channel has on now, with the
 * now-line drawn; the D-pad moves the selection in all four directions; a preview starts once focus
 * rests on a programme on now and stops when it moves; OK plays a channel or opens a programme still
 * to come; Back closes that, then leaves.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class LiveFocusTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val played = mutableListOf<String>()
    private val source = FakeSource()
    private val preview = FakePreview()
    private val state = BrowseHostState()
    private var playerOpen = false

    private fun show(access: BrowseAccess = BrowseAccess("Alex", permissions = setOf("watch.live"))) {
        state.navigator.push(Dest.Live)
        rule.setContent {
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                BrowseHost(
                    BrowseActions(play = { id, _ -> played += id }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}, previewAllowed = { !playerOpen }),
                    access, state = state, source = source, preview = preview,
                )
            }
        }
        settle(200)
    }

    private fun settle(ms: Long = 400) {
        repeat(4) { rule.waitForIdle(); ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS) }
        rule.waitForIdle()
    }

    private fun focused(): SemanticsNodeInteraction = rule.onNode(isFocused())
    /** A press, and less than the preview's delay after it. */
    private fun press(key: Key) { focused().performKeyInput { pressKey(key) }; settle(200) }
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; settle(300) }

    /** The selected cell's tag: `cell:<channel>:<programme>`. */
    private fun selected(): String = rule.onAllNodes(isSelected()).fetchSemanticsNodes()
        .map { it.config.getOrElseNullable(SemanticsProperties.TestTag) { null }.orEmpty() }.single { it.startsWith("cell:") }
    private fun focusedTag(): String = rule.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.config?.getOrElseNullable(SemanticsProperties.TestTag) { null }.orEmpty()
    private fun channelOf(tag: String) = tag.split(':').let { "${it[1]}:${it[2]}" }
    private fun onNow(channel: Int) = Fixtures.channel(channel).now!!.id

    @Test fun opensOnWhatIsOnNowWithTheNowLineAndMovesInAllFourDirections() {
        show()
        rule.onNodeWithTag("guide:grid").assertIsFocused()
        rule.onNodeWithTag("now-line").assertExists()
        assertEquals("cell:ch:1:${onNow(1)}", selected())
        rule.onNodeWithTag("hero:live").assertExists()

        press(Key.DirectionRight)
        val later = selected()
        assertEquals("ch:1", channelOf(later))
        assertNotEquals("cell:ch:1:${onNow(1)}", later)
        press(Key.DirectionLeft)
        assertEquals("cell:ch:1:${onNow(1)}", selected())

        press(Key.DirectionDown)
        assertEquals("cell:ch:2:${onNow(2)}", selected())
        press(Key.DirectionDown)
        assertEquals("cell:ch:3:${onNow(3)}", selected())
        press(Key.DirectionUp)
        assertEquals("cell:ch:2:${onNow(2)}", selected())
        rule.onNodeWithTag("guide:grid").assertIsFocused()

        // Up from the first channel: the pills.
        press(Key.DirectionUp)
        press(Key.DirectionUp)
        assertTrue(focusedTag().startsWith("livetab:"))
    }

    /**
     * A sports feed's guide is one programme for the whole day. It began hours before the view, and it
     * must fill its row in the view with its title at the left: a guide of such channels showed nothing.
     */
    @Test fun aProgrammeThatBeganHoursAgoFillsItsRowInTheView() {
        source.gameFeeds = setOf(1, 2)
        show()
        assertEquals("cell:ch:1:feed:1", selected())
        for (n in 1..2) {
            val row = rule.onNodeWithTag("row:ch:$n").fetchSemanticsNode().boundsInRoot
            val cell = rule.onNodeWithTag("cell:ch:$n:feed:$n")
            cell.assertIsDisplayed()
            val seen = cell.fetchSemanticsNode().boundsInRoot
            assertTrue("channel $n: the programme covers its row, $seen in $row", seen.width > row.width * 0.75f && seen.right > row.right - 24f)
            rule.onNode(hasText("Game feed $n: Harbour at Summit") and hasParent(hasTestTag("cell:ch:$n:feed:$n")), useUnmergedTree = true).assertIsDisplayed()
        }
        // A channel with an ordinary evening below them is as it was.
        rule.onNodeWithTag("cell:ch:3:${onNow(3)}").assertIsDisplayed()
        // Later in the same programme, and back to now: still there.
        press(Key.DirectionDown)
        assertEquals("cell:ch:2:feed:2", selected())
        rule.onNodeWithTag("cell:ch:2:feed:2").assertIsDisplayed()
    }

    /** A child with a rating limit and a guide without ratings gets no channel: the screen says why, not "try other filters". */
    @Test fun aPersonWithARatingLimitIsToldWhyThereAreNoChannels() {
        source.channelCount = 0
        show(BrowseAccess("Sam", permissions = setOf("watch.live"), ratedOnly = true))
        rule.onNodeWithTag("guide:empty").assertTextEquals(RATED_ONLY_EMPTY)
    }

    @Test fun downPastTheScreenScrollsAndKeepsTheTimeOfDay() {
        show()
        repeat(14) { press(Key.DirectionDown) }
        val tag = selected()
        assertEquals("ch:15", channelOf(tag))
        rule.onNodeWithTag("row:ch:15").assertExists()
        // Channel 14 has no guide: its row is one cell, passed over on the way.
        rule.onNodeWithTag("guide:grid").assertIsFocused()
    }

    @Test fun leftFromTheFirstProgrammeReachesTheGroupsAndAGroupFiltersTheGuide() {
        show()
        var guard = 0
        while (!focusedTag().startsWith("group:") && guard++ < 8) press(Key.DirectionLeft)
        assertTrue(focusedTag().startsWith("group:"))
        press(Key.DirectionDown) // All → Favorites
        press(Key.DirectionDown) // → News
        rule.onNodeWithTag("group:News").assertIsFocused()
        press(Key.DirectionCenter)
        settle()
        rule.onNodeWithTag("guide:grid").assertIsFocused()
        rule.onNodeWithTag("row:ch:1").assertExists()
        rule.onNodeWithTag("row:ch:2").assertDoesNotExist()
        rule.onNodeWithTag("row:ch:6").assertExists()
        press(Key.DirectionLeft)
        guard = 0
        while (!focusedTag().startsWith("group:") && guard++ < 8) press(Key.DirectionLeft)
        press(Key.DirectionRight)
        rule.onNodeWithTag("guide:grid").assertIsFocused()
    }

    @Test fun thePreviewStartsAfterARestAndStopsWhenFocusMoves() {
        show()
        // Not yet: focus has only just arrived.
        assertTrue(preview.resolves.isEmpty())
        settle(800)
        assertEquals(listOf("ch:1" to null), preview.resolves)
        assertEquals("ch:1", preview.playing)
        rule.onNodeWithTag("preview").assertExists()

        // Onto a programme still to come: stopped at once, nothing new asked for.
        press(Key.DirectionRight)
        assertNull(preview.playing)
        rule.onNodeWithTag("preview").assertDoesNotExist()
        settle(800)
        assertEquals(1, preview.resolves.size)

        // A run of presses down the guide asks for nothing until focus rests.
        press(Key.DirectionLeft)
        press(Key.DirectionDown)
        press(Key.DirectionDown)
        assertEquals(1, preview.resolves.size)
        settle(800)
        assertEquals("ch:3", preview.playing)
        // The channel left a moment ago is named, so the hub frees its connection at once.
        assertEquals("ch:3" to "ch:1", preview.resolves.last())
    }

    @Test fun noPreviewWithoutLiveTvOrWhileThePlayerIsOpen() {
        show(BrowseAccess("Alex", permissions = setOf("watch.live"), liveTv = false))
        settle(1_000)
        assertTrue(preview.resolves.isEmpty())
        rule.onNodeWithTag("preview").assertDoesNotExist()
    }

    @Test fun noPreviewWhileThePlayerIsOpen() {
        playerOpen = true
        show()
        settle(1_000)
        assertTrue(preview.resolves.isEmpty())
    }

    @Test fun okOnWhatIsOnNowPlaysTheChannel() {
        show()
        settle(800)
        assertEquals("ch:1", preview.playing)
        press(Key.DirectionCenter)
        assertEquals(listOf("ch:1"), played)
        assertNull(preview.playing)
    }

    @Test fun okOnAProgrammeToComeOpensItsDetailsWithRecordAndBackClosesThem() {
        show()
        press(Key.DirectionRight)
        press(Key.DirectionCenter)
        rule.onNodeWithTag("programme-details").assertExists()
        assertTrue(played.isEmpty())
        press(Key.DirectionCenter) // Record
        assertEquals(1, source.recorded.size)
        rule.onNodeWithTag("details:recording").assertExists()
        back()
        rule.onNodeWithTag("programme-details").assertDoesNotExist()
        rule.onNodeWithTag("guide:grid").assertIsFocused()
        back()
        assertTrue(state.navigator.current is Dest.Home)
        assertNull(preview.playing)
    }

    @Test fun whatsOnShowsRowsOfWhatIsOnAndOkPlays() {
        show()
        repeat(2) { press(Key.DirectionUp) }
        while (focusedTag() != "livetab:WhatsOn") press(Key.DirectionRight)
        press(Key.DirectionCenter)
        settle()
        rule.onNodeWithTag("whatson").assertExists()
        press(Key.DirectionDown)
        assertTrue(focusedTag().startsWith("card:ch:"))
        val id = focusedTag().removePrefix("card:")
        press(Key.DirectionCenter)
        assertEquals(listOf(id), played)
    }
}

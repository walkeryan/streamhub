package com.streamhub.tv.feature.browse

import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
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
 * Native Search with the remote's keys: the menu opens it on the keyboard's "a"; OK types, Delete
 * deletes; results come after a pause in typing; Right moves from the keyboard to them; OK opens a
 * title page and remembers the query; voice fills the query; Back returns.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class SearchFocusTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val played = mutableListOf<String>()
    private val voice = mutableListOf<Boolean>()
    private val source = FakeSource()
    private val state = BrowseHostState()

    private fun show(start: Dest = Dest.Home()) {
        if (start != Dest.Home()) state.navigator.push(start)
        rule.setContent {
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                BrowseHost(
                    BrowseActions(play = { id, _ -> played += id }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}, voice = { voice += it }),
                    BrowseAccess("Alex", permissions = setOf("watch.live")), state = state, source = source,
                )
            }
        }
        settle()
    }

    private fun settle(ms: Long = 600) {
        repeat(4) { rule.waitForIdle(); ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS) }
        rule.waitForIdle()
    }

    private fun focused(): SemanticsNodeInteraction = rule.onNode(isFocused())
    private fun press(key: Key) { focused().performKeyInput { pressKey(key) }; settle(300) }
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; settle(300) }

    @Test fun theMenuOpensSearchOnTheKeyboard() {
        show()
        press(Key.DirectionLeft)
        press(Key.DirectionUp) // Home → Search
        rule.onNodeWithTag("menu:search").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("search").assertExists()
        rule.onNodeWithTag("key:a").assertIsFocused()
        // Until something is typed: the prompt, Popular Searches and the recent searches.
        rule.onNodeWithTag("search:popular").assertExists()
        rule.onNodeWithTag("recent:harbour").assertExists()
        back()
        rule.onNodeWithTag("card:lib:movie:1").assertIsFocused()
    }

    @Test fun typingDeletingAndOpeningAResult() {
        show(Dest.Search)
        rule.onNodeWithTag("key:a").assertIsFocused()
        // h: down a row, right one.
        press(Key.DirectionDown); press(Key.DirectionRight)
        rule.onNodeWithTag("key:h").assertIsFocused()
        press(Key.DirectionCenter)
        press(Key.DirectionUp); press(Key.DirectionLeft)
        rule.onNodeWithTag("key:a").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("search:text").assertTextEquals("ha")
        // r: two rows down to m, then right to the end of that row.
        press(Key.DirectionDown); press(Key.DirectionDown)
        rule.onNodeWithTag("key:m").assertIsFocused()
        repeat(5) { press(Key.DirectionRight) }
        rule.onNodeWithTag("key:r").assertIsFocused()
        press(Key.DirectionCenter)
        press(Key.DirectionCenter) // "harr"
        rule.onNodeWithTag("search:text").assertTextEquals("harr")
        // Delete (under the third and fourth columns): left to p, down to the bottom row.
        press(Key.DirectionLeft); press(Key.DirectionLeft)
        repeat(4) { press(Key.DirectionDown) }
        rule.onNodeWithTag("key:delete").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("search:text").assertTextEquals("har")
        settle(600)
        // Results: the titles and the channels that match; asked after the typing paused, not per key.
        rule.onNodeWithTag("search:results").assertExists()
        rule.onNodeWithTag("results:movies").assertExists()
        rule.onNodeWithTag("results:channels").assertExists()
        // A single letter is never asked; the last query asked is what is typed.
        assertTrue(source.searches.none { it.first.length < 2 })
        assertEquals("har", source.searches.last().first)
        // Right from the keyboard reaches the results.
        repeat(4) { press(Key.DirectionUp) }
        repeat(6) { if (rule.onAllNodes(isFocused()).fetchSemanticsNodes().isNotEmpty() && !inResults()) press(Key.DirectionRight) }
        assertTrue("focus is on a result", inResults())
        // Find the movie row and open its first title.
        var guard = 0
        while (!focusedTag().startsWith("card:lib:") && guard++ < 6) press(Key.DirectionDown)
        val id = focusedTag().removePrefix("card:")
        press(Key.DirectionCenter)
        assertEquals(Dest.Title(id).key, state.navigator.current.key)
        assertEquals("har", source.recent.first())
        // Back returns to Search, on the result it came from.
        back()
        rule.onNodeWithTag("card:$id").assertIsFocused()
    }

    @Test fun aRecentSearchIsAskedAgainAndCanBeForgotten() {
        show(Dest.Search)
        rule.onNodeWithTag("recent:harbour").assertExists()
        var guard = 0
        while (focusedTag() != "recent:harbour" && guard++ < 10) press(Key.DirectionDown)
        rule.onNodeWithTag("recent:harbour").assertIsFocused()
        press(Key.DirectionCenter)
        settle(600)
        rule.onNodeWithTag("search:text").assertTextEquals("harbour")
        rule.onNodeWithTag("results:movies").assertExists()
        rule.onNodeWithTag("recent:harbour").assertIsFocused()
        press(Key.DirectionRight)
        rule.onNodeWithTag("forget:harbour").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("recent:harbour").assertDoesNotExist()
        assertEquals(listOf("cinder lake"), source.recent)
    }

    @Test fun voiceFillsTheQuery() {
        show(Dest.Search)
        rule.runOnUiThread { state.listening() }
        settle()
        rule.onNodeWithTag("key:mic").assertExists()
        rule.runOnUiThread { state.heard("glass", final = false) }
        settle()
        rule.onNodeWithTag("search:text").assertTextEquals("glass")
        rule.runOnUiThread { state.heard("glasshouse", final = true) }
        settle(800)
        rule.onNodeWithTag("search:text").assertTextEquals("glasshouse")
        rule.onNodeWithTag("card:lib:movie:5").assertExists()
    }

    @Test fun theMicStartsAndStopsListening() {
        show(Dest.Search)
        press(Key.DirectionUp)
        var guard = 0
        while (focusedTag() != "key:mic" && guard++ < 6) press(Key.DirectionRight)
        rule.onNodeWithTag("key:mic").assertIsFocused()
        press(Key.DirectionCenter)
        assertEquals(listOf(true), voice)
        rule.runOnUiThread { state.listening() }
        settle()
        press(Key.DirectionCenter)
        assertEquals(listOf(true, false), voice)
    }

    private fun focusedTag(): String = rule.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { null }.orEmpty()

    private fun inResults(): Boolean = focusedTag().let { it.startsWith("card:") || it.startsWith("broadcast:") }
}

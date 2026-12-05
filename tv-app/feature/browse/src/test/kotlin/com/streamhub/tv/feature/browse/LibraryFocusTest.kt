package com.streamhub.tv.feature.browse

import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performClick
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import kotlinx.serialization.json.Json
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
 * A library with the remote: the grid opens on its first poster; Up reaches Sort, whose drawer
 * changes the listing and gives focus back to Sort on Back; a held OK (or Menu) opens the card's menu
 * rather than the title; a short OK opens the title and Back returns to the same poster.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class LibraryFocusTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val source = FakeSource()
    private val state = BrowseHostState()

    private fun show(saved: String? = """{"source":"","sort":"title","order":"","language":"all","category":"","genre":""}""") {
        saved?.let { source.prefs["p1"] = mutableMapOf(libraryPrefKey("movies") to Json.parseToJsonElement(it)) }
        state.navigator.push(Dest.Library("movies", "Movies"))
        rule.setContent {
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                BrowseHost(
                    BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}),
                    BrowseAccess("Alex", permissions = setOf("watch.live"), owner = true), state = state, source = source,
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

    @Test fun theGridOpensOnItsFirstPosterWithTheCount() {
        show()
        rule.onNodeWithTag("grid").assertExists()
        rule.onNodeWithTag("card:lib:movie:100").assertIsFocused()
        rule.onNodeWithTag("library:count").assertExists()
        rule.onNodeWithTag("jump-rail").assertExists()
    }

    @Test fun withNothingChosenTheShelvesShow() {
        show(saved = null)
        rule.onNodeWithTag("shelves").assertExists()
        rule.onNodeWithTag("card:lib:movie:100").assertIsFocused()
    }

    @Test fun sortDrawerChangesTheListingAndBackReturnsToSort() {
        show()
        press(Key.DirectionUp)
        rule.onNodeWithTag("chip:Title").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("sort-drawer").assertExists()
        rule.onNodeWithTag("panel:Title").assertIsFocused()
        press(Key.DirectionDown) // Release date
        press(Key.DirectionCenter)
        assertEquals("release", source.pageCalls.last().second.sort)
        // Focus stays in the drawer: Up from its first row goes nowhere else.
        repeat(4) { press(Key.DirectionUp) }
        rule.onNodeWithTag("panel:Recently added").assertIsFocused()
        back()
        rule.onNodeWithTag("sort-drawer").assertDoesNotExist()
        rule.onNodeWithTag("chip:Release date").assertIsFocused()
    }

    @Test fun holdingOkOpensTheCardMenuAndItsActionsCallTheHub() {
        show()
        focused().performKeyInput { keyDown(Key.DirectionCenter); advanceEventTime(700); keyUp(Key.DirectionCenter) }
        settle()
        rule.onNodeWithTag("card-menu").assertExists()
        rule.onNodeWithTag("library").assertExists()
        rule.onNodeWithTag("panel:Add to My List").assertIsFocused()
        press(Key.DirectionCenter)
        assertEquals(listOf("saved:lib:movie:100:true"), source.cardCalls)
        rule.onNodeWithTag("panel:Remove from My List").assertIsFocused()
        press(Key.DirectionDown)
        press(Key.DirectionCenter)
        assertEquals("rate:lib:movie:100:up", source.cardCalls.last())
        // The owner may remove it, after saying so.
        rule.onNodeWithTag("panel:Remove from library").assertExists()
        back()
        rule.onNodeWithTag("card-menu").assertDoesNotExist()
        rule.onNodeWithTag("card:lib:movie:100").assertIsFocused()
    }

    @Test fun theMenuKeyOpensTheCardMenuToo() {
        show()
        press(Key.Menu)
        rule.onNodeWithTag("card-menu").assertExists()
    }

    @Test fun okOpensTheTitleAndBackReturnsToThatPoster() {
        show()
        press(Key.DirectionRight)
        rule.onNodeWithTag("card:lib:movie:101").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("title").assertExists()
        back()
        rule.onNodeWithTag("grid").assertExists()
        rule.onNodeWithTag("card:lib:movie:101").assertIsFocused()
    }

    @Test fun theFilterDrawerShowsTheFiltersInForceAndClearsThem() {
        show("""{"source":"","sort":"title","order":"","language":"fra","category":"","genre":"drama"}""")
        press(Key.DirectionUp)
        press(Key.DirectionRight); press(Key.DirectionRight)
        rule.onNodeWithTag("chip:Filter · 3").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("filter-drawer").assertExists()
        rule.onNodeWithTag("filter-chips").assertExists()
        rule.onNodeWithTag("panel:Clear all").assertExists()
        val before = source.pageCalls.size
        rule.onNodeWithTag("panel:Clear all").performClick()
        settle()
        assertTrue(source.pageCalls.size > before)
        assertEquals(null, source.pageCalls.last().second.genre)
        assertEquals("all", source.pageCalls.last().second.language)
    }
}

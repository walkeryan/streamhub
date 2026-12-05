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
 * Focus flow of native browsing with the remote's keys (D-pad, OK, Back) — also what a phone remote
 * (the Google TV app's D-pad) sends: Home opens on the first poster; Left opens the menu on Home;
 * Right closes it and focus returns to the poster; OK opens a title page with focus on Play; Play
 * hands the title to the player; ⋯ opens More Actions; Back returns to the poster it came from.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class BrowseFocusTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val played = mutableListOf<Pair<String, Long?>>()
    private val web = mutableListOf<String>()
    private val source = FakeSource()
    private val state = BrowseHostState()

    private fun show(access: BrowseAccess = BrowseAccess("Alex", permissions = setOf("watch.live", "requests.create"))) {
        rule.setContent {
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                BrowseHost(
                    BrowseActions(play = { id, start -> played += id to start }, openWeb = { web += it }, openTvSettings = {}, openPhoneControl = {}),
                    access, state = state, source = source,
                )
            }
        }
        settle()
    }

    /** Lets view-model delays (hero settle, detail) and the first-focus frames run. */
    private fun settle(ms: Long = 600) {
        repeat(4) {
            rule.waitForIdle()
            ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS)
        }
        rule.waitForIdle()
    }

    private fun focused(): SemanticsNodeInteraction = rule.onNode(isFocused())
    private fun press(key: Key) { focused().performKeyInput { pressKey(key) }; settle(300) }
    /** The remote's Back as the activity receives it (Compose leaves Back to the activity's dispatcher). */
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; settle(300) }

    @Test fun homeOpensOnTheFirstPosterAndRightMovesAlongTheRow() {
        show()
        rule.onNodeWithTag("card:lib:movie:1").assertIsFocused()
        press(Key.DirectionRight)
        rule.onNodeWithTag("card:lib:movie:2").assertIsFocused()
        // The hero follows the focused title once focus has rested on it.
        assertTrue(source.titleCalls.contains("lib:movie:2"))
    }

    @Test fun downMovesToTheNextRowAndBackReturnsToTheFirst() {
        show()
        press(Key.DirectionDown)
        rule.onNodeWithTag("card:lib:movie:10").assertIsFocused()
        back()
        rule.onNodeWithTag("card:lib:movie:1").assertIsFocused()
    }

    @Test fun leftOpensTheMenuOnHomeAndRightGivesFocusBack() {
        show()
        press(Key.DirectionRight)
        press(Key.DirectionLeft)
        press(Key.DirectionLeft) // the first poster's left is the rail
        rule.onNodeWithTag("menu").assertExists()
        rule.onNodeWithTag("menu:home").assertIsFocused()
        press(Key.DirectionDown)
        rule.onNodeWithTag("menu:movies").assertIsFocused()
        press(Key.DirectionRight)
        rule.onNodeWithTag("menu").assertDoesNotExist()
        rule.onNodeWithTag("card:lib:movie:1").assertIsFocused()
    }

    @Test fun backClosesTheMenu() {
        show()
        press(Key.DirectionLeft)
        rule.onNodeWithTag("menu:home").assertIsFocused()
        back()
        rule.onNodeWithTag("menu").assertDoesNotExist()
        rule.onNodeWithTag("card:lib:movie:1").assertIsFocused()
    }

    @Test fun sportsOpensItsNativeScreenNotTheWebApp() {
        show()
        press(Key.DirectionLeft)
        repeat(4) { press(Key.DirectionDown) } // Home → Movies → TV Shows → Live TV → Sports
        rule.onNodeWithTag("menu:sports").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("sports").assertExists()
        assertTrue(web.isEmpty())
    }

    @Test fun theProfileRowOpensItsSubmenuAndTvSettingsIsThere() {
        show()
        press(Key.DirectionLeft)
        repeat(3) { press(Key.DirectionUp) } // Home → Search → My List → profile
        rule.onNodeWithTag("menu:profile").assertIsFocused()
        press(Key.DirectionRight)
        rule.onNodeWithTag("menu:sub").assertExists()
        rule.onNodeWithTag("menu:tv-settings").assertExists()
        press(Key.DirectionLeft)
        rule.onNodeWithTag("menu:profile").assertIsFocused()
    }

    @Test fun okOpensTheTitlePageOnPlayAndPlayHandsOffToThePlayer() {
        show()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("title").assertExists()
        rule.onNodeWithTag("action:Resume").assertIsFocused()
        press(Key.DirectionCenter)
        assertEquals(listOf<Pair<String, Long?>>("lib:movie:1" to null), played)
        // Play from the start sends position 0.
        press(Key.DirectionRight)
        rule.onNodeWithTag("action:Play from the start").assertIsFocused()
        press(Key.DirectionCenter)
        assertEquals("lib:movie:1" to 0L, played.last())
    }

    @Test fun moreActionsOpensAtTheRightAndLeftClosesIt() {
        show()
        press(Key.DirectionCenter)
        repeat(3) { press(Key.DirectionRight) }
        rule.onNodeWithTag("action:More").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("more-actions").assertExists()
        rule.onNodeWithTag("panel:Play from the beginning").assertIsFocused()
        press(Key.DirectionLeft)
        rule.onNodeWithTag("more-actions").assertDoesNotExist()
        rule.onNodeWithTag("action:More").assertIsFocused()
    }

    @Test fun backFromATitleReturnsToThePosterItWasOpenedFrom() {
        show()
        press(Key.DirectionRight)
        press(Key.DirectionCenter)
        rule.onNodeWithTag("title").assertExists()
        back()
        rule.onNodeWithTag("home").assertExists()
        rule.onNodeWithTag("card:lib:movie:2").assertIsFocused()
    }

    @Test fun aCastCircleOpensThePersonPage() {
        show()
        press(Key.DirectionCenter)
        press(Key.DirectionDown) // actions → cast
        rule.onNodeWithTag("person:Ada Moreno").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("person").assertExists()
        rule.onNodeWithTag("card:lib:movie:10").assertIsFocused()
    }

    @Test fun moviesInTheMenuOpensTheNativeLibrary() {
        show()
        press(Key.DirectionLeft)
        press(Key.DirectionDown)
        press(Key.DirectionCenter)
        rule.onNodeWithTag("library").assertExists()
        rule.onNodeWithTag("card:lib:movie:10:p1").assertIsFocused()
    }
}

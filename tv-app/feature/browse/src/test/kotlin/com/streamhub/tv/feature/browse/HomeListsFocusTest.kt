package com.streamhub.tv.feature.browse

import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import com.streamhub.tv.core.data.model.Notice
import com.streamhub.tv.core.data.model.Room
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
 * Home's hero buttons and banners, Continue Watching's Remove and Undo, "See all", and the menu's
 * My List and Requests, with the remote's keys.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class HomeListsFocusTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val played = mutableListOf<String>()
    private val web = mutableListOf<String>()
    private val source = FakeSource()
    private val state = BrowseHostState()

    private fun show(access: BrowseAccess = BrowseAccess("Alex", permissions = setOf("watch.live", "requests.create"))) {
        rule.setContent {
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                BrowseHost(
                    BrowseActions(play = { id, _ -> played += id }, openWeb = { web += it }, openTvSettings = {}, openPhoneControl = {}),
                    access, state = state, source = source,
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

    @Test fun upFromTheFirstRowReachesTheHeroButtonsAndTheCarousel() {
        show()
        rule.onNodeWithTag("card:lib:movie:1").assertIsFocused()
        press(Key.DirectionUp)
        rule.onNodeWithTag("action:Open").assertIsFocused()
        // Three featured titles: the dots show where the carousel is.
        rule.onNodeWithTag("hero-dots").assertExists()
        press(Key.DirectionRight)
        rule.onNodeWithTag("action:Details").assertIsFocused()
        press(Key.DirectionRight)
        rule.onNodeWithTag("action:Pause featured rotation").assertIsFocused()
        press(Key.DirectionCenter)
        assertEquals(FEATURED_PAUSED_PREF, source.lists.prefSaves.single().first)
        press(Key.DirectionDown)
        rule.onNodeWithTag("card:lib:movie:1").assertIsFocused()
    }

    @Test fun removeFromContinueWatchingOffersUndo() {
        show()
        press(Key.DirectionRight)
        press(Key.Menu)
        rule.onNodeWithTag("card-menu").assertExists()
        rule.onNodeWithTag("panel:Remove from Continue Watching").performClick()
        settle(800)
        assertEquals(listOf("lib:movie:2" to true), source.lists.hidden)
        rule.onNodeWithTag("card:lib:movie:2").assertDoesNotExist()
        rule.onNodeWithTag("undo-bar").assertExists()
        rule.onNodeWithTag("undo").assertIsFocused()
        press(Key.DirectionCenter) // focus is on Undo
        settle(800)
        assertEquals("lib:movie:2" to false, source.lists.hidden.last())
        rule.onNodeWithTag("undo-bar").assertDoesNotExist()
        rule.onNodeWithTag("card:lib:movie:2").assertIsFocused()
    }

    @Test fun aShelfsSeeAllOpensItsListing() {
        show()
        press(Key.DirectionDown)
        rule.onNodeWithTag("row:recent-movies").assertExists()
        repeat(8) { press(Key.DirectionRight) }
        rule.onNodeWithTag("see-all").assertIsFocused()
        press(Key.DirectionCenter)
        settle()
        assertEquals(listOf("/browse/movies?category=Recently%20Added"), web)
    }

    @Test fun noticesAndRoomsSitOverTheRows() {
        source.lists.notices += Notice("n1", title = "Ironwood is available", body = "Your request is ready", refId = "lib:movie:10")
        source.lists.rooms = listOf(Room(code = "ROOM42", hostName = "Sam", maxMembers = 4))
        show()
        // The banners sit above the rows; Up from the first row brings them in.
        press(Key.DirectionUp)
        rule.onNodeWithTag("notice:n1").assertExists()
        rule.onNodeWithContentDescription("Dismiss").performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertEquals(listOf("n1"), source.lists.read)
        rule.onNodeWithTag("notice:n1").assertDoesNotExist()
        rule.onNodeWithTag("room:ROOM42").assertExists()
        rule.onNodeWithContentDescription("Join").performSemanticsAction(SemanticsActions.OnClick)
        settle()
        assertTrue(web.last().startsWith("/room/ROOM42"))
    }

    @Test fun myListAndRequestsInTheMenuOpenNativeScreens() {
        source.lists.mine = listOf(com.streamhub.tv.core.data.model.MediaRequest("r1", titleId = "tmdb:movie:1", title = "Ironwood"))
        show()
        press(Key.DirectionLeft)
        repeat(2) { press(Key.DirectionUp) } // Home → Search → My List
        rule.onNodeWithTag("menu:my-list").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("my-list").assertExists()
        rule.onNodeWithTag("mylist-favorites").assertIsFocused()
        press(Key.DirectionRight)
        press(Key.DirectionCenter)
        rule.onNodeWithTag("mylist-count").assertExists()
        press(Key.DirectionLeft); press(Key.DirectionLeft); press(Key.DirectionLeft)
        rule.onNodeWithTag("menu").assertExists()
        repeat(8) { press(Key.DirectionDown) } // My List, Search, Home, Movies, TV Shows, Live TV, Sports, For You, Requests
        rule.onNodeWithTag("menu:requests").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("requests").assertExists()
        rule.onNodeWithTag("request:r1").assertExists()
        assertTrue(web.isEmpty())
    }
}

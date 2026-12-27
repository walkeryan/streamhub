package com.streamhub.tv.feature.browse

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import coil3.asImage
import coil3.compose.AsyncImagePreviewHandler
import coil3.compose.LocalAsyncImagePreviewHandler
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.CastMember
import com.streamhub.tv.core.data.model.TitleDetail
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
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * A film's page: after going down to the cast and the similar titles, going back up to the buttons shows
 * the whole top of the page again (the title's name, its details and summary), not only the buttons.
 * An invented film.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class TitleScrollTopTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val film = TitleDetail(
        id = "tmdb:movie:77", kind = MediaKind.MOVIE, title = "The Lamp Keeper", year = 2025, backdrop = "art://backdrop/7",
        overview = "A keeper on a rock far out at sea finds that the light has been answering a ship nobody else can see. " +
            "Through one long winter he writes down every signal, and by spring the mainland wants to know what he was told.",
        genres = listOf("Drama"), contentRating = "PG-13", runtimeMin = 104,
        cast = (1..8).map { CastMember(name = "Player $it", character = "Part $it") },
    )
    private val similar = (1..8).map { Tile(id = "tmdb:movie:${100 + it}", kind = MediaKind.MOVIE, title = "Film $it", poster = "art://poster/$it") }

    private fun settle(ms: Long = 600) {
        repeat(4) { rule.waitForIdle(); ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS) }
        rule.waitForIdle()
    }

    private fun press(key: Key) { rule.onNode(isFocused()).performKeyInput { pressKey(key) }; settle(400) }

    private fun showPage() {
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        rule.setContent {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(
                LocalInspectionMode provides true,
                LocalAsyncImagePreviewHandler provides AsyncImagePreviewHandler { _ -> Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).asImage() },
            ) {
                StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                    TitleContent(
                        TitleState(detail = film, similar = similar, loading = false), FocusMemory(),
                        BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}),
                        onOpen = {}, onPerson = { _, _ -> }, onTitle = {}, onSeason = {},
                    )
                }
            }
        }
        settle(1_200)
    }

    private fun markTop() = rule.onNodeWithTag("title-mark", useUnmergedTree = true).getBoundsInRoot().top

    @Test fun goingBackUpToTheButtonsShowsTheTopOfThePageAgain() {
        showPage()
        val top = markTop()
        press(Key.DirectionDown) // the cast
        press(Key.DirectionDown) // more like this
        assertTrue("the page should have moved down for this test to mean anything", markTop() < top)
        press(Key.DirectionUp)
        press(Key.DirectionUp) // the buttons
        settle(1_200)
        rule.onNodeWithTag("title-mark", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(top, markTop())
    }
}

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
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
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
 * A show's page: the episode in focus shows its place, name and short summary under the row, at a fixed
 * height, so the viewer can tell whether they have seen it. With -Pstreamhub.screenshots=<dir> it also
 * writes `browse-tv-title-episode-summary.png`. An invented series.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class EpisodeSpotlightTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val out = System.getProperty("streamhub.screenshots").orEmpty()

    private val names = listOf("Landfall", "Slack Water", "What the Net Held", "Glass Floats", "The Long Ebb", "Spring Tide")
    private val summaries = listOf(
        "The crew returns to the island after a winter away and finds the harbour master missing.",
        "Mara takes the boat out alone at slack water and pulls up a net that is not theirs.",
        "A body in the catch sends the crew to the mainland police, who know more than they say. Mara and her father argue about " +
            "whether to keep fishing the north bank, and Theo finds a ledger hidden under the deck boards that names every boat in " +
            "the fleet. By morning someone has burned the ledger…",
        "Glass floats wash up along the beach, each one marked with a date.",
        "The tide goes out further than anyone remembers, uncovering the old wreck.",
        null,
    )
    private val episodes = names.mapIndexed { i, name ->
        Tile(
            id = "lib:hw:s1e${i + 1}", kind = MediaKind.EPISODE, title = "E${i + 1} · $name", backdrop = "art://backdrop/${30 + i}",
            progressPct = when (i) { 0 -> 100.0; 1 -> 35.0; else -> null }, seasonNumber = 1, episodeNumber = i + 1, runtimeMin = 48,
            overview = summaries[i],
        )
    }
    private val show = TitleDetail(
        id = "tmdb:tv:20", kind = MediaKind.SHOW, title = "Harbour Watch", year = 2024, backdrop = "art://backdrop/20",
        overview = "A fishing crew on a remote island keeps the harbour running through a winter of storms and secrets.",
        genres = listOf("Drama", "Mystery"), contentRating = "TV-14",
        seasons = listOf(
            Tile(id = "lib:hw:s1", kind = MediaKind.SEASON, title = "Season 1", seasonNumber = 1),
            Tile(id = "lib:hw:s2", kind = MediaKind.SEASON, title = "Season 2", seasonNumber = 2),
        ),
        episodes = episodes,
    )

    private fun art(url: String, w: Int, h: Int): Bitmap {
        val n = url.substringAfterLast('/').toIntOrNull() ?: url.hashCode()
        val hue = ((n * 47) % 360).toFloat()
        val a = android.graphics.Color.HSVToColor(floatArrayOf(hue, 0.55f, 0.75f))
        val b = android.graphics.Color.HSVToColor(floatArrayOf((hue + 40) % 360, 0.7f, 0.25f))
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), a, b, Shader.TileMode.CLAMP) })
        return bmp
    }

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
                LocalAsyncImagePreviewHandler provides AsyncImagePreviewHandler { request -> art(request.data.toString(), 480, 270).asImage() },
            ) {
                StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                    TitleContent(
                        TitleState(detail = show, episodes = episodes, loading = false), FocusMemory(),
                        BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}),
                        onOpen = {}, onPerson = { _, _ -> }, onTitle = {}, onSeason = {},
                    )
                }
            }
        }
        settle(1_200)
    }

    private fun heading() = rule.onNodeWithTag("episode-spotlight:heading", useUnmergedTree = true)
    private fun summary() = rule.onNodeWithTag("episode-spotlight:summary", useUnmergedTree = true)
    private fun spotHeight() = rule.onNodeWithTag("episode-spotlight", useUnmergedTree = true).getBoundsInRoot().let { it.bottom - it.top }

    @Test fun theFocusedEpisodeShowsItsSummaryUnderTheRowWithoutMovingThePage() {
        showPage()
        // Before the row has focus: the episode Play would start (the second, half watched).
        heading().assertTextEquals("S1 · E2 · Slack Water")
        press(Key.DirectionDown) // the season pills
        press(Key.DirectionDown) // the episodes
        press(Key.DirectionRight)
        press(Key.DirectionRight)
        heading().assertTextEquals("S1 · E3 · What the Net Held")
        summary().assertIsDisplayed()
        val height = spotHeight()
        if (out.isNotBlank()) {
            val view = rule.activity.window.decorView
            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(image))
            File(out).mkdirs()
            File(out, "browse-tv-title-episode-summary.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        // The last one has no summary: its name alone, in a block of the same height.
        repeat(3) { press(Key.DirectionRight) }
        heading().assertTextEquals("S1 · E6 · Spring Tide")
        summary().assertDoesNotExist()
        assertEquals(height, spotHeight())
    }

    @Test fun theHeadingNamesTheSeasonEpisodeAndName() {
        assertEquals("S1 · E3 · What the Net Held", episodeHeading(episodes[2]))
        assertEquals("Pilot", episodeHeading(Tile(id = "x", kind = MediaKind.EPISODE, title = "Pilot")))
        assertEquals("S2 · Special", episodeHeading(Tile(id = "y", kind = MediaKind.EPISODE, title = "Special", seasonNumber = 2)))
    }
}

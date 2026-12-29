package com.streamhub.tv.feature.browse

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import coil3.asImage
import coil3.compose.AsyncImagePreviewHandler
import coil3.compose.LocalAsyncImagePreviewHandler
import com.streamhub.tv.core.data.model.CastMember
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.Row
import com.streamhub.tv.core.data.model.RowLayout
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * The server can send the same thing twice: an actor with two parts in one film, a title that is in
 * "More Like This" twice, two seasons or two Home rows with one id. A lazy list stops the whole app
 * ("Key … was already used") when two items share a key, so each list shows the first and goes on.
 * Invented titles and people.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class DuplicateKeysTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun settle(ms: Long = 800) {
        repeat(4) { rule.waitForIdle(); ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS) }
        rule.waitForIdle()
    }

    private fun tile(n: Int, kind: MediaKind = MediaKind.MOVIE) = Tile(id = "tmdb:movie:$n", kind = kind, title = "Film $n", poster = "art://poster/$n")

    private fun showTitle(state: TitleState) {
        rule.setContent {
            CompositionLocalProvider(
                LocalInspectionMode provides true,
                LocalAsyncImagePreviewHandler provides AsyncImagePreviewHandler { _ -> Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).asImage() },
            ) {
                StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                    TitleContent(
                        state, FocusMemory(), BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}),
                        onOpen = {}, onPerson = { _, _ -> }, onTitle = {}, onSeason = {},
                    )
                }
            }
        }
        settle()
    }

    private val film = TitleDetail(id = "tmdb:movie:77", kind = MediaKind.MOVIE, title = "The Lamp Keeper", year = 2025, overview = "A keeper far out at sea.")

    @Test fun anActorListedTwiceDoesNotStopTheTitlePage() {
        showTitle(TitleState(loading = false, detail = film.copy(cast = listOf(CastMember("Ada Moreno", "Keeper"), CastMember("Ravi Lund", "Captain"), CastMember("Ada Moreno", "Keeper")))))
        rule.onNodeWithTag("cast").assertExists()
    }

    @Test fun aTitleTwiceInMoreLikeThisDoesNotStopTheTitlePage() {
        showTitle(TitleState(loading = false, detail = film, similar = listOf(tile(1), tile(2), tile(1), tile(3))))
        rule.onNodeWithTag("row:similar").assertExists()
    }

    @Test fun twoSeasonsWithOneIdDoNotStopTheTitlePage() {
        val season = Tile(id = "lib:season:5", kind = MediaKind.SEASON, title = "Season 1")
        showTitle(TitleState(loading = false, detail = film.copy(kind = MediaKind.SHOW, seasons = listOf(season, season.copy(title = "Season 2")))))
        rule.onNodeWithTag("seasons").assertExists()
    }

    @Test fun homeWithARowTwiceAndATitleTwiceInARowStillOpens() {
        val source = FakeSource()
        val row = Row("recent-movies", "Recently Added", RowLayout.POSTER, listOf(tile(1), tile(2), tile(1)))
        source.homeResponse = Fixtures.home.copy(rows = listOf(row, row.copy(title = "Recently Added again")))
        rule.setContent {
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                BrowseHost(BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}), BrowseAccess("Alex"), source = source)
            }
        }
        settle()
        rule.onNodeWithTag("row:recent-movies").assertExists()
        rule.onNodeWithTag("card:tmdb:movie:1").assertExists()
    }

    @Test fun aListWithNothingTwiceIsLeftAsItIs() {
        val tiles = listOf(tile(1), tile(2))
        assertSame(tiles, tiles.uniqueBy { it.id })
        assertEquals(listOf("tmdb:movie:1", "tmdb:movie:2"), listOf(tile(1), tile(2), tile(1)).uniqueBy { it.id }.map { it.id })
    }
}

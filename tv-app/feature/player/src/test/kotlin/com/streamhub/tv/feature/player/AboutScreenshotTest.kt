package com.streamhub.tv.feature.player

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import coil3.annotation.ExperimentalCoilApi
import coil3.asImage
import coil3.compose.AsyncImagePreviewHandler
import coil3.compose.LocalAsyncImagePreviewHandler
import com.streamhub.tv.core.player.TrackOption
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Quality section of the drawer and the "About this title" card over the picture, for review:
 * `./gradlew :feature:player:testDebugUnitTest --tests '*AboutScreenshotTest*' -Pstreamhub.screenshots=<dir> -Pstreamhub.screenshotArt=<dir>`.
 * Fictional titles and people only; the box art is a plain tile.
 */
@OptIn(ExperimentalCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class AboutScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Composable
    private fun WithArt(content: @Composable () -> Unit) = CompositionLocalProvider(
        LocalAsyncImagePreviewHandler provides AsyncImagePreviewHandler { Bitmap.createBitmap(2, 3, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF3A4A66.toInt()) }.asImage() },
        content = content,
    )

    private fun card(name: String, m: AboutModel) = rule.shoot(name, Behind.ClearPicture) {
        WithArt {
            Box(Modifier.fillMaxSize()) {
                AboutCard(m, Modifier.align(Alignment.BottomStart).padding(start = Tokens.Canvas.SafeMarginX, bottom = Tokens.Canvas.SafeMarginY))
            }
        }
    }

    @Test fun film() = card(
        "player-about-film",
        AboutModel(
            title = "The Long Film", art = "art://poster", facts = listOf("2019", "PG-13", "112 min"), genres = "Drama, Mystery, Adventure",
            cast = "Ada Lin, Bo Park, Cy Reed, Dee Moss",
            overview = "A lighthouse keeper finds a map in the wall of the lamp room and follows it down the coast, one harbour town at a time, with the winter storms a day behind her and an old friend who would rather she stayed.",
        ),
    )

    @Test fun episode() = card(
        "player-about-episode",
        AboutModel(
            title = "Harbour Lights", art = "art://poster", line = "S2 E4 · The Tide Turns", facts = listOf("2021", "TV-14", "46 min"), genres = "Drama",
            cast = "Ada Lin, Bo Park", overview = "The ferry is late, and the whole town knows why.",
        ),
    )

    @Test fun loading() = card("player-about-loading", AboutModel(title = "A Film With A Very Long Name That Runs Over Two Lines Of The Card", art = "art://poster", facts = listOf("113 min"), loading = true))

    @Test fun channel() = card(
        "player-about-channel",
        AboutModel(
            title = "7  Harbour One", art = "art://logo", artIsLogo = true, line = "Evening Report", facts = listOf("20:00–21:00"), genres = "News",
            overview = "The day in the harbour towns, with the weather for the crossing.",
        ),
    )

    /** A 4K film at 60 Mbit/s on a TV that can have it in 4K: the whole ladder. */
    private val film = QualitySource(3840, 2160, 60_000, "hdr10")

    private fun drawer(name: String, atAbout: Boolean, page: DrawerPage = DrawerPage.Menu) = rule.shoot(name, Behind.ClearPicture) {
        val first = remember { FocusRequester() }
        val about = remember { FocusRequester() }
        LaunchedEffect(Unit) { withFrameNanos { }; runCatching { (if (atAbout) about else first).requestFocus() } }
        Box(Modifier.fillMaxSize()) {
            SettingsDrawer(
                SettingsModel(
                    audioTracks = listOf(TrackOption("English 5.1", "en", 0, 0, selected = true)), subtitlesOff = true,
                    quality = QualityPolicy.rows(QualityChoice.Auto, film, QualityPolicy.caps(film, fourK = true), inForce = QualityChoice.Cap(1080, 20_000)), qualityNote = QualityPolicy.CONVERTED_NOTE,
                    autoplay = true, aspectLabel = "Fit", sleepOptions = PlayerViewModel.SLEEP_OPTIONS, aboutLabel = "About this title",
                ),
                SettingsActions(), first, remember { FocusRequester() }, remember { FocusRequester() }, Modifier.align(Alignment.CenterEnd), aboutOpener = about, startPage = page,
            )
        }
    }

    /** Auto has lowered a 4K film to 1080p at 20 Mbit/s: its tick, and what it lowered to at the row's end. */
    @Test fun drawerQuality() = drawer("player-settings-quality", atAbout = false, page = DrawerPage.Quality)

    /** The drawer as it comes back after the card: focus on "About this title". */
    @Test fun drawerAbout() = drawer("player-settings-about", atAbout = true)
}

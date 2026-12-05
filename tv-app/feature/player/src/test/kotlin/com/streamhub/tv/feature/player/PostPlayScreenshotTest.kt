package com.streamhub.tv.feature.player

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import coil3.annotation.ExperimentalCoilApi
import coil3.asImage
import coil3.compose.AsyncImagePreviewHandler
import coil3.compose.LocalAsyncImagePreviewHandler
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * The post-play screen at the TV's 1920×1080 (960×540 dp at xhdpi), the picture in its corner, for
 * review against Plex's player. Runs only when asked:
 * `./gradlew :feature:player:testDebugUnitTest --tests '*PostPlayScreenshotTest*' -Pstreamhub.screenshots=<dir>`
 * (`-Pstreamhub.screenshotArt=<dir>`: backdrop.jpg plays in the corner, c1.jpg … c8.jpg are the cards).
 * Fictional titles only.
 */
@OptIn(ExperimentalCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class PostPlayScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val out = System.getProperty("streamhub.screenshots").orEmpty()
    private val art = System.getProperty("streamhub.screenshotArt").orEmpty()

    private fun bitmap(name: String): Bitmap? = art.takeIf { it.isNotBlank() }?.let { File(it, name) }?.takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }

    private fun shoot(name: String, model: PostPlayModel) {
        assumeTrue("screenshots only when -Pstreamhub.screenshots is given", out.isNotBlank())
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        val picture = bitmap("backdrop.jpg")
        val cards = (1..8).associate { "c$it.jpg" to bitmap("c$it.jpg") }
        rule.setContent {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(
                LocalInspectionMode provides true,
                LocalAsyncImagePreviewHandler provides AsyncImagePreviewHandler { request ->
                    val file = request.data.toString().substringAfterLast('/')
                    (cards[file] ?: Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF2A3346.toInt()) }).asImage()
                },
            ) {
                StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                    Box(Modifier.fillMaxSize().background(Color.Black)) {
                        // The player's own layering: the picture moved into its corner, the screen around it.
                        PostPlayPicture(postPlay = true) { m -> Credits(picture, m) }
                        PostPlayScreen(model, onPlay = {}, onReplay = {}, onBackToTitle = {}, onInteract = {})
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        val view = rule.activity.window.decorView
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(image))
        File(out).mkdirs()
        File(out, "postplay-tv-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Composable
    private fun Credits(picture: Bitmap?, modifier: Modifier) {
        Box(modifier.background(Color(0xFF15181E))) {
            picture?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        }
    }

    /** The credits started: the picture keeps playing in the corner, Up next and More like this beside and under it; nothing counts down yet. */
    @Test fun creditsWithUpNext() = shoot("credits-upnext", PostPlayFixtures.model())

    /** The picture ran out: Up next plays in 8 s (the ring counts down). */
    @Test fun atTheEndCountingDown() = shoot("end-countdown", PostPlayFixtures.model(secondsLeft = 8, ended = true))

    /** Autoplay off: no Up next title; the first card has focus. */
    @Test fun creditsWithoutUpNext() = shoot("credits-more", PostPlayFixtures.model(upNext = false))

    /** Nothing like it plays here: Replay and Back to title, back in 6 s. */
    @Test fun nothingLikeIt() = shoot("end-nothing", PostPlayFixtures.model(upNext = false, more = 0, secondsLeft = 6, ended = true, countdownPlays = false))
}

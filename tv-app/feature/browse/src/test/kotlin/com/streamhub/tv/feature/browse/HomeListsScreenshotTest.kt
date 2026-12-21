package com.streamhub.tv.feature.browse

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import com.streamhub.tv.core.data.model.ForYouFeed
import com.streamhub.tv.core.data.model.HomeResponse
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.MediaRequest
import com.streamhub.tv.core.data.model.Notice
import com.streamhub.tv.core.data.model.RequestProgress
import com.streamhub.tv.core.data.model.Room
import com.streamhub.tv.core.data.model.RoomMember
import com.streamhub.tv.core.data.model.RoomTitle
import com.streamhub.tv.core.data.model.TogetherPicks
import com.streamhub.tv.core.data.model.UpcomingEpisode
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
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Home's extras, For You, My List and Requests at the TV's 1920×1080:
 * `./gradlew :feature:browse:testDebugUnitTest --tests '*HomeListsScreenshotTest*' -Pstreamhub.screenshots=<dir>`
 * writes `browse-tv-<name>.png`. Fictional titles and people; the art is drawn here.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class HomeListsScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val out = System.getProperty("streamhub.screenshots").orEmpty()
    private val source = FakeSource().also { seed(it) }
    /** The preview's picture: a still drawn like the art (a live stream cannot play here). */
    private val preview = object : LivePreviewBackend by FakePreview() {
        private val still by lazy { art("art://backdrop/20", 520, 292).asImageBitmap() }
        @androidx.compose.runtime.Composable override fun Surface(modifier: androidx.compose.ui.Modifier) {
            androidx.compose.foundation.Image(still, null, modifier, contentScale = androidx.compose.ui.layout.ContentScale.Crop)
        }
    }

    /** A title's art: two colours from its number, a soft light and a dark foot, the shape of a poster or a still. */
    private fun art(url: String, w: Int, h: Int): Bitmap {
        val n = url.substringAfterLast('/').substringAfterLast(':').toIntOrNull() ?: url.hashCode()
        val hue = ((n * 47) % 360).toFloat()
        val a = android.graphics.Color.HSVToColor(floatArrayOf(hue, 0.55f, 0.75f))
        val b = android.graphics.Color.HSVToColor(floatArrayOf((hue + 40) % 360, 0.7f, 0.25f))
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), a, b, Shader.TileMode.CLAMP) })
        c.drawCircle(w * 0.68f, h * 0.38f, h * 0.42f, Paint().apply { shader = RadialGradient(w * 0.68f, h * 0.38f, h * 0.42f, 0x88FFF2D8.toInt(), 0x00FFF2D8, Shader.TileMode.CLAMP) })
        c.drawRect(0f, h * 0.72f, w.toFloat(), h.toFloat(), Paint().apply { shader = LinearGradient(0f, h * 0.72f, 0f, h.toFloat(), 0x00000000, 0x99000000.toInt(), Shader.TileMode.CLAMP) })
        return bmp
    }

    private fun settle(ms: Long = 800) {
        repeat(4) { rule.waitForIdle(); ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS) }
        rule.waitForIdle()
    }

    private fun press(key: Key) { rule.onNode(isFocused()).performKeyInput { pressKey(key) }; settle(400) }

    private fun shoot(name: String, start: Dest = Dest.Home(), steps: (BrowseHostState) -> Unit = {}) {
        assumeTrue("screenshots only when -Pstreamhub.screenshots is given", out.isNotBlank())
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        // The page colour each title's art gives (palette is not run on drawn art here).
        (0..40).forEach { n -> ArtTint.put("art://backdrop/$n", Color(ArtTint.pageColourOf(android.graphics.Color.HSVToColor(floatArrayOf(((n * 47) % 360).toFloat(), 0.55f, 0.75f))))) }
        val state = BrowseHostState()
        if (start is Dest.Home) state.navigator.stack[0] = start else state.navigator.push(start)
        rule.setContent {
            val inputMode = LocalInputModeManager.current
            LaunchedEffect(Unit) { inputMode.requestInputMode(InputMode.Keyboard) }
            CompositionLocalProvider(
                LocalInspectionMode provides true,
                LocalAsyncImagePreviewHandler provides AsyncImagePreviewHandler { request ->
                    val url = request.data.toString()
                    when {
                        "backdrop" in url -> art(url, 480, 270)
                        "poster" in url -> art(url, 120, 180)
                        else -> art(url, 96, 96)
                    }.asImage()
                },
            ) {
                StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                    BrowseHost(
                        BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}, voice = {}),
                        BrowseAccess("Alex", permissions = setOf("watch.live", "requests.create", "recordings.view")),
                        state = state, source = source, preview = preview,
                    )
                }
            }
        }
        settle(1_200)
        steps(state)
        settle(1_200)
        val view = rule.activity.window.decorView
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        File(out).mkdirs()
        File(out, "browse-tv-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun homeHero() = shoot("home-hero") { press(Key.DirectionUp) }
    @Test fun homeBanners() = shoot("home-banners") { press(Key.DirectionUp) }
    @Test fun homeContinueMenu() = shoot("home-continue-menu") { press(Key.DirectionRight); press(Key.Menu) }
    @Test fun homeUndo() = shoot("home-undo") {
        press(Key.DirectionRight); press(Key.Menu)
        rule.onNodeWithTag("panel:Remove from Continue Watching").performSemanticsAction(SemanticsActions.OnClick)
        settle(1_000)
    }
    @Test fun homeEmpty() { source.homeResponse = HomeResponse(); shoot("home-empty") }
    @Test fun forYou() = shoot("for-you", Dest.Home(HomeTab.ForYou)) { press(Key.DirectionDown) }
    @Test fun forYouMenu() = shoot("for-you-menu", Dest.Home(HomeTab.ForYou)) { press(Key.DirectionDown); press(Key.DirectionDown); press(Key.Menu) }
    @Test fun forYouGroupSheet() = shoot("for-you-group-sheet", Dest.Home(HomeTab.ForYou)) {
        // Up from the first row reaches the hero's buttons, past the note.
        press(Key.DirectionUp); press(Key.DirectionRight); press(Key.DirectionRight)
        rule.onNodeWithTag("action:Find something together").assertIsFocused()
        press(Key.DirectionCenter)
    }
    @Test fun forYouGroup() {
        source.lists.saved = "AB12CD"
        source.lists.group = TogetherPicks("AB12CD", 2, tiles = Fixtures.recentRow.take(6))
        shoot("for-you-group", Dest.Home(HomeTab.ForYou))
    }
    @Test fun myList() = shoot("my-list", Dest.MyList()) { press(Key.DirectionDown); press(Key.DirectionDown) }
    @Test fun myListHistory() = shoot("my-list-history", Dest.MyList(MyListTab.History)) { press(Key.DirectionDown); press(Key.DirectionDown) }
    @Test fun myListEmpty() { source.lists.watchlist = emptyList(); shoot("my-list-empty", Dest.MyList(MyListTab.Watchlist)) }
    @Test fun requests() = shoot("requests", Dest.Requests()) { press(Key.DirectionDown) }
    @Test fun requestsAll() = shoot("requests-all", Dest.Requests(all = true)) { press(Key.DirectionDown) }
    @Test fun requestsDecline() = shoot("requests-decline", Dest.Requests(all = true)) {
        rule.onNodeWithTag("decline:r1").performSemanticsAction(SemanticsActions.OnClick)
    }

    private companion object {
        fun seed(s: FakeSource) {
            s.lists.notices += Notice("n1", "request_available", "Ironwood is ready to watch", "The film you asked for is in the library now.", "lib:movie:10")
            s.lists.rooms = listOf(Room(code = "ROOM42", hostName = "Sam", maxMembers = 6, members = listOf(RoomMember("a", "Sam", host = true), RoomMember("b", "Kim")), title = RoomTitle("e1", "episode", "The Crossing", "Harbour Lights · S01E03")))
            val show = Fixtures.showsRow[0]
            s.feed = ForYouFeed(
                newEpisodes = Fixtures.showsRow.take(4).map { it.copy(kind = MediaKind.EPISODE, subtitle = "S2 E1") },
                comingUp = listOf(UpcomingEpisode(show, 2, 5, "The Return", "2026-12-09"), UpcomingEpisode(Fixtures.showsRow[1], 1, 8, "Low Water", "2026-12-11")),
                movies = Fixtures.recentRow.map { if (it.id == "lib:movie:12") it.copy(id = "tmdb:movie:12", requestable = true) else it },
                series = Fixtures.showsRow.drop(2),
                reason = "Because you watched Northbound and Paper Comets",
                feedback = mapOf("lib:movie:13" to "down"),
            )
            s.lists.history = Fixtures.continueRow.mapIndexed { i, t -> if (i % 3 == 0) t.copy(progressPct = 100.0) else t }
            s.lists.favorites = Fixtures.recentRow + Fixtures.showsRow + listOf(Fixtures.movie(40, "Harbour One").copy(id = "ch:1", kind = MediaKind.CHANNEL, subtitle = "101"))
            fun req(id: String, title: String, n: Int, state: String, phase: String, percent: Int? = null, who: String? = null, detail: String? = null) = MediaRequest(
                id, profileName = who, mediaType = if (n % 2 == 0) "tv" else "movie", titleId = "tmdb:movie:$n", title = title, year = 2024, poster = "art://poster/$n",
                state = state, progress = RequestProgress(phase, percent = percent, eta = percent?.let { "2026-12-05T12:20:00Z" }, checkedAt = percent?.let { "2026-12-05T12:00:00Z" }, detail = detail),
                createdAt = "2026-12-0${n % 5 + 1}T10:00:00Z",
            )
            s.lists.mine = listOf(
                req("m1", "Copper Sky", 17, "sent", "downloading", 42, detail = "2 of 8 episodes"),
                req("m2", "Wild Orchard", 16, "available", "available"),
                req("m3", "Blue Hour", 15, "failed", "failed", detail = "No release found"),
            )
            s.lists.everyone = s.lists.mine.map { it.copy(profileName = "Alex") } + listOf(req("r1", "Halfway Home", 14, "pending_approval", "requested", who = "Kim"))
            s.lists.canApprove = true
        }
    }
}

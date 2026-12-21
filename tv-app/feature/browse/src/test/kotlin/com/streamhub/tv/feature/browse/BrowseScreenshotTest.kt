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
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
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
 * Native browsing at the TV's 1920×1080, for side-by-side review against the reference frames:
 * `./gradlew :feature:browse:testDebugUnitTest --tests '*BrowseScreenshotTest*' -Pstreamhub.screenshots=<dir>`
 * writes `browse-tv-<name>.png`. Fictional titles; the art is drawn here (a gradient per title).
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class BrowseScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val out = System.getProperty("streamhub.screenshots").orEmpty()
    private val source = FakeSource()
    private val live = FakeLiveTv()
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
    private fun focusedTag(): String = rule.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()
        ?.config?.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { null }.orEmpty()
    private fun pressUntil(key: Key, tag: String, max: Int = 24) { repeat(max) { if (focusedTag() == tag) return; press(key) } }

    private fun shoot(name: String, start: Dest = Dest.Home(), steps: (BrowseHostState) -> Unit = {}) {
        assumeTrue("screenshots only when -Pstreamhub.screenshots is given", out.isNotBlank())
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        // The page colour each title's art gives (palette is not run on drawn art here).
        (0..40).forEach { n -> ArtTint.put("art://backdrop/$n", Color(ArtTint.pageColourOf(android.graphics.Color.HSVToColor(floatArrayOf(((n * 47) % 360).toFloat(), 0.55f, 0.75f))))) }
        val state = BrowseHostState()
        if (start != Dest.Home()) state.navigator.push(start)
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
                        BrowseAccess("Alex", permissions = setOf("watch.live", "requests.create", "recordings.view"), owner = true),
                        state = state, source = source, preview = preview, liveTv = live,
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

    @Test fun home() = shoot("home") { press(Key.DirectionRight) }
    @Test fun homeMenu() = shoot("home-menu") { press(Key.DirectionLeft) }
    @Test fun homeSecondRow() = shoot("home-row2") { press(Key.DirectionDown) }
    @Test fun title() = shoot("title", Dest.Title(Fixtures.continueRow[0].id, Fixtures.continueRow[0]))
    @Test fun titleMore() = shoot("title-more", Dest.Title(Fixtures.continueRow[0].id, Fixtures.continueRow[0])) {
        repeat(3) { press(Key.DirectionRight) }
        press(Key.DirectionCenter)
    }
    @Test fun titleCast() = shoot("title-cast", Dest.Title(Fixtures.continueRow[0].id, Fixtures.continueRow[0])) { press(Key.DirectionDown) }
    @Test fun titleMissing() = shoot("title-missing", Dest.Title(Fixtures.MISSING, null))
    @Test fun titleRequested() = shoot("title-requested", Dest.Title(Fixtures.REQUESTED, null))
    @Test fun person() = shoot("person", Dest.Person(null, "Ada Moreno"))
    @Test fun library() = shoot("library", Dest.Library("movies", "Movies"))
    @Test fun search() = shoot("search", Dest.Search)
    @Test fun searchResults() = shoot("search-results", Dest.Search) { state ->
        rule.runOnUiThread { state.heard("har", final = true) }
        settle(1_000)
        press(Key.DirectionRight)
    }
    @Test fun guide() = shoot("guide", Dest.Live) { settle(1_000) }
    @Test fun guideLater() = shoot("guide-later", Dest.Live) { press(Key.DirectionDown); press(Key.DirectionRight); press(Key.DirectionRight) }
    @Test fun whatsOn() = shoot("whats-on", Dest.Live) {
        press(Key.DirectionUp); pressUntil(Key.DirectionRight, "livetab:WhatsOn", 3); press(Key.DirectionCenter); settle(800); press(Key.DirectionDown)
    }

    // Live TV's panels.
    @Test fun liveOptions() = shoot("live-options", Dest.Live) { press(Key.DirectionUp); pressUntil(Key.DirectionRight, "live:options"); press(Key.DirectionCenter) }
    @Test fun liveLineup() = shoot("live-lineup", Dest.Live) {
        press(Key.DirectionUp); pressUntil(Key.DirectionRight, "live:options"); press(Key.DirectionCenter)
        pressUntil(Key.DirectionDown, "options:lineup"); press(Key.DirectionCenter)
        repeat(3) { press(Key.DirectionDown) }; press(Key.DirectionCenter)
    }
    @Test fun liveDetails() = shoot("live-details", Dest.Live) { press(Key.Menu) }
    @Test fun liveRecord() = shoot("live-record", Dest.Live) {
        press(Key.DirectionRight); press(Key.DirectionCenter); pressUntil(Key.DirectionDown, "details:more"); press(Key.DirectionCenter)
    }

    // Sports.
    @Test fun sports() = shoot("sports", Dest.Sports)
    @Test fun sportsRows() = shoot("sports-rows", Dest.Sports) { press(Key.DirectionDown); press(Key.DirectionDown) }
    @Test fun sportsPicker() = shoot("sports-picker", Dest.Sports) { press(Key.DirectionCenter) }
    @Test fun sportsSheet() = shoot("sports-sheet", Dest.Sports) { press(Key.Menu) }
    @Test fun sportsFilters() = shoot("sports-filters", Dest.Sports) {
        repeat(3) { press(Key.DirectionUp) }; pressUntil(Key.DirectionUp, "sports:filters", 4); press(Key.DirectionCenter)
    }

    // Recordings.
    @Test fun recordings() = shoot("recordings", Dest.Recordings)
    @Test fun recordingsPlan() = shoot("recordings-plan", Dest.Recordings) { press(Key.DirectionDown); press(Key.DirectionCenter) }
    @Test fun recordingsRecorded() = shoot("recordings-recorded", Dest.Recordings) { pressUntil(Key.DirectionRight, "rec:tab:Recorded"); press(Key.DirectionCenter) }
    @Test fun recordingsRules() = shoot("recordings-rules", Dest.Recordings) { pressUntil(Key.DirectionRight, "rec:tab:Rules"); press(Key.DirectionCenter) }
    @Test fun recordingsRuleEdit() = shoot("recordings-rule-edit", Dest.Recordings) {
        pressUntil(Key.DirectionRight, "rec:tab:Rules"); press(Key.DirectionCenter)
        press(Key.DirectionDown); pressUntil(Key.DirectionRight, "rule:rule1:more"); press(Key.DirectionCenter); press(Key.DirectionCenter)
    }
    @Test fun recordingsDelete() = shoot("recordings-delete", Dest.Recordings) {
        pressUntil(Key.DirectionRight, "rec:tab:Recorded"); press(Key.DirectionCenter)
        press(Key.DirectionDown); press(Key.DirectionDown); pressUntil(Key.DirectionRight, "rec:r3:more"); press(Key.DirectionCenter); press(Key.DirectionCenter)
    }

    // ---- Libraries: tabs, the grid with its rail, the Sort and Filter drawers, a card's menu ----
    private fun savedLibrary(json: String) {
        source.prefs["p1"] = mutableMapOf(libraryPrefKey("movies") to kotlinx.serialization.json.Json.parseToJsonElement(json))
    }
    private val byTitle = """{"source":"","sort":"title","order":"","language":"all","category":"","genre":""}"""
    private val dramaByTitle = """{"source":"","sort":"title","order":"","language":"fra","category":"","genre":"drama"}"""
    private val movies = Dest.Library("movies", "Movies")

    @Test fun libraryRecommended() = shoot("library-recommended", movies)
    @Test fun libraryGrid() { savedLibrary(byTitle); shoot("library-grid", movies) { press(Key.DirectionDown) } }
    @Test fun librarySortDrawer() { savedLibrary(byTitle); shoot("library-sort", movies) { press(Key.DirectionUp); press(Key.DirectionCenter); press(Key.DirectionDown) } }
    @Test fun libraryFilterDrawer() {
        savedLibrary(dramaByTitle)
        shoot("library-filter", movies) { press(Key.DirectionUp); press(Key.DirectionRight); press(Key.DirectionRight); press(Key.DirectionCenter) }
    }
    @Test fun libraryFilterGenres() {
        savedLibrary(dramaByTitle)
        shoot("library-filter-genre", movies) {
            press(Key.DirectionUp); press(Key.DirectionRight); press(Key.DirectionRight); press(Key.DirectionCenter)
            rule.onNodeWithTag("panel:Genre").performClick(); settle(600)
        }
    }
    @Test fun libraryLetterRail() {
        savedLibrary(byTitle)
        shoot("library-rail", movies) { repeat(10) { press(Key.DirectionRight) }; repeat(5) { press(Key.DirectionDown) } }
    }
    @Test fun libraryCategories() = shoot("library-categories", movies) {
        rule.onNodeWithTag("tab:Categories").performClick(); settle(800)
    }
    @Test fun libraryDiscover() = shoot("library-discover", movies) {
        rule.onNodeWithTag("tab:Discover").performClick(); settle(800)
    }
    @Test fun libraryCardMenu() { savedLibrary(byTitle); shoot("library-card-menu", movies) { press(Key.Menu); settle(600) } }
}

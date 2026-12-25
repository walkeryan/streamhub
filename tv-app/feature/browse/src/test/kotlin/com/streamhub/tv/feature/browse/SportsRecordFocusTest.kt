package com.streamhub.tv.feature.browse

import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import com.streamhub.tv.core.data.model.CatalogFacet
import com.streamhub.tv.core.data.model.NativeSportsFilters
import com.streamhub.tv.core.data.model.SportsEvent
import com.streamhub.tv.core.data.model.SportsEventsPage
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * The Record panel of a game to come takes focus on Record, whatever its first feed's guide start is:
 * a league feed's guide block begins hours before the kickoff, and there is nothing to watch yet.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class SportsRecordFocusTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val base = FakeLiveTv()
    private val state = BrowseHostState()

    private class OneGame(val base: FakeLiveTv, val events: (Long) -> List<SportsEvent>) : LiveTvSource by base {
        override suspend fun sportsEvents(filters: NativeSportsFilters, date: String, days: Int, offset: Int, limit: Int): SportsEventsPage {
            val now = System.currentTimeMillis()
            var list = events(now)
            if (filters.status == "live") list = list.filter { isLive(it, now) }
            if (filters.status == "replay") list = list.filter { it.replay }
            filters.sport?.let { s -> list = list.filter { it.sport == s } }
            return SportsEventsPage(events = list.drop(offset).take(limit), total = list.size, sports = events(now).groupBy { it.sport }.map { (k, v) -> CatalogFacet(k, v.size) })
        }
    }

    private fun show(events: (Long) -> List<SportsEvent>) {
        state.navigator.push(Dest.Sports)
        rule.setContent {
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                BrowseHost(
                    BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}, playRequest = { _, _ -> }),
                    BrowseAccess("Alex", permissions = setOf("watch.live", "recordings.view")), state = state, source = FakeSource(), preview = FakePreview(), liveTv = OneGame(base, events),
                )
            }
        }
        settle(600)
    }

    private fun settle(ms: Long = 400) {
        repeat(4) { rule.waitForIdle(); ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS) }
        rule.waitForIdle()
    }
    private fun press(key: Key) { rule.onNode(isFocused()).performKeyInput { pressKey(key) }; settle(250) }
    private fun focusedTag(): String = rule.onAllNodes(isFocused()).fetchSemanticsNodes().firstOrNull()?.config?.getOrElseNullable(SemanticsProperties.TestTag) { null }.orEmpty()
    private fun iso(ms: Long) = Instant.ofEpochMilli(ms).toString()
    private val hour = 3_600_000L

    private fun game(id: String, now: Long, feedStart: Long) = SportsEvent(
        id, "Copper Valley Miners at Riverside Herons", "American football", iso(now + 3 * hour), iso(now + 6 * hour), "upcoming", liveEvidence = true,
        feeds = listOf(LiveFixtures.feed(3, "p:$id", feedStart)), away = "Copper Valley Miners", home = "Riverside Herons",
    )

    @Test fun aGameToComeOnItsOwnProgrammeFocusesRecord() {
        show { now -> listOf(game("u1", now, now + 3 * hour)) }
        assertEquals("sports:tile:u1", focusedTag())
        press(Key.DirectionCenter)
        rule.onNodeWithTag("record").assertExists()
        assertEquals("record:once", focusedTag())
    }

    @Test fun aGameToComeOnALeagueFeedWhoseGuideBlockHasBegunFocusesRecord() {
        // The feed's half-day guide block began twenty minutes ago; the kickoff is in three hours.
        show { now -> listOf(game("g1", now, now - hour / 3)) }
        assertEquals("sports:tile:g1", focusedTag())
        press(Key.DirectionCenter)
        rule.onNodeWithTag("record").assertExists()
        assertEquals("record:once", focusedTag())
        press(Key.DirectionCenter)
        assertEquals(1, base.scheduled.size)
    }
}

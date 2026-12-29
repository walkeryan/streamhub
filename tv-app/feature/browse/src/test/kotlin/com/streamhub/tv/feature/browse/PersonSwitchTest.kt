package com.streamhub.tv.feature.browse

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.streamhub.tv.core.data.model.HomeResponse
import com.streamhub.tv.core.data.model.Row
import com.streamhub.tv.core.data.model.RowLayout
import com.streamhub.tv.core.data.model.TitleDetail
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * Someone else starts watching while native browsing is open on a title page. Browsing starts again
 * on Home with the new person's rows, and a page opened again is read again for them: nothing the
 * app read for the person before is drawn. Invented people and titles.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class PersonSwitchTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val source = FakeSource()
    private val people = BrowsePeople()

    private fun show() {
        rule.setContent {
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                PersonBrowsing(people) { state ->
                    BrowseHost(
                        BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}),
                        BrowseAccess("Someone", permissions = setOf("watch.live", "requests.create")), state = state, source = source,
                    )
                }
            }
        }
        settle()
    }

    private fun settle(ms: Long = 600) {
        repeat(4) { rule.waitForIdle(); ShadowLooper.idleMainLooper(ms / 4, TimeUnit.MILLISECONDS) }
        rule.waitForIdle()
    }

    private fun open(dest: Dest) { rule.runOnUiThread { people.state.navigator.push(dest) }; settle() }

    private fun barrysHome() = HomeResponse(hero = emptyList(), rows = listOf(Row("continue_watching", "Continue Watching", RowLayout.POSTER, Fixtures.showsRow.take(3))))
    /** Barry already asked for the film Amy can still ask for. */
    private fun barrysDetail(id: String): TitleDetail = if (id == Fixtures.MISSING) Fixtures.detail(Fixtures.REQUESTED).copy(id = id) else Fixtures.detail(id)

    @Test fun afterASwitchBrowsingStartsAgainOnHomeWithTheNewPersonsRows() {
        assertFalse("the first person known keeps what is open", people.show("hub|amy"))
        show()
        rule.onNodeWithTag("card:lib:movie:1").assertIsFocused()
        open(Dest.Title(Fixtures.MISSING))
        rule.onNodeWithTag("title").assertExists()
        val amys = people.state
        val homeReads = source.homeCalls

        source.homeResponse = barrysHome()
        source.detailOf = ::barrysDetail
        rule.runOnUiThread { assertTrue(people.show("hub|barry")) }
        settle()

        // Not Amy's title page with Barry's name beside it: Home, read again, with Barry's titles.
        rule.onNodeWithTag("title").assertDoesNotExist()
        rule.onNodeWithTag("home").assertExists()
        assertTrue("Home was read again for the new person", source.homeCalls > homeReads)
        rule.onNodeWithTag("card:lib:movie:1").assertDoesNotExist()
        rule.onNodeWithTag("card:lib:movie:20").assertIsFocused()
        // Amy's screens and where her focus was are gone with her.
        assertNotSame(amys, people.state)
        assertEquals(listOf<Dest>(Dest.Home()), people.state.navigator.stack.toList())
    }

    @Test fun aTitlePageOpenedAgainIsReadForTheNewPerson() {
        people.show("hub|amy")
        show()
        open(Dest.Title(Fixtures.MISSING))
        // Amy can ask for this film.
        rule.onNodeWithTag("title-request").assertExists()

        source.detailOf = ::barrysDetail
        rule.runOnUiThread { people.show("hub|barry") }
        settle()
        open(Dest.Title(Fixtures.MISSING))

        // Barry asked for it already. The page Amy had open said "Request"; his must not.
        rule.onNodeWithTag("title").assertExists()
        rule.onNodeWithTag("title-request").assertDoesNotExist()
    }

    @Test fun theSamePersonAgainOrNobodyChangesNothing() {
        people.show("hub|amy")
        show()
        open(Dest.Title("lib:movie:2"))
        val state = people.state
        rule.runOnUiThread {
            assertFalse(people.show("hub|amy"))
            assertFalse("signed out for a moment, or not read yet", people.show(null))
        }
        settle()
        assertSame(state, people.state)
        rule.onNodeWithTag("title").assertExists()
    }
}

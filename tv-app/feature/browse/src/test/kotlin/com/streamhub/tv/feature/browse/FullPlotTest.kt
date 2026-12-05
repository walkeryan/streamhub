package com.streamhub.tv.feature.browse

import androidx.activity.ComponentActivity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.TitleRecap
import com.streamhub.tv.core.ui.theme.StreamHubTheme
import com.streamhub.tv.core.ui.theme.ThemeRepository
import com.streamhub.tv.core.ui.theme.Tokens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * The full plot on a title page: hidden behind its button until OK is pressed, then read paragraph by
 * paragraph with Down, credited when it is Wikipedia's. Invented plot and article.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class FullPlotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val source = FakeSource()
    private val plot = TitleRecap(
        id = "lib:movie:2", available = true, source = "wikipedia", sourceLabel = "Wikipedia", sourceTitle = "Northbound (film)",
        license = "CC BY-SA 4.0", paragraphs = listOf(
            "A night-train conductor finds a girl hiding in the mail car.",
            "At the border she reveals the conductor is her father, and he stops the train in the snow.",
        ),
    )

    private fun show() {
        rule.setContent {
            StreamHubTheme(tokens = Tokens.themes.getValue(ThemeRepository.DEFAULT_THEME)) {
                BrowseHost(BrowseActions(play = { _, _ -> }, openWeb = {}, openTvSettings = {}, openPhoneControl = {}), BrowseAccess("Alex"), state = BrowseHostState(), source = source)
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

    @Test fun thePlotStaysHiddenUntilOkThenDownReadsItAndUpReturns() {
        source.recaps["lib:movie:2"] = plot
        show()
        press(Key.DirectionRight)
        press(Key.DirectionCenter) // opens Northbound
        rule.onNodeWithTag("title").assertExists()
        assertTrue(source.recapCalls.contains("lib:movie:2"))
        rule.onNodeWithTag("recap").assertExists()
        rule.onNodeWithTag("recap:body").assertDoesNotExist()
        press(Key.DirectionDown) // actions → the reveal
        rule.onNodeWithTag("recap:toggle").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("recap:body").assertExists()
        rule.onNodeWithTag("recap:credit").assertTextContains("From Wikipedia · Northbound (film) · CC BY-SA 4.0")
        press(Key.DirectionDown)
        rule.onNodeWithTag("recap:p0").assertIsFocused()
        press(Key.DirectionDown)
        rule.onNodeWithTag("recap:p1").assertIsFocused()
        press(Key.DirectionUp)
        press(Key.DirectionUp)
        rule.onNodeWithTag("recap:toggle").assertIsFocused()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("recap:body").assertDoesNotExist()
    }

    @Test fun aTitleWithoutAFullPlotHasNoReveal() {
        show()
        press(Key.DirectionCenter)
        rule.onNodeWithTag("title").assertExists()
        rule.onNodeWithTag("recap").assertDoesNotExist()
    }

    @Test fun onlyFilmsAndEpisodesHaveOneAndARepeatOfTheSynopsisIsNotShown() {
        assertTrue(hasRecap(MediaKind.MOVIE) && hasRecap(MediaKind.VOD) && hasRecap(MediaKind.EPISODE))
        assertFalse(hasRecap(MediaKind.SHOW) || hasRecap(MediaKind.SEASON) || hasRecap(MediaKind.SERIES))
        assertTrue(recapWorthShowing(plot, "A conductor and a girl."))
        assertFalse(recapWorthShowing(plot.copy(paragraphs = listOf("Same  words.")), "Same words."))
        assertFalse(recapWorthShowing(plot.copy(available = false), null))
        assertFalse(recapWorthShowing(null, null))
        assertEquals("From TMDB · Northbound", recapCredit(TitleRecap(source = "tmdb", sourceLabel = "TMDB", sourceTitle = "Northbound")))
    }
}

package com.streamhub.tv.feature.player

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.Programme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The two-channel screen in each layout, its options and its channel list, for review:
 * `./gradlew :feature:player:testDebugUnitTest --tests '*MultiviewScreenshotTest*' -Pstreamhub.screenshots=<dir>`.
 * Fictional channels; a flat colour stands in for each picture.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w960dp-h540dp-land-xhdpi")
class MultiviewScreenshotTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun channel(n: Int, name: String, now: String) =
        Channel(id = "ch:tv:$n", sourceId = "tv", number = n, name = name, group = "Sports", now = Programme(id = "p$n", channelId = "ch:tv:$n", start = "2026-01-04T18:00:00Z", stop = "2026-01-04T21:00:00Z", title = now))
    private val channels = listOf(
        channel(201, "Harbour Sports 1", "Football: Northgate v Eastfield"), channel(202, "Harbour Sports 2", "Football: Lakeside v Ridgeway"),
        channel(203, "Gridiron Live", "Pre-game show"), channel(204, "Field One", "Football: Westbrook v Marlow"), channel(205, "Field Two", "Highlights"),
    )
    private val panes = channels.map { PaneTitle(it.id, it.name, it.sourceId) }
    private val pair = MultiviewState(selected = listOf(panes[0], panes[1]), active = true)
    private val film = PaneTitle("tmdb:movie:7", "The Long Tide")
    private val actions = MultiviewActions({ _, _ -> }, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {})

    @Composable
    private fun Picture(pane: Int, modifier: Modifier) {
        val colours = if (pane == 0) listOf(Color(0xFF1F5B33), Color(0xFF2F7D46)) else listOf(Color(0xFF263E78), Color(0xFF3657A6))
        Box(modifier.background(Brush.verticalGradient(colours)), contentAlignment = Alignment.Center) { Text("Game ${pane + 1}", color = Color.White.copy(alpha = 0.35f), fontSize = 22.sp) }
    }

    private fun shot(name: String, s: MultiviewState) = rule.shoot("multiview-$name") {
        MultiviewContent(s, buffering = listOf(false, false), actions = actions) { _, pane, modifier -> Picture(pane, modifier) }
    }

    @Test fun halfAndHalf() = shot("50-50", pair)
    @Test fun halfAndHalfSoundRight() = shot("50-50-sound-right", pair.copy(audioPane = 1))
    @Test fun seventyThirty() = shot("70-30", pair.copy(layout = MultiviewLayout.Large))
    @Test fun seventyThirtySoundRight() = shot("70-30-sound-right", pair.copy(layout = MultiviewLayout.Large, audioPane = 1))
    @Test fun pictureInPicture() = shot("pip", pair.copy(layout = MultiviewLayout.Pip))
    @Test fun pictureInPictureOther() = shot("pip-other", pair.copy(layout = MultiviewLayout.Pip, audioPane = 1))
    @Test fun topAndBottom() = shot("top-bottom", pair.copy(layout = MultiviewLayout.Stacked))
    @Test fun cornerToCorner() = shot("corners", pair.copy(layout = MultiviewLayout.Diagonal))
    private val mine = listOf(CustomPane(0.36f, 0.4f, 0.68f), CustomPane(0.8f, 0.76f, 0.36f))
    @Test fun myLayout() = shot("my-layout", pair.copy(layout = MultiviewLayout.Custom, custom = mine))
    @Test fun moving() = shot("moving", pair.copy(layout = MultiviewLayout.Custom, custom = mine, arrange = Arrange(1)))
    @Test fun optionsWithMyLayout() = shot("options-my-layout", pair.copy(menu = true, layout = MultiviewLayout.Custom, custom = mine))
    @Test fun switchedFeed() = shot("switched-feed", pair.copy(notice = "Harbour Sports 2 stopped. Now on Field One, the same game."))
    @Test fun options() = shot("options", pair.copy(menu = true))
    @Test fun optionsForAFilm() = shot("options-film", pair.copy(menu = true, selected = listOf(film, panes[1])))
    @Test fun choosingInBrowse() = rule.shoot("multiview-choose-banner") {
        Box(Modifier.background(Color(0xFF14161B)), contentAlignment = Alignment.TopCenter) { SplitPickBanner(MultiviewPick(panes[0])) }
    }
    @Test fun starting() = shot("starting", pair.copy(active = false, busy = true))
    @Test fun failed() = shot("failed", pair.copy(active = false, failure = multiviewFailure("multiview_capacity")))
}

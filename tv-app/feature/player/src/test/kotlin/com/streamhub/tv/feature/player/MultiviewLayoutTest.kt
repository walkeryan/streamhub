package com.streamhub.tv.feature.player

import androidx.compose.ui.input.key.Key
import com.streamhub.tv.core.data.model.AlternateFeed
import com.streamhub.tv.core.data.model.Channel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The two-channel screen's rules that need no player: who is heard, where the pictures are, what can be chosen. */
class MultiviewLayoutTest {
    private fun channel(n: Int) = Channel(id = "ch:tv:$n", sourceId = "tv", number = n, name = "Sports $n", group = "Sports")
    private val channels = (1..4).map(::channel)
    private val pair = MultiviewState(selected = listOf(channels[0], channels[1]), channels = channels, active = true)

    @Test fun leftAndRightGiveTheSoundToThePictureOnThatSide() {
        assertEquals(0, heardAfter(pair, 0))
        assertEquals(1, heardAfter(pair, 1))
        // Pressing towards the picture that already has the sound changes nothing.
        assertEquals(1, heardAfter(pair.copy(audioPane = 1), 1))
        // Swapped: pane 1 is on the left.
        assertEquals(1, heardAfter(pair.copy(swapped = true), 0))
        assertEquals(0, heardAfter(pair.copy(swapped = true), 1))
    }

    @Test fun inPictureInPictureEitherKeyChangesThePicturesOver() {
        val pip = pair.copy(layout = MultiviewLayout.Pip)
        assertEquals(1, heardAfter(pip, 0))
        assertEquals(1, heardAfter(pip, 1))
        assertEquals(0, heardAfter(pip.copy(audioPane = 1), 0))
        // The one that is heard is the one that fills the screen.
        assertEquals(listOf(0, 1), slotPanes(pip))
        assertEquals(listOf(1, 0), slotPanes(pip.copy(audioPane = 1)))
    }

    @Test fun sideBySideThePicturesKeepTheirSidesWhoeverIsHeard() {
        assertEquals(listOf(0, 1), slotPanes(pair.copy(audioPane = 1)))
        assertEquals(listOf(1, 0), slotPanes(pair.copy(swapped = true, layout = MultiviewLayout.Large)))
    }

    @Test fun topAndBottomHasNoSidesSoEitherKeyGivesTheSoundToTheOther() {
        val stacked = pair.copy(layout = MultiviewLayout.Stacked)
        assertEquals(1, heardAfter(stacked, 0))
        assertEquals(0, heardAfter(stacked.copy(audioPane = 1), 0))
    }

    @Test fun cornerToCornerAndMyLayoutGoByWhereThePicturesAre() {
        assertEquals(1, heardAfter(pair.copy(layout = MultiviewLayout.Diagonal), 1))
        // "My layout" with slot 0 put on the right: Right gives it the sound.
        val mine = pair.copy(layout = MultiviewLayout.Custom, custom = listOf(CustomPane(0.75f, 0.5f, 0.4f), CustomPane(0.25f, 0.5f, 0.4f)))
        assertEquals(0, heardAfter(mine.copy(audioPane = 1), 1))
        assertEquals(1, heardAfter(mine, 0))
    }

    @Test fun upAndDownGoRoundTheLayouts() {
        val round = generateSequence(MultiviewLayout.Equal) { it.step(1, hasCustom = false) }.take(6).toList()
        assertEquals(listOf(MultiviewLayout.Equal, MultiviewLayout.Large, MultiviewLayout.Stacked, MultiviewLayout.Diagonal, MultiviewLayout.Pip, MultiviewLayout.Equal), round)
        assertEquals(MultiviewLayout.Pip, MultiviewLayout.Equal.step(-1, hasCustom = false))
        // "My layout" joins the round once there is one.
        assertEquals(MultiviewLayout.Custom, MultiviewLayout.Pip.step(1, hasCustom = true))
        assertEquals(MultiviewLayout.Custom, MultiviewLayout.Equal.step(-1, hasCustom = true))
    }

    @Test fun topAndBottomIsOneAboveTheOther() {
        val (top, bottom) = slotRects(MultiviewLayout.Stacked, 0, 960f, 540f)
        assertTrue(top.bottom() < bottom.y)
        assertEquals(top.x, bottom.x, 0.01f)
        assertEquals(top.width, bottom.width, 0.01f)
    }

    @Test fun cornerToCornerOverlapsALittleInTheMiddle() {
        val (first, second) = slotRects(MultiviewLayout.Diagonal, 0, 960f, 540f)
        assertTrue(first.x < second.x && first.y < second.y)
        val overlapW = first.right() - second.x; val overlapH = first.bottom() - second.y
        assertTrue("overlap $overlapW x $overlapH", overlapW > 0f && overlapH > 0f)
        // A little: under a tenth of either picture is covered.
        assertTrue(overlapW * overlapH < first.width * first.height * 0.1f)
    }

    @Test fun aPictureMovesAndStopsAtTheScreensEdge() {
        val start = CustomPane(0.5f, 0.5f, 0.4f)
        assertTrue(start.moved(1, 0).cx > start.cx)
        assertTrue(start.moved(0, -1).cy < start.cy)
        val far = generateSequence(start) { it.moved(1, 1) }.elementAt(100)
        slotRects(MultiviewLayout.Custom, 0, 960f, 540f, listOf(far, far)).forEach { assertOnScreen(it); assertWide(it) }
        assertEquals(960f, far.rect(960f, 540f).right(), 0.5f)
        assertEquals(540f, far.rect(960f, 540f).bottom(), 0.5f)
    }

    @Test fun aPictureGrowsToTheWholeScreenAndShrinksToAFifth() {
        val start = CustomPane(0.9f, 0.9f, 0.2f).moved(0, 0)
        val largest = generateSequence(start) { it.resized(1) }.elementAt(100)
        assertEquals(PaneRect(0f, 0f, 960f, 540f), largest.rect(960f, 540f).let { PaneRect(Math.round(it.x).toFloat(), Math.round(it.y).toFloat(), Math.round(it.width).toFloat(), Math.round(it.height).toFloat()) })
        val smallest = generateSequence(largest) { it.resized(-1) }.elementAt(100)
        assertEquals(0.2f, smallest.w, 0.001f)
    }

    @Test fun whereAPictureIsCanBeTakenOverAsMyLayout() {
        val rects = slotRects(MultiviewLayout.Diagonal, 0, 960f, 540f)
        val again = rects.map { CustomPane.of(it, 960f, 540f).rect(960f, 540f) }
        rects.zip(again).forEach { (a, b) -> assertEquals(a.x, b.x, 0.01f); assertEquals(a.y, b.y, 0.01f); assertEquals(a.width, b.width, 0.01f) }
    }

    @Test fun moveAndResizeSaysWhatTheKeysDoAtEachStep() {
        assertTrue(arrangeHint(Arrange(0), "Sports 1").startsWith("Moving Sports 1"))
        assertTrue(arrangeHint(Arrange(0, resize = true), "Sports 1").contains("other picture"))
        assertTrue(arrangeHint(Arrange(1, resize = true, second = true), "Sports 2").contains("done"))
    }

    private fun PaneRect.right() = x + width
    private fun PaneRect.bottom() = y + height
    private fun assertOnScreen(r: PaneRect) { assertTrue("$r", r.x >= 0f && r.y >= 0f && r.right() <= 960.01f && r.bottom() <= 540.01f) }
    private fun assertWide(r: PaneRect) = assertEquals(16f / 9f, r.width / r.height, 0.01f)

    @Test fun everyLayoutKeepsBothPicturesOnScreenAndInShape() {
        for (layout in MultiviewLayout.entries) for (heard in 0..1) slotRects(layout, heard, 960f, 540f).forEach { assertOnScreen(it); assertWide(it) }
    }

    @Test fun sideBySideIsTwoPicturesOfOneSizeThatDoNotTouch() {
        val (left, right) = slotRects(MultiviewLayout.Equal, 0, 960f, 540f)
        assertEquals(left.width, right.width, 0.01f)
        assertTrue(left.right() < right.x)
        assertEquals(left.y, right.y, 0.01f)
    }

    @Test fun seventyThirtyMakesTheOneWithSoundLargerWhereItStands() {
        val (bigLeft, smallRight) = slotRects(MultiviewLayout.Large, 0, 960f, 540f)
        assertEquals(7f / 3f, bigLeft.width / smallRight.width, 0.02f)
        assertTrue(bigLeft.right() < smallRight.x)
        val (smallLeft, bigRight) = slotRects(MultiviewLayout.Large, 1, 960f, 540f)
        assertEquals(7f / 3f, bigRight.width / smallLeft.width, 0.02f)
        assertTrue(smallLeft.right() < bigRight.x)
    }

    @Test fun pictureInPictureFillsTheScreenWithASmallOneInTheCorner() {
        val (full, small) = slotRects(MultiviewLayout.Pip, 0, 960f, 540f)
        assertEquals(PaneRect(0f, 0f, 960f, 540f), full)
        assertTrue(small.width < 300f && small.x > 480f && small.y > 270f)
    }

    @Test fun aPaneCanBeGivenAnyChannelButTheOtherPanes() {
        assertEquals(listOf("ch:tv:2", "ch:tv:3", "ch:tv:4"), pickable(channels, listOf(channels[0], null), 1).map { it.id })
        // Changing a pane: its own channel stays in the list (it is where focus starts), the other's does not.
        assertEquals(listOf("ch:tv:1", "ch:tv:3", "ch:tv:4"), pickable(channels, listOf(channels[0], channels[1]), 0).map { it.id })
        // Only channels: a recording in the list cannot be half of a pair.
        assertTrue(pickable(channels + channel(9).copy(id = "rec:9"), listOf(channels[0], null), 1).none { it.id == "rec:9" })
    }

    @Test fun twoChannelsIsOfferedOnALiveChannelWithAnotherToPutBesideIt() {
        val live = PlayerScreenState(live = true, channels = channels, index = 2)
        val start = twoChannelsStart(live)
        assertNotNull(start)
        assertEquals("ch:tv:3", start!!.first.id)
        assertNull(twoChannelsStart(live.copy(live = false)))
        assertNull(twoChannelsStart(live.copy(roomCode = "ABCD")))
        assertNull(twoChannelsStart(live.copy(channels = listOf(channels[2]), index = 0)))
        assertNull(twoChannelsStart(live.copy(index = -1)))
    }

    @Test fun theRemotesKeys() {
        assertEquals(MultiviewKey.Left, multiviewKey(Key.DirectionLeft))
        assertEquals(MultiviewKey.Right, multiviewKey(Key.DirectionRight))
        assertEquals(MultiviewKey.Up, multiviewKey(Key.DirectionUp))
        assertEquals(MultiviewKey.Down, multiviewKey(Key.ChannelDown))
        assertEquals(MultiviewKey.Ok, multiviewKey(Key.DirectionCenter))
        assertNull(multiviewKey(Key.Back))
    }

    @Test fun aStillPictureFirstJoinsItsOwnStreamAgainAndOnlyThenGivesUp() {
        assertEquals(StallStep.Wait, stallStep(STALL_REJOIN_MS - 1, rejoins = 0, played = true))
        assertEquals(StallStep.Rejoin, stallStep(STALL_REJOIN_MS, rejoins = 0, played = true))
        assertEquals(StallStep.Rejoin, stallStep(STALL_REJOIN_MS, rejoins = STALL_MAX_REJOINS - 1, played = true))
        assertEquals(StallStep.GiveUp, stallStep(STALL_REJOIN_MS, rejoins = STALL_MAX_REJOINS, played = true))
        // A pane that has not shown a picture yet is given longer: starting is not stalling.
        assertEquals(StallStep.Wait, stallStep(STALL_REJOIN_MS, rejoins = 0, played = false))
        assertEquals(StallStep.Rejoin, stallStep(STALL_START_MS, rejoins = 0, played = false))
    }

    @Test fun aFailedPaneMovesToAnotherFeedOfItsGameButNeverBackNorOntoTheOtherPane() {
        val feeds = listOf(AlternateFeed("ch:tv:2", "Sports 2"), AlternateFeed("rec:1", "A recording"), AlternateFeed("ch:tv:3", "Sports 3", 3), AlternateFeed("ch:tv:9", "Sports 9", 9))
        // The other pane is on Sports 2: the next one is taken.
        assertEquals("ch:tv:3", nextFeed(feeds, tried = setOf("ch:tv:1"), otherPane = "ch:tv:2")?.channelId)
        assertEquals("ch:tv:9", nextFeed(feeds, tried = setOf("ch:tv:1", "ch:tv:3"), otherPane = "ch:tv:2")?.channelId)
        assertNull(nextFeed(feeds, tried = setOf("ch:tv:1", "ch:tv:3", "ch:tv:9"), otherPane = "ch:tv:2"))
        assertNull(nextFeed(emptyList(), tried = emptySet(), otherPane = null))
        // The feed is the channel of the list when it is in it; one that is not is made from what the feed says.
        assertEquals(channels[2], channelOf(feeds[2], channels))
        val outside = channelOf(feeds[3], channels)
        assertEquals("tv", outside.sourceId); assertEquals(9, outside.number); assertEquals("Sports 9", outside.name)
    }

    @Test fun aRefusalIsSaidInPlainWords() {
        assertTrue(multiviewFailure("multiview_capacity").contains("two channels at once"))
        assertTrue(multiviewFailure("stream_limit_reached").contains("Users"))
        assertTrue(multiviewFailure(null).isNotBlank())
    }
}

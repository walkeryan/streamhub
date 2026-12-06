package com.streamhub.tv.feature.player

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerKeyMapTest {
    private fun live(key: Int, longPress: Boolean = false) = PlayerKeyMap.resolve(key, isLive = true, menuOpen = false, controlsVisible = false, longPress = longPress)
    private fun film(key: Int, controls: Boolean = false, longPress: Boolean = false) =
        PlayerKeyMap.resolve(key, isLive = false, menuOpen = false, controlsVisible = controls, longPress = longPress)

    @Test fun backIsAlwaysThePlayers() {
        for (live in listOf(true, false)) for (menu in listOf(true, false)) for (controls in listOf(true, false)) {
            assertEquals(PlayerCommand.Back, PlayerKeyMap.resolve(KeyEvent.KEYCODE_BACK, live, menu, controls))
        }
    }

    // ---- Back (PlayerKeyMap.back) ----

    private val playingTitle = BackContext(canMinimise = true, titlePlaying = true)

    @Test fun backClosesAPlayingTitleByDefault() {
        assertEquals(BackAction.Exit, PlayerKeyMap.back(playingTitle))
        assertEquals("the preference off is the default", BackAction.Exit, PlayerKeyMap.back(playingTitle.copy(backMinimises = false)))
    }

    @Test fun withThePreferenceBackMinimisesAPlayingTitle() {
        assertEquals(BackAction.Minimise, PlayerKeyMap.back(playingTitle.copy(backMinimises = true)))
        // Only a title that plays, on a TV that has picture-in-picture.
        assertEquals("paused, or live", BackAction.Exit, PlayerKeyMap.back(playingTitle.copy(backMinimises = true, titlePlaying = false)))
        assertEquals("no picture-in-picture", BackAction.Exit, PlayerKeyMap.back(playingTitle.copy(backMinimises = true, canMinimise = false)))
    }

    @Test fun whatIsOpenGoesFirstWhateverThePreference() {
        for (pref in listOf(true, false)) {
            val c = playingTitle.copy(backMinimises = pref)
            assertEquals(BackAction.DismissUpNext, PlayerKeyMap.back(c.copy(upNextCard = true, controlsVisible = true)))
            assertEquals(BackAction.HideOverlay, PlayerKeyMap.back(c.copy(menuOpen = true)))
            assertEquals(BackAction.HideOverlay, PlayerKeyMap.back(c.copy(controlsVisible = true)))
            assertEquals(BackAction.AskLeaveRoom, PlayerKeyMap.back(c.copy(inRoom = true)))
            assertEquals(BackAction.CommitNumber, PlayerKeyMap.back(c.copy(typingNumber = true, titlePlaying = false)))
            assertEquals(BackAction.LastChannelWindow, PlayerKeyMap.back(c.copy(liveWithLastChannel = true, titlePlaying = false)))
        }
        assertEquals("live without a last channel closes", BackAction.Exit, PlayerKeyMap.back(BackContext(canMinimise = true, backMinimises = true)))
    }

    // ---- The "About this title" card ----

    @Test fun backClosesTheAboutCardBeforeAnythingElse() {
        for (pref in listOf(true, false)) {
            val c = playingTitle.copy(backMinimises = pref, aboutCard = true)
            assertEquals(BackAction.CloseAbout, PlayerKeyMap.back(c))
            assertEquals(BackAction.CloseAbout, PlayerKeyMap.back(c.copy(upNextCard = true)))
            assertEquals("in a room it closes the card, not the room", BackAction.CloseAbout, PlayerKeyMap.back(c.copy(inRoom = true)))
            assertEquals(BackAction.CloseAbout, PlayerKeyMap.back(c.copy(liveWithLastChannel = true, titlePlaying = false)))
        }
    }

    @Test fun selectClosesTheAboutCardAndHoldingItStillOpensTheMenu() {
        for (isLive in listOf(true, false)) for (room in listOf(true, false)) {
            for (key in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                assertEquals(PlayerCommand.CloseAbout, PlayerKeyMap.resolve(key, isLive, menuOpen = false, controlsVisible = false, inRoom = room, aboutOpen = true))
                assertEquals(PlayerCommand.OpenMenu, PlayerKeyMap.resolve(key, isLive, menuOpen = false, controlsVisible = false, longPress = true, inRoom = room, aboutOpen = true))
            }
        }
    }

    @Test fun theAboutCardTakesNoOtherKey() {
        // Play, pause, seek, zap and the menu mean what they mean with nothing open: the card never stands in their way.
        val keys = listOf(
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_REWIND,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_BACK,
        )
        for (isLive in listOf(true, false)) for (room in listOf(true, false)) for (key in keys) {
            assertEquals(
                "key $key live=$isLive room=$room",
                PlayerKeyMap.resolve(key, isLive, menuOpen = false, controlsVisible = false, inRoom = room),
                PlayerKeyMap.resolve(key, isLive, menuOpen = false, controlsVisible = false, inRoom = room, aboutOpen = true),
            )
        }
    }

    @Test fun liveZapsWithDpadAndChannelKeys() {
        assertEquals(PlayerCommand.Zap(+1), live(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(PlayerCommand.Zap(-1), live(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(PlayerCommand.Zap(+1), live(KeyEvent.KEYCODE_CHANNEL_UP))
        assertEquals(PlayerCommand.Zap(-1), live(KeyEvent.KEYCODE_CHANNEL_DOWN))
    }

    @Test fun liveSelectOpensTheChannelListAndHoldingItOpensTheMenu() {
        for (key in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            assertEquals(PlayerCommand.OpenChannelList, live(key))
            assertEquals(PlayerCommand.OpenMenu, live(key, longPress = true))
        }
    }

    @Test fun liveArrowsSeekWithoutOpeningAMenu() {
        assertEquals(PlayerCommand.Seek(-10000), live(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(PlayerCommand.Seek(10000), live(KeyEvent.KEYCODE_DPAD_RIGHT))
    }

    @Test fun digitsTypeAChannelNumberOnlyInLive() {
        assertEquals(PlayerCommand.Digit(0), live(KeyEvent.KEYCODE_0))
        assertEquals(PlayerCommand.Digit(7), live(KeyEvent.KEYCODE_7))
        assertEquals(PlayerCommand.Digit(9), live(KeyEvent.KEYCODE_NUMPAD_9))
        assertEquals(PlayerCommand.None, film(KeyEvent.KEYCODE_7))
    }

    @Test fun filmSelectOrDownBringsUpTheControls() {
        assertEquals(PlayerCommand.ShowControls, film(KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals(PlayerCommand.ShowControls, film(KeyEvent.KEYCODE_DPAD_DOWN))
        assertEquals(PlayerCommand.ShowControls, film(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(PlayerCommand.OpenMenu, film(KeyEvent.KEYCODE_DPAD_CENTER, longPress = true))
    }

    @Test fun filmLeftRightSeekTenSecondsWhileTheControlsAreHidden() {
        assertEquals(PlayerCommand.Seek(-10_000), film(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(PlayerCommand.Seek(10_000), film(KeyEvent.KEYCODE_DPAD_RIGHT))
    }

    @Test fun visibleControlsOwnDpadAndSelect() {
        for (key in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) {
            assertEquals(PlayerCommand.None, film(key, controls = true))
        }
    }

    @Test fun openMenuSwallowsNothingButBack() {
        for (key in listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MENU)) {
            assertEquals(PlayerCommand.None, PlayerKeyMap.resolve(key, isLive = true, menuOpen = true, controlsVisible = false))
            assertEquals(PlayerCommand.None, PlayerKeyMap.resolve(key, isLive = false, menuOpen = true, controlsVisible = false, longPress = true))
        }
    }

    @Test fun mediaKeysWorkWhateverHasFocus() {
        for (controls in listOf(true, false)) {
            assertEquals(PlayerCommand.TogglePlayPause, film(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, controls))
            assertEquals(PlayerCommand.Play, film(KeyEvent.KEYCODE_MEDIA_PLAY, controls))
            assertEquals(PlayerCommand.Pause, film(KeyEvent.KEYCODE_MEDIA_PAUSE, controls))
            assertEquals(PlayerCommand.Seek(-30_000), film(KeyEvent.KEYCODE_MEDIA_REWIND, controls))
            assertEquals(PlayerCommand.Seek(30_000), film(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, controls))
            assertEquals(PlayerCommand.OpenMenu, film(KeyEvent.KEYCODE_MENU, controls))
        }
        assertEquals(PlayerCommand.TogglePlayPause, live(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertEquals(PlayerCommand.ShowInfo, live(KeyEvent.KEYCODE_INFO))
    }

    @Test fun lastChannelKeyIsLiveOnly() {
        assertEquals(PlayerCommand.LastChannel, live(KeyEvent.KEYCODE_LAST_CHANNEL))
        assertEquals(PlayerCommand.None, film(KeyEvent.KEYCODE_LAST_CHANNEL))
    }

    @Test fun channelKeysAndUnknownKeysDoNothingInAFilm() {
        assertEquals(PlayerCommand.None, film(KeyEvent.KEYCODE_CHANNEL_UP))
        assertEquals(PlayerCommand.None, film(KeyEvent.KEYCODE_CHANNEL_DOWN))
        assertEquals(PlayerCommand.None, film(KeyEvent.KEYCODE_VOLUME_UP))
        assertEquals(PlayerCommand.None, live(KeyEvent.KEYCODE_VOLUME_UP))
    }

    @Test fun holdingTheScrubberAccelerates() {
        assertEquals(10_000L, PlayerKeyMap.seekStepMs(0))
        assertEquals(10_000L, PlayerKeyMap.seekStepMs(4))
        assertEquals(30_000L, PlayerKeyMap.seekStepMs(5))
        assertEquals(60_000L, PlayerKeyMap.seekStepMs(15))
        assertEquals(120_000L, PlayerKeyMap.seekStepMs(30))
        val steps = (0..60).map(PlayerKeyMap::seekStepMs)
        assertTrue(steps.zipWithNext().all { (a, b) -> b >= a })
    }

    // ---- watch rooms ---------------------------------------------------------------------------

    private fun liveRoom(key: Int, longPress: Boolean = false) =
        PlayerKeyMap.resolve(key, isLive = true, menuOpen = false, controlsVisible = false, longPress = longPress, inRoom = true)

    @Test fun aLiveRoomStaysOnItsChannel() {
        val changesChannel = listOf(
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_NUMPAD_3, KeyEvent.KEYCODE_LAST_CHANNEL,
        )
        for (key in changesChannel) assertEquals("key $key", PlayerCommand.None, liveRoom(key))
        assertEquals(PlayerCommand.ShowInfo, liveRoom(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(PlayerCommand.ShowInfo, liveRoom(KeyEvent.KEYCODE_DPAD_DOWN))
    }

    @Test fun aLiveRoomPlaysAndPausesWithSelectAndKeepsTheMenu() {
        assertEquals(PlayerCommand.TogglePlayPause, liveRoom(KeyEvent.KEYCODE_DPAD_CENTER))
        assertEquals(PlayerCommand.OpenMenu, liveRoom(KeyEvent.KEYCODE_DPAD_CENTER, longPress = true))
        assertEquals(PlayerCommand.OpenMenu, liveRoom(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(PlayerCommand.OpenMenu, liveRoom(KeyEvent.KEYCODE_MENU))
        assertEquals(PlayerCommand.TogglePlayPause, liveRoom(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
        assertEquals(PlayerCommand.Back, liveRoom(KeyEvent.KEYCODE_BACK))
    }

    @Test fun aFilmRoomKeepsTheFilmMapping() {
        for (key in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_REWIND)) {
            assertEquals("key $key", film(key), PlayerKeyMap.resolve(key, isLive = false, menuOpen = false, controlsVisible = false, inRoom = true))
        }
    }

    @Test fun mediaNextAndPreviousMoveBetweenEpisodesOfATitleOnly() {
        assertEquals(PlayerCommand.NextItem, film(KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals(PlayerCommand.PreviousItem, film(KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        assertEquals("with the controls up too", PlayerCommand.NextItem, film(KeyEvent.KEYCODE_MEDIA_NEXT, controls = true))
        assertEquals(PlayerCommand.None, live(KeyEvent.KEYCODE_MEDIA_NEXT))
        assertEquals("a room stays on its title", PlayerCommand.None, PlayerKeyMap.resolve(KeyEvent.KEYCODE_MEDIA_NEXT, isLive = false, menuOpen = false, controlsVisible = false, inRoom = true))
    }
}

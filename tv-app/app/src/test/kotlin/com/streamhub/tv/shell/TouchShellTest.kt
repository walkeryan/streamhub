package com.streamhub.tv.shell

import android.content.pm.ActivityInfo
import com.streamhub.tv.core.data.api.StreamHubJson
import com.streamhub.tv.core.ui.components.DeviceKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Every decision TouchShell.kt makes, per device kind. The TV rows are the guarantee that the TV path
 * is what it was before phones and tablets were supported: native browsing as set, landscape, no
 * edge-to-edge, no hidden bars, no picture-in-picture of the shell, Back twice to exit, no browser.
 */
class TouchShellTest {
    private val server = "http://hub.invalid:8787"
    private val playing = WebPlayerState(active = true, playing = true)

    @Test fun aTvKeepsEverythingAsItWas() {
        val tv = DeviceKind.Tv
        assertEquals(true, nativeBrowseFor(tv, true))
        assertEquals(false, nativeBrowseFor(tv, false))
        assertNull(nativeBrowseFor(tv, null))
        assertTrue(offersNativeBrowseSetting(tv))
        for (sw in listOf(360, 540, 720, 1080)) for (active in listOf(false, true)) {
            assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, shellOrientation(tv, sw, active))
        }
        assertFalse(drawsEdgeToEdge(tv))
        assertFalse(hidesSystemBars(tv, true))
        assertFalse(entersPipOnLeave(tv, playing, pipSupported = true))
        assertEquals(RootBack.ConfirmThenFinish, rootBackFor(tv))
        assertFalse(opensOutside(tv, server, "https://www.imdb.com/title/tt1"))
        assertTrue(playsNatively(tv))
        assertEquals("tv", hostName(tv))
        assertTrue("the TV app asks the owner's inbox itself", asksOwnerInbox(tv))
    }

    @Test fun aPhoneOrTabletBrowsesAndPlaysInTheWebApp() {
        for (kind in listOf(DeviceKind.Phone, DeviceKind.Tablet)) {
            // Whatever the stored setting (an install that was once on a TV, a restore), no native browsing.
            assertEquals(false, nativeBrowseFor(kind, true))
            assertEquals(false, nativeBrowseFor(kind, null))
            assertFalse(offersNativeBrowseSetting(kind))
            assertFalse(playsNatively(kind))
            // The web app asks there. Two askers would each get only some of the items.
            assertFalse(asksOwnerInbox(kind))
            assertTrue(drawsEdgeToEdge(kind))
            assertEquals(RootBack.MoveToBack, rootBackFor(kind))
        }
        assertEquals("phone", hostName(DeviceKind.Phone))
        assertEquals("tablet", hostName(DeviceKind.Tablet))
    }

    @Test fun aPhoneTurnsFreelyAndPlaysInLandscapeButTheFoldsInnerScreenTurnsWhilePlayingToo() {
        val phone = DeviceKind.Phone
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, shellOrientation(phone, 344, webPlayerActive = false))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, shellOrientation(phone, 344, webPlayerActive = true))
        // Unfolded: the inner screen is tablet-sized, any way up while playing.
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, shellOrientation(phone, 673, webPlayerActive = true))
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, shellOrientation(DeviceKind.Tablet, 800, webPlayerActive = true))
    }

    @Test fun barsHideAndPictureInPictureIsOfferedOnlyWhileTheWebPlayerIsFullScreen() {
        val phone = DeviceKind.Phone
        assertTrue(hidesSystemBars(phone, true))
        assertFalse(hidesSystemBars(phone, false))
        assertTrue(entersPipOnLeave(phone, playing, pipSupported = true))
        assertFalse(entersPipOnLeave(phone, playing, pipSupported = false))
        assertFalse(entersPipOnLeave(phone, WebPlayerState(active = true, playing = false), pipSupported = true))
        assertFalse(entersPipOnLeave(phone, WebPlayerState(), pipSupported = true))
    }

    @Test fun onlyWebLinksAwayFromTheServerOpenInTheBrowser() {
        val phone = DeviceKind.Phone
        assertTrue(opensOutside(phone, server, "https://www.imdb.com/title/tt1"))
        assertFalse(opensOutside(phone, server, "http://hub.invalid:8787/title/x"))
        assertFalse(opensOutside(phone, server, "javascript:alert(1)"))
        assertFalse(opensOutside(phone, server, "file:///sdcard/x"))
        assertFalse(opensOutside(phone, server, "intent://x#Intent;end"))
    }

    @Test fun webPlayerMessagesAreCheckedStrictly() {
        assertEquals(WebPlayerState(true, true), parseWebPlayer("""{"v":1,"kind":"web_player","active":true,"playing":true}"""))
        assertEquals(WebPlayerState(false, false), parseWebPlayer("""{"v":1,"kind":"web_player","active":false,"playing":true}"""))
        assertNull(parseWebPlayer("""{"v":2,"kind":"web_player","active":true,"playing":true}"""))
        assertNull(parseWebPlayer("""{"v":1,"kind":"keep_clear","active":true,"playing":true}"""))
        assertNull(parseWebPlayer("""{"v":1,"kind":"web_player","active":"yes","playing":true}"""))
        assertNull(parseWebPlayer("""{"v":1,"kind":"web_player"}"""))
        assertNull(parseWebPlayer("not json"))
        assertNull(parseWebPlayer("{" + " ".repeat(600) + "}"))
    }

    @Test fun theSafeAreaIsInCssPixelsAndTheKeyboardCoversTheBottom() {
        assertEquals(SafeArea(24, 0, 48, 0), safeAreaCss(63, 0, 126, 0, density = 2.625f, imeVisible = false))
        assertEquals(SafeArea(24, 0, 0, 0), safeAreaCss(63, 0, 126, 0, density = 2.625f, imeVisible = true))
        val script = safeAreaScript(SafeArea(24, 1, 48, 2))
        assertTrue(script.contains("'--shell-inset-top','24px'") && script.contains("'--shell-inset-bottom','48px'") && script.contains("'--shell-inset-left','2px'"))
    }

    @Test fun capabilitiesSayWhatTheHostIsAndWhetherItPlaysNatively() {
        val tv = StreamHubJson.parseToJsonElement(capabilitiesJson("1.10.0", 42, emptyList(), emptyList(), emptyList())) as JsonObject
        assertEquals("tv", tv["host"]!!.jsonPrimitive.content)
        assertEquals("true", tv["native_playback"]!!.jsonPrimitive.content)
        val phone = StreamHubJson.parseToJsonElement(capabilitiesJson("1.10.0", 42, emptyList(), emptyList(), emptyList(), host = "phone", nativePlayback = false)) as JsonObject
        assertEquals("phone", phone["host"]!!.jsonPrimitive.content)
        assertEquals("false", phone["native_playback"]!!.jsonPrimitive.content)
    }

    @Test fun pagesSitInsideTheSystemBarsOutsideThePlayer() {
        val bars = Bounds(0, 84, 0, 126)
        val browse = touchPageFrame(bars, imeBottom = 0, inWebPlayer = false)
        assertEquals(Bounds(0, 84, 0, 126), browse.margins)
        assertEquals(Bounds.ZERO, browse.underBars)
        // The keyboard is taller than the navigation bar: the page ends above it.
        assertEquals(Bounds(0, 84, 0, 900), touchPageFrame(bars, imeBottom = 900, inWebPlayer = false).margins)
    }

    @Test fun theWebPlayerFillsTheScreenAndIsToldTheBars() {
        val bars = Bounds(0, 84, 0, 126)
        val playing = touchPageFrame(bars, imeBottom = 0, inWebPlayer = true)
        assertEquals(Bounds.ZERO, playing.margins)
        assertEquals(bars, playing.underBars)
    }
}

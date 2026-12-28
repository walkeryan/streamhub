package com.streamhub.tv.shell

import android.content.pm.ActivityInfo
import com.streamhub.tv.core.data.api.StreamHubJson
import com.streamhub.tv.core.ui.components.DeviceKind
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale

/*
 * Phones and tablets (a Galaxy Z Fold folded or open) run the same APK as the TV. Every way the shell
 * behaves differently on them is decided here, from [DeviceKind], so the TV path stays exactly what it
 * was: on a TV each of these answers is the value the shell used before touch devices were supported
 * (TouchShellTest proves it per kind).
 *
 * On a touch device the web app is the whole interface, browsing and playback alike, in its phone or
 * tablet layout (web-app/src/lib/layout.ts reads `host` from capabilities()). Native browsing and the
 * native player are TV screens, built for a remote.
 */

/** Below this smallest width a phone plays in landscape; a Fold's inner screen or a tablet plays any way up. */
const val PHONE_MAX_SMALLEST_WIDTH_DP = 600

/** `capabilities().host`: what the page is running on. */
fun hostName(kind: DeviceKind): String = kind.name.lowercase(Locale.ROOT)

/** Native browsing as the shell uses it: the TV keeps its setting, a touch device always browses in the web app. */
fun nativeBrowseFor(kind: DeviceKind, setting: Boolean?): Boolean? = if (kind.isTouch) false else setting

/** Whether TV settings offers the "Native browsing" switch (a touch device has no native browsing to turn on). */
fun offersNativeBrowseSetting(kind: DeviceKind): Boolean = !kind.isTouch

/**
 * The shell activity's requested orientation. A TV is landscape, as the manifest used to say. A phone
 * turns freely (the system's rotation lock still applies), and while the web player is full screen it
 * plays in landscape either way up; a Fold's inner screen or a tablet keeps turning freely then too.
 */
fun shellOrientation(kind: DeviceKind, smallestWidthDp: Int, webPlayerActive: Boolean): Int = when {
    kind == DeviceKind.Tv -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
    webPlayerActive && smallestWidthDp < PHONE_MAX_SMALLEST_WIDTH_DP -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    else -> ActivityInfo.SCREEN_ORIENTATION_USER
}

/**
 * Who asks the owner's inbox (GET /inbox) and shows what it holds. The server gives each item once,
 * so only one of the two may ask: the app on a TV, the web app on a phone or tablet (its inbox.ts
 * stands down in the TV shell and runs in the touch shell, where the web player plays).
 */
fun asksOwnerInbox(kind: DeviceKind): Boolean = !kind.isTouch

/** Edge-to-edge drawing with the system bars shown (the page is told their size): touch devices only. */
fun drawsEdgeToEdge(kind: DeviceKind): Boolean = kind.isTouch

/** The system bars are hidden (swipe brings them back for a moment) while the web player is full screen on a touch device. */
fun hidesSystemBars(kind: DeviceKind, webPlayerActive: Boolean): Boolean = kind.isTouch && webPlayerActive

/** Leaving the app while the web player plays shrinks it into picture-in-picture: touch devices only. */
fun entersPipOnLeave(kind: DeviceKind, web: WebPlayerState, pipSupported: Boolean): Boolean =
    kind.isTouch && pipSupported && web.active && web.playing

/**
 * Back on the web app's home screen with nothing to close. The TV asks for a second press and then
 * finishes (ExitConfirmation); a phone goes to the background like other apps, keeping its place.
 */
enum class RootBack { ConfirmThenFinish, MoveToBack }
fun rootBackFor(kind: DeviceKind): RootBack = if (kind.isTouch) RootBack.MoveToBack else RootBack.ConfirmThenFinish

/**
 * What happens to an address that is not the paired server's. On the TV it loads nowhere (there is
 * no browser to send it to, see [mayLoad]); on a phone or tablet a web link opens in the browser
 * (or the app that handles it). Only http(s) is ever handed out.
 */
fun opensOutside(kind: DeviceKind, serverUrl: String, url: String): Boolean =
    kind.isTouch && !mayLoad(serverUrl, url) && originOf(url) != null

/** Whether the native player and the phone-control receiver are this device's (a TV); a touch device plays in the web app. */
fun playsNatively(kind: DeviceKind): Boolean = !kind.isTouch

// ---- The web player on a touch device ----------------------------------------------------------------

/** What the page says about its own player: full screen (`active`) and playing. */
data class WebPlayerState(val active: Boolean = false, val playing: Boolean = false)

/** Longer than any real `web_player` message. */
private const val MAX_WEB_PLAYER_JSON = 512

/**
 * A page → shell `{"v":1,"kind":"web_player","active":bool,"playing":bool}` message (web-app's
 * webPlayerMessage): the web player went full screen or left it, started or stopped playing.
 * Null for anything else.
 */
fun parseWebPlayer(json: String): WebPlayerState? {
    if (json.length > MAX_WEB_PLAYER_JSON) return null
    val root = runCatching { StreamHubJson.parseToJsonElement(json) }.getOrNull() as? JsonObject ?: return null
    val v = (root["v"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull
    if (v != BRIDGE_VERSION.toLong() || (root["kind"] as? JsonPrimitive)?.takeIf { it.isString }?.content != "web_player") return null
    val active = (root["active"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: return null
    val playing = (root["playing"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull ?: return null
    return WebPlayerState(active, active && playing)
}

// ---- Safe areas ------------------------------------------------------------------------------------

/** The system bars and display cutout around the page, in CSS px (dp: the touch page's viewport is device-width). */
data class SafeArea(val top: Int, val right: Int, val bottom: Int, val left: Int)

/** Left, top, right and bottom in physical px. */
data class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    companion object { val ZERO = Bounds(0, 0, 0, 0) }
}

/** Where a touch device's WebView sits ([margins]) and what of the system bars is still under the page ([underBars]). */
data class PageFrame(val margins: Bounds, val underBars: Bounds)

/**
 * Outside the web player the WebView is inset by the system bars and the cutout, so nothing on a page
 * is drawn under the status bar; inside it the page fills the screen and is told the bars' size.
 * [imeBottom] is the keyboard's height when it is up: the page then ends above it.
 */
fun touchPageFrame(bars: Bounds, imeBottom: Int, inWebPlayer: Boolean): PageFrame =
    if (inWebPlayer) {
        PageFrame(Bounds(0, 0, 0, imeBottom), bars)
    } else {
        PageFrame(Bounds(bars.left, bars.top, bars.right, maxOf(bars.bottom, imeBottom)), Bounds.ZERO)
    }

/** [SafeArea] from window insets in physical px. While the keyboard is up the page is above it, so nothing is under its bottom edge. */
fun safeAreaCss(topPx: Int, rightPx: Int, bottomPx: Int, leftPx: Int, density: Float, imeVisible: Boolean): SafeArea {
    val d = if (density > 0f) density else 1f
    fun css(px: Int) = Math.round(px.coerceAtLeast(0) / d)
    return SafeArea(css(topPx), css(rightPx), if (imeVisible) 0 else css(bottomPx), css(leftPx))
}

/**
 * Sets `--shell-inset-{top,right,bottom,left}` on the page's root element. The web app's CSS reads
 * them before `env(safe-area-inset-*)` (which an Android WebView does not always report).
 */
fun safeAreaScript(area: SafeArea): String =
    "(function(){var s=document.documentElement.style;" +
        "s.setProperty('--shell-inset-top','${area.top}px');s.setProperty('--shell-inset-right','${area.right}px');" +
        "s.setProperty('--shell-inset-bottom','${area.bottom}px');s.setProperty('--shell-inset-left','${area.left}px')})()"

/** Pauses whatever the page plays: a touch device that leaves the app without picture-in-picture stops the picture. */
const val PAUSE_MEDIA_SCRIPT = "(function(){document.querySelectorAll('video,audio').forEach(function(m){try{m.pause()}catch(e){}})})()"

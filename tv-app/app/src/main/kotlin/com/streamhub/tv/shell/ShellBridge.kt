package com.streamhub.tv.shell

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import com.streamhub.tv.core.data.auth.WebTokenBroker
import com.streamhub.tv.core.data.model.PlaybackRequest
import com.streamhub.tv.feature.player.MiniPlayerCommand

/**
 * `window.StreamHubTV`: added with addJavascriptInterface before the first page loads, so the web app
 * finds it at document start. Calls arrive on a WebView thread; everything is checked here
 * ([parseShellPlay], WebTokenBroker) and then handed to the main thread. Nothing that arrives from
 * the page is trusted as an address: playback is resolved through the API by the TV itself.
 */
class ShellBridge(
    private val tokens: WebTokenBroker,
    private val capabilities: () -> String,
    /** Main thread. Whether the page that called is the paired server's (see [mayLoad]). */
    private val pageAllowed: () -> Boolean,
    private val onCast: (CastAction) -> Unit = {},
    private val onPlay: (ShellPlay) -> Unit,
    /** Main thread. A title got focus: what Play needs first is fetched ahead (see PlaybackPrewarm). */
    private val onPrepare: (PlaybackRequest) -> Unit = {},
    private val onSignedOut: (reason: String?) -> Unit,
    /** Main thread. A mini player bar button; true when a player in picture-in-picture took it. */
    private val onMiniPlayerCommand: (MiniPlayerCommand) -> Boolean = { false },
    /** Main thread. The page's microphone button: start or stop listening. */
    private val onVoiceCommand: (VoiceCommand) -> Unit = {},
    /** Main thread. What the page wants the picture-in-picture window to stay off (see PipLayout.kt). */
    private val onKeepClear: (KeepClearReport) -> Unit = {},
    /** Any thread. True while the TV runs the phone-control receiver natively (native browsing). */
    private val receiverNative: () -> Boolean = { false },
    /** Main thread. The page needs to be in front ("who": "Who's watching?") or no longer does. */
    private val onAttention: (kind: String, on: Boolean) -> Unit = { _, _ -> },
    /** Main thread. A native screen the page asks for: `tv_settings` or `phone_control`. */
    private val onOpenNative: (kind: String) -> Unit = {},
    /** Main thread. A phone or tablet's web player went full screen or left it, started or stopped (see [parseWebPlayer]). */
    private val onWebPlayer: (WebPlayerState) -> Unit = {},
) {
    private val main = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun play(json: String?): Boolean {
        val parsed = json?.let(::parseShellPlay) ?: ParsedPlay.Rejected("empty")
        if (parsed !is ParsedPlay.Ok) { Log.w(TAG, "play() refused: ${(parsed as ParsedPlay.Rejected).reason}"); return false }
        main.post { if (pageAllowed()) onPlay(parsed.play) }
        return true
    }

    /**
     * The page's title (or Continue Watching tile) got focus. Cheap and safe to call on every focus:
     * only `GET /playback/options` is fetched ahead, never a resolve (no stream lease, no counted play).
     */
    @JavascriptInterface
    fun prepare(json: String?): Boolean {
        val request = json?.let(::parseShellPrepare) ?: return false
        main.post { if (pageAllowed()) onPrepare(request) }
        return true
    }

    @JavascriptInterface
    fun signedOut(reason: String?) {
        val said = reason?.trim()?.take(300)?.filter { it >= ' ' }?.takeIf { it.isNotEmpty() }
        main.post { if (pageAllowed()) onSignedOut(said) }
    }

    /**
     * A `{"v":1,"kind":…}` message from the page: `mini_player_command`, the web app's mini player bar
     * (see [parseMiniPlayerCommand]), `voice_command`, its microphone button (see [parseVoiceCommand]), or
     * `keep_clear`, the page's rects for the picture-in-picture window to avoid (see [parseKeepClear]), or
     * `web_player`, a phone or tablet's own web player (see [parseWebPlayer]).
     * False when refused or of an unknown kind.
     */
    @JavascriptInterface
    fun message(json: String?): Boolean {
        if (json == null) { Log.w(TAG, "message() refused"); return false }
        parseMiniPlayerCommand(json)?.let { command ->
            main.post { if (pageAllowed()) onMiniPlayerCommand(command) }
            return true
        }
        parseVoiceCommand(json)?.let { command ->
            main.post { if (pageAllowed()) onVoiceCommand(command) }
            return true
        }
        parseWebPlayer(json)?.let { state ->
            main.post { if (pageAllowed()) onWebPlayer(state) }
            return true
        }
        parseKeepClear(json)?.let { report ->
            main.post { if (pageAllowed()) onKeepClear(report) }
            return true
        }
        Log.w(TAG, "message() refused")
        return false
    }

    @JavascriptInterface
    fun castState(): String = CastReceiver.snapshot()

    @JavascriptInterface
    fun castCommand(payload: String?): Boolean {
        val command = parseCastAction(payload) ?: return false
        main.post { if (pageAllowed()) onCast(command) }
        return true
    }

    /**
     * Whether the TV itself polls `/cast/receiver/sync` now (native browsing is showing). The web app's
     * receiver stands down while this is true, so one TV is one receiver.
     */
    @JavascriptInterface
    fun castReceiverNative(): Boolean = receiverNative()

    /** The page asks to be shown over native browsing (`who`), or says it is done (`on` false). */
    @JavascriptInterface
    fun attention(kind: String?, on: Boolean) {
        val k = kind?.takeIf { it in ATTENTION_KINDS } ?: return
        main.post { if (pageAllowed()) onAttention(k, on) }
    }

    /** Opens a native screen of the TV's own: `tv_settings` (incl. "Native browsing") or `phone_control`. */
    @JavascriptInterface
    fun openNative(kind: String?): Boolean {
        val k = kind?.takeIf { it in NATIVE_SCREENS } ?: return false
        main.post { if (pageAllowed()) onOpenNative(k) }
        return true
    }

    @JavascriptInterface
    fun capabilities(): String = capabilities.invoke()

    /** The answer to `window.streamhubShell.token(id, …)`; only ids the TV issued are taken. */
    @JavascriptInterface
    fun deliverToken(id: String?, json: String?) {
        if (id == null || id.length != 32) return
        tokens.deliver(id, json)
    }

    companion object {
        const val NAME = "StreamHubTV"
        private const val TAG = "StreamHubShell"
        /** Reasons the page may ask to be in front of native browsing. */
        val ATTENTION_KINDS = setOf("who", "gate")
        val NATIVE_SCREENS = setOf("tv_settings", "phone_control")
    }
}

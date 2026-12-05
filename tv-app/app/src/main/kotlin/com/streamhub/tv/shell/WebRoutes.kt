package com.streamhub.tv.shell

import com.streamhub.tv.core.data.api.StreamHubJson
import kotlinx.serialization.json.JsonPrimitive

/**
 * A screen native browsing does not have yet, shown by the web app at its route. Only a path of the
 * web app itself: it starts with one `/`, has no scheme, host, backslash or control character.
 */
fun validWebRoute(route: String): Boolean =
    route.length in 1..512 && route.startsWith("/") && !route.startsWith("//") && route.none { it == '\\' || it.code < 0x20 || it.code == 0x7f }

/**
 * Moves the already loaded web app to [route] without reloading it: a new history entry the way
 * react-router writes one (`{usr, key, idx}`) and a `popstate`, which its BrowserRouter follows. The
 * script answers the path it was on before (`pathname + search`): Back that returns there leaves the
 * web app for native browsing again.
 */
fun openRouteScript(route: String): String {
    require(validWebRoute(route))
    val r = StreamHubJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(route))
    return "(function(r){var b=location.pathname+location.search;if(b===r)return b;var s=history.state||{};" +
        "var i=(typeof s.idx==='number'?s.idx:0)+1;history.pushState({usr:null,key:Math.random().toString(36).slice(2,10),idx:i},'',r);" +
        "window.dispatchEvent(new PopStateEvent('popstate',{state:history.state}));return b})($r)"
}

/** Where the web app is: `pathname + search`. */
const val CURRENT_ROUTE_SCRIPT = "(function(){return location.pathname+location.search})()"

/** Whether the web app has installed what the shell calls (`window.streamhubShell.token`). */
const val SHELL_API_READY_SCRIPT = "(function(){var s=window.streamhubShell;return !!(s&&typeof s.token==='function')})()"

/** A JSON string answer from evaluateJavascript (not ShellProtocol's jsString, which encodes one), decoded; null for anything else. */
fun jsAnswer(answer: String?): String? = runCatching {
    (StreamHubJson.parseToJsonElement(answer ?: return null) as? JsonPrimitive)?.takeIf { it.isString }?.content
}.getOrNull()

/**
 * The web app over native browsing: shown at [route], left again when Back returns to [base] or the
 * web app has nothing left to go back to. [attention] is a reason the web app asked to be in front
 * (`who`: "Who's watching?"), which ends when it says so.
 */
data class WebOverlay(val route: String, val base: String?, val attention: String? = null)

/** After a Back the web app handled: whether to return to native browsing. */
fun overlayDone(overlay: WebOverlay, outcome: BackOutcome, now: String?): Boolean =
    overlay.attention == null && (outcome == BackOutcome.Exit || (overlay.base != null && now == overlay.base && overlay.route != overlay.base))

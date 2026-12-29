package com.streamhub.tv.shell

import com.streamhub.tv.feature.browse.Dest

/**
 * The name a crash report gives the web app's screen at [route]: `web:` and the route's first word
 * (`web:title`, `web:requests`, `web:home`). Never the rest of the route: that names a title or a person.
 */
fun webScreenName(route: String?): String {
    val first = route.orEmpty().substringBefore('?').trim('/').substringBefore('/')
    val word = first.takeIf { it.isNotEmpty() && it.length <= 24 && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }
    return "web:" + (word ?: if (first.isEmpty()) "home" else "other")
}

/**
 * Which of Android's reasons for an app's ending (ApplicationExitInfo.reason) are worth a report, and
 * under which name. A Java crash is not: the app's own handler already wrote that one, with its stack.
 * Memory running out counts only when the app was in front ([inFront]): Android ends apps in the
 * background all the time and nobody sees it.
 */
fun exitReasonToReport(reason: Int, inFront: Boolean): String? = when (reason) {
    5 -> "CRASH_NATIVE"            // ApplicationExitInfo.REASON_CRASH_NATIVE
    6 -> "ANR"                     // REASON_ANR
    7 -> "INITIALIZATION_FAILURE"  // REASON_INITIALIZATION_FAILURE
    3 -> if (inFront) "LOW_MEMORY" else null   // REASON_LOW_MEMORY
    9 -> if (inFront) "EXCESSIVE_RESOURCE_USAGE" else null // REASON_EXCESSIVE_RESOURCE_USAGE
    else -> null
}

/**
 * The name a crash report gives a native screen: `native:` and the kind of screen, never which title
 * or person. Written out word by word: a name taken from the class would be whatever letter the
 * release build renamed the class to.
 */
fun nativeScreenName(dest: Dest): String = "native:" + when (dest) {
    is Dest.Home -> "Home"
    is Dest.Title -> "Title"
    is Dest.Person -> "Person"
    is Dest.Library -> "Library"
    Dest.Search -> "Search"
    Dest.Live -> "Live"
    Dest.Sports -> "Sports"
    Dest.Recordings -> "Recordings"
    is Dest.Settings -> "Settings"
    is Dest.MyList -> "MyList"
    is Dest.Requests -> "Requests"
}

/**
 * Whether an ending Android remembers ([atMs]) is reported now. Not one already reported
 * ([reportedUpToMs]). Not one from before this build was installed ([installedAtMs]) either: Android
 * does not say which build ended, and the report would name this one. After an update, the first
 * start sent the old build's endings as "exit in" the new version.
 */
fun exitIsThisBuilds(atMs: Long, reportedUpToMs: Long, installedAtMs: Long): Boolean = atMs > reportedUpToMs && atMs >= installedAtMs

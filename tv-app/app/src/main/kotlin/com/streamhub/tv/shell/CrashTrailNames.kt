package com.streamhub.tv.shell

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

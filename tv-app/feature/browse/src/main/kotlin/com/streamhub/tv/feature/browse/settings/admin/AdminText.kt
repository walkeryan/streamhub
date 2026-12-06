package com.streamhub.tv.feature.browse.settings.admin

import com.streamhub.tv.core.data.model.AccessLimits
import com.streamhub.tv.core.data.model.AdminUser
import com.streamhub.tv.core.data.model.AuditEntry
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.net.URI
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/*
 * The words of Users and Sources, as web-app/src/lib/people.ts and Sources.tsx put them, so the TV
 * and the web read the same.
 */

/** One permission as the Users screen names it. */
data class PermissionItem(val id: String, val label: String, val hint: String)
data class PermissionGroup(val title: String, val items: List<PermissionItem>)

/** Every permission the server checks, in the web's order and words (PERMISSION_GROUPS). */
val PERMISSION_GROUPS = listOf(
    PermissionGroup("Watching", listOf(
        PermissionItem("watch.library", "Library", "Movies and shows from your own library"),
        PermissionItem("watch.vod", "On demand", "Movies and series from IPTV sources"),
        PermissionItem("watch.live", "Live TV", "Channels, the guide and sports"),
        PermissionItem("watch.adult", "Adult titles", "Still locked behind their own PIN"),
    )),
    PermissionGroup("Watching together", listOf(
        PermissionItem("rooms.join", "Join watch rooms", "Watch along when invited"),
        PermissionItem("rooms.create", "Start watch rooms", "Invite others to watch along"),
    )),
    PermissionGroup("Recordings", listOf(
        PermissionItem("recordings.view", "Watch recordings", "Play what has been recorded"),
        PermissionItem("recordings.schedule", "Schedule recordings", "Record programmes and set rules"),
    )),
    PermissionGroup("Requests", listOf(
        PermissionItem("requests.create", "Request titles", "Ask for movies and shows no source has"),
        PermissionItem("requests.auto_approve", "Requests skip approval", "What they ask for is sent straight away"),
        PermissionItem("requests.approve", "Approve requests", "Decide other people's requests"),
    )),
    PermissionGroup("Access", listOf(
        PermissionItem("remote.access", "Away from home", "Use StreamHub outside the home network"),
        PermissionItem("users.invite", "Invite people", "Create invite links, for roles no wider than their own"),
    )),
    PermissionGroup("Managing", listOf(
        PermissionItem("users.manage", "Manage users", "This screen: people, roles, devices"),
        PermissionItem("sources.manage", "Manage sources", "Add, sync and remove sources"),
        PermissionItem("system.manage", "Manage the server", "Settings, stream recovery, parental policy"),
    )),
)
val PERMISSION_COUNT = PERMISSION_GROUPS.sumOf { it.items.size }

val MOVIE_RATINGS = listOf("G", "PG", "PG-13", "R", "NC-17")
val TV_RATINGS = listOf("TV-Y", "TV-Y7", "TV-G", "TV-PG", "TV-14", "TV-MA")
val STREAM_CHOICES = listOf(1, 2, 3, 4, 6)
/** The most live TV streams the web's stepper goes to. */
const val IPTV_MAX = 20

/** What a new role starts with (the web's NEW_ROLE). */
val NEW_ROLE_PERMISSIONS = listOf("watch.library", "watch.vod", "watch.live", "rooms.join", "requests.create")

fun limitsSummary(l: AccessLimits): String {
    val parts = mutableListOf(l.maxStreams?.let { "$it stream${if (it > 1) "s" else ""} at once" } ?: "Any number of streams")
    if (l.ratingCeilingMovie != null || l.ratingCeilingTv != null) parts += "up to ${listOfNotNull(l.ratingCeilingMovie, l.ratingCeilingTv).joinToString(" / ")}"
    if (!l.allowUnrated) parts += "unrated hidden"
    if (!l.iptv) parts += "live TV off"
    else l.maxIptvStreams?.let { parts += "$it live TV stream${if (it > 1) "s" else ""}" }
    return parts.joinToString(" · ")
}

private fun parseInstant(iso: String?): Instant? = iso?.let { runCatching { Instant.parse(it) }.getOrNull() ?: runCatching { java.time.OffsetDateTime.parse(it).toInstant() }.getOrNull() }

/** "5 min ago", "3 h ago", "yesterday", then the date. Null reads as never. */
fun ago(iso: String?, now: Long = System.currentTimeMillis()): String {
    val at = parseInstant(iso) ?: return "never"
    val minutes = (now - at.toEpochMilli()) / 60_000
    return when {
        minutes < 2 -> "just now"
        minutes < 60 -> "$minutes min ago"
        minutes < 60 * 24 -> "${minutes / 60} h ago"
        minutes < 60 * 48 -> "yesterday"
        else -> DateTimeFormatter.ofPattern(if (minutes > 60 * 24 * 300) "d MMM yyyy" else "d MMM", Locale.getDefault()).withZone(ZoneId.systemDefault()).format(at)
    }
}

/** "5 Dec 2026, 14:30": an invite's expiry. */
fun dateTime(iso: String?): String = parseInstant(iso)?.let {
    DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.getDefault()).withZone(ZoneId.systemDefault()).format(it)
} ?: ""

/** Whether [iso] is still ahead. */
fun isFuture(iso: String?, now: Long = System.currentTimeMillis()): Boolean = (parseInstant(iso)?.toEpochMilli() ?: 0) > now

val SIGN_IN = mapOf("google" to "Google", "plex" to "Plex", "password" to "Password", "managed" to "Managed")
/** The sign-in methods in the order the web lists them. */
val METHODS = listOf("google", "plex", "password")

/** "Google sign-in", "Google + Plex sign-in"; someone with no sign-in of their own is "Managed". */
fun signInSummary(u: AdminUser): String {
    val held = u.signInMethods
    return "${if (held.isNotEmpty()) held.joinToString(" + ") { SIGN_IN[it] ?: it } else SIGN_IN[u.kind] ?: u.kind} sign-in"
}

val STATUS = mapOf("active" to "Active", "pending" to "Waiting for approval", "suspended" to "Suspended")
val DEVICE_KIND = mapOf("browser" to "Browser", "tv" to "TV", "api" to "App")

/** A name for a device that was never given one, from what its browser says it is. */
fun deviceName(label: String?, kind: String, agent: String?): String {
    label?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val a = agent.orEmpty()
    val system = when {
        "iPhone" in a -> "iPhone"
        "iPad" in a -> "iPad"
        "Android" in a -> "Android"
        "Mac OS X" in a || "Macintosh" in a -> "Mac"
        "Windows" in a -> "Windows"
        "Linux" in a -> "Linux"
        else -> ""
    }
    val what = when (kind) { "tv" -> "TV"; "api" -> "App"; else -> "Browser" }
    return if (system.isNotEmpty()) "$what on $system" else what
}

/** Which kind someone's secret is, or null when they have none (an older hub says only has_pin and pin_arrows). */
fun kindOf(u: AdminUser): String? = if (!u.hasPin) null else u.pinKind ?: if (u.pinArrows != null) "arrows" else "pin"

val SECRET_NOUN = mapOf("pin" to "PIN", "arrows" to "arrow pattern", "password" to "password")
const val PASSWORD_MIN = 6
const val PASSWORD_MAX = 64

/** How someone signs in, as one line: "Signs in with a password". */
fun signsInWith(u: AdminUser): String = when (kindOf(u)) {
    "password" -> "Signs in with a password"
    "arrows" -> "Signs in with an arrow pattern${u.pinArrows?.let { " of $it arrows" } ?: ""}"
    "pin" -> "Signs in with a number PIN"
    else -> "No PIN"
}

private fun said(e: AuditEntry, key: String): String? = (e.detail[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

/** One line of the audit log in words; an action this build does not know is shown by its name. */
fun auditLine(e: AuditEntry, roleName: (String) -> String): String {
    val who = e.actorName ?: "Someone"
    val whom = e.targetName ?: said(e, "display_name") ?: "a user"
    val role = said(e, "role_id") ?: said(e, "after")
    val asRole = role?.let { " as ${roleName(it)}" }.orEmpty()
    val method = SIGN_IN[said(e, "method").orEmpty()] ?: "a"
    val ofOther = if (e.targetName != null && e.targetName != who) e.targetName else null
    return when (e.action) {
        "user.signup" -> "$whom signed in for the first time and asked to join"
        "user.approve" -> "$who approved $whom$asRole"
        "user.deny" -> "$who declined $whom"
        "user.create" -> "$who added $whom$asRole"
        "user.invite_accept" -> "$whom joined with an invite$asRole"
        "user.role_change" -> "$who changed $whom's role${role?.let { " to ${roleName(it)}" }.orEmpty()}"
        "user.access_change" -> "$who changed $whom's permissions or limits"
        "user.rename" -> "$who renamed ${said(e, "before") ?: "someone"} to ${said(e, "after") ?: whom}"
        "user.update" -> "$who edited $whom"
        "user.suspend" -> "$who suspended $whom"
        "user.reinstate" -> "$who reinstated $whom"
        "user.remove" -> "$who removed $whom"
        "user.pin_set" -> "$who set a PIN for $whom"
        "user.pin_clear" -> "$who cleared $whom's PIN"
        "user.signin_link" -> "$whom linked $method sign-in"
        "user.signin_unlink" -> "$who removed $method sign-in${ofOther?.let { " from $it" }.orEmpty()}"
        "user.password_set" -> "$whom chose a password"
        "user.password_change" -> "$whom changed their password"
        "user.password_reset" -> "$who reset $whom's password and made a setup link"
        "user.plex_friend_accept" -> "$whom joined through Plex, as someone the Plex server is shared with"
        "auth.lockout" -> "Too many wrong sign-in attempts${e.targetName?.let { " for $it" } ?: if (said(e, "scope") == "address") " from one address" else ""}: locked for a while"
        "session.refresh_reuse" -> "A device of $whom was signed out: an old sign-in token was used again"
        "role.create" -> "$who created the role ${said(e, "name") ?: role?.let(roleName).orEmpty()}".trim()
        "role.update" -> "$who edited the role ${role?.let(roleName).orEmpty()}".trim()
        "role.delete" -> "$who deleted the role ${said(e, "name").orEmpty()}".trim()
        "invite.create" -> "$who created an invite${role?.let { " for ${roleName(it)}" }.orEmpty()}"
        "invite.revoke" -> "$who revoked an invite${role?.let { " for ${roleName(it)}" }.orEmpty()}"
        "session.revoke" -> "$who signed out a device${ofOther?.let { " of $it" }.orEmpty()}"
        "session.shared_device" -> "$who ${if ((e.detail["shared_device"] as? JsonPrimitive)?.booleanOrNull == true) "marked a device as shared" else "made a device personal again"}"
        else -> "$who: ${e.action}${e.targetName?.let { " ($it)" }.orEmpty()}"
    }
}

private val SENSITIVE = Regex("user|pass|token|key|secret|auth", RegexOption.IGNORE_CASE)

/** Credentials never appear on screen: no user info in the address, and sensitive query values masked (shown as dots, not percent-escaped). */
fun redactUrl(u: String): String = runCatching {
    val uri = URI(u)
    if (uri.scheme == null || uri.host == null) error("not absolute")
    val query = uri.rawQuery?.split('&')?.joinToString("&") { part ->
        val key = URLDecoder.decode(part.substringBefore('='), "UTF-8")
        if (SENSITIVE.containsMatchIn(key)) "${part.substringBefore('=')}=•••" else part
    }
    val port = if (uri.port >= 0) ":${uri.port}" else ""
    val path = uri.rawPath?.ifEmpty { "/" } ?: "/"
    "${uri.scheme}://${uri.host}$port$path${query?.let { "?$it" }.orEmpty()}${uri.rawFragment?.let { "#$it" }.orEmpty()}"
}.getOrElse { u.replace(Regex("//[^@/]*@"), "//") }

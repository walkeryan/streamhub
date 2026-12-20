package com.streamhub.tv.googletv

import com.streamhub.tv.shell.validId
import java.io.ByteArrayOutputStream

/**
 * A `streamhub://` link, from the Watch Next row, Google Assistant or another app:
 *
 * - `streamhub://title/<hub id>` opens the title's page;
 * - `streamhub://play/<hub id>` plays it, from where the person left off;
 * - anything else of the scheme (another host, no id, a malformed one) opens Home.
 *
 * The hub id is one percent-encoded path segment (`streamhub://play/lib%3Aplex-1%3A4711` or, as
 * [deepLink] writes it, `streamhub://play/lib:plex-1:4711`). It is checked like an id the web app's
 * bridge hands over ([validId]) and is only ever passed to the API, never used as an address.
 */
sealed interface DeepLink {
    data class Title(val id: String) : DeepLink
    data class Play(val id: String) : DeepLink
    data object Home : DeepLink
}

const val DEEP_LINK_SCHEME = "streamhub"

/** The link [parseDeepLink] reads back: [play] true plays [id], false opens its page. */
fun deepLink(id: String, play: Boolean): String {
    require(validId(id)) { "not a hub id" }
    return "$DEEP_LINK_SCHEME://${if (play) "play" else "title"}/${percentEncode(id, keep = ":")}"
}

/**
 * Reads [link]. Null when it is not a `streamhub:` link at all (a plain launch carries none);
 * [DeepLink.Home] when it is one but names nothing this app knows.
 */
fun parseDeepLink(link: String?): DeepLink? {
    if (link == null) return null
    val colon = link.indexOf(':')
    if (colon <= 0 || !link.substring(0, colon).equals(DEEP_LINK_SCHEME, ignoreCase = true)) return null
    if (link.length > MAX_LINK) return DeepLink.Home
    val rest = link.substring(colon + 1)
    if (!rest.startsWith("//")) return DeepLink.Home
    // A query or a fragment adds nothing a link of ours needs.
    val target = rest.substring(2).substringBefore('#').substringBefore('?')
    val slash = target.indexOf('/')
    if (slash <= 0) return DeepLink.Home
    val host = target.substring(0, slash).lowercase()
    val segment = target.substring(slash + 1)
    // Exactly one segment: a `/` inside an id travels as %2F.
    if (segment.isEmpty() || '/' in segment) return DeepLink.Home
    val id = percentDecode(segment)?.takeIf(::validId) ?: return DeepLink.Home
    return when (host) {
        "title" -> DeepLink.Title(id)
        "play" -> DeepLink.Play(id)
        else -> DeepLink.Home
    }
}

/** The web app's page of a title (`/title/:id`), for when it, not native browsing, is the screen. */
fun webTitleRoute(id: String): String = "/title/" + percentEncode(id)

/** Percent-encodes [value] as UTF-8, keeping RFC 3986's unreserved characters and those in [keep]. */
internal fun percentEncode(value: String, keep: String = ""): String = buildString {
    for (b in value.toByteArray(Charsets.UTF_8)) {
        val c = (b.toInt() and 0xff).toChar()
        if (c.isLetterOrDigit() && c.code < 0x80 || c in "-._~" || c in keep) append(c)
        else append('%').append(HEX[c.code shr 4]).append(HEX[c.code and 0xf])
    }
}

/** Undoes [percentEncode]; null for a `%` not followed by two hex digits or bytes that are not UTF-8. */
internal fun percentDecode(value: String): String? {
    val out = ByteArrayOutputStream(value.length)
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '%') {
            if (i + 2 >= value.length) return null
            val hi = Character.digit(value[i + 1], 16)
            val lo = Character.digit(value[i + 2], 16)
            if (hi < 0 || lo < 0) return null
            out.write(hi * 16 + lo)
            i += 3
        } else {
            out.write(c.toString().toByteArray(Charsets.UTF_8))
            i++
        }
    }
    val bytes = out.toByteArray()
    val decoder = Charsets.UTF_8.newDecoder()
    return runCatching { decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }.getOrNull()
}

private const val HEX = "0123456789ABCDEF"
private const val MAX_LINK = 2048

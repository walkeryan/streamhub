package com.streamhub.tv.googletv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** `streamhub://` links: what opens a title, what plays it, and that everything else opens Home. */
class DeepLinksTest {
    @Test fun titleAndPlayLinksNameTheirHubId() {
        assertEquals(DeepLink.Title("tmdb:movie:603"), parseDeepLink("streamhub://title/tmdb:movie:603"))
        assertEquals(DeepLink.Play("lib:plex-1:4711"), parseDeepLink("streamhub://play/lib:plex-1:4711"))
        assertEquals("the scheme and host are case-insensitive", DeepLink.Play("rec:42"), parseDeepLink("StreamHub://PLAY/rec:42"))
    }

    @Test fun anIdIsOnePercentEncodedSegment() {
        assertEquals(DeepLink.Title("lib:plex-1:4711"), parseDeepLink("streamhub://title/lib%3Aplex-1%3A4711"))
        assertEquals("a slash inside an id travels encoded", DeepLink.Play("lib:jf/1:ab"), parseDeepLink("streamhub://play/lib:jf%2F1:a%62"))
        assertEquals("a query or fragment is ignored", DeepLink.Play("tmdb:tv:1"), parseDeepLink("streamhub://play/tmdb:tv:1?from=launcher#x"))
    }

    @Test fun whatThisAppWritesItReadsBack() {
        for (id in listOf("tmdb:movie:603", "lib:plex-1:4711", "lib:jf/1:a?b#c", "x:100%")) {
            assertEquals(DeepLink.Play(id), parseDeepLink(deepLink(id, play = true)))
            assertEquals(DeepLink.Title(id), parseDeepLink(deepLink(id, play = false)))
        }
        assertEquals("streamhub://play/lib:plex-1:4711", deepLink("lib:plex-1:4711", play = true))
    }

    @Test fun unknownOrMalformedLinksOpenHome() {
        listOf(
            "streamhub://",
            "streamhub:title/tmdb:movie:1",
            "streamhub://title",
            "streamhub://title/",
            "streamhub://title/a/b",
            "streamhub://settings/tmdb:movie:1",
            "streamhub://play/%zz",
            "streamhub://play/%4",
            "streamhub://play/%C3%28",
            "streamhub://play/a%20b%0A",
            "streamhub://play/" + "x".repeat(600),
            "streamhub://play/" + "x".repeat(3000),
        ).forEach { assertEquals(it, DeepLink.Home, parseDeepLink(it)) }
    }

    @Test fun otherLinksAreNotOurs() {
        assertNull(parseDeepLink(null))
        assertNull(parseDeepLink("https://example.com/title/tmdb:movie:1"))
        assertNull(parseDeepLink("streamhubx://play/tmdb:movie:1"))
        assertNull(parseDeepLink("no scheme"))
    }

    @Test fun theWebAppsTitleRouteEncodesTheId() {
        assertEquals("/title/lib%3Aplex-1%3A4711", webTitleRoute("lib:plex-1:4711"))
        assertEquals("/title/a%2Fb%3Fc", webTitleRoute("a/b?c"))
    }
}

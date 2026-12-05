package com.streamhub.tv.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules around native browsing: its default, which web routes it may open, when Back returns to it. */
class NativeBrowseRulesTest {
    @Test fun nativeBrowsingIsOnByDefaultOnlyForANewInstall() {
        assertTrue(nativeBrowseDefault(hasServer = false))
        assertFalse(nativeBrowseDefault(hasServer = true))
    }

    @Test fun onlyTheWebAppsOwnPathsCanBeOpened() {
        assertTrue(validWebRoute("/search"))
        assertTrue(validWebRoute("/settings?tab=profiles"))
        assertFalse(validWebRoute("//evil.example/x"))
        assertFalse(validWebRoute("https://evil.example"))
        assertFalse(validWebRoute("/a\\b"))
        assertFalse(validWebRoute("/a\nb"))
        assertFalse(validWebRoute(""))
    }

    @Test fun theRouteIsPassedAsAJsonString() {
        val script = openRouteScript("/search?q=\"x')")
        assertTrue(script.endsWith("""("/search?q=\"x')")"""))
    }

    @Test fun jsAnswersAreDecodedOnlyWhenTheyAreStrings() {
        assertEquals("/live", jsAnswer("\"/live\""))
        assertNull(jsAnswer("true"))
        assertNull(jsAnswer(null))
        assertNull(jsAnswer("not json"))
    }

    @Test fun backReturnsToNativeBrowsingWhenTheWebAppIsBackWhereItStarted() {
        val overlay = WebOverlay("/search", "/")
        assertFalse(overlayDone(overlay, BackOutcome.Consumed, "/search"))
        assertTrue(overlayDone(overlay, BackOutcome.Consumed, "/"))
        assertTrue(overlayDone(overlay, BackOutcome.Exit, "/search"))
        // While the web app asks to stay in front ("Who's watching?") Back stays there.
        assertFalse(overlayDone(overlay.copy(attention = "who"), BackOutcome.Exit, "/"))
    }
}

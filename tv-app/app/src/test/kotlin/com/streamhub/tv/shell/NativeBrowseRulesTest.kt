package com.streamhub.tv.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules around native browsing: its default, which web routes it may open, when Back returns to it. */
class NativeBrowseRulesTest {
    @Test fun nativeBrowsingIsOnForEveryTvUnlessThePersonTurnedItOff() {
        // A new install, and an existing one that never stored the setting.
        assertTrue(nativeBrowseOn(stored = null, explicit = false))
        // 1.7 stored off by itself for installs that already had a server: those browse natively now.
        assertTrue(nativeBrowseOn(stored = false, explicit = false))
        assertTrue(nativeBrowseOn(stored = true, explicit = false))
        // A choice made in TV settings stands.
        assertFalse(nativeBrowseOn(stored = false, explicit = true))
        assertTrue(nativeBrowseOn(stored = true, explicit = true))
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

    @Test fun phoneControlIsOnUnlessThePersonTurnedItOffHere() {
        assertTrue(phoneControlOn(stored = null, explicit = false))
        // A value stored before 1.13.1 was written without anyone choosing it.
        assertTrue(phoneControlOn(stored = false, explicit = false))
        assertTrue(phoneControlOn(stored = true, explicit = true))
        org.junit.Assert.assertFalse(phoneControlOn(stored = false, explicit = true))
    }
}

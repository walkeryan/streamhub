package com.streamhub.tv.core.data.repo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Try again" after a failed Play, and what is kept for Play, belong to the person who pressed it. */
class RetryOwnerTest {
    private val amy = CatalogScope("http://hub/api/v1", "amy", listOf("en"))
    private val barry = CatalogScope("http://hub/api/v1", "barry", listOf("en"))

    @Test fun aPlainPlayIsRetriedOnlyForThePersonWhoPressedIt() {
        // submit() drops an attempt whose owner is not the person watching. A plain Play had no owner at
        // all, so after a switch in the web app "Try again" played Amy's title as Barry.
        assertEquals(amy, retryOwner(expectedOwner = null, pressedBy = amy))
        assertEquals("an attempt that was already bound keeps its owner", barry, retryOwner(expectedOwner = barry, pressedBy = amy))
    }

    @Test fun afterASwitchOnlyTheNewPersonsOwnThingsAreKept() {
        assertTrue(keptFor(owner = barry, now = barry))
        assertFalse(keptFor(owner = amy, now = barry))
        assertFalse("nobody's: not kept", keptFor(owner = null, now = barry))
        assertFalse(keptFor(owner = amy, now = null))
    }
}

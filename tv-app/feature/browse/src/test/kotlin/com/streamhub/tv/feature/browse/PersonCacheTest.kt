package com.streamhub.tv.feature.browse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** What native browsing keeps in memory belongs to one person; nobody else is ever shown it. */
class PersonCacheTest {
    private val home = Fixtures.home
    private val film = Fixtures.detail("lib:movie:1")

    @Test fun whatWasReadIsKeptForTheSamePerson() {
        val cache = PersonCache()
        val asked = cache.enter("hub|amy")
        cache.putHome(asked, home); cache.putTitle(asked, film)
        assertEquals(asked, cache.enter("hub|amy"))
        assertSame(home, cache.home())
        assertSame(film, cache.title("lib:movie:1"))
    }

    @Test fun aSwitchDropsEverythingAtOnceBeforeAnyRequest() {
        val cache = PersonCache()
        val asked = cache.enter("hub|amy")
        cache.putHome(asked, home); cache.putTitle(asked, film)
        // Barry starts watching. No request has been made for him yet, and a new Home is about to be drawn.
        cache.forget()
        assertNull("Amy's Home must not be Barry's first frame", cache.home())
        assertNull(cache.title("lib:movie:1"))
    }

    @Test fun theNextRequestForSomeoneElseDropsEverythingToo() {
        val cache = PersonCache()
        var told = 0
        val asked = cache.enter("hub|amy")
        cache.putHome(asked, home); cache.putTitle(asked, film)
        cache.enter("hub|barry") { told++ }
        assertNull(cache.home())
        assertNull(cache.title("lib:movie:1"))
        assertEquals(1, told)
    }

    @Test fun anAnswerAskedForThePersonBeforeIsNotKept() {
        val cache = PersonCache()
        val amys = cache.enter("hub|amy")
        // The switch happens while Amy's requests are still on their way.
        cache.forget()
        val barrys = cache.enter("hub|barry")
        cache.putHome(amys, home); cache.putTitle(amys, film)
        assertNull(cache.home())
        assertNull(cache.title("lib:movie:1"))
        // Barry's own answers are kept.
        cache.putHome(barrys, home)
        assertSame(home, cache.home())
    }

    @Test fun progressChangedReadsAgainForTheSamePerson() {
        val cache = PersonCache()
        val asked = cache.enter("hub|amy")
        cache.putHome(asked, home); cache.putTitle(asked, film)
        cache.clear()
        assertNull(cache.home())
        // Still Amy: an answer asked before the clear is hers and is kept.
        cache.putHome(asked, home)
        assertSame(home, cache.home())
    }
}

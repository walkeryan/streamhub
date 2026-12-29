package com.streamhub.tv.shell

import com.streamhub.tv.feature.browse.BrowsePeople
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/** The stored session names someone else: browsing starts again and what was kept for the person before goes. */
class PersonChangeTest {
    private val people = BrowsePeople()
    private val done = mutableListOf<String>()
    private val change = PersonChange(people, forgetBrowsing = { done += "forget" }, after = { done += "after" })

    @Test fun anotherPersonGetsNewScreensAndNothingKeptForTheLastOne() {
        change.watching("hub|amy")
        val amys = people.session
        assertEquals("the first person known keeps what is open, and there is nothing to forget", emptyList<String>(), done)
        change.watching("hub|barry")
        assertNotSame(amys, people.session)
        assertEquals("hub|barry", people.session.person)
        // Forgotten first: the new screens must not start from what was read for Amy.
        assertEquals(listOf("forget", "after"), done)
    }

    @Test fun theSamePersonOrNobodyChangesNothing() {
        change.watching("hub|amy")
        val amys = people.session
        change.watching("hub|amy")
        change.watching(null)
        assertSame(amys, people.session)
        assertEquals(emptyList<String>(), done)
    }

    @Test fun theSamePersonOnAnotherServerIsSomeoneElse() {
        change.watching("hub|amy")
        change.watching("other|amy")
        assertEquals(listOf("forget", "after"), done)
    }
}

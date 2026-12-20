package com.streamhub.tv.feature.browse

import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.RequestStates
import com.streamhub.tv.core.data.model.SourceBadge
import com.streamhub.tv.core.data.model.SourceType
import com.streamhub.tv.core.data.model.Tile
import com.streamhub.tv.core.data.model.TitleDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** A title no source has must not offer Play: the page offers Request, or says why there is nothing to press. */
class TitlePlayTargetTest {
    private val plex = SourceBadge("s1", SourceType.PLEX, "Plex", playableInApp = true)
    private val elsewhere = SourceBadge("s2", SourceType.STREAMING_SERVICE, "Elsewhere", playableInApp = false)
    private fun film(sources: List<SourceBadge> = emptyList(), state: String? = null, requestable: Boolean = false) =
        TitleDetail(id = "tmdb:movie:1", kind = MediaKind.MOVIE, title = "Film", sources = sources, requestState = state, requestable = requestable)

    @Test fun `a film in the library plays`() {
        assertEquals("Play", playTarget(film(listOf(plex)), emptyList())?.label)
        assertNull(unavailableNote(film(listOf(plex))))
    }

    @Test fun `a film no source has offers no Play`() {
        assertNull(playTarget(film(requestable = true), emptyList()))
        assertNull(playTarget(film(listOf(elsewhere), requestable = true), emptyList()))
        assertEquals("Not available from your sources.", unavailableNote(film(requestable = true)))
    }

    @Test fun `a library item with its own id still plays`() {
        assertNotNull(playTarget(TitleDetail(id = "plex:42", kind = MediaKind.EPISODE, title = "Pilot"), emptyList()))
    }

    @Test fun `a series plays its next episode and has none without episodes`() {
        val show = TitleDetail(id = "tmdb:tv:2", kind = MediaKind.SHOW, title = "Show", requestable = true)
        assertNull(playTarget(show, emptyList()))
        val episode = Tile(id = "e1", kind = MediaKind.EPISODE, title = "Pilot", seasonNumber = 1, episodeNumber = 1)
        assertEquals("Play S1 E1", playTarget(show, listOf(episode))?.label)
    }

    @Test fun `the request button and the note follow the request`() {
        assertEquals("Request", requestLabel(null))
        assertEquals("Request again", requestLabel(RequestStates.DECLINED))
        assertEquals("Request again", requestLabel(RequestStates.FAILED))
        assertEquals("Request: Requested", unavailableNote(film(state = RequestStates.PENDING_APPROVAL)))
    }
}

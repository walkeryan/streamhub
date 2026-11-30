package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.model.CastMember
import com.streamhub.tv.core.data.model.Channel
import com.streamhub.tv.core.data.model.MediaKind
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode
import com.streamhub.tv.core.data.model.PlaybackShow
import com.streamhub.tv.core.data.model.Programme
import com.streamhub.tv.core.data.model.TitleDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

/** Fictional titles, people and channels only. */
class AboutCardModelTest {
    private val film = PlaybackDescriptor(id = "lib:s1:42", mode = PlaybackMode.DIRECT, url = "http://hub.test/stream/a", title = "The Long Film", subtitle = "2019", poster = "http://hub.test/img/film.jpg", durationMs = 6_780_000, variantId = "lib:s1:42")
    private val filmDetail = TitleDetail(
        id = "lib:s1:42", kind = MediaKind.MOVIE, title = "The Long Film", year = 2019, poster = "http://hub.test/img/film-art.jpg",
        overview = " A lighthouse keeper finds a map. ", genres = listOf("Drama", "Mystery", "Adventure", "Family"), runtimeMin = 112,
        cast = listOf("Ada Lin", "Bo Park", " ", "Cy Reed", "Dee Moss", "Eli Voss").map { CastMember(it) }, contentRating = "PG-13",
    )
    private val episode = PlaybackDescriptor(
        id = "lib:s1:204", mode = PlaybackMode.DIRECT, url = "http://hub.test/stream/b", title = "The Tide Turns", subtitle = "S02E04", poster = "http://hub.test/img/still.jpg",
        durationMs = 2_820_000, variantId = "lib:s1:204", show = PlaybackShow("lib:s1:2", "Harbour Lights"), seasonNumber = 2, episodeNumber = 4,
    )

    @Test fun beforeTheDetailsArriveTheCardSaysWhatThePlayerKnows() {
        val m = AboutCards.title(film, null, null, loading = true)
        assertEquals("The Long Film", m.title)
        assertEquals("http://hub.test/img/film.jpg", m.art)
        assertEquals("the runtime is the stream's own length", listOf("113 min"), m.facts)
        assertEquals("2019", m.line)
        assertNull(m.cast); assertNull(m.genres); assertNull(m.overview)
        assertTrue(m.loading)
        assertFalse(m.artIsLogo)
    }

    @Test fun aFilmShowsYearRatingRuntimeGenresCastAndOverview() {
        val m = AboutCards.title(film, filmDetail, null)
        assertEquals(listOf("2019", "PG-13", "112 min"), m.facts)
        assertNull("a subtitle that is only the year is not said twice", m.line)
        assertEquals("Drama, Mystery, Adventure", m.genres)
        assertEquals("the first four names, blanks left out", "Ada Lin, Bo Park, Cy Reed, Dee Moss", m.cast)
        assertEquals("A lighthouse keeper finds a map.", m.overview)
        assertEquals("http://hub.test/img/film-art.jpg", m.art)
        assertFalse(m.loading)
    }

    @Test fun aFailedFetchLeavesTheBasics() {
        // No details and nothing on its way: the same card as before, without the loading line.
        val m = AboutCards.title(film, null, null, loading = false)
        assertEquals("The Long Film", m.title)
        assertEquals(listOf("113 min"), m.facts)
        assertFalse(m.loading)
    }

    @Test fun anEpisodeIsItsShowWithTheEpisodeLine() {
        val before = AboutCards.title(episode, null, null, loading = true)
        assertEquals("Harbour Lights", before.title)
        assertEquals("S2 E4 · The Tide Turns", before.line)
        assertEquals(listOf("47 min"), before.facts)
        val own = TitleDetail(id = "lib:s1:204", kind = MediaKind.EPISODE, title = "The Tide Turns", year = 2021, overview = "The ferry is late.", runtimeMin = 46, poster = "http://hub.test/img/still.jpg")
        val show = TitleDetail(
            id = "lib:s1:2", kind = MediaKind.SERIES, title = "Harbour Lights", year = 2018, poster = "http://hub.test/img/show.jpg", overview = "A town by the sea.",
            genres = listOf("Drama"), cast = listOf(CastMember("Ada Lin"), CastMember("Bo Park")), contentRating = "TV-14",
        )
        val m = AboutCards.title(episode, own, show)
        // The episode's own year, runtime and story; the show's rating, genres, cast and box art.
        assertEquals(listOf("2021", "TV-14", "46 min"), m.facts)
        assertEquals("Drama", m.genres)
        assertEquals("Ada Lin, Bo Park", m.cast)
        assertEquals("The ferry is late.", m.overview)
        assertEquals("http://hub.test/img/show.jpg", m.art)
        // Only the show arrived: its story stands in.
        assertEquals("A town by the sea.", AboutCards.title(episode, null, show).overview)
    }

    @Test fun anEpisodeWithoutItsNumbersStillNamesItself() {
        val m = AboutCards.title(episode.copy(seasonNumber = null, episodeNumber = null), null, null)
        assertEquals("Harbour Lights", m.title)
        assertEquals("The Tide Turns", m.line)
    }

    // ---- A live channel ----

    private fun at(iso: String) = Instant.parse(iso).toEpochMilli()
    private fun programme(id: String, start: String, stop: String, title: String, description: String? = null) =
        Programme(id = id, channelId = "ch:tv:7", start = start, stop = stop, title = title, description = description, category = "News")
    private val now = programme("p1", "2026-11-13T20:00:00Z", "2026-11-13T21:00:00Z", "Evening Report", "The day in the harbour towns.")
    private val next = programme("p2", "2026-11-13T21:00:00+00:00", "2026-11-13T22:30:00+00:00", "Night Film")
    private val channel = Channel(id = "ch:tv:7", sourceId = "tv", number = 7, name = "Harbour One", logo = "http://hub.test/img/logo.png", group = "Local", now = now, next = next)
    private val live = PlaybackDescriptor(id = "ch:tv:7", mode = PlaybackMode.HLS, url = "http://hub.test/stream/c", live = true, title = "Harbour One")

    @Test fun aChannelShowsWhatIsOnNowWithItsTimes() {
        val on = AboutCards.programmeOn(channel, at("2026-11-13T20:30:00Z"))
        assertEquals(now, on)
        val m = AboutCards.channel(live, channel, on, ZoneOffset.UTC)
        assertEquals("7  Harbour One", m.title)
        assertEquals("Evening Report", m.line)
        assertEquals(listOf("20:00–21:00"), m.facts)
        assertEquals("News", m.genres)
        assertEquals("The day in the harbour towns.", m.overview)
        assertEquals("http://hub.test/img/logo.png", m.art)
        assertTrue(m.artIsLogo)
        assertEquals("times are the TV's own", listOf("21:00–22:00"), AboutCards.channel(live, channel, on, ZoneOffset.ofHours(1)).facts)
    }

    @Test fun theGuideSliceIsReadAgainstTheClock() {
        // The list was fetched during the first programme; the second has started since.
        assertEquals(next, AboutCards.programmeOn(channel, at("2026-11-13T21:00:00Z")))
        assertEquals(next, AboutCards.programmeOn(channel, at("2026-11-13T22:29:59Z")))
        // Older than both: a programme that ended is not passed off as what is on.
        assertNull(AboutCards.programmeOn(channel, at("2026-11-13T22:30:00Z")))
        assertNull(AboutCards.programmeOn(channel, at("2026-11-13T19:59:59Z")))
        assertNull(AboutCards.programmeOn(channel.copy(now = null, next = null), at("2026-11-13T20:30:00Z")))
        assertNull("times that cannot be read", AboutCards.programmeOn(channel.copy(now = now.copy(start = "soon"), next = null), at("2026-11-13T20:30:00Z")))
    }

    @Test fun aChannelWithoutAGuideIsJustTheChannel() {
        val m = AboutCards.channel(live, null, null, ZoneOffset.UTC)
        assertEquals("Harbour One", m.title)
        assertNull(m.line); assertNull(m.overview); assertNull(m.art)
        assertTrue(m.facts.isEmpty())
    }

    // ---- From the player's state ----

    @Test fun theCardFollowsWhatIsPlaying() {
        assertNull(AboutCards.of(PlayerScreenState()))
        val key = "lib:s1:42"
        val loaded = PlayerScreenState(descriptor = film, about = AboutDetails(key, filmDetail))
        assertEquals("Ada Lin, Bo Park, Cy Reed, Dee Moss", AboutCards.of(loaded)?.cast)
        // Details kept from another title are not shown under this one.
        assertNull(AboutCards.of(loaded.copy(about = AboutDetails("lib:s1:43", filmDetail)))?.cast)
        assertTrue(AboutCards.of(loaded.copy(about = AboutDetails(key, loading = true)))!!.loading)
        val tuned = PlayerScreenState(descriptor = live, live = true, channels = listOf(channel), index = 0)
        assertEquals("Evening Report", AboutCards.of(tuned, at("2026-11-13T20:30:00Z"), ZoneOffset.UTC)?.line)
        // Behind live the guide's "now" is not what is on screen.
        assertNull(AboutCards.of(tuned.copy(bufferTimeshift = true), at("2026-11-13T20:30:00Z"), ZoneOffset.UTC)?.line)
        // The list's row is another channel (a zap is under way): only the channel's own name.
        assertEquals("Harbour One", AboutCards.of(tuned.copy(index = -1), at("2026-11-13T20:30:00Z"), ZoneOffset.UTC)?.title)
    }
}

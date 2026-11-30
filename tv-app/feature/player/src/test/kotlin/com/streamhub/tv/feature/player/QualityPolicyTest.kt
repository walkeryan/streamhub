package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.api.StreamHubJson
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode
import com.streamhub.tv.core.data.model.PlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityPolicyTest {
    private val auto = QualityChoice.Auto
    private val original = QualityChoice.Original
    private fun cap(height: Int) = QualityChoice.Cap(height)
    private val allCaps = listOf(1080, 720, 480)
    private val minute = 60_000L

    // ---- What a title offers ----

    @Test fun onlyCapsBelowTheFileAreOffered() {
        assertEquals(listOf(1080, 720, 480), QualityPolicy.caps(2160))
        assertEquals(listOf(720, 480), QualityPolicy.caps(1080))
        assertEquals("a wide film that is 800 tall", listOf(720, 480), QualityPolicy.caps(800))
        assertEquals(listOf(480), QualityPolicy.caps(720))
        assertEquals(listOf(480), QualityPolicy.caps(576))
        assertEquals(emptyList<Int>(), QualityPolicy.caps(480))
        // A height nobody knows offers nothing, as in the web player.
        assertEquals(emptyList<Int>(), QualityPolicy.caps(null))
        assertEquals(emptyList<Int>(), QualityPolicy.caps(0))
    }

    @Test fun aFileThisTvCannotDecodeIsAlready1080AtMost() {
        assertEquals(listOf(720, 480), QualityPolicy.caps(2160, convertedOnly = true))
        assertEquals(listOf(720, 480), QualityPolicy.caps(1080, convertedOnly = true))
        assertEquals(listOf(480), QualityPolicy.caps(720, convertedOnly = true))
    }

    @Test fun aRememberedCapAppliesOnlyWhereItIsOffered() {
        assertEquals(720, QualityPolicy.wanted(cap(720), allCaps))
        // The file is no taller than the cap: nothing would change, so it reads as the original.
        assertNull(QualityPolicy.wanted(cap(1080), listOf(720, 480)))
        assertNull(QualityPolicy.wanted(cap(720), emptyList()))
        assertNull(QualityPolicy.wanted(original, allCaps))
        assertNull("Auto starts with the original", QualityPolicy.wanted(auto, allCaps))
    }

    // ---- The rows ----

    private fun labels(rows: List<QualityRow>) = rows.map { it.label }
    private fun ticked(rows: List<QualityRow>) = rows.filter { it.checked }.map { it.label }

    @Test fun theSectionListsAutoTheOriginalAndTheCaps() {
        val rows = QualityPolicy.rows(auto, 2160, allCaps, inForce = null)
        assertEquals(listOf("Auto", "Original (2160p)", "1080p", "720p", "480p"), labels(rows))
        assertEquals(listOf(auto, original, cap(1080), cap(720), cap(480)), rows.map { it.choice })
        assertEquals(listOf("Auto"), ticked(rows))
        assertNull("nothing lowered yet", rows.first().detail)
        assertEquals(listOf("Auto", "Original (1080p)", "720p", "480p"), labels(QualityPolicy.rows(auto, 1080, listOf(720, 480), null)))
    }

    @Test fun aTitleWithNoLowerQualityHasNoSection() {
        assertTrue(QualityPolicy.rows(auto, 480, emptyList(), null).isEmpty())
        assertTrue(QualityPolicy.rows(cap(720), null, emptyList(), null).isEmpty())
    }

    @Test fun theTickIsOnWhatIsInForce() {
        assertEquals(listOf("Original (2160p)"), ticked(QualityPolicy.rows(original, 2160, allCaps, null)))
        assertEquals(listOf("720p"), ticked(QualityPolicy.rows(cap(720), 2160, allCaps, 720)))
        // Auto keeps its own tick and says what it lowered to.
        val lowered = QualityPolicy.rows(auto, 2160, allCaps, 1080)
        assertEquals(listOf("Auto"), ticked(lowered))
        assertEquals("1080p now", lowered.first().detail)
        // A cap the server could not give: the stream that plays is the uncapped one, and the tick says so.
        assertEquals(listOf("Original (2160p)"), ticked(QualityPolicy.rows(cap(720), 2160, allCaps, null)))
        // A remembered cap the file already meets: the original.
        assertEquals(listOf("Original (720p)"), ticked(QualityPolicy.rows(cap(1080), 720, listOf(480), null)))
    }

    @Test fun aFileThisTvCannotDecodeIsNotCalledOriginal() {
        val rows = QualityPolicy.rows(original, 2160, listOf(720, 480), null, convertedOnly = true)
        assertEquals(listOf("Auto", "Best for this TV (1080p)", "720p", "480p"), labels(rows))
        assertEquals(listOf("Best for this TV (1080p)"), ticked(rows))
        assertEquals("Best for this TV (720p)", QualityPolicy.rows(auto, 720, listOf(480), null, convertedOnly = true)[1].label)
    }

    // ---- Auto ----

    private fun stalls(vararg at: Long) = at.fold(AutoQuality()) { state, t -> QualityPolicy.stalled(state, t) }

    @Test fun oneStallIsNotEnough() {
        assertNull(QualityPolicy.stepDown(stalls(10_000), 10_000, allCaps, null))
        assertNull(QualityPolicy.stepDown(AutoQuality(), 10_000, allCaps, null))
    }

    @Test fun twoStallsWithinTwoMinutesLowerOneCap() {
        val state = stalls(10_000, 10_000 + 2 * minute)
        assertEquals(1080, QualityPolicy.stepDown(state, 10_000 + 2 * minute, allCaps, null))
        // One step below what is playing, never further.
        assertEquals(720, QualityPolicy.stepDown(state, 10_000 + 2 * minute, allCaps, 1080))
        assertEquals(480, QualityPolicy.stepDown(state, 10_000 + 2 * minute, allCaps, 720))
        assertEquals("a 1080p file starts at 720p", 720, QualityPolicy.stepDown(state, 10_000 + 2 * minute, listOf(720, 480), null))
    }

    @Test fun stallsFurtherApartAreForgotten() {
        val state = stalls(10_000, 10_001 + 2 * minute)
        assertEquals(listOf(10_001 + 2 * minute), state.stalls)
        assertNull(QualityPolicy.stepDown(state, 10_001 + 2 * minute, allCaps, null))
        // Two that were close enough stop counting once the window has passed them.
        assertNull(QualityPolicy.stepDown(stalls(10_000, 20_000), 20_001 + 2 * minute, allCaps, null))
    }

    @Test fun nothingLowerThanTheLowestCap() {
        assertNull(QualityPolicy.stepDown(stalls(0, 1_000), 1_000, allCaps, 480))
        assertNull(QualityPolicy.stepDown(stalls(0, 1_000), 1_000, emptyList(), null))
    }

    @Test fun atMostOneStepEveryFiveMinutes() {
        val stepped = QualityPolicy.stepped(1_000)
        assertEquals(AutoQuality(emptyList(), 1_000), stepped)
        // Stalls straight after the step are counted but cannot lower again yet.
        val soon = QualityPolicy.stalled(QualityPolicy.stalled(stepped, 30_000), 40_000)
        assertNull(QualityPolicy.stepDown(soon, 40_000, allCaps, 1080))
        val late = QualityPolicy.stalled(QualityPolicy.stalled(stepped, 4 * minute), 4 * minute + 30_000)
        assertNull("one millisecond short of five minutes", QualityPolicy.stepDown(late, 999 + 5 * minute, allCaps, 1080))
        assertEquals(720, QualityPolicy.stepDown(late, 1_000 + 5 * minute, allCaps, 1080))
    }

    @Test fun thereIsNoWayBackUp() {
        // Whatever the state, the answer is a cap below the one in force, or nothing.
        for (inForce in allCaps) {
            val next = QualityPolicy.stepDown(stalls(0, 1_000), 1_000, allCaps, inForce)
            assertTrue(next == null || next < inForce)
        }
    }

    @Test fun subtitlesKeepTheQualityWhereItIs() {
        // A converted stream carries no subtitles: Auto does not take them away.
        assertNull(QualityPolicy.stepDown(stalls(0, 1_000), 1_000, allCaps, null, subtitlesOn = true))
        assertEquals(1080, QualityPolicy.stepDown(stalls(0, 1_000), 1_000, allCaps, null, subtitlesOn = false))
    }

    @Test fun theNoticeNamesTheNewQuality() {
        assertEquals("Quality lowered to 720p to stop buffering", QualityPolicy.loweredNotice(720))
    }

    // ---- Remembered on the TV ----

    @Test fun theChoiceSurvivesStorage() {
        for (choice in listOf(auto, original, cap(1080), cap(720), cap(480))) {
            assertEquals(choice, QualityPolicy.parse(QualityPolicy.stored(choice)))
        }
        assertEquals(listOf("auto", "original", "720"), listOf(auto, original, cap(720)).map(QualityPolicy::stored))
    }

    @Test fun anythingUnreadableIsAuto() {
        for (stored in listOf(null, "", "auto", "360", "2160", "720p", "Original", "-1")) assertEquals(stored, auto, QualityPolicy.parse(stored))
    }

    // ---- What is sent (QualityRequests) ----

    private val file = PlaybackDescriptor(id = "tmdb:movie:7", mode = PlaybackMode.DIRECT, url = "http://hub.test/stream/a", title = "The Long Film", variantId = "lib:s1:42", tvCompatibleAvailable = true)
    private val played = PlaybackRequest("tmdb:movie:7", sourceId = "s1", allowUnverifiedAudio = true)

    @Test fun aCapIsTheConvertedFormOfTheSelectedFile() {
        val capped = QualityRequests.converted(played, file, 720)
        // What the server needs to give this TV a cap: prefer_hls, the file's variant and the height; and the title it replaces.
        assertEquals(played.copy(variantId = "lib:s1:42", preferHls = true, maxHeight = 720, replaces = "tmdb:movie:7"), capped)
        assertEquals(
            """{"id":"tmdb:movie:7","source_id":"s1","client":"android_tv","variant_id":"lib:s1:42","allow_unverified_audio":true,"prefer_hls":true,"start_position_ms":1234567,"max_height":720,"replaces":"tmdb:movie:7"}""",
            StreamHubJson.encodeToString(PlaybackRequest.serializer(), QualityRequests.positioned(capped, 1_234_567)),
        )
        // Uncapped but converted (a file this TV cannot decode): no height, the server's 1080p ceiling applies.
        assertNull(QualityRequests.converted(played, file, null).maxHeight)
        // Another cap from a capped stream keeps the variant and replaces the same title.
        assertEquals(capped.copy(maxHeight = 480), QualityRequests.converted(capped, file.copy(mode = PlaybackMode.HLS, tvCompatibleAvailable = false), 480))
    }

    @Test fun theAudioTrackBeingHeardIsCarriedIntoTheConvertedForm() {
        assertEquals(2, QualityRequests.converted(played, file, 720, heard = 2).audioTrack)
        assertEquals("a track the request already names wins", 1, QualityRequests.converted(played.copy(audioTrack = 1), file, 720, heard = 2).audioTrack)
        assertEquals("else the one the server chose before", 3, QualityRequests.converted(played, file.copy(audioTrack = 3), 720).audioTrack)
        assertNull("else the server's own choice", QualityRequests.converted(played, file, 720).audioTrack)
    }

    @Test fun originalIsTheFileItselfAgain() {
        val capped = QualityRequests.positioned(QualityRequests.converted(played, file, 720, heard = 2), 600_000)
        val back = QualityRequests.file(capped, kept = played, d = file)
        // The request the file was first played with, naming the title so the converted stream is stopped at once.
        assertEquals(played.copy(replaces = "tmdb:movie:7"), back)
        val sent = StreamHubJson.encodeToString(PlaybackRequest.serializer(), back)
        for (gone in listOf("prefer_hls", "max_height", "start_position_ms", "audio_track")) assertTrue(gone, !sent.contains(gone))
        // Without the first request to go back to, what made it converted is taken off.
        assertEquals(played.copy(variantId = "lib:s1:42", replaces = "tmdb:movie:7"), QualityRequests.file(capped, kept = null, d = file))
    }

    @Test fun onlyAConvertedStreamIsStartedAtAPositionByTheServer() {
        assertEquals(played, QualityRequests.positioned(played, 600_000))
        assertEquals(600_000L, QualityRequests.positioned(QualityRequests.converted(played, file, 720), 600_000).startPositionMs)
        assertNull(QualityRequests.positioned(QualityRequests.converted(played, file, 720).copy(startPositionMs = 5), null).startPositionMs)
    }
}

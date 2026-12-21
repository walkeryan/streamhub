package com.streamhub.tv.feature.player

import com.streamhub.tv.core.data.api.StreamHubJson
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode
import com.streamhub.tv.core.data.model.PlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QualityPolicyTest {
    private val auto = QualityChoice.Auto
    private val original = QualityChoice.Original
    private fun cap(height: Int, kbps: Int) = QualityChoice.Cap(height, kbps)
    private fun source(width: Int?, height: Int?, kbps: Int? = null, range: String? = "sdr") = QualitySource(width, height, kbps, range)
    private fun labels(caps: List<QualityChoice.Cap>) = caps.map(QualityPolicy::label)
    private val minute = 60_000L

    /** A 4K film at 60 Mbit/s on a TV and a server that can do 4K: the whole ladder. */
    private val film4k = source(3840, 2160, 60_000)
    private val ladder = QualityPolicy.caps(film4k, fourK = true)
    private val below4k = ladder.filter { it.height < 2160 }

    // ---- What a title offers ----

    @Test fun theLadderIsFourSizesAtSeveralRates() {
        assertEquals(QualityPolicy.LADDER, ladder)
        assertEquals(
            listOf("4K · 40 Mbps", "4K · 25 Mbps", "4K · 15 Mbps", "1080p · 20 Mbps", "1080p · 12 Mbps", "1080p · 8 Mbps", "1080p · 5 Mbps", "720p · 4 Mbps", "720p · 2.8 Mbps", "480p · 1.4 Mbps"),
            labels(ladder),
        )
    }

    @Test fun aPictureIsClassedByItsLargerSide() {
        assertEquals(2160, QualityPolicy.sourceClass(3840, 2160))
        assertEquals("a wide film is still 4K", 2160, QualityPolicy.sourceClass(3840, 1600))
        assertEquals(1080, QualityPolicy.sourceClass(1920, 1080))
        assertEquals(1080, QualityPolicy.sourceClass(1920, 800))
        assertEquals(720, QualityPolicy.sourceClass(1280, 720))
        assertEquals(720, QualityPolicy.sourceClass(1280, 536))
        assertEquals("576 lines are more than 480p", 720, QualityPolicy.sourceClass(720, 576))
        assertEquals(480, QualityPolicy.sourceClass(854, 480))
        // Height alone when nobody knows the width.
        assertEquals(2160, QualityPolicy.sourceClass(null, 2160))
        assertEquals(1080, QualityPolicy.sourceClass(null, 800))
        assertEquals(480, QualityPolicy.sourceClass(null, 480))
        assertNull(QualityPolicy.sourceClass(1920, null))
        assertNull(QualityPolicy.sourceClass(1920, 0))
    }

    @Test fun onlyRowsNoLargerThanTheFileAreOffered() {
        assertEquals(below4k.filter { it.height <= 1080 }, QualityPolicy.caps(source(1920, 1080)))
        assertEquals(labels(below4k), labels(QualityPolicy.caps(source(1920, 800))))
        assertEquals(listOf("720p · 4 Mbps", "720p · 2.8 Mbps", "480p · 1.4 Mbps"), labels(QualityPolicy.caps(source(1280, 720))))
        assertEquals(listOf("480p · 1.4 Mbps"), labels(QualityPolicy.caps(source(854, 480))))
        // A height nobody knows offers nothing: the section is hidden.
        assertEquals(emptyList<QualityChoice.Cap>(), QualityPolicy.caps(source(null, null)))
        assertEquals(emptyList<QualityChoice.Cap>(), QualityPolicy.caps(source(1920, 0)))
    }

    @Test fun onlyRowsBelowTheFilesOwnRateAreOffered() {
        // A 1080p film at 9 Mbit/s: a row at 12 would cost more than the file itself.
        assertEquals(listOf("1080p · 8 Mbps", "1080p · 5 Mbps", "720p · 4 Mbps", "720p · 2.8 Mbps", "480p · 1.4 Mbps"), labels(QualityPolicy.caps(source(1920, 1080, 9_000))))
        // A 4K film at 18 Mbit/s keeps one 4K row.
        assertEquals("4K · 15 Mbps", labels(QualityPolicy.caps(source(3840, 2160, 18_000), fourK = true)).first())
        assertEquals("1080p · 12 Mbps", labels(QualityPolicy.caps(source(3840, 2160, 15_000), fourK = true)).first())
        // A rate equal to a row's is not below it; a file below every row has no section.
        assertEquals(listOf("480p · 1.4 Mbps"), labels(QualityPolicy.caps(source(1280, 720, 2_800))))
        assertEquals(emptyList<QualityChoice.Cap>(), QualityPolicy.caps(source(1280, 720, 1_200)))
        // A rate nobody knows leaves every row of the size.
        assertEquals(4, QualityPolicy.caps(source(1920, 1080, null)).count { it.height == 1080 })
    }

    @Test fun fourKNeedsAServerThatEncodesHevcAndATvThatDecodesIt() {
        assertEquals(below4k, QualityPolicy.caps(film4k))
        assertEquals(ladder, QualityPolicy.caps(film4k, fourK = true))
        assertTrue(QualityPolicy.fourK(serverHevc = true, tvHevc = "main10", dynamicRange = "hdr10"))
        assertTrue(QualityPolicy.fourK(true, "main10", "sdr"))
        assertTrue(QualityPolicy.fourK(true, "main", "sdr"))
        // An HDR picture is kept HDR, which is 10-bit; so is one whose range nobody knows.
        assertFalse(QualityPolicy.fourK(true, "main", "hdr10"))
        assertFalse(QualityPolicy.fourK(true, "main", "hlg"))
        assertFalse(QualityPolicy.fourK(true, "main", null))
        assertFalse("the TV has no 4K HEVC decoder", QualityPolicy.fourK(true, null, "sdr"))
        assertFalse("the server cannot encode it", QualityPolicy.fourK(false, "main10", "sdr"))
        // A smaller file has no 4K rows whatever can be done.
        assertTrue(QualityPolicy.caps(source(1920, 1080), fourK = true).none { it.height == 2160 })
    }

    @Test fun aFileThisTvCannotDecodeIsOfferedTheRowsBelowItsConvertedForm() {
        // Its uncapped stream is the server's 1080p at 8 Mbit/s: no 4K whatever the TV says, and nothing dearer than that.
        val rows = listOf("1080p · 5 Mbps", "720p · 4 Mbps", "720p · 2.8 Mbps", "480p · 1.4 Mbps")
        assertEquals(rows, labels(QualityPolicy.caps(film4k, convertedOnly = true, fourK = true)))
        assertEquals(rows, labels(QualityPolicy.caps(source(1920, 1080), convertedOnly = true)))
        assertEquals(listOf("720p · 4 Mbps", "720p · 2.8 Mbps", "480p · 1.4 Mbps"), labels(QualityPolicy.caps(source(1280, 720), convertedOnly = true)))
        assertEquals(listOf("720p · 2.8 Mbps", "480p · 1.4 Mbps"), labels(QualityPolicy.caps(source(1280, 720, 3_500), convertedOnly = true)))
    }

    @Test fun aRememberedRowAppliesAsTheNearestOneOffered() {
        assertEquals(cap(720, 4_000), QualityPolicy.wanted(cap(720, 4_000), ladder))
        // 4K cannot be had here: the best row at or below its rate.
        assertEquals(cap(1080, 20_000), QualityPolicy.wanted(cap(2160, 25_000), below4k))
        assertEquals(cap(1080, 12_000), QualityPolicy.wanted(cap(2160, 15_000), below4k))
        // The file is smaller than the row: the rate is what the connection was chosen for.
        assertEquals(cap(720, 4_000), QualityPolicy.wanted(cap(1080, 5_000), QualityPolicy.caps(source(1280, 720))))
        assertEquals(cap(480, 1_400), QualityPolicy.wanted(cap(720, 2_800), QualityPolicy.caps(source(854, 480))))
        // Nothing that low on offer: the original.
        assertNull(QualityPolicy.wanted(cap(480, 1_400), listOf(cap(720, 4_000), cap(720, 2_800))))
        assertNull(QualityPolicy.wanted(cap(720, 2_800), emptyList()))
        assertNull(QualityPolicy.wanted(original, ladder))
        assertNull("Auto starts with the original", QualityPolicy.wanted(auto, ladder))
    }

    @Test fun whatIsInForceIsWhatTheServerSays() {
        assertEquals(cap(2160, 25_000), QualityPolicy.inForce(2160, 25_000))
        assertNull("an uncapped stream", QualityPolicy.inForce(null, null))
        assertNull(QualityPolicy.inForce(null, 8_000))
        // A server that names no rate: the one asked for when the size is the same, else that size's rate of old.
        assertEquals(cap(1080, 12_000), QualityPolicy.inForce(1080, null, asked = cap(1080, 12_000)))
        assertEquals(cap(1080, 5_000), QualityPolicy.inForce(1080, null, asked = cap(2160, 25_000)))
        assertEquals(cap(720, 2_800), QualityPolicy.inForce(720, null))
        // The server gave something else than was asked: that is what the tick follows.
        assertEquals(cap(1080, 8_000), QualityPolicy.inForce(1080, 8_000, asked = cap(2160, 15_000)))
    }

    // ---- The rows ----

    private fun ticked(rows: List<QualityRow>) = rows.filter { it.checked }.map { it.label }

    @Test fun theSectionListsAutoTheOriginalAndTheLadder() {
        val rows = QualityPolicy.rows(auto, film4k, ladder, inForce = null)
        assertEquals(listOf("Auto", "Original (4K)") + labels(ladder), rows.map { it.label })
        assertEquals(listOf(auto, original) + ladder, rows.map { it.choice })
        assertEquals(12, rows.size)
        assertEquals(listOf("Auto"), ticked(rows))
        assertNull("nothing lowered yet", rows.first().detail)
        val hd = source(1920, 1080, 9_000)
        assertEquals(listOf("Auto", "Original (1080p)", "1080p · 8 Mbps", "1080p · 5 Mbps", "720p · 4 Mbps", "720p · 2.8 Mbps", "480p · 1.4 Mbps"), QualityPolicy.rows(auto, hd, QualityPolicy.caps(hd), null).map { it.label })
    }

    @Test fun theOriginalIsNamedByItsSize() {
        fun named(s: QualitySource) = QualityPolicy.rows(auto, s, QualityPolicy.caps(s), null)[1].label
        assertEquals("Original (4K)", named(source(3840, 1600)))
        assertEquals("Original (1080p)", named(source(1920, 800)))
        assertEquals("Original (720p)", named(source(1280, 536)))
        assertEquals("Original (576p)", named(source(720, 576)))
        assertEquals("Original (480p)", named(source(null, 480)))
    }

    @Test fun aTitleWithNoRowHasNoSection() {
        assertTrue(QualityPolicy.rows(auto, source(854, 480, 900), emptyList(), null).isEmpty())
        assertTrue(QualityPolicy.rows(cap(720, 2_800), source(null, null), emptyList(), null).isEmpty())
    }

    @Test fun theTickIsOnWhatIsInForce() {
        assertEquals(listOf("Original (4K)"), ticked(QualityPolicy.rows(original, film4k, ladder, null)))
        assertEquals(listOf("720p · 4 Mbps"), ticked(QualityPolicy.rows(cap(720, 4_000), film4k, ladder, cap(720, 4_000))))
        assertEquals("the same size at another rate is another row", listOf("1080p · 12 Mbps"), ticked(QualityPolicy.rows(cap(1080, 12_000), film4k, ladder, cap(1080, 12_000))))
        // Auto keeps its own tick and says what it lowered to.
        val lowered = QualityPolicy.rows(auto, film4k, ladder, cap(1080, 20_000))
        assertEquals(listOf("Auto"), ticked(lowered))
        assertEquals("1080p · 20 Mbps now", lowered.first().detail)
        // A row the server could not give: the stream that plays is the uncapped one, and the tick says so.
        assertEquals(listOf("Original (4K)"), ticked(QualityPolicy.rows(cap(720, 4_000), film4k, ladder, null)))
        // It gave another row than the one chosen: the tick is on what plays.
        assertEquals(listOf("1080p · 8 Mbps"), ticked(QualityPolicy.rows(cap(2160, 15_000), film4k, ladder, cap(1080, 8_000))))
    }

    @Test fun aFileThisTvCannotDecodeIsNotCalledOriginal() {
        val rows = QualityPolicy.rows(original, film4k, QualityPolicy.caps(film4k, convertedOnly = true), null, convertedOnly = true)
        assertEquals(listOf("Auto", "Best for this TV (1080p)", "1080p · 5 Mbps", "720p · 4 Mbps", "720p · 2.8 Mbps", "480p · 1.4 Mbps"), rows.map { it.label })
        assertEquals(listOf("Best for this TV (1080p)"), ticked(rows))
        val small = source(1280, 720)
        assertEquals("Best for this TV (720p)", QualityPolicy.rows(auto, small, QualityPolicy.caps(small, convertedOnly = true), null, convertedOnly = true)[1].label)
    }

    @Test fun aRefusedFileOnATvStillSentHevcKeepsItsRowsAndPlaysAtTheBestOne() {
        // A 4K Dolby Vision film whose picture the player refused, on a TV that decodes 4K HEVC: the
        // file's own rows, 4K among them, and no uncapped stream to name. No row chosen is the best row.
        assertEquals(cap(2160, 40_000), QualityPolicy.unrowed(ladder, rowsOnly = true))
        assertEquals(cap(1080, 20_000), QualityPolicy.unrowed(below4k, rowsOnly = true))
        assertNull(QualityPolicy.unrowed(emptyList(), rowsOnly = true))
        // A file that plays, or one whose only form is the server's H.264: its uncapped stream.
        assertNull(QualityPolicy.unrowed(ladder, rowsOnly = false))

        val onAuto = QualityPolicy.rows(auto, film4k, ladder, cap(2160, 40_000), rowsOnly = true)
        assertEquals(listOf("Auto") + labels(ladder), onAuto.map { it.label })
        assertEquals(listOf("Auto"), ticked(onAuto))
        assertEquals("4K · 40 Mbps now", onAuto.first().detail)
        // "Original" remembered from another title: the tick is on the row that plays.
        assertEquals(listOf("4K · 40 Mbps"), ticked(QualityPolicy.rows(original, film4k, ladder, cap(2160, 40_000), rowsOnly = true)))
        assertEquals(listOf("1080p · 8 Mbps"), ticked(QualityPolicy.rows(cap(1080, 8_000), film4k, ladder, cap(1080, 8_000), rowsOnly = true)))
        // Auto lowers from the row in force like on any other title.
        val twice = QualityPolicy.stalled(QualityPolicy.stalled(AutoQuality(), 0), 1_000)
        assertEquals(cap(1080, 20_000), QualityPolicy.stepDown(twice, 1_000, ladder, cap(2160, 40_000), film4k))
    }

    // ---- Auto ----

    private fun stalls(vararg at: Long) = at.fold(AutoQuality()) { state, t -> QualityPolicy.stalled(state, t) }
    private val twice = stalls(0, 1_000)
    private fun step(inForce: QualityChoice.Cap?, s: QualitySource = film4k, caps: List<QualityChoice.Cap> = ladder) = QualityPolicy.stepDown(twice, 1_000, caps, inForce, s)

    @Test fun oneStallIsNotEnough() {
        assertNull(QualityPolicy.stepDown(stalls(10_000), 10_000, ladder, null, film4k))
        assertNull(QualityPolicy.stepDown(AutoQuality(), 10_000, ladder, null, film4k))
    }

    @Test fun twoStallsWithinTwoMinutesLowerToSixTenthsOfTheRateThatStalled() {
        val state = stalls(10_000, 10_000 + 2 * minute)
        // The file is 60 Mbit/s: the best row at 36 or less.
        assertEquals(cap(2160, 25_000), QualityPolicy.stepDown(state, 10_000 + 2 * minute, ladder, null, film4k))
        // Then from the row in force, never to a larger picture.
        assertEquals(cap(2160, 15_000), step(cap(2160, 25_000)))
        assertEquals(cap(1080, 8_000), step(cap(2160, 15_000)))
        assertEquals(cap(720, 4_000), step(cap(1080, 8_000)))
        assertEquals(cap(480, 1_400), step(cap(720, 4_000)))
        assertEquals("40 leaves 24: 1080p at 20 beats 4K at 15", cap(1080, 20_000), step(cap(2160, 40_000)))
        assertEquals(cap(1080, 12_000), step(cap(1080, 20_000)))
        assertEquals(cap(1080, 5_000), step(cap(1080, 12_000)))
        assertEquals(cap(720, 2_800), step(cap(1080, 5_000)))
        // Without 4K on this TV the first step is the best of the rest.
        assertEquals(cap(1080, 20_000), step(null, caps = below4k))
        // A 1080p film at 9 Mbit/s goes to 5.
        val hd = source(1920, 1080, 9_000)
        assertEquals(cap(1080, 5_000), step(null, hd, QualityPolicy.caps(hd)))
    }

    @Test fun aFileOfUnknownRateGoesToTheBestRowOfTheSizeBelow() {
        val unknown = source(3840, 2160, null)
        assertEquals(cap(1080, 20_000), step(null, unknown, QualityPolicy.caps(unknown, fourK = true)))
        val hd = source(1920, 1080, null)
        assertEquals(cap(720, 4_000), step(null, hd, QualityPolicy.caps(hd)))
        // The smallest size has nothing below it: its lowest row.
        val sd = source(854, 480, null)
        assertEquals(cap(480, 1_400), step(null, sd, QualityPolicy.caps(sd)))
    }

    @Test fun aFileThisTvCannotDecodeStepsDownFromItsConvertedForm() {
        // What stalled is the server's 8 Mbit/s form, not the 60 Mbit/s file.
        val caps = QualityPolicy.caps(film4k, convertedOnly = true)
        assertEquals(cap(720, 4_000), QualityPolicy.stepDown(twice, 1_000, caps, null, film4k, convertedOnly = true))
        assertEquals(cap(720, 2_800), QualityPolicy.stepDown(twice, 1_000, caps, cap(1080, 5_000), film4k, convertedOnly = true))
    }

    @Test fun stallsFurtherApartAreForgotten() {
        val state = stalls(10_000, 10_001 + 2 * minute)
        assertEquals(listOf(10_001 + 2 * minute), state.stalls)
        assertNull(QualityPolicy.stepDown(state, 10_001 + 2 * minute, ladder, null, film4k))
        // Two that were close enough stop counting once the window has passed them.
        assertNull(QualityPolicy.stepDown(stalls(10_000, 20_000), 20_001 + 2 * minute, ladder, null, film4k))
    }

    @Test fun nothingLowerThanTheLowestRow() {
        assertNull(step(cap(480, 1_400)))
        assertNull(step(null, caps = emptyList()))
        // 2.8 leaves 1.68: the 480p row; from there, nothing.
        assertEquals(cap(480, 1_400), step(cap(720, 2_800)))
    }

    @Test fun atMostOneStepEveryFiveMinutes() {
        val stepped = QualityPolicy.stepped(1_000)
        assertEquals(AutoQuality(emptyList(), 1_000), stepped)
        // Stalls straight after the step are counted but cannot lower again yet.
        val soon = QualityPolicy.stalled(QualityPolicy.stalled(stepped, 30_000), 40_000)
        assertNull(QualityPolicy.stepDown(soon, 40_000, ladder, cap(1080, 8_000), film4k))
        val late = QualityPolicy.stalled(QualityPolicy.stalled(stepped, 4 * minute), 4 * minute + 30_000)
        assertNull("one millisecond short of five minutes", QualityPolicy.stepDown(late, 999 + 5 * minute, ladder, cap(1080, 8_000), film4k))
        assertEquals(cap(720, 4_000), QualityPolicy.stepDown(late, 1_000 + 5 * minute, ladder, cap(1080, 8_000), film4k))
    }

    @Test fun thereIsNoWayBackUp() {
        // Whatever is in force, the answer is a lower rate and no larger a picture, or nothing.
        for (inForce in ladder) {
            val next = step(inForce)
            assertTrue("$inForce -> $next", next == null || (next.kbps < inForce.kbps && next.height <= inForce.height))
        }
    }

    @Test fun subtitlesKeepTheQualityWhereItIs() {
        // A converted stream carries no subtitles: Auto does not take them away.
        assertNull(QualityPolicy.stepDown(twice, 1_000, ladder, null, film4k, subtitlesOn = true))
        assertEquals(cap(2160, 25_000), QualityPolicy.stepDown(twice, 1_000, ladder, null, film4k, subtitlesOn = false))
    }

    @Test fun theNoticeNamesTheNewQuality() {
        assertEquals("Quality lowered to 1080p · 8 Mbps to stop buffering", QualityPolicy.loweredNotice(cap(1080, 8_000)))
        assertEquals("Quality lowered to 720p · 2.8 Mbps to stop buffering", QualityPolicy.loweredNotice(cap(720, 2_800)))
    }

    // ---- Remembered on the TV ----

    @Test fun theChoiceSurvivesStorage() {
        for (choice in listOf(auto, original) + ladder) assertEquals(choice, QualityPolicy.parse(QualityPolicy.stored(choice)))
        assertEquals(listOf("auto", "original", "720@4000", "2160@25000"), listOf(auto, original, cap(720, 4_000), cap(2160, 25_000)).map(QualityPolicy::stored))
    }

    @Test fun aChoiceStoredAsAHeightAloneIsThatSizeAtItsOldRate() {
        assertEquals(cap(1080, 5_000), QualityPolicy.parse("1080"))
        assertEquals(cap(720, 2_800), QualityPolicy.parse("720"))
        assertEquals(cap(480, 1_400), QualityPolicy.parse("480"))
    }

    @Test fun anythingUnreadableIsAuto() {
        for (stored in listOf(null, "", "auto", "360", "2160", "720p", "Original", "-1", "1080@", "@5000", "1080@5001", "1080@x", "4000@720")) assertEquals(stored, auto, QualityPolicy.parse(stored))
    }

    // ---- What this TV decodes (HevcDecode) ----

    @Test fun theTvSaysWhatItDecodesOfHevcAtFourK() {
        fun decoder(hardware: Boolean = true, plays2160: Boolean = true, main10: Boolean = false) = HevcDecoder(hardware, plays2160, main10)
        assertNull(HevcDecode.best(emptyList()))
        assertEquals("main", HevcDecode.best(listOf(decoder())))
        assertEquals("main10", HevcDecode.best(listOf(decoder(main10 = true))))
        assertEquals("main10", HevcDecode.best(listOf(decoder(), decoder(main10 = true))))
        // A decoder that stops at 1080p is none for this, 10-bit or not.
        assertNull(HevcDecode.best(listOf(decoder(plays2160 = false, main10 = true))))
        assertEquals("the 4K one has 8 bits only", "main", HevcDecode.best(listOf(decoder(), decoder(plays2160 = false, main10 = true))))
        // A software decoder lists every size and plays none of them in time.
        assertNull(HevcDecode.best(listOf(decoder(hardware = false, main10 = true))))
        assertEquals("main", HevcDecode.best(listOf(decoder(hardware = false, main10 = true), decoder())))
    }

    // ---- What is sent (QualityRequests) ----

    private val file = PlaybackDescriptor(id = "tmdb:movie:7", mode = PlaybackMode.DIRECT, url = "http://hub.test/stream/a", title = "The Long Film", variantId = "lib:s1:42", tvCompatibleAvailable = true)
    private val played = PlaybackRequest("tmdb:movie:7", sourceId = "s1", allowUnverifiedAudio = true)

    private val row720 = cap(720, 4_000)

    @Test fun aRowIsTheConvertedFormOfTheSelectedFile() {
        val capped = QualityRequests.converted(played, file, row720)
        // What the server needs to give this TV a row: prefer_hls, the file's variant, the size and the rate; and the title it replaces.
        assertEquals(played.copy(variantId = "lib:s1:42", preferHls = true, maxHeight = 720, maxBitrateKbps = 4_000, replaces = "tmdb:movie:7"), capped)
        assertEquals(
            """{"id":"tmdb:movie:7","source_id":"s1","client":"android_tv","variant_id":"lib:s1:42","allow_unverified_audio":true,"prefer_hls":true,"start_position_ms":1234567,"max_height":720,"max_bitrate_kbps":4000,"replaces":"tmdb:movie:7"}""",
            StreamHubJson.encodeToString(PlaybackRequest.serializer(), QualityRequests.positioned(capped, 1_234_567)),
        )
        // Uncapped but converted (a file this TV cannot decode): no size or rate, the server's 1080p ceiling applies.
        val uncapped = QualityRequests.converted(played, file, null)
        assertNull(uncapped.maxHeight); assertNull(uncapped.maxBitrateKbps); assertNull(uncapped.videoHevc)
        // Another row from a capped stream keeps the variant and replaces the same title.
        assertEquals(capped.copy(maxHeight = 480, maxBitrateKbps = 1_400), QualityRequests.converted(capped, file.copy(mode = PlaybackMode.HLS, tvCompatibleAvailable = false), cap(480, 1_400)))
    }

    @Test fun aFourKRowNamesWhatThisTvDecodesOfHevc() {
        val fourK = QualityRequests.converted(played, file, cap(2160, 25_000), hevc = "main10")
        assertEquals(played.copy(variantId = "lib:s1:42", preferHls = true, maxHeight = 2160, maxBitrateKbps = 25_000, videoHevc = "main10", replaces = "tmdb:movie:7"), fourK)
        assertEquals(
            """{"id":"tmdb:movie:7","source_id":"s1","client":"android_tv","variant_id":"lib:s1:42","allow_unverified_audio":true,"prefer_hls":true,"max_height":2160,"max_bitrate_kbps":25000,"video_hevc":"main10","replaces":"tmdb:movie:7"}""",
            StreamHubJson.encodeToString(PlaybackRequest.serializer(), fourK),
        )
        // A file this TV's decoder refused is asked for without it, whatever the request before said: it comes as H.264.
        assertNull(QualityRequests.converted(fourK, file, cap(1080, 5_000)).videoHevc)
        // A TV with no 4K HEVC decoder names none.
        assertFalse(StreamHubJson.encodeToString(PlaybackRequest.serializer(), QualityRequests.converted(played, file, row720)).contains("video_hevc"))
    }

    @Test fun theAudioTrackBeingHeardIsCarriedIntoTheConvertedForm() {
        assertEquals(2, QualityRequests.converted(played, file, row720, heard = 2).audioTrack)
        assertEquals("a track the request already names wins", 1, QualityRequests.converted(played.copy(audioTrack = 1), file, row720, heard = 2).audioTrack)
        assertEquals("else the one the server chose before", 3, QualityRequests.converted(played, file.copy(audioTrack = 3), row720).audioTrack)
        assertNull("else the server's own choice", QualityRequests.converted(played, file, row720).audioTrack)
    }

    @Test fun originalIsTheFileItselfAgain() {
        val capped = QualityRequests.positioned(QualityRequests.converted(played, file, cap(2160, 25_000), heard = 2, hevc = "main10"), 600_000)
        val back = QualityRequests.file(capped, kept = played, d = file)
        // The request the file was first played with, naming the title so the converted stream is stopped at once.
        assertEquals(played.copy(replaces = "tmdb:movie:7"), back)
        val sent = StreamHubJson.encodeToString(PlaybackRequest.serializer(), back)
        for (gone in listOf("prefer_hls", "max_height", "max_bitrate_kbps", "video_hevc", "start_position_ms", "audio_track")) assertTrue(gone, !sent.contains(gone))
        // Without the first request to go back to, what made it converted is taken off.
        assertEquals(played.copy(variantId = "lib:s1:42", replaces = "tmdb:movie:7"), QualityRequests.file(capped, kept = null, d = file))
    }

    @Test fun aPictureSubtitleIsAskedForOnTheConvertedFormAndKeptThroughQualities() {
        val capped = QualityRequests.converted(played, file, row720)
        val burned = QualityRequests.burned(capped, file.copy(mode = PlaybackMode.HLS), 3)
        assertEquals(capped.copy(burnSubtitle = 3), burned)
        assertTrue(StreamHubJson.encodeToString(PlaybackRequest.serializer(), burned).contains("\"burn_subtitle\":3"))
        // Another quality keeps it drawn in; none asked for leaves the field out.
        assertEquals(3, QualityRequests.converted(burned, file, cap(480, 1_400)).burnSubtitle)
        assertNull(QualityRequests.burned(burned, file, null).burnSubtitle)
        assertFalse(StreamHubJson.encodeToString(PlaybackRequest.serializer(), capped).contains("burn_subtitle"))
        // The file itself carries its picture subtitles as tracks: nothing to ask for, and the field goes when it is played again.
        assertEquals(played, QualityRequests.burned(played, file, 3))
        assertNull(QualityRequests.file(burned, kept = null, d = file).burnSubtitle)
    }

    @Test fun onlyAConvertedStreamIsStartedAtAPositionByTheServer() {
        assertEquals(played, QualityRequests.positioned(played, 600_000))
        assertEquals(600_000L, QualityRequests.positioned(QualityRequests.converted(played, file, row720), 600_000).startPositionMs)
        assertNull(QualityRequests.positioned(QualityRequests.converted(played, file, row720).copy(startPositionMs = 5), null).startPositionMs)
    }
}

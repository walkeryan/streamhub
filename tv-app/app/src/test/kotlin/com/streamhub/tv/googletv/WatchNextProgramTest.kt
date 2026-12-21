package com.streamhub.tv.googletv

import android.app.Application
import android.content.Intent
import androidx.tvprovider.media.tv.TvContractCompat
import com.streamhub.tv.core.data.model.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A Watch Next entry as the program the launcher reads: its type, art, position and the link it opens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WatchNextProgramTest {
    private val pkg = "com.streamhub.tv.debug"

    @Test fun aFilmToContinue() {
        val entry = WatchNextEntry(
            id = "lib:plex-1:100", kind = WatchNextKind.Continue, mediaKind = MediaKind.MOVIE, title = "The Film",
            art = "https://img.example/film-wide.jpg", wideArt = true, durationMs = 6_000_000, positionMs = 2_400_000,
            engagedAtMs = 1_800_000_000_000L,
        )
        val p = watchNextProgram(entry, pkg)
        assertEquals(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE, p.watchNextType)
        assertEquals(TvContractCompat.PreviewProgramColumns.TYPE_MOVIE, p.type)
        assertEquals("The Film", p.title)
        assertEquals("lib:plex-1:100", p.internalProviderId)
        assertEquals(6_000_000, p.durationMillis)
        assertEquals(2_400_000, p.lastPlaybackPositionMillis)
        assertEquals(1_800_000_000_000L, p.lastEngagementTimeUtcMillis)
        assertEquals("https://img.example/film-wide.jpg", p.posterArtUri.toString())
        assertEquals(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_16_9, p.posterArtAspectRatio)

        // The launcher starts the intent: this app's deep link, in this build of the app only.
        val intent = Intent.parseUri(p.intentUri.toString(), Intent.URI_INTENT_SCHEME)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("streamhub://play/lib:plex-1:100", intent.dataString)
        assertEquals(pkg, intent.`package`)
        assertEquals(DeepLink.Play("lib:plex-1:100"), parseDeepLink(intent.dataString))
    }

    @Test fun theNextEpisodeHasNoPosition() {
        val entry = WatchNextEntry(
            id = "lib:plex-1:204", kind = WatchNextKind.Next, mediaKind = MediaKind.EPISODE, title = "Severance",
            episodeTitle = "Woe's Hollow", season = 2, episode = 4, art = "https://img.example/series.jpg",
            durationMs = 3_000_000, engagedAtMs = 1L,
        )
        val p = watchNextProgram(entry, pkg)
        assertEquals(TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT, p.watchNextType)
        assertEquals(TvContractCompat.PreviewProgramColumns.TYPE_TV_EPISODE, p.type)
        assertEquals("Severance", p.title)
        assertEquals("Woe's Hollow", p.episodeTitle)
        assertEquals("2", p.seasonNumber)
        assertEquals("4", p.episodeNumber)
        assertEquals(TvContractCompat.PreviewProgramColumns.ASPECT_RATIO_2_3, p.posterArtAspectRatio)
        assertFalse(p.toContentValues().containsKey(TvContractCompat.PreviewProgramColumns.COLUMN_LAST_PLAYBACK_POSITION_MILLIS))
    }
}

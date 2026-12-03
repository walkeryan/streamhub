package com.streamhub.tv.core.player

import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import com.streamhub.tv.core.data.model.PlaybackDescriptor
import com.streamhub.tv.core.data.model.PlaybackMode
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaItemMapperTest {
    private fun d(url: String, mime: String? = null, mode: PlaybackMode = PlaybackMode.DIRECT, live: Boolean = false) =
        PlaybackDescriptor(id = "x", mode = mode, url = url, mime = mime, live = live)

    @Test fun explicitMimeWins() = assertEquals(MimeTypes.APPLICATION_M3U8, MediaItemMapper.mimeFor(d("http://a/b", "application/x-mpegURL")))
    @Test fun hlsMode() = assertEquals(MimeTypes.APPLICATION_M3U8, MediaItemMapper.mimeFor(d("http://a/stream/tok", mode = PlaybackMode.HLS)))
    @Test fun dashByExt() = assertEquals(MimeTypes.APPLICATION_MPD, MediaItemMapper.mimeFor(d("http://a/m.mpd?x=1")))
    @Test fun liveXtreamWithoutExtIsTs() = assertEquals(MimeTypes.VIDEO_MP2T, MediaItemMapper.mimeFor(d("http://p:8080/u/p/123", live = true)))
    @Test fun vodUnknownIsNull() = assertEquals(null, MediaItemMapper.mimeFor(d("http://plex/library/parts/1/file")))

    @Test fun aRoomsSharedStreamIsPinnedToItsPositionAndStartsPartWayIntoTheTitle() {
        val shared = d("http://hub.test:8787/api/v1/stream/t/index.m3u8", mode = PlaybackMode.HLS).copy(streamEpoch = 3, startPositionMs = 600_000, durationMs = 7_200_000)
        assertEquals(true, MediaItemMapper.pinsPosition(shared))
        assertEquals(600_000L, MediaItemMapper.timeZeroMs(shared))
        assertEquals(0L, MediaItemMapper.timeZeroMs(shared.copy(startPositionMs = null)))
    }

    @Test fun compatiblePlexStreamKeepsTitleTimeAndCodecFailuresExcludeNetworkErrors() {
        val stream = d("http://hub.test/stream/index.m3u8", mode = PlaybackMode.HLS).copy(startPositionMs = 120_000)
        assertEquals(true, MediaItemMapper.pinsPosition(stream))
        assertEquals(120_000L, MediaItemMapper.timeZeroMs(stream))
        assertEquals(true, isCodecFailure(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
        assertEquals(true, isCodecFailure(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED))
        assertEquals(false, isCodecFailure(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
        assertEquals(false, isCodecFailure(PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR))
    }

    @Test fun onlyARefusedHevcPictureCountsAgainstTheTvsHevcDecoder() {
        // A Dolby Vision, AV1 or VC-1 picture the player refused: the TV's HEVC decoder is not in question.
        assertEquals(false, refusedHevc(videoRefused = true, videoMimes = listOf("video/dolby-vision")))
        assertEquals(false, refusedHevc(videoRefused = true, videoMimes = listOf("video/av01")))
        assertEquals(false, refusedHevc(videoRefused = true, videoMimes = listOf("video/wvc1")))
        // The sound alone was refused.
        assertEquals(false, refusedHevc(videoRefused = false, videoMimes = listOf("video/hevc")))
        assertEquals(false, refusedHevc(videoRefused = false, videoMimes = emptyList()))
        // HEVC itself, or a picture nobody can name: the converted form is not to be HEVC.
        assertEquals(true, refusedHevc(videoRefused = true, videoMimes = listOf("video/hevc")))
        assertEquals(true, refusedHevc(videoRefused = true, videoMimes = listOf("video/dolby-vision", "VIDEO/HEVC")))
        assertEquals(true, refusedHevc(videoRefused = true, videoMimes = listOf(null)))
        assertEquals(true, refusedHevc(videoRefused = true, videoMimes = emptyList()))
    }

    @Test fun everyOtherStreamCoversItsWholeTitle() {
        val own = d("http://media.test/film.mkv")
        assertEquals(false, MediaItemMapper.pinsPosition(own))
        assertEquals(0L, MediaItemMapper.timeZeroMs(own))
        // start_position_ms without an epoch is not a room's shared stream.
        assertEquals(0L, MediaItemMapper.timeZeroMs(own.copy(startPositionMs = 90_000)))
        assertEquals(false, MediaItemMapper.pinsPosition(d("http://hub.test/ch", live = true)))
    }
}

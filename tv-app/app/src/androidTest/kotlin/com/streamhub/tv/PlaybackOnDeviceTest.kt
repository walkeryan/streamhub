package com.streamhub.tv

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.Surface
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.streamhub.tv.core.player.PlayerEngine
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The player as the app builds it ([PlayerEngine]: its renderers, extractors and HTTP source) plays a
 * file of each kind the hub sends, on the device's own decoders, from start to end.
 */
@RunWith(AndroidJUnit4::class)
class PlaybackOnDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val testAssets: Context = instrumentation.context
    private val server = AssetServer(testAssets)
    private var engine: PlayerEngine? = null
    private val texture = SurfaceTexture(0)
    private val surface = Surface(texture)

    @After fun tearDown() {
        instrumentation.runOnMainSync { engine?.exo?.release() }
        surface.release()
        texture.release()
        server.close()
    }

    private class Outcome {
        val firstFrame = CountDownLatch(1)
        val ended = CountDownLatch(1)
        @Volatile var error: PlaybackException? = null
        @Volatile var video: Format? = null
        @Volatile var audio: Format? = null
    }

    private fun play(asset: String): Outcome {
        val outcome = Outcome()
        instrumentation.runOnMainSync {
            val e = PlayerEngine(context, handleAudioFocus = false)
            engine = e
            e.exo.addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    outcome.video = e.exo.videoFormat
                    outcome.audio = e.exo.audioFormat
                    outcome.firstFrame.countDown()
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) outcome.ended.countDown()
                }

                override fun onPlayerError(error: PlaybackException) {
                    outcome.error = error
                    outcome.firstFrame.countDown()
                    outcome.ended.countDown()
                }
            })
            e.exo.setVideoSurface(surface)
            e.exo.volume = 0f
            e.exo.setMediaItem(MediaItem.fromUri(server.url(asset)))
            e.exo.prepare()
            e.exo.play()
        }
        assertTrue("no first frame of $asset", outcome.firstFrame.await(30, TimeUnit.SECONDS))
        assertTrue("$asset never reached its end", outcome.ended.await(30, TimeUnit.SECONDS))
        assertNull("$asset failed: ${outcome.error?.errorCodeName}", outcome.error)
        return outcome
    }

    @Test fun anH264FilmWithAacPlaysToTheEnd() {
        val outcome = play("h264_aac.mp4")
        val video = checkNotNull(outcome.video) { "no picture format" }
        assertEquals(MimeTypes.VIDEO_H264, video.sampleMimeType)
        assertEquals(640, video.width)
        // The frame rate the screen is matched to ("Match frame rate"), read from the file.
        assertEquals(23.976f, video.frameRate, 0.01f)
        assertEquals(MimeTypes.AUDIO_AAC, outcome.audio?.sampleMimeType)
    }

    @Test fun anHevcFilmPlaysToTheEnd() {
        val outcome = play("hevc_aac.mp4")
        assertEquals(MimeTypes.VIDEO_H265, outcome.video?.sampleMimeType)
        assertEquals(25f, outcome.video?.frameRate ?: 0f, 0.01f)
    }
}

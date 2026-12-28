package com.streamhub.tv.core.player

import android.net.Uri
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.common.C
import com.streamhub.tv.core.data.api.StreamRefusals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException

/** A stream the owner stopped answers 403 `stream_stopped`: read from the failed load, and not asked for again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@androidx.annotation.OptIn(UnstableApi::class)
class OwnerStopErrorTest {
    private val spec = DataSpec(Uri.parse("https://hub.example.com/api/v1/stream/t/index.m3u8"))
    private fun answer(status: Int, body: String) =
        HttpDataSource.InvalidResponseCodeException(status, null, null, emptyMap(), spec, body.toByteArray())
    private val stopped = answer(403, """{"code":"stream_stopped","message":"The owner stopped this stream."}""")

    @Test fun theStopIsReadFromAFailedLoad() {
        val refusal = ownerStop(stopped)
        assertNotNull(refusal)
        assertEquals(StreamRefusals.STREAM_STOPPED, refusal!!.error?.code)
        assertEquals("wrapped as the player reports it", StreamRefusals.STREAM_STOPPED,
            ownerStop(PlaybackException("load failed", IOException(stopped), PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))?.error?.code)
    }

    @Test fun otherFailuresAreNotAnOwnerStop() {
        assertNull(ownerStop(answer(403, """{"code":"playback_paused","message":"x"}""")))
        assertNull(ownerStop(answer(403, """{"code":"remote_access_denied","message":"x"}""")))
        assertNull(ownerStop(answer(403, "<html>Forbidden</html>")))
        assertNull(ownerStop(answer(404, """{"code":"stream_stopped","message":"x"}""")))
        assertNull(ownerStop(IOException("connection reset")))
        assertNull(ownerStop(null))
    }

    @Test fun aStoppedStreamIsNotAskedForAgain() {
        val policy = RefusalAwareLoadErrorPolicy(6)
        val info = LoadErrorHandlingPolicy.LoadErrorInfo(LoadEventInfo(1L, spec, 0L), MediaLoadData(C.DATA_TYPE_MANIFEST), stopped, 1)
        assertEquals(C.TIME_UNSET, policy.getRetryDelayMsFor(info))
    }
}

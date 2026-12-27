package com.shadow.media.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource.HttpDataSourceException
import androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.FallbackOptions
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import com.shadow.media.network.NetworkStorageFailure
import com.shadow.media.network.NetworkStorageFailureException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [28])
class VideoLoadErrorPolicyTest {
    private val spec = DataSpec(Uri.parse("https://example.com/video"))
    private val emby = VideoLoadErrorPolicy(embyHttp = true)
    private val external = VideoLoadErrorPolicy()
    private fun http(code: Int) = InvalidResponseCodeException(code, null, null, emptyMap(), spec, byteArrayOf())
    private fun info(error: IOException, data: MediaLoadData = MediaLoadData(C.DATA_TYPE_MEDIA)) =
        LoadErrorInfo(LoadEventInfo.Builder(1L, spec, 0L).build(), data, error, 2)

    @Test fun permanentErrorsReturnToThePlayerWithoutLoaderBackoff() {
        val errors = listOf(http(401), http(403), http(404), http(410), IOException(SSLHandshakeException("certificate")),
            NetworkStorageFailureException(NetworkStorageFailure.ACCESS, IOException()),
            NetworkStorageFailureException(NetworkStorageFailure.MISSING, IOException()))
        for (error in errors) {
            assertEquals(C.TIME_UNSET, external.getRetryDelayMsFor(info(error)))
            assertEquals(C.TIME_UNSET, emby.getRetryDelayMsFor(info(error)))
        }
    }

    @Test fun embyDoesNotMultiplyHttpOpenRetriesButInterruptedReadsStillRecover() {
        for (code in listOf(408, 429, 503)) {
            assertEquals(C.TIME_UNSET, emby.getRetryDelayMsFor(info(http(code))))
            assertEquals(1_000L, external.getRetryDelayMsFor(info(http(code))))
        }
        fun timeout(type: Int) = info(HttpDataSourceException(SocketTimeoutException(), spec,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, type))
        assertEquals(C.TIME_UNSET, emby.getRetryDelayMsFor(timeout(HttpDataSourceException.TYPE_OPEN)))
        assertEquals(1_000L, emby.getRetryDelayMsFor(timeout(HttpDataSourceException.TYPE_READ)))
        assertEquals(1_000L, external.getRetryDelayMsFor(timeout(HttpDataSourceException.TYPE_OPEN)))
    }

    @Test fun adaptiveTracksRetainMedia3FallbackAndLateSegmentRetries() {
        val segment = MediaLoadData(C.DATA_TYPE_MEDIA, C.TRACK_TYPE_VIDEO, null, C.SELECTION_REASON_UNKNOWN,
            null, C.TIME_UNSET, C.TIME_UNSET)
        val missing = info(http(404), segment)
        assertEquals(1_000L, emby.getRetryDelayMsFor(missing))
        assertEquals(1_000L, emby.getRetryDelayMsFor(info(http(503), segment)))
        assertEquals(1_000L, emby.getRetryDelayMsFor(info(http(503), MediaLoadData(C.DATA_TYPE_MANIFEST))))
        val fallback = emby.getFallbackSelectionFor(FallbackOptions(1, 0, 2, 0, false), missing)
        assertEquals(LoadErrorHandlingPolicy.FALLBACK_TYPE_TRACK, fallback?.type)
    }
}

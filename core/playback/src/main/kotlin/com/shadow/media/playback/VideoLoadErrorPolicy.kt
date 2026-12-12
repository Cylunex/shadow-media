package com.shadow.media.playback

import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import com.shadow.media.model.NetworkPolicy
import com.shadow.media.network.NetworkStorageFailure
import com.shadow.media.network.NetworkStorageFailureException
import javax.net.ssl.SSLException

/** Leave adaptive track/location selection and interrupted reads to Media3. */
internal class VideoLoadErrorPolicy(private val embyHttp: Boolean = false) : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorInfo): Long {
        val data = loadErrorInfo.mediaLoadData
        val progressive = data.dataType == C.DATA_TYPE_MEDIA && data.trackType == C.TRACK_TYPE_UNKNOWN
        for (cause in generateSequence<Throwable>(loadErrorInfo.exception) { it.cause }.take(16)) {
            when (cause) {
                is SSLException, is HttpDataSource.InvalidContentTypeException -> return C.TIME_UNSET
                is NetworkStorageFailureException -> if (cause.kind == NetworkStorageFailure.ACCESS ||
                    cause.kind == NetworkStorageFailure.MISSING) return C.TIME_UNSET
                is HttpDataSource.HttpDataSourceException -> {
                    if (NetworkPolicy.offlineOnly) return C.TIME_UNSET
                    // Emby already handles opening the route (including temporary CDN redirects).
                    // Repeating that budget in the progressive loader delays player-level recovery.
                    if (embyHttp && progressive && cause.type == HttpDataSource.HttpDataSourceException.TYPE_OPEN) {
                        return C.TIME_UNSET
                    }
                    if (cause is HttpDataSource.InvalidResponseCodeException) {
                        // A just-published live segment can still be missing on a CDN edge.
                        if (!progressive && data.dataType == C.DATA_TYPE_MEDIA && cause.responseCode == 404) continue
                        if (!classifyPlaybackFailure(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                                httpStatus = cause.responseCode).canAutoRetry) return C.TIME_UNSET
                    }
                }
            }
        }
        return super.getRetryDelayMsFor(loadErrorInfo)
    }
}

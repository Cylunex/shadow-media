@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.shadow.media.audio

import android.net.Uri
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadProgress
import androidx.media3.exoplayer.offline.DownloadRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class MediaOfflineStoreTest {
    private fun download(state: Int, progress: DownloadProgress = DownloadProgress(), operation: String = "op") =
        Download(DownloadRequest.Builder(operation, Uri.parse("shadow-offline://song/resource.mp3")).build(),
            state, 0, 0, 100, if (state == Download.STATE_STOPPED) 1 else 0, Download.FAILURE_REASON_NONE, progress)

    @Test fun pausedAndEmptyQueuesStopPollingButWaitingDownloadsStayMonitored() {
        assertFalse(emptyList<Download>().needsMonitoring())
        val idle = listOf(download(Download.STATE_STOPPED), download(Download.STATE_REMOVING), download(Download.STATE_COMPLETED))
        assertFalse(idle.needsMonitoring())
        assertTrue((idle + download(Download.STATE_QUEUED)).needsMonitoring())
        assertTrue((idle + download(Download.STATE_DOWNLOADING)).needsMonitoring())
    }

    @Test fun samplesOnlyChangedProgressForTheCurrentOperation() {
        val sampler = MediaProgressSampler()
        val progress = DownloadProgress().apply { bytesDownloaded = 12 }
        val active = listOf(download(Download.STATE_STOPPED), download(Download.STATE_DOWNLOADING, progress))
        assertEquals(MediaProgressSampler.Sample("song", "op", 12, 100), sampler.changed(active))
        assertNull(sampler.changed(active))
        progress.bytesDownloaded = 42
        assertEquals(42L, sampler.changed(active)?.bytes)
        assertEquals("next", sampler.changed(listOf(download(Download.STATE_DOWNLOADING, progress, "next")))?.operation)
        assertNull(sampler.changed(listOf(download(Download.STATE_STOPPED))))
    }
}

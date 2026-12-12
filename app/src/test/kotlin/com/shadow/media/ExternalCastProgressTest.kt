package com.shadow.media

import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.MediaKey
import com.shadow.media.model.PlayMethod
import com.shadow.media.model.PlaybackCandidate
import com.shadow.media.network.DlnaPosition
import org.junit.Assert.*
import org.junit.Test

class ExternalCastProgressTest {
    private val store = CastReturnPositions()
    private val version = ExternalMediaEntry("film:version:cut", "mdc:one", "Film", "https://example.com/video")
    private val key = version.castKey
    private val remote = CastPlaybackState(positionMs = 43_000, durationMs = 90_000)

    @Test fun rendererResetOnStopPreservesTheExternalPositionButExplicitSeekToZeroWins() {
        val stopped = DlnaPosition(0, 0, "STOPPED", "")
        assertEquals(remote, remote.pollPosition(stopped, 0, external = true))
        assertEquals(remote, remote.pollPosition(stopped.copy(transport = "NO_MEDIA_PRESENT"), 0, external = true))
        assertEquals(0L, remote.pollPosition(stopped.copy(transport = "PAUSED_PLAYBACK"), 0, external = true).positionMs)
        assertEquals(3_000L, remote.pollPosition(stopped, 3_000, external = false).positionMs)
    }

    @Test fun extensionlessCastUsesTheRefreshedTypeThenTheOriginalAndFinallyTheFilename() {
        val old = version.copy(mimeType = "video/webm")
        val fresh = PlaybackCandidate("https://example.com/refreshed", PlayMethod.DIRECT_STREAM, emptyMap(),
            mimeType = "Application/X-MpegURL; charset=UTF-8")
        val prepared = prepareExternalCast(old, fresh, 15_000)
        assertEquals("application/vnd.apple.mpegurl", prepared.mime)
        assertEquals(prepared.mime, prepared.entry.mimeType)
        assertEquals(fresh.url, prepared.entry.url)
        assertEquals(15_000L, prepared.positionMs)
        assertEquals("video/webm", prepareExternalCast(old, fresh.copy(mimeType = "application/octet-stream"), 0).mime)
        assertEquals("video/webm", prepareExternalCast(old, null, 0).mime)
        val guessed = prepareExternalCast(version, fresh.copy(url = "https://example.com/cut.mkv?v=1", mimeType = "bad"), 0)
        assertEquals("video/x-matroska", guessed.mime)
        assertNull(guessed.entry.mimeType)
    }

    @Test fun pausedLocalUpdatesUseCastPositionUnderTheOriginalSourceAndVersion() {
        store.start(key)
        store.save(key, remote)
        assertEquals(MediaKey("external:mdc:one", version.id), externalHistoryKey(version.sourceId, version.id))
        assertNull(store.get(externalHistoryKey(version.sourceId, version.id)))
        assertEquals(CastProgress(43_000, 90_000), store.externalProgress(version, 3_000, null, false))
        for (other in listOf(version.copy(sourceId = "mdc:two"), version.copy(id = "film:version:other"))) {
            assertEquals(CastProgress(3_000, 88_000), store.externalProgress(other, 3_000, 88_000, false))
        }
        assertEquals(CastProgress(54_000, 90_000), store.externalProgress(version, 54_000, 90_000, true))
    }

    @Test fun stopKeepsOneReturnSeekForThePausedPageThenLocalPlaybackWins() {
        store.start(key)
        store.save(key, remote)
        store.finish(key)
        assertEquals(43_000L, store.externalProgress(version, 3_000, null, false).positionMs)
        assertEquals(43_000L, store.take(key))
        assertNull(store.take(key))
        assertEquals(6_000L, store.externalProgress(version, 6_000, null, false).positionMs)
    }

    @Test fun delayedStopOrFinalPollCannotReArmAConsumedSeek() {
        store.start(key)
        store.save(key, remote)
        store.save(key, remote.copy(positionMs = 65_000))
        assertEquals(65_000L, store.take(key))
        store.save(key, remote)
        store.finish(key)
        assertNull(store.get(key))
    }

    @Test fun leavingAfterStopCapturesTheFinalPositionWithoutPinningANewSessionToIt() {
        store.start(key)
        store.save(key, remote.copy(durationMs = 0))
        store.finish(key)
        val snapshot = store.externalProgress(version, 2_000, 89_000, false)
        store.externalPlayer(key, attached = false)
        store.externalPlayer(key, attached = true)
        assertEquals(CastProgress(43_000, 89_000), snapshot)
        assertEquals(CastProgress(0, null), store.externalProgress(version, 0, null, false))
    }

    @Test fun castOutlivingThePlayerDropsItsReturnSeekOnceStopped() {
        store.start(key)
        store.externalPlayer(key, attached = false)
        store.save(key, remote)
        assertEquals(43_000L, store.get(key)?.positionMs)
        store.finish(key)
        assertNull(store.get(key))
        store.start(key)
        store.externalPlayer(key, attached = false)
        store.externalPlayer(key, attached = true)
        store.save(key, remote)
        store.finish(key)
        assertEquals(43_000L, store.take(key))
    }

    @Test fun localAndCachedPlaybackRemainUntouchedAndOtherPlayersCannotConsumeEmbyPosition() {
        val cached = version.copy(sourceId = "emby:one", id = "work", url = "shadow-cached:work")
        assertEquals(CastProgress(4_000, 44_000), store.externalProgress(cached, 4_000, 44_000, false))
        store.start(cached.castKey)
        store.save(cached.castKey, remote)
        store.externalPlayer(key, attached = false)
        assertNull(store.take(key))
        store.finish(cached.castKey)
        assertEquals(43_000L, store.take(cached.castKey))
    }
}

package com.shadow.media

import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.MediaKey
import com.shadow.media.model.PlayMethod
import com.shadow.media.model.PlaybackCandidate
import com.shadow.media.network.DlnaPosition
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ExternalCastProgressTest {
    private val store = CastReturnPositions()
    private val version = ExternalMediaEntry("film:version:cut", "mdc:one", "Film", "https://example.com/video")
    private val key = version.castKey
    private val remote = CastPlaybackState(positionMs = 43_000, durationMs = 90_000)

    @Test fun failedSetupDoesNotSeedAZeroAndAnExplicitSeekToZeroStillSaves() {
        val recorded = mutableListOf<CastProgress>()
        val target = CastHistoryTarget({ true }) { recorded += it }
        store.start(key, target)
        store.finish(key)
        assertNull(store.take(key))
        assertTrue(recorded.isEmpty())
        store.start(key, target)
        store.save(key, remote.copy(positionMs = 0))
        store.finish(key)
        assertEquals(listOf(CastProgress(0, 90_000)), recorded)
    }

    @Test fun returningToLocalPlaybackStopsAllLaterCastWritesToTheSameSession() {
        val positions = mutableListOf<Long>()
        store.start(key, CastHistoryTarget({ true }) { positions += it.positionMs })
        store.save(key, remote)
        store.checkpoint(key)
        assertEquals(43_000L, store.take(key))
        positions += 1_000L // Local seek after the return position has been consumed.
        store.save(key, remote.copy(positionMs = 50_000))
        store.checkpoint(key)
        store.finish(key)
        assertEquals(listOf(43_000L, 1_000L), positions)
    }

    @Test fun reopeningTheSameVideoRejectsTheOldCastHistoryAndItsReturnPosition() = runTest {
        val history = VideoHistoryWriter(backgroundScope) { }
        val owner = history.begin(version.historyKey)
        val captured = history.current(version.historyKey)
        assertSame(owner, captured)
        store.start(key, CastHistoryTarget({ history.owns(captured) }) { fail("obsolete cast write") })
        store.save(key, remote)
        assertEquals(43_000L, store.get(key)?.positionMs)
        val next = history.begin(version.historyKey)
        assertNull(store.get(key))
        store.save(key, remote.copy(positionMs = 60_000))
        store.checkpoint(key)
        store.finish(key)
        assertNull(store.take(key))
        assertTrue(history.owns(next))
    }

    @Test fun rendererResetOnStopPreservesDirectAndTranscodedPositionsButExplicitSeekToZeroWins() {
        val stopped = DlnaPosition(0, 0, "STOPPED", "")
        assertEquals(remote, remote.pollPosition(stopped, 0))
        assertEquals(remote, remote.pollPosition(stopped.copy(transport = "NO_MEDIA_PRESENT"), 0))
        assertEquals(0L, remote.pollPosition(stopped.copy(transport = "PAUSED_PLAYBACK"), 0).positionMs)
        assertEquals(remote, remote.pollPosition(stopped, 3_000))
        assertEquals(3_000L, remote.pollPosition(stopped.copy(transport = "PLAYING"), 3_000).positionMs)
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
        assertNull(store.get(key.copy(sourceId = "external:mdc:one")))
        assertEquals(CastProgress(43_000, 90_000), store.externalProgress(version, 3_000, null, false))
        for (other in listOf(version.copy(sourceId = "mdc:two"), version.copy(id = "film:version:other"))) {
            assertEquals(CastProgress(3_000, 88_000), store.externalProgress(other, 3_000, 88_000, false))
        }
        assertEquals(CastProgress(54_000, 90_000), store.externalProgress(version, 54_000, 90_000, true))
    }

    @Test fun duplicateQueueEntriesCannotConsumeOrInheritEachOthersCastPosition() {
        val first = version.copy(queueEntryId = "first")
        val second = version.copy(queueEntryId = "second")
        store.start(first.castKey)
        store.save(first.castKey, remote)
        store.localPlayer(second.castKey, attached = true)
        assertNull(store.take(second.castKey))
        assertNull(store.get(version.castKey))
        assertEquals(CastProgress(0, null), store.externalProgress(second, 0, null, false))
        assertEquals(43_000L, store.take(first.castKey))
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

    @Test fun embyHistoryCapturesTheRendererDurationAndPositionBeforeTheReturnSeek() {
        val emby = CastKey("emby:one", "movie")
        store.start(emby)
        store.save(emby, remote)
        val captured = store.playbackProgress(emby, 5_000, 10_000)
        assertEquals(43_000L, store.take(emby))
        assertEquals(CastProgress(43_000, 90_000), captured)
        assertEquals(CastProgress(7_000, 10_000), store.playbackProgress(emby, 7_000, 10_000))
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
        store.localPlayer(key, attached = false)
        store.localPlayer(key, attached = true)
        assertEquals(CastProgress(43_000, 89_000), snapshot)
        assertEquals(CastProgress(0, null), store.externalProgress(version, 0, null, false))
    }

    @Test fun castOutlivingThePlayerDropsItsReturnSeekOnceStopped() {
        store.start(key)
        store.localPlayer(key, attached = false)
        store.save(key, remote)
        assertEquals(43_000L, store.get(key)?.positionMs)
        store.finish(key)
        assertNull(store.get(key))
        store.start(key)
        store.localPlayer(key, attached = false)
        store.localPlayer(key, attached = true)
        store.save(key, remote)
        store.finish(key)
        assertEquals(43_000L, store.take(key))
    }

    @Test fun localAndCachedPlaybackRemainUntouchedAndOtherPlayersCannotConsumeEmbyPosition() {
        val cached = version.copy(sourceId = "emby:one", id = "work", url = "shadow-cached:work")
        assertEquals(CastProgress(4_000, 44_000), store.externalProgress(cached, 4_000, 44_000, false))
        store.start(cached.castKey)
        store.save(cached.castKey, remote)
        store.localPlayer(key, attached = false)
        assertNull(store.take(key))
        store.finish(cached.castKey)
        assertEquals(43_000L, store.take(cached.castKey))
    }
}

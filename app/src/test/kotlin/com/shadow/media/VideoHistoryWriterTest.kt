package com.shadow.media

import com.shadow.media.database.MediaHistoryEntity
import com.shadow.media.model.MediaKey
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class VideoHistoryWriterTest {
    private val key = MediaKey("mdc-tvbox:account", "site:work:disc3")
    private fun row(position: Long) = MediaHistoryEntity(key.stableId, key.providerId, key.itemId, "电影",
        positionMs = position, lastPlayedAtEpochMs = 1)

    @Test fun lateHeartbeatsAndDisposalCannotUndoARewindOrReviveAnEndedSession() = runTest {
        val rows = mutableListOf<MediaHistoryEntity>()
        val writer = VideoHistoryWriter(backgroundScope) { rows.add(it) }
        val session = writer.begin(key)
        assertTrue(writer.save(session, row(50_000)))
        val heartbeat = session.capture()
        assertTrue(writer.save(session, row(10_000)))
        assertFalse(writer.save(session, row(60_000), heartbeat))
        testScheduler.runCurrent()
        assertEquals(10_000L, rows.single().positionMs)
        assertTrue(writer.save(session, row(100_000).copy(completed = true), terminal = true))
        assertFalse(writer.save(session, row(95_000)))
        testScheduler.runCurrent()
        assertTrue(rows.last().completed)
        val replay = writer.begin(key)
        assertFalse(writer.save(session, row(0)))
        assertFalse(writer.save(writer.begin(key.copy(providerId = "other")), row(5_000)))
        assertTrue(writer.save(replay, row(10_000)))
        testScheduler.runCurrent()
        assertEquals(10_000L, rows.last().positionMs)
        assertFalse(rows.last().completed)
    }

    @Test fun explicitZeroAndExactVolumeBeatHistoryAndCrossCutTransfer() = runTest {
        suspend fun saved(actual: MediaKey) = if (actual == key) 1_234_500L else 42_000L
        assertEquals(1_234_500L, tvBoxStartPosition(key, key, null, 0, ::saved))
        assertEquals(0L, tvBoxStartPosition(key, key, 0, 0, ::saved))
        assertEquals(12_500L, tvBoxStartPosition(key, key, 12_500, 0, ::saved))
        assertEquals(42_000L, tvBoxStartPosition(key, key.copy(itemId = "site:work:disc2"), null, 1_234_500, ::saved))
        assertEquals(0L, tvBoxStartPosition(key, key.copy(itemId = "site:work:newcut"), 90_000, 0) { 0 })
    }

}

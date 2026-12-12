package com.shadow.media.audio

import androidx.media3.common.Player
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import com.shadow.media.database.*

class AudioQueuePersistenceTest {
    private fun snapshot() = AudioQueueSnapshot(AudioQueueEntity("AUDIOBOOK", "second", 12345, 1.75f, 2, true), listOf(
        AudioQueueEntryEntity("first", "AUDIOBOOK", "same-asset", "v1", 0, 2),
        AudioQueueEntryEntity("second", "AUDIOBOOK", "same-asset", "v1", 1, 0),
        AudioQueueEntryEntity("third", "AUDIOBOOK", "other-asset", "v2", 2, 1),
    ))

    @Test fun duplicateTracksRestoreTheSelectedOccurrenceAndActualShuffleOrder() {
        val saved = snapshot()
        assertEquals(saved, saved.retaining(setOf("first", "second", "third")))
        assertEquals(listOf("second", "third", "first"), saved.entries.sortedBy { it.shuffleOrdinal }.map { it.entryId })
    }
    @Test fun removingTheCurrentOccurrenceSelectsItsSuccessorWithoutReusingPosition() {
        val restored = snapshot().retaining(setOf("first", "third"))
        assertEquals("third", restored.queue.currentEntryId)
        assertEquals(0L, restored.queue.positionMs)
        assertEquals(listOf(1, 0), restored.entries.map { it.shuffleOrdinal })
    }
    @Test fun missingSongResumesTheNextShuffleOccurrenceWithoutReorderingThePlaylist() {
        val base = snapshot()
        val saved = AudioQueueSnapshot(
            base.queue.copy(id = "MUSIC", currentEntryId = "third"),
            base.entries.map { it.copy(queueId = "MUSIC") },
        )
        val valid = setOf("first", "second")
        val restored = saved.retaining(valid)
        // Playback order was second -> third -> first. The two surviving entries share one asset.
        assertEquals("first", restored.queue.currentEntryId)
        assertEquals(0L, restored.queue.positionMs)
        assertEquals(listOf("first", "second"), restored.entries.map { it.entryId })
        assertEquals(listOf(1, 0), restored.entries.map { it.shuffleOrdinal })
        assertEquals("second", saved.copy(queue = saved.queue.copy(shuffleEnabled = false)).retaining(valid).queue.currentEntryId)
        assertEquals("second", base.copy(queue = base.queue.copy(currentEntryId = "third")).retaining(valid).queue.currentEntryId)
    }

    @Test fun removingLastShuffledOccurrenceWrapsOnlyWhenRepeatingThePlaylist() {
        val base = snapshot()
        val saved = AudioQueueSnapshot(
            base.queue.copy(id = "MUSIC", currentEntryId = "first", repeatMode = Player.REPEAT_MODE_ALL),
            base.entries.map { it.copy(queueId = "MUSIC") },
        )
        val valid = setOf("second", "third")
        assertEquals("second", saved.retaining(valid).queue.currentEntryId)
        val once = saved.copy(queue = saved.queue.copy(repeatMode = Player.REPEAT_MODE_OFF))
        assertEquals("third", once.retaining(valid).queue.currentEntryId)
    }

    @Test fun missingPredecessorDoesNotResetCurrentTrackPosition() {
        val restored = snapshot().retaining(setOf("second", "third"))
        assertEquals("second", restored.queue.currentEntryId)
        assertEquals(12345L, restored.queue.positionMs)
        assertEquals(listOf(0, 1), restored.entries.map { it.ordinal })
    }
    @Test fun allMissingAssetsRestoreAnEmptyQueue() {
        val restored = snapshot().retaining(emptySet())
        assertNull(restored.queue.currentEntryId)
        assertEquals(0L, restored.queue.positionMs)
        assertTrue(restored.entries.isEmpty())
    }
    @Test fun invalidLegacyParametersAreNormalized() {
        val saved = snapshot().let { it.copy(queue = it.queue.copy(speed = Float.NaN, positionMs = -1, repeatMode = 9)) }
        val restored = saved.retaining(saved.entries.map { it.entryId }.toSet())
        assertEquals(1f, restored.queue.speed)
        assertEquals(0L, restored.queue.positionMs)
        assertEquals(0, restored.queue.repeatMode)
    }
    @Test fun positionTicksDoNotReplaceEntriesAndEditsRemainIndependent() = runBlocking {
        val dao = MemoryQueueDao()
        val saved = snapshot()
        dao.save(saved)
        dao.save(saved.copy(queue = saved.queue.copy(positionMs = 90000)))
        assertEquals(1, dao.entryWrites)
        assertEquals(90000L, dao.load("AUDIOBOOK")!!.queue.positionMs)
        dao.save(saved.retaining(setOf("first", "third")))
        assertEquals(2, dao.entryWrites)
        assertEquals(listOf("first", "third"), dao.load("AUDIOBOOK")!!.entries.map { it.entryId })
    }
    @Test fun pendingSavesSurviveWriterOwnershipChangesAndFlushBeforeRestore() = runBlocking {
        val dao = MemoryQueueDao()
        val saved = snapshot()
        AudioQueuePersistence.Writer(dao).save(saved)
        AudioQueuePersistence.Writer(dao).save(saved.copy(queue = saved.queue.copy(currentEntryId = "third", positionMs = 45678)))
        AudioQueuePersistence.flush()
        assertEquals(2, dao.fullReads)
        assertEquals("third", dao.load("AUDIOBOOK")!!.queue.currentEntryId)
        assertEquals(45678L, dao.load("AUDIOBOOK")!!.queue.positionMs)
    }

    @Test fun positionOnlyChangesAvoidReadingAllEntriesAndDuplicateCallbacksDoNotWrite() = runBlocking {
        val dao = MemoryQueueDao()
        val writer = AudioQueuePersistence.Writer(dao)
        val first = snapshot()
        writer.save(first)
        val next = first.copy(queue = first.queue.copy(currentEntryId = "first", positionMs = 5678))
        repeat(8) { writer.save(next) }
        AudioQueuePersistence.flush()
        assertEquals(1, dao.fullReads)
        assertEquals(2, dao.headerWrites)
        assertEquals(1, dao.entryWrites)
        assertEquals(next.queue, dao.queue)
        val edited = next.retaining(setOf("first", "third"))
        writer.save(edited)
        AudioQueuePersistence.flush()
        assertEquals(2, dao.fullReads)
        assertEquals(2, dao.entryWrites)
        assertEquals(edited.entries, dao.entries)
    }

    @Test fun failedStructuralSaveCannotBeSkippedByTheNextTick() = runBlocking {
        val dao = MemoryQueueDao()
        val writer = AudioQueuePersistence.Writer(dao)
        val original = snapshot()
        writer.save(original)
        AudioQueuePersistence.flush()
        val edited = original.retaining(setOf("first", "second"))
        dao.failNextRead = true
        writer.save(edited)
        AudioQueuePersistence.flush()
        assertNotNull(AudioQueuePersistence.error.value)
        writer.save(edited.copy(queue = edited.queue.copy(positionMs = 222)))
        AudioQueuePersistence.flush()
        assertNull(AudioQueuePersistence.error.value)
        assertEquals(edited.entries, dao.entries)
        assertEquals(222L, dao.queue?.positionMs)
    }

    @Test fun identicalTimelineRebuildAvoidsRoomReadButShuffleChangeStillSavesEntries() = runBlocking {
        val dao = MemoryQueueDao()
        val writer = AudioQueuePersistence.Writer(dao)
        writer.save(snapshot())
        val refreshed = snapshot().let { it.copy(queue = it.queue.copy(positionMs = 5678)) }
        writer.save(refreshed)
        AudioQueuePersistence.flush()
        assertEquals(1, dao.fullReads)
        assertEquals(2, dao.headerWrites)
        assertEquals(5678L, dao.queue?.positionMs)
        val shuffled = refreshed.copy(entries = refreshed.entries.map { it.copy(shuffleOrdinal = it.ordinal) })
        writer.save(shuffled)
        AudioQueuePersistence.flush()
        assertEquals(2, dao.fullReads)
        assertEquals(2, dao.entryWrites)
        assertEquals(shuffled.entries, dao.entries)
    }

    private class MemoryQueueDao : AudioQueueDao {
        var queue: AudioQueueEntity? = null
        var entries = emptyList<AudioQueueEntryEntity>()
        var entryWrites = 0
        var fullReads = 0
        var headerWrites = 0
        var failNextRead = false
        override suspend fun load(id: String): AudioQueueSnapshot? {
            fullReads++
            if (failNextRead) { failNextRead = false; error("Simulated read failure") }
            return queue?.let { AudioQueueSnapshot(it, entries) }
        }
        override suspend fun putQueue(queue: AudioQueueEntity) { this.queue = queue; headerWrites++ }
        override suspend fun putEntries(entries: List<AudioQueueEntryEntity>) { this.entries = entries; entryWrites++ }
        override suspend fun removeEntries(id: String) { entries = emptyList() }
    }
}

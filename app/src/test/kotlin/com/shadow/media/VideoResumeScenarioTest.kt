package com.shadow.media

import android.app.Application
import androidx.paging.PagingSource
import androidx.room.Room
import com.shadow.media.database.*
import com.shadow.media.model.MediaKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class VideoResumeScenarioTest {
    private val key = MediaKey("tvbox:source", "show::0::1")
    private val legacy = key.copy(providerId = "external:${key.providerId}")

    @Test fun offlinePlaybackPreservesTheOccurrenceAndPausedIntent() {
        val asset = LibraryAssetEntity("movie", "local-video", "film.mp4", "电影", kind = "MOVIE", format = "mp4", addedAt = 1)
        val paused = asset.videoEntry(1234, playing = false, queueEntryId = "second")
        assertEquals("second", paused.queueEntryId)
        assertFalse(paused.playWhenReady)
        assertEquals(1234L, paused.startPositionMs)
        assertEquals("shadow-cached://movie/resource.mp4", paused.url)
        assertNull(asset.videoEntry(-1).queueEntryId)
        assertEquals(0L, asset.videoEntry(-1).startPositionMs)
    }

    @Test fun onlineAndDownloadedPlaybackShareOneResumePointEvenWithOldHistory() = runBlocking {
        assertEquals(key, externalHistoryKey(key.providerId, key.itemId))
        assertEquals(key, externalHistoryKey(key.providerId, key.itemId, cached = true))
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ShadowMediaDatabase::class.java).build()
        try {
            val local = LocalMediaStateRepository(db.dao())
            suspend fun save(id: MediaKey, time: Long, completed: Boolean = false) {
                local.recordHistory(MediaHistoryEntity(id.stableId, id.providerId, id.itemId, "剧集",
                    positionMs = time * 1000, completed = completed, lastPlayedAtEpochMs = time))
            }
            suspend fun visible(): List<ContinueRow> {
                val result = db.libraryStateDao().continuing(listOf(key.providerId), listOf("MOVIE"))
                    .load(PagingSource.LoadParams.Refresh(null, 20, false))
                return (result as PagingSource.LoadResult.Page).data
            }
            save(legacy, 20)
            assertEquals(20_000L, local.history(key.stableId)?.positionMs)
            save(key, 10)
            assertEquals(20_000L, visible().single().positionMs)
            save(key, 20)
            assertEquals("history:${key.stableId}", visible().single().rowId)
            save(legacy, 30, completed = true)
            assertTrue(visible().isEmpty())
            assertTrue(local.history(key.stableId)!!.completed)
            assertEquals(0L, local.resumePosition(key))
            assertNull(db.libraryStateDao().latestContinuing(listOf(key.providerId)).first())
            save(key, 40)
            assertEquals(40_000L, visible().single().positionMs)
            assertEquals(40_000L, local.resumePosition(key))
        } finally { db.close() }
    }
}

package com.shadow.media.audio

import androidx.room.Room
import com.shadow.media.database.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class AudioQueueMetadataTest {
    @Test fun batchedReadsDeduplicateIdsWithoutMixingChapterRevisionsOrLoadingNonAudio() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ShadowMediaDatabase::class.java).build()
        try {
            for ((id, kind) in listOf("song" to "MUSIC", "book" to "AUDIOBOOK", "text" to "BOOK")) {
                db.libraryDao().putAsset(LibraryAssetEntity(id, "local", id, id, author = "Narrator",
                    kind = kind, format = "mp3", revision = "v2", addedAt = 1))
            }
            val dao = db.musicDao()
            dao.putTrack(MusicTrackEntity("song", album = "Album", artist = "Singer", track = 2, lyrics = "x".repeat(50_000)))
            db.chapterDao().insert(listOf(
                AudioChapterEntity("book", "2", "v2", "track", "Second", 100, null),
                AudioChapterEntity("book", "1", "v2", "track", "First", 0, 100),
                AudioChapterEntity("book", "0", "v1", "track", "Obsolete", 0, 100),
            ))
            val sizes = mutableListOf<Int>()
            val batches = object : MusicDao by dao {
                override suspend fun queueSources(ids: List<String>): List<AudioQueueSource> {
                    sizes += ids.size
                    return dao.queueSources(ids)
                }
                override suspend fun queueChapters(ids: List<String>): List<AudioChapterEntity> {
                    sizes += ids.size
                    return dao.queueChapters(ids)
                }
            }
            val ids = listOf("song", "book", "text") + List(1997) { "missing-$it" }
            val loaded = batches.queueMetadata(ids)
            assertEquals(List(10) { 400 }, sizes)
            assertEquals(setOf("book", "song"), loaded.keys)
            assertEquals("Singer", loaded.getValue("song").source.artist)
            assertEquals("Album", loaded.getValue("song").source.album)
            assertEquals("Narrator", loaded.getValue("book").source.artist)
            assertEquals(listOf("First", "Second"), loaded.getValue("book").chapters.map { it.title })
            sizes.clear()
            assertEquals(setOf("song"), batches.queueMetadata(List(2000) { "song" }).keys)
            assertEquals(listOf(1, 1), sizes)
        } finally { db.close() }
    }
}

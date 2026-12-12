package com.shadow.media

import androidx.paging.PagingSource
import androidx.room.Room
import com.shadow.media.database.*
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = android.app.Application::class)
class MusicPlaylistTest {
    private lateinit var db: ShadowMediaDatabase
    private val dao get() = db.musicDao()
    private val playlist = MusicFilter(playlist = "mix")

    @Before fun setup() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ShadowMediaDatabase::class.java).build()
        for ((id, title) in listOf("a" to "Alpha", "b" to "Blue")) {
            db.libraryDao().putAsset(LibraryAssetEntity(id, "local", id, title, kind = "MUSIC", format = "mp3", addedAt = 1))
            dao.putTrack(MusicTrackEntity(id, artist = if (id == "a") "100%_Live" else "100xxLive"))
        }
        dao.putPlaylist(MusicPlaylistEntity("mix", "Mix", 1))
        dao.append("mix", listOf("a", "missing", "b", "a"))
    }

    @After fun close() = db.close()

    private suspend fun visible(filter: MusicFilter): List<MusicRow> {
        val source = filter.page(dao)
        return try {
            val page = source.load(PagingSource.LoadParams.Refresh(null, 50, false))
            (page as PagingSource.LoadResult.Page).data
        } finally { source.invalidate() }
    }

    @Test fun filteredRowsAndQueuePreserveEachOccurrenceAndSkipMissingSongs() = runBlocking {
        val rows = visible(playlist)
        val ids = listOf("a", "b", "a")
        assertEquals(ids, rows.map { it.asset.id })
        assertEquals(3, rows.mapNotNull { it.playlistEntryId }.distinct().size)
        assertEquals(MusicQueue(ids), playlist.playlistSelection(dao, null))
        assertEquals(MusicQueue(ids, 2), playlist.playlistSelection(dao, rows.last().playlistEntryId))
        val blue = playlist.copy(query = "Blue")
        assertEquals(listOf("b"), visible(blue).map { it.asset.id })
        assertEquals(MusicQueue(listOf("b")), blue.playlistSelection(dao, null))
        assertNull(blue.playlistSelection(dao, rows.first().playlistEntryId))
        val escaped = playlist.copy(query = "%_")
        assertEquals(listOf("a", "a"), visible(escaped).map { it.asset.id })
        assertEquals(MusicQueue(listOf("a", "a"), 1), escaped.playlistSelection(dao, rows.last().playlistEntryId))
        assertEquals(listOf("a", "b"), visible(MusicFilter()).map { it.asset.id })
    }

    @Test fun aTapTracksTheEntryAcrossReorderingAndNeverFallsBackToAnotherDuplicate() = runBlocking {
        val entries = dao.entries("mix").map { it.entryId }
        val target = entries.last()
        dao.reorder("mix", listOf(entries[2], target, entries[0], entries[1]))
        assertEquals(MusicQueue(listOf("b", "a", "a"), 1), playlist.playlistSelection(dao, target))
        dao.deleteEntry(target)
        assertNull(playlist.playlistSelection(dao, target))
    }

    @Test fun aTapBeyondTheQueueLimitIsPlayableInItsOwnWindow() = runBlocking {
        dao.append("mix", List(1997) { "a" } + listOf("b", "a"))
        val target = dao.entries("mix").last().entryId
        assertEquals(2000, playlist.playlistSelection(dao, null)?.ids?.size)
        assertEquals(MusicQueue(listOf("b", "a"), 1), playlist.playlistSelection(dao, target))
    }
}

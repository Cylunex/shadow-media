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

    private suspend fun visible(filter: MusicFilter, offset: Int? = null): List<MusicRow> {
        val source = filter.page(dao)
        return try {
            val page = source.load(PagingSource.LoadParams.Refresh(offset, 50, false))
            (page as PagingSource.LoadResult.Page).data
        } finally { source.invalidate() }
    }

    @Test fun filteredRowsAndQueuePreserveEachOccurrenceAndSkipMissingSongs() = runBlocking {
        val rows = visible(playlist)
        val ids = listOf("a", "b", "a")
        assertEquals(ids, rows.map { it.asset.id })
        assertEquals(3, rows.mapNotNull { it.playlistEntryId }.distinct().size)
        assertEquals(MusicQueue(ids), playlist.selection(dao, null))
        assertEquals(MusicQueue(ids, 2), playlist.selection(dao, rows.last()))
        val blue = playlist.copy(query = "Blue")
        assertEquals(listOf("b"), visible(blue).map { it.asset.id })
        assertEquals(MusicQueue(listOf("b")), blue.selection(dao, null))
        assertNull(blue.selection(dao, rows.first()))
        val escaped = playlist.copy(query = "%_")
        assertEquals(listOf("a", "a"), visible(escaped).map { it.asset.id })
        assertEquals(MusicQueue(listOf("a", "a"), 1), escaped.selection(dao, rows.last()))
        assertEquals(listOf("a", "b"), visible(MusicFilter()).map { it.asset.id })
    }

    @Test fun aTapTracksTheEntryAcrossReorderingAndNeverFallsBackToAnotherDuplicate() = runBlocking {
        val entries = dao.entries("mix").map { it.entryId }
        val target = visible(playlist).last()
        dao.reorder("mix", listOf(entries[2], entries.last(), entries[0], entries[1]))
        assertEquals(MusicQueue(listOf("b", "a", "a"), 1), playlist.selection(dao, target))
        dao.deleteEntry(entries.last())
        assertNull(playlist.selection(dao, target))
    }

    @Test fun aTapBeyondTheQueueLimitIsPlayableInItsOwnWindow() = runBlocking {
        dao.append("mix", List(1997) { "a" } + listOf("b", "a"))
        val target = visible(playlist, offset = 2000).last()
        assertEquals(2000, playlist.selection(dao, null)?.ids?.size)
        assertEquals(MusicQueue(listOf("b", "a"), 1), playlist.selection(dao, target))
    }

    @Test fun tappingAnAlbumTrackPreservesDiscOrderAndFollowingTracks() = runBlocking {
        dao.putTrack(MusicTrackEntity("a", albumKey = "album", disc = 2, track = 1))
        dao.putTrack(MusicTrackEntity("b", albumKey = "album", disc = 1, track = 2))
        val album = MusicFilter(album = "album")
        val rows = visible(album)
        assertEquals(listOf("b", "a"), rows.map { it.asset.id })
        assertEquals(MusicQueue(listOf("b", "a")), album.selection(dao, rows.first()))
        assertEquals(MusicQueue(listOf("b", "a"), 1), album.selection(dao, rows.last()))
        assertEquals(MusicQueue(listOf("a")), album.copy(query = "Alpha").selection(dao, rows.last()))
        assertNull(album.copy(query = "Alpha").selection(dao, rows.first()))
        assertNull(album.selection(dao, visible(playlist).first()))
    }

    @Test fun recentlyPlayedAndFavoriteQueuesMatchTheFilteredLibrary() = runBlocking {
        dao.putListening(MusicListeningEntity("a", lastPlayedAt = 10))
        dao.putListening(MusicListeningEntity("b", lastPlayedAt = 20))
        db.libraryDao().favorite("b", true)
        for (filter in listOf(MusicFilter(recent = true), MusicFilter(favorite = true), MusicFilter(query = "%_"))) {
            val rows = visible(filter)
            assertEquals(MusicQueue(rows.map { it.asset.id }, rows.lastIndex), filter.selection(dao, rows.last()))
        }
    }
}

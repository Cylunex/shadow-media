package com.shadow.media

import androidx.paging.PagingSource
import androidx.room.Room
import com.shadow.media.database.*
import kotlinx.coroutines.flow.first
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

    @Test fun deepTapReadsOnlyItsWindowAndAStaleHintNeverSelectsAnotherOccurrence() = runBlocking {
        dao.append("mix", List(3997) { "a" } + listOf("b", "a"))
        val target = visible(playlist, offset = 4000).last()
        val offsets = mutableListOf<Int>()
        val delegate = dao
        val counted = object : MusicDao by delegate {
            override suspend fun playlistQueue(playlist: String, query: String, limit: Int, offset: Int): List<MusicPlaylistEntryEntity> {
                offsets += offset
                return delegate.playlistQueue(playlist, query, limit, offset)
            }
        }
        val expected = MusicQueue(listOf("b", "a"), 1)
        assertEquals(expected, playlist.selection(counted, target, indexHint = 4001))
        assertEquals(listOf(4000), offsets)
        offsets.clear()
        assertEquals(expected, playlist.selection(counted, target, indexHint = 2001))
        assertEquals(listOf(2000, 0, 4000), offsets)
        offsets.clear()
        val chosen = requireNotNull(target.playlistEntryId)
        assertTrue(dao.moveToPosition("mix", chosen, 0))
        val moved = requireNotNull(playlist.selection(counted, target, indexHint = 4001))
        assertEquals(0, moved.startIndex)
        assertEquals(2000, moved.ids.size)
        assertEquals(listOf(4000, 0), offsets)
        offsets.clear()
        dao.deleteEntry(chosen)
        assertNull(playlist.selection(counted, target, indexHint = 4001))
        assertEquals(listOf(4000, 0, 2000), offsets)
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

    @Test fun editorPagesRetainMissingEntriesAndAMoveAfterTwoThousandOnlyChangesItsNeighbours() = runBlocking {
        dao.append("mix", List(1996) { "a" } + listOf("b", "a"))
        val source = dao.playlistEditor("mix")
        try {
            assertTrue(source.jumpingSupported)
            val first = source.load(PagingSource.LoadParams.Refresh(0, 20, true)) as PagingSource.LoadResult.Page
            assertEquals(listOf("Alpha", null, "Blue", "Alpha"), first.data.take(4).map { it.title })
            assertEquals(2002, first.itemsAfter + first.data.size)
            val last = source.load(PagingSource.LoadParams.Append(2000, 20, true)) as PagingSource.LoadResult.Page
            assertEquals(listOf("Blue", "Alpha"), last.data.map { it.title })
            val before = dao.entries("mix")
            val chosen = last.data.last().entryId
            assertTrue(dao.moveToPosition("mix", chosen, 2000))
            val after = dao.entries("mix")
            assertEquals(before.take(2000), after.take(2000))
            assertEquals(chosen, after[2000].entryId)
            assertEquals(before[2000].entryId, after.last().entryId)
        } finally { source.invalidate() }
    }

    @Test fun directMovesResolvePositionsAcrossGapsAndIgnoreStaleOrForeignEntries() = runBlocking {
        val original = dao.entries("mix")
        val selected = original.last().entryId
        dao.deleteEntry(original[1].entryId)
        val visible = listOf(original[0], original[2], original[3]).map { it.entryId }
        assertTrue(dao.moveToPosition("mix", selected, 0))
        assertEquals(listOf(selected, visible[0], visible[1]), dao.entries("mix").map { it.entryId })
        assertTrue(dao.moveToPosition("mix", selected, 2))
        assertFalse(dao.moveToPosition("mix", original[1].entryId, 0))
        assertFalse(dao.moveToPosition("mix", selected, -1))
        assertFalse(dao.moveToPosition("mix", selected, 3))
        dao.createWithSong(newMusicPlaylist("  收藏  ").copy(id = "other"), "b")
        assertFalse(dao.moveToPosition("other", selected, 0))
        assertEquals(visible, dao.entries("mix").map { it.entryId })
        assertEquals("收藏", dao.playlist("other")?.title)
        assertEquals(listOf("b"), dao.entries("other").map { it.assetId })
    }

    @Test fun editorSearchCountsEveryDuplicateButUsesTheAbsolutePositionAcrossGaps() = runBlocking {
        val original = dao.entries("mix")
        dao.createWithSong(newMusicPlaylist("Other"), "a")
        dao.putTrack(MusicTrackEntity("b", album = "夏日精选"))
        suspend fun find(term: String, offset: Int = 0) = dao.playlistMatch("mix", term, offset).first()
        assertEquals(MusicPlaylistMatch(original[0].entryId, 0, 2), find("%_"))
        assertEquals(MusicPlaylistMatch(original[3].entryId, 3, 2), find("aLPHa", 1))
        assertEquals(MusicPlaylistMatch(original[2].entryId, 2, 1), find("夏日"))
        assertNull(find("Alpha", 2))
        assertNull(find("missing"))
        dao.deleteEntry(original[1].entryId)
        assertEquals(MusicPlaylistMatch(original[3].entryId, 2, 2), find("live", 1))
        dao.append("mix", List(2_001) { "a" } + "b")
        assertEquals(MusicPlaylistMatch(dao.entries("mix").last().entryId, 2_004, 2), find("Blue", 1))
    }
}

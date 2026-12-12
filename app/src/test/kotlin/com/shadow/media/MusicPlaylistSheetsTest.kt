package com.shadow.media

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.paging.PagingSource
import androidx.room.Room
import com.shadow.media.database.*
import com.shadow.media.ui.theme.ShadowMediaTheme
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w320dp-h640dp-mdpi", application = android.app.Application::class)
class MusicPlaylistSheetsTest {
    @get:Rule val compose = createMediaComposeRule()
    private lateinit var db: ShadowMediaDatabase
    private val dao get() = db.musicDao()
    private var added by mutableStateOf<MusicPlaylistEntity?>(null)

    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ShadowMediaDatabase::class.java).build()
    }

    @After fun close() = db.close()

    private fun showPicker(playlists: List<MusicPlaylistEntity>) {
        compose.setContent {
            ShadowMediaTheme { Column { MusicPlaylistPicker(playlists, dao, "song") { added = it } } }
        }
    }

    @Test fun theLastOfManyPlaylistsIsReachableByScrollingAndName() {
        val lists = List(80) { MusicPlaylistEntity("list-$it", "歌单 $it", it.toLong()) }
        runBlocking { lists.forEach { dao.putPlaylist(it) } }
        showPicker(lists)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(79)
        compose.onNodeWithText("歌单 79").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextInput("79")
        compose.onNodeWithText("歌单 78").assertDoesNotExist()
        compose.onNodeWithText("歌单 79").performClick()
        compose.waitUntil(10_000) { added != null }
        assertEquals(lists.last(), added)
        assertEquals("song", runBlocking { dao.entries("list-79").single().assetId })
    }

    @Test fun createAndAddDoesNotRequireLeavingTheSong() {
        showPicker(emptyList())
        compose.onNode(hasSetTextAction()).performTextInput("Morning")
        compose.onNodeWithText("新建并加入《Morning》").performClick()
        compose.waitUntil(10_000) { added != null }
        val id = requireNotNull(added).id
        runBlocking {
            assertEquals("Morning", dao.playlist(id)?.title)
            assertEquals("song", dao.entries(id).single().assetId)
        }
    }

    @Test fun movingASpecificDuplicateAndRemovingAMissingSongUpdateTheVisibleOrder() {
        val list = newMusicPlaylist("日常")
        val chosen = runBlocking {
            db.libraryDao().putAsset(LibraryAssetEntity("song", "local", "song", "Alpha", kind = "MUSIC",
                format = "mp3", addedAt = 1))
            dao.putTrack(MusicTrackEntity("song", artist = "Singer"))
            dao.putPlaylist(list)
            dao.append(list.id, listOf("song", "missing", "song"))
            dao.entries(list.id).last().entryId
        }
        // Drive the editor from real Room pages independently of Paging's presentation dispatcher.
        fun page() = runBlocking {
            val source = dao.playlistEditor(list.id)
            try {
                (source.load(PagingSource.LoadParams.Refresh(0, 50, true)) as PagingSource.LoadResult.Page).data
            } finally { source.invalidate() }
        }
        var rows by mutableStateOf(page())
        compose.setContent {
            ShadowMediaTheme {
                val current = rows
                MusicPlaylistEditorContent(list, dao, {}, {}, current.size,
                    rowKey = { current[it].entryId }, rowAt = { current[it] },
                    loading = false, failed = false, retry = {})
            }
        }
        compose.onNodeWithText("2 · 来源条目已移除").assertExists()
        compose.onNodeWithContentDescription("第 3 项操作").performClick()
        compose.onNodeWithText("移动到指定位置").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("2")
        compose.onNodeWithText("移动").performClick()
        compose.waitUntil(10_000) { runBlocking { dao.entries(list.id)[1].entryId == chosen } }
        rows = page()
        compose.onNodeWithText("3 · 来源条目已移除").assertExists()
        assertEquals(chosen, runBlocking { dao.entries(list.id)[1].entryId })
        compose.onNodeWithContentDescription("第 3 项操作").performClick()
        compose.onNodeWithText("从歌单移除").performClick()
        compose.waitUntil(10_000) { runBlocking { dao.entries(list.id).size == 2 } }
        rows = page()
        compose.onNodeWithText("共 2 项").assertExists()
        assertEquals(chosen, runBlocking { dao.entries(list.id).last().entryId })
    }
}

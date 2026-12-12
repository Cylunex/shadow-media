package com.shadow.media

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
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

    private fun waitText(label: String) {
        compose.waitUntil(12_000) {
            // Paging presents on the main looper, then Compose lays out the new snapshot.
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            compose.mainClock.advanceTimeBy(80)
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
    }

    // Paging Compose holds AndroidUiDispatcher.Main for the sandbox lifetime. Run this end-to-end
    // interaction with its own SDK looper so earlier activity tests cannot leave a paused frame.
    @Test @Config(sdk = [29])
    fun findJumpMoveAndRemoveUseTheSameRoomPagerAndKeepDuplicateIdentity() {
        val list = newMusicPlaylist("旅途")
        val chosen = runBlocking {
            for ((id, name) in listOf("song" to "Alpha", "last" to "远方")) {
                db.libraryDao().putAsset(LibraryAssetEntity(id, "local", id, name, kind = "MUSIC",
                    format = "mp3", addedAt = 1))
                dao.putTrack(MusicTrackEntity(id, artist = if (id == "song") "Singer" else "示例"))
            }
            dao.putPlaylist(list)
            dao.append(list.id, listOf("song") + List(38) { "missing" } + "song" + List(560) { "missing" } + "last")
            dao.entries(list.id)[39].entryId
        }
        compose.setContent { ShadowMediaTheme { MusicPlaylistEditor(list, dao, {}, {}) } }
        waitText("共 601 项")
        compose.onNodeWithContentDescription("在歌单中查找").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Singer")
        waitText("第 1 项 · 1 / 2")
        compose.onNodeWithContentDescription("上一个匹配项").performClick()
        waitText("第 40 项 · 2 / 2")
        compose.onNodeWithText("40 · Alpha").assertIsDisplayed()
        compose.onNodeWithContentDescription("下一个匹配项").performClick()
        waitText("第 1 项 · 1 / 2")
        compose.onNodeWithText("1 · Alpha").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextReplacement("No match")
        waitText("未找到匹配的歌曲")
        compose.onNodeWithContentDescription("上一个匹配项").assertIsNotEnabled()

        // Jump outside the 250-item paging window and delete the last item. Keeping live keys
        // alongside a stale count used to throw when Compose looked up index 600 after removal.
        compose.onNode(hasSetTextAction()).performTextReplacement("远方")
        waitText("601 · 远方")
        compose.onNodeWithText("601 · 远方").assertIsDisplayed()
        compose.onNodeWithContentDescription("第 601 项操作").performClick()
        compose.onNodeWithText("从歌单移除").performClick()
        waitText("共 600 项")
        compose.onNodeWithText("601 · 远方").assertDoesNotExist()

        compose.onNodeWithContentDescription("在歌单中查找").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Alpha")
        waitText("第 1 项 · 1 / 2")
        compose.onNodeWithContentDescription("下一个匹配项").performClick()
        waitText("40 · Alpha")
        compose.onNodeWithContentDescription("第 40 项操作").performClick()
        compose.onNodeWithText("移动到指定位置").performClick()
        compose.onAllNodes(hasSetTextAction()).onLast().performTextInput("2")
        compose.onNodeWithText("移动").performClick()
        waitText("2 · Alpha")
        compose.onNodeWithText("2 · Alpha").assertIsDisplayed()
        assertEquals(chosen, runBlocking { dao.entries(list.id)[1].entryId })
        compose.onNodeWithText("3 · 来源条目已移除").assertIsDisplayed()
        compose.onNodeWithContentDescription("第 3 项操作").performClick()
        compose.onNodeWithText("从歌单移除").performClick()
        waitText("共 599 项")
        assertEquals(chosen, runBlocking { dao.entries(list.id)[1].entryId })
    }
}

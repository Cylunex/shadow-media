package com.shadow.media

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import com.shadow.media.ui.theme.ShadowMediaTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.library.NovelRepository
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w360dp-h640dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelWorkOverviewTest {
    @get:Rule val compose = createMediaComposeRule()
    @Test @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun inlineContentsFollowsTheReadingVersionAndKeepsItsAnchorOutOfOtherVersions() {
        val server = MockWebServer()
        val requests = java.util.concurrent.CopyOnWriteArrayList<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val version = request.requestUrl?.queryParameter("version_id")
                val rows = if (version == "v2")
                    """{"version_id":"v2","total":11,"offset":5,"next_offset":10,"items":[
                       {"id":"volume","title":"第二卷","readable":false,"ordinal":60},
                       {"id":"c6","title":"月下归舟","readable":true,"ordinal":80}]}"""
                else """{"version_id":"v1","total":1,"offset":0,"next_offset":null,
                       "items":[{"id":"c1","title":"旧版开篇","readable":true,"ordinal":20}]}"""
                return MockResponse().setBody(rows)
            }
        }
        server.start()
        try {
            val connection = CatalogConnection(name = "示例", kind = CatalogKind.OPDS, url = server.url("/novel/").toString(), allowHttp = true)
            val repo = NovelRepository(compose.activity, connectionLoader = { listOf(connection) })
            val work = JSONObject("""{"id":"detail","title":"山海来信","description":"${"来信".repeat(250)}",
                "availability":["local"],"progress":{"version_id":"v2","chapter_id":"c6","ratio":0.35},
                "last_chapter_title":"月下归舟","latest_chapter_title":"江上新雨",
                "versions":[{"id":"v1","label":"旧版本","state":"ready"},{"id":"v2","label":"新版","state":"ready"}]}""")
            var action = ""
            compose.setContent { ShadowMediaTheme { Surface {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    NovelWorkDetails(repo, connection, work, true,
                        NovelWorkActions({ action = "shelf" }, { action = "calendar" }, { action = "journal" }, { action = "notes" },
                            onEdit = { action = "edit" }, onDeleteOrRestore = { action = "delete" }),
                        onRead = { action = "read" }, onAuthor = {}, onSearch = { action = "sources" },
                        onChapter = { version, chapter -> action = "$version/${chapter ?: "resume"}" }, onFullContents = { action = it })
                }
            } } }
            fun waitText(label: String) = compose.waitUntil(8_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
            waitText("上次读到")
            compose.onNodeWithText("读至 月下归舟 · 本章 35%").assertIsDisplayed()
            compose.onNodeWithText("最新 江上新雨").assertIsDisplayed()
            compose.onNodeWithText("加入书架").assertIsDisplayed().performClick()
            assertEquals("shelf", action)
            compose.onNodeWithText("删除作品").assertDoesNotExist()
            for ((title, expected) in listOf("本书日历" to "calendar", "阅读手记" to "journal", "本机摘录" to "notes", "换源 / 找书源" to "sources",
                "编辑资料" to "edit", "删除作品" to "delete")) {
                compose.onNodeWithContentDescription("更多作品操作").performClick()
                compose.onNodeWithText(title).performScrollTo().performClick()
                assertEquals(expected, action)
            }
            compose.onNodeWithText("章节目录").performScrollTo().performClick()
            compose.onNodeWithText("上次读到").assertDoesNotExist()
            compose.onNodeWithText("目录").performScrollTo().performClick()
            waitText("上次读到")
            compose.onNodeWithText("章节目录").assertIsDisplayed()
            compose.onNodeWithText("第二卷").assertIsNotEnabled()
            compose.onNodeWithText("月下归舟").performScrollTo().performClick()
            assertEquals("v2/resume", action)
            compose.onNodeWithContentDescription("选择目录版本").performScrollTo().performClick()
            compose.onNodeWithText("旧版本").performClick()
            waitText("旧版开篇")
            compose.onNodeWithText("上次读到").assertDoesNotExist()
            compose.onNodeWithText("完整目录与下载").performScrollTo().performClick()
            assertEquals("v1", action)
            compose.onNodeWithText("旧版开篇").performScrollTo().performClick()
            assertEquals("v1/c1", action)
            assertTrue(requests.all { it.method == "GET" && it.requestUrl!!.encodedPath.endsWith("/works/detail/contents") })
            assertEquals("c6", requests.first().requestUrl!!.queryParameter("anchor_id"))
            assertEquals("5", requests.first().requestUrl!!.queryParameter("limit"))
            assertNull(requests.last().requestUrl!!.queryParameter("anchor_id"))
        } finally { server.shutdown() }
    }

    @Test fun deletedMetadataRecordCanBeRestoredFromItsMenuWithoutAReadableVersion() {
        val work = JSONObject("""{"id":"deleted","title":"无版本作品","deleted_at":1,"availability":["metadata_only"]}""")
        var restored = false
        compose.setContent { ShadowMediaTheme { Surface { Column(Modifier.fillMaxSize().padding(20.dp)) {
            NovelWorkOverview(work, true, true, {}, {}, {}, actions =
                NovelWorkActions(null, {}, {}, {}, onDeleteOrRestore = { restored = true }))
        } } } }
        compose.onNodeWithText("找书源").assertIsDisplayed()
        compose.onNodeWithContentDescription("更多作品操作").performClick()
        compose.onNodeWithText("删除作品").assertDoesNotExist()
        compose.onNodeWithText("恢复作品").performClick()
        assertTrue(restored)
    }

    @Test fun primaryReadActionStaysAboveLongDescriptionAndIntroductionCanExpand() {
        val work = JSONObject().put("id", "work").put("title", "山海来信").put("author", "行舟")
            .put("category", "奇幻").put("serial_status", "ongoing").put("availability", JSONArray().put("readable"))
            .put("versions", JSONArray().put(JSONObject().put("id", "v1")))
            .put("genre_tags", JSONArray().put("成长").put("冒险"))
            .put("description", "少年带着一封来信踏上旅途，在山海间寻找故乡的答案。".repeat(25))
        var read = false
        var search = false
        compose.setContent { ShadowMediaTheme { Surface { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
            NovelWorkOverview(work, true, true, onRead = { read = true }, onAuthor = {}, onSearch = { search = true })
        } } } }
        compose.onNodeWithText("开始阅读").assertIsDisplayed().performClick()
        compose.onNodeWithText("找书源").assertIsDisplayed().performClick()
        assertTrue(read)
        assertTrue(search)
        compose.onNodeWithText("展开简介").performScrollTo().performClick()
        compose.onNodeWithText("收起简介").performScrollTo().assertIsDisplayed().performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("山海来信"))
        System.getenv("NATIVE_READER_SCREENSHOTS")?.let { folder ->
            val bitmap = compose.runOnIdle {
                val view = compose.activity.window.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
            File(folder).mkdirs()
            File(folder, "novel-work-overview.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test fun metadataOnlyWorkDisablesReadAndKeepsSourceSearchAvailable() {
        val work = JSONObject().put("id", "metadata").put("title", "山海来信").put("availability", JSONArray().put("metadata_only"))
        var searched = false
        compose.setContent { ShadowMediaTheme { Surface { Column(Modifier.fillMaxSize().padding(20.dp)) {
            NovelWorkOverview(work, true, true, onRead = { fail("No readable version") }, onAuthor = {}, onSearch = { searched = true })
        } } } }
        compose.onNodeWithText("暂无可读版本").assertIsNotEnabled()
        compose.onNodeWithText("找书源").performClick()
        assertTrue(searched)
    }
}

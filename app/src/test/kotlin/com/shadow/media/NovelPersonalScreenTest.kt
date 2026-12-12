package com.shadow.media

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.ui.test.*
import com.shadow.media.library.*
import com.shadow.media.ui.theme.ShadowMediaTheme
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w320dp-h640dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelPersonalScreenTest {
    @get:Rule val compose = createMediaComposeRule()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private val server = MockWebServer()
    private var runningElsewhere = false
    private var failFirstCheck = false
    private var opened = ""
    private var location: List<String?> = emptyList()

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val url = request.requestUrl!!
                if (failFirstCheck && url.encodedPath.endsWith("/jobs/j1")) {
                    failFirstCheck = false
                    return MockResponse().setResponseCode(503).setBody("""{"message":"检查结果暂不可用"}""")
                }
                return MockResponse().setBody(when (url.encodedPath.substringAfterLast('/')) {
                    "reading-calendar" -> """{"summary":{"active_days":1,"chapters":2,"works":1,"longest_streak":1},
                        "days":[{"day":7,"chapters":2}],"items":[{"work_id":"w","version_id":"v","chapter_id":"c",
                        "title":"山海来信","chapter_title":"旧雨","day":7,"last":1796654401.125}],"total":1}"""
                    "updates" -> if (runningElsewhere) """{"items":[{"work_id":"w","title":"山海来信",
                        "binding_id":"binding","status":"running","active_job_id":"j1"}],"total":1}"""
                    else """{"counts":{"all":1,"new":1,"issues":1},"items":[{
                        "work_id":"w","version_id":"s2","first_new_chapter_id":"c4","title":"山海来信","source":"小书房",
                        "author":"行舟","latest_chapter_title":"远方","binding_id":"binding","update_count":3,"status":"truncated"}],"total":1}"""
                    "reading" -> if (url.queryParameter("kind") == "notes") """{"note_total":1,"reaction_total":100,
                        "notes":[{"work_id":"w","id":"k","title":"暮色","chapter_title":"全书笔记","kind":"note","text":"落霞与孤鹜"}]}"""
                    else """{"note_total":0,"reaction_total":1,"reactions":[{"work":{"title":"山海来信","id":"w"},
                        "reaction":{"review":"谜底","spoiler":true,"rating":5}}]}"""
                    "refresh" -> """{"job_id":"j1"}"""
                    "j1" -> """{"id":"j1","state":"succeeded","result":{}}"""
                    else -> "{}"
                })
            }
        }
        server.start()
    }
    @After fun stop() { server.shutdown() }

    private fun launch(section: String, work: String = "") {
        val c = CatalogConnection(name = "书库", kind = CatalogKind.OPDS, url = server.url("/").toString(), allowHttp = true)
        val repo = NovelRepository(compose.activity, api = NovelApi(), connectionLoader = { listOf(c) })
        compose.setContent { ShadowMediaTheme { Surface {
            NovelPersonalScreen(repo, c, section, work, { opened = it }, { id, v, ch -> location = listOf(id, v, ch) }, { opened = "local" })
        } } }
        waitText("山海来信")
    }
    private fun waitText(value: String) {
        compose.waitUntil(10_000) { compose.onAllNodesWithText(value).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun capture(name: String) {
        System.getenv("NATIVE_READER_SCREENSHOTS")?.let { directory ->
            val bitmap = compose.runOnIdle {
                val view = compose.activity.window.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
            File(directory).mkdirs()
            File(directory, "novel-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test fun calendarFiltersByWorkAndDayAndResetsDateWhenChangingMonth() {
        launch("calendar", "w")
        compose.onNodeWithContentDescription("7日，2章").performClick()
        waitText("查看整月")
        waitText("山海来信")
        val selected = requests.last().requestUrl!!
        assertEquals("7", selected.queryParameter("day"))
        assertEquals("w", selected.queryParameter("work_id"))
        capture("calendar")
        compose.onNodeWithContentDescription("上个月").performClick()
        waitText("山海来信")
        val previous = requests.last().requestUrl!!
        assertNotEquals(selected.queryParameter("month"), previous.queryParameter("month"))
        assertNull(previous.queryParameter("day"))
        compose.onNodeWithText("山海来信").performScrollTo().performClick()
        assertEquals("w", opened)
        assertTrue(requests.all { it.method == "GET" })
    }

    @Test fun updateIssuesRetainReadableChaptersAndRetryOnlyTheSelectedBinding() {
        launch("updates")
        compose.onNodeWithText("需处理 1").performClick()
        waitText("山海来信")
        assertEquals("issues", requests.last().requestUrl!!.queryParameter("scope"))
        capture("updates")
        compose.onNodeWithText("读首个新章").performClick()
        assertEquals(listOf("w", "s2", "c4"), location)
        compose.onNodeWithText("续读").performClick()
        assertEquals(listOf("w", null, null), location)
        compose.onNodeWithText("重试检查").performClick()
        waitText("已检查追更")
        assertEquals("/api/v1/bindings/binding/refresh", requests.single { it.method == "POST" }.path)
        assertTrue(requests.any { it.path!!.startsWith("/api/v1/jobs/j1") })
    }

    @Test fun reopeningFollowsTheActiveJobFromAnotherDeviceWithoutResubmission() {
        runningElsewhere = true
        launch("updates")
        compose.onNodeWithText("查看检查结果").performClick()
        waitText("已检查追更")
        assertTrue(requests.all { it.method == "GET" })
        assertEquals(1, requests.count { it.path!!.startsWith("/api/v1/jobs/j1?include_payload=false") })
    }

    @Test fun retryAfterPollingErrorChecksTheOriginalJobInsteadOfSubmittingAgain() {
        failFirstCheck = true
        launch("updates")
        compose.onNodeWithText("重试检查").performClick()
        waitText("查看检查结果")
        compose.onNodeWithText("查看检查结果").performClick()
        waitText("已检查追更")
        assertEquals(1, requests.count { it.method == "POST" })
        assertEquals(2, requests.count { it.path!!.startsWith("/api/v1/jobs/j1") })
    }

    @Test fun journalHidesSpoilersAndRespectsIndependentNotesPagination() {
        launch("journal", "w")
        compose.onNodeWithText("谜底").assertDoesNotExist()
        compose.onNodeWithText("展开含剧透的短评").performClick()
        compose.onNodeWithText("谜底").assertIsDisplayed()
        compose.onNodeWithText("笔记").performClick()
        waitText("落霞与孤鹜")
        compose.onNodeWithText("下一页").assertDoesNotExist()
        compose.onNodeWithText("回看原文").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextInput("孤鹜")
        compose.onNode(hasSetTextAction()).performImeAction()
        waitText("落霞与孤鹜")
        val url = requests.last().requestUrl!!
        assertEquals("notes", url.queryParameter("kind"))
        assertEquals("w", url.queryParameter("work_id"))
        assertEquals("孤鹜", url.queryParameter("q"))
        compose.onNodeWithText("本机书签与摘录").performClick()
        assertEquals("local", opened)
    }

    @Test fun releaseNeedsAnUnambiguousVersionAndChapter() {
        val item = JSONObject("""{"update_count":2,"version_id":"v","first_new_chapter_id":null}""")
        assertNull(firstNovelRelease(item))
        assertEquals("v" to "c", firstNovelRelease(item.put("first_new_chapter_id", "c")))
        assertNull(firstNovelRelease(item.put("version_id", "")))
        assertNull(firstNovelRelease(item.put("version_id", "v").put("update_count", 0)))
    }

    @Test fun localJacketsUseSameCodePointsAsWebIncludingSupplementaryCharacters() {
        assertEquals(R.drawable.novel_lilac, novelJacket(" 山海来信 ").art)
        assertTrue(novelJacket(" 山海来信 ").vertical)
        assertEquals(R.drawable.novel_sakura, novelJacket("😀").art)
        assertFalse(novelJacket("😀").vertical)
        assertEquals(R.drawable.novel_gold, novelJacket(" ").art)
    }

    @Test fun recentBooksSwipeToReadSecondWorkWithChapterProgress() {
        val books = listOf("星河", "山海来信").map { JSONObject().put("id", it).put("title", it)
            .put("progress", JSONObject().put("ratio", .43)) }
        compose.setContent { ShadowMediaTheme { Surface { Column {
            NovelRecentBooks(books, true, { opened = it }, {}, {})
        } } } }
        compose.onNodeWithText("山海来信").performScrollTo()
        compose.onAllNodesWithText("继续阅读").onLast().performClick()
        assertEquals("山海来信", opened)
    }
}

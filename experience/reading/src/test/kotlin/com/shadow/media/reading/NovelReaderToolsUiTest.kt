package com.shadow.media.reading

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.shadow.media.database.NovelPublicationEntity
import com.shadow.media.library.*
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelReaderToolsUiTest {
    private fun RecordedRequest.route(): String? = path?.let {
        if (requestUrl!!.encodedPath.startsWith("/api/v1/jobs/")) it.substringBefore('?') else it
    }
    // Room callbacks can resume an unconfined recomposition on a thread without an Android Looper.
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    private lateinit var c: CatalogConnection
    private var browserData = """{"items":[{"id":"s"}],"groups":[],"tags":[]}"""
    private var handler: (RecordedRequest) -> MockResponse = { MockResponse().setBody("{}") }
    @Before fun setup() {
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse {
            requests += request.route().orEmpty() to request.body.clone().readUtf8()
            return if (request.route().orEmpty().startsWith("/api/v1/source-browser")) json(browserData) else handler(request)
        } }; server.start()
        c = CatalogConnection(name = "测试书库", kind = CatalogKind.OPDS, url = server.url("/").toString(), allowHttp = true)
    }
    @After fun teardown() { server.shutdown() }
    private fun json(value: String) = MockResponse().setBody(value)
    private fun repository() = NovelRepository(compose.activity, api = NovelApi(), connectionLoader = { listOf(c) })
    private fun publication() = NovelPublicationEntity("current", novelScope(c), "work", "v1", "{}", "r")
    private fun waitText(text: String) = compose.waitUntil(10_000) { compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty() }

    @Test fun addingARuleFocusesTheNewPatternAndPreservesExecutionOrder() {
        val existing = (1..40).joinToString(",") { """{"id":"rule-$it","pattern":"广告 $it"}""" }
        handler = { request ->
            if (request.method == "PUT") {
                val body = JSONObject(request.body.clone().readUtf8())
                json(JSONObject().put("revision", 8).put("items", body.getJSONArray("items")).toString())
            } else json("""{"revision":7,"items":[$existing]}""")
        }
        val repo = repository()
        compose.setContent { MaterialTheme { Column(Modifier.fillMaxSize()) {
            NovelTextRulesPanel(repo, novelScope(c))
        } } }
        waitText("规则 1 · 名称")
        compose.onNodeWithText("新增规则").performClick()
        compose.onNode(isFocused() and hasSetTextAction()).assertIsDisplayed().performTextInput("新水印")
        compose.onNodeWithText("保存并应用").performClick()
        compose.waitUntil(10_000) { requests.any { it.first == "/api/v1/reading-rules" && it.second.isNotBlank() } }
        val saved = JSONObject(requests.single { it.first == "/api/v1/reading-rules" && it.second.isNotBlank() }.second)
        assertEquals(7, saved.getInt("expected_revision"))
        val rules = saved.novelObjects("items")
        assertEquals((1..40).map { "rule-$it" }, rules.dropLast(1).map { it.getString("id") })
        assertEquals("新水印", rules.last().getString("pattern"))
    }

    @Test fun missingChapterOffersTheMatchingChapterWithoutOpeningUntilSelected() {
        val error = JSONObject().put("message", "来源返回 HTTP 404")
        assertTrue(NovelApiException(400, "source_chapter_missing", error).isMissingNovelChapter())
        assertTrue(NovelApiException(400, "invalid_input", error).isMissingNovelChapter())
        assertFalse(NovelApiException(404, "not_found", error).isMissingNovelChapter())
        var opened: Pair<String, String>? = null
        compose.setContent {
            MaterialTheme {
                NovelChapterRecoveryDialog(
                    NativeChapterRef("old-next", "第21章 启程", 20, "unused.xhtml"), "v1",
                    load = { JSONObject("""{"items":[
                        {"version_id":"v1","chapter_id":"old-next","label":"原书源"},
                        {"version_id":"v2","chapter_id":"new-next","label":"备用书源","title":"第二十一章 启程"}
                    ]}""") },
                    onDismiss = {},
                    onOpenSources = {},
                    onOpenChapter = { version, chapter -> opened = version to chapter },
                )
            }
        }
        waitText("备用书源")
        compose.onNodeWithText("原书源").assertDoesNotExist()
        compose.runOnIdle { assertNull(opened) }
        compose.onNodeWithText("备用书源").performClick()
        compose.runOnIdle { assertEquals("v2" to "new-next", opened) }
    }

    private fun screenshot(name: String) {
        System.getenv("NATIVE_READER_SCREENSHOTS")?.let { path ->
            val bitmap = compose.runOnIdle { val view = compose.activity.window.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) } }
            File(path).mkdirs(); File(path, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
        }
    }

    @Test fun reopeningSourcesKeepsRemoteRowsAndStableScrollWhileRefreshFails() {
        var shown by mutableStateOf(true)
        var failRefresh = false
        val versions = (1..40).joinToString(",") { """{"id":"v$it","state":"ready","label":"来源 $it"}""" }
        handler = { request -> if (request.route() == "/api/v1/works/work") {
            if (failRefresh) MockResponse().setResponseCode(503).setBody("{}").setBodyDelay(1, TimeUnit.SECONDS)
            else json("""{"id":"work","versions":[$versions],"previous_cached_versions":[{"id":"v20","label":"旧记录"}]}""")
        } else json("{}") }
        val repo = repository(); val state = NovelReaderSourceState(); val pub = publication()
        compose.setContent { MaterialTheme { Surface { Column(Modifier.fillMaxSize()) {
            if (shown) NovelReaderSourcesPanel(repo, pub, "示例小说", "当前章", true, state) { _, _ -> }
        } } } }
        compose.waitUntil(10_000) { state.catalogs[pub.scope to pub.workId]?.versions?.size == 40 }
        val catalog = state.catalogs.getValue(pub.scope to pub.workId)
        compose.runOnIdle { runBlocking { catalog.list.scrollToItem(20, 7) } }
        val initialKey = compose.runOnIdle { catalog.list.layoutInfo.visibleItemsInfo.first().key }
        compose.onNodeWithText("来源 20").performClick()
        waitText("返回书源列表")
        compose.onNodeWithText("返回书源列表").performClick()
        compose.waitForIdle()
        assertEquals(initialKey, compose.runOnIdle { catalog.list.layoutInfo.visibleItemsInfo.first().key })
        compose.runOnIdle { shown = false; failRefresh = true }
        compose.waitForIdle()
        compose.runOnIdle { shown = true }
        compose.waitForIdle()
        assertEquals(40, compose.runOnIdle { catalog.versions.size })
        assertEquals(initialKey, compose.runOnIdle { catalog.list.layoutInfo.visibleItemsInfo.first().key })
        waitText("HTTP 503")
        assertEquals(40, compose.runOnIdle { catalog.versions.size })
        assertEquals(initialKey, compose.runOnIdle { catalog.list.layoutInfo.visibleItemsInfo.first().key })
        assertFalse(requests.any { it.first.contains("progress") && it.second.isNotBlank() })
    }

    @Test fun tagsAndGroupsPersistWhileRetryAndContinuationKeepSubmittedScope() {
        browserData = """{"items":[{"id":"s"},{"id":"s2"}],"groups":[{"id":"a","name":"常用"},{"id":"b","name":"备用"}],"tags":["稳定","快速"]}"""
        var jobs = 0
        handler = { request -> when {
            request.route() == "/api/v1/works/work" -> json("""{"id":"work","title":"山海来信","author":"行舟","versions":[]}""")
            request.route() == "/api/v1/integration" -> json("""{"capabilities":{"source_search_modes":true}}""")
            request.route().orEmpty().startsWith("/api/v1/source-selection") -> json("""{"provider_ids":["s","s2"]}""")
            request.route() == "/api/v1/search-jobs" -> json("""{"job_id":"job${++jobs}"}""")
            request.route() == "/api/v1/jobs/job1" -> json("""{"state":"succeeded","result":{"remaining":1,"items":[],"sources":[{"provider_id":"s","ok":false}]}}""")
            request.route() == "/api/v1/jobs/job2" -> json("""{"state":"succeeded","result":{"remaining":0,"items":[],"sources":[{"provider_id":"s","ok":true}]}}""")
            else -> json("""{"state":"succeeded","result":{"remaining":0,"items":[],"sources":[{"provider_id":"s2","ok":true}]}}""")
        } }
        var shown by mutableStateOf(true)
        val state = NovelReaderSourceState(); val repo = repository()
        compose.setContent { MaterialTheme { Column(Modifier.fillMaxSize()) {
            if (shown) NovelReaderSourcesPanel(repo, publication(), "山海来信", "当前章", true, state) { _, _ -> fail("Scope must not open reading") }
        } } }
        waitText("搜索范围 ·")
        compose.onNodeWithText("搜索范围 ·", substring = true).performClick()
        waitText("稳定")
        compose.onNodeWithText("常用", substring = false).performClick()
        compose.onNodeWithText("稳定", substring = false).performScrollTo().performClick()
        compose.onNodeWithText("应用范围").performClick()
        compose.onNodeWithText("搜索可用书源").performScrollTo().performClick()
        compose.waitUntil(10_000) { state.jobState == "succeeded" }
        assertEquals(1, state.result!!.getInt("remaining"))
        val selection = requests.single { it.first.startsWith("/api/v1/source-selection") }.first
        assertTrue(selection.contains("group_id=a")); assertTrue(selection.contains("tag="))
        compose.onNodeWithText("搜索范围 ·", substring = true).performClick()
        compose.onNodeWithText("常用", substring = false).performClick()
        compose.onNodeWithText("备用", substring = false).performClick()
        compose.onNodeWithText("应用范围").performClick()
        compose.onNodeWithText("书名或作者").performScrollTo().performTextReplacement("新的关键词")
        compose.onNodeWithText("重试未完成的 1 个来源").performScrollTo().performClick()
        compose.waitUntil(10_000) { state.jobId == "job2" && state.jobState == "succeeded" }
        assertEquals(1, state.result!!.getInt("remaining"))
        compose.onNodeWithText("继续搜索 1 源").performClick()
        compose.waitUntil(10_000) { state.jobId == "job3" && state.jobState == "succeeded" }
        val bodies = requests.filter { it.first == "/api/v1/search-jobs" }.map { JSONObject(it.second) }
        bodies.forEach { assertEquals("山海来信", it.getString("q")); assertEquals(listOf("a"), it.novelStrings("group_ids")) }
        assertEquals(listOf("s"), bodies[1].novelStrings("provider_ids"))
        assertEquals(listOf("s2"), bodies[2].novelStrings("provider_ids"))
        assertEquals(setOf("s", "s2"), state.result!!.novelObjects("sources").map { it.getString("provider_id") }.toSet())
        compose.runOnIdle { shown = false }; compose.waitForIdle(); compose.runOnIdle { shown = true }
        waitText("搜索范围 ·")
        assertEquals(listOf("b"), state.filter.groups); assertEquals(listOf("稳定"), state.filter.tags)
        assertEquals(listOf("b"), NovelSourceScopeStore(compose.activity).load("${c.id}:reader")!!.filter.groups)
        assertEquals(3, requests.count { it.first == "/api/v1/search-jobs" })
        assertFalse(requests.any { it.first.contains("progress") || it.first.endsWith("/collect") })
    }

    @Test fun sourceDirectoryKeepsPageAndScrollAcrossReturnAndSheetClose() {
        handler = { request -> if (request.route() == "/api/v1/works/work") json("""{"id":"work","versions":[{"id":"v1","state":"ready","label":"主书源"}]}""")
            else {
                val offset = request.requestUrl?.queryParameter("offset")?.toIntOrNull() ?: 0
                val rows = (offset until offset + 100).joinToString(",") { """{"id":"c$it","title":"章节 $it","ordinal":$it,"readable":true}""" }
                json("""{"version_id":"v1","total":200,"offset":$offset,"limit":100,"next_offset":${if (offset == 0) "100" else "null"},"items":[$rows]}""")
            }
        }
        var shown by mutableStateOf(true)
        val state = NovelReaderSourceState(); val repo = repository()
        compose.setContent { MaterialTheme { Column(Modifier.fillMaxSize()) {
            if (shown) NovelReaderSourcesPanel(repo, publication(), "示例小说", "章节 0", true, state, "c0", 0) { _, _ -> fail("Preview must not open reading") }
        } } }
        waitText("主书源")
        compose.onNodeWithText("主书源 · 当前").performClick()
        waitText("章节 0")
        compose.onNodeWithContentDescription("下一页目录").performClick()
        waitText("章节 100")
        scrollToItem("c120", "章节 120")
        compose.onNodeWithText("返回书源列表").performClick()
        compose.onNodeWithText("主书源 · 当前").performClick()
        waitText("章节 120")
        compose.onNodeWithText("章节 120").assertIsDisplayed()
        compose.runOnIdle { shown = false }; compose.waitForIdle(); compose.runOnIdle { shown = true }
        waitText("章节 120")
        compose.onNodeWithText("章节 120").assertIsDisplayed()
        val contents = requests.filter { it.first.contains("/contents?") }
        assertTrue(contents.last().first.contains("offset=100"))
        assertFalse(contents.last().first.contains("anchor_id="))
        assertFalse(requests.any { it.first.contains("progress") })
    }

    @Test fun failedRefreshKeepsOldRowsAndEmptyTagScopeNeverSearchesAllSources() {
        handler = { request -> when {
            request.route() == "/api/v1/works/work" -> json("""{"id":"work","title":"山海来信","author":"行舟","versions":[]}""")
            request.route() == "/api/v1/integration" -> json("""{"capabilities":{"source_search_modes":true}}""")
            request.route().orEmpty().startsWith("/api/v1/source-selection") -> json("""{"provider_ids":[]}""")
            request.route() == "/api/v1/search-jobs" -> json("""{"job_id":"failed"}""")
            else -> json("""{"state":"failed","error":"查询中断","result":{"items":[],"sources":[{"provider_id":"s","ok":false}]}}""")
        } }
        val state = NovelReaderSourceState().apply {
            query = "新查询"; submitted = "旧查询"
            result = JSONObject("""{"items":[{"provider_id":"old","bookUrl":"https://example.com/old","name":"旧结果","author":"另一作者","capabilities":["detail","toc","chapter"]}],"sources":[{"provider_id":"old","ok":true}]}""")
        }
        val repo = repository()
        compose.setContent { MaterialTheme { Column(Modifier.fillMaxSize()) {
            NovelReaderSourcesPanel(repo, publication(), "山海来信", "当前章", true, state) { _, _ -> fail("Search must not move reading") }
        } } }
        waitText("搜索可用书源")
        compose.onNodeWithText("搜索可用书源").performScrollTo().performClick()
        waitText("重试原搜索")
        assertNotNull(state.previousResult)
        val oldResult = requireNotNull(state.previousResult).novelObjects("items").single()
        scrollToItem("result:" + novelSourceIdentity(oldResult), "旧结果")
        compose.runOnIdle { state.filter = state.filter.copy(tags = listOf("无匹配标签")) }
        compose.onNodeWithText("搜索可用书源").performScrollTo().performClick()
        waitText("当前范围没有可搜索书源")
        assertEquals(1, requests.count { it.first == "/api/v1/search-jobs" })
        assertNotNull(state.previousResult)
        assertFalse(requests.any { it.first.contains("progress") || it.first.endsWith("/collect") })
    }

    @Test fun readingShortcutsAreAvailableDirectlyInTheHeader() {
        var selected = ""
        compose.setContent { MaterialTheme { NativeReaderHeader("示例小说", "第一章", "已同步", true,
            onBack = {}, onClose = {}, onBookmark = {}, sources = true, onPanel = { selected = it }) } }
        compose.onNodeWithText("换源").assertIsDisplayed().performClick()
        assertEquals("书源", selected)
        compose.onNodeWithText("替换").assertIsDisplayed().performClick()
        assertEquals("替换", selected)
        compose.onNodeWithText("搜正文").assertIsDisplayed()
        compose.onNodeWithText("书签").assertIsDisplayed()
        screenshot("novel-reader-header-shortcuts-320")
    }

    @Test fun continuationIsVisibleAboveLongSourceListsAndRetainsEarlierSources() {
        handler = { request -> when (request.route()) {
            "/api/v1/works/work" -> json("""{"id":"work","versions":[],"title":"山海来信","author":"行舟"}""")
            "/api/v1/integration" -> json("""{"capabilities":{"source_search_modes":true}}""")
            "/api/v1/search-jobs" -> json("""{"job_id":"next"}""")
            "/api/v1/jobs/next" -> json("""{"state":"succeeded","result":{"remaining":0,"items":[],"sources":[{"provider_id":"new","ok":true}]}}""")
            else -> json("{}")
        } }
        val repo = repository()
        val state = NovelReaderSourceState().apply {
            submitted = "山海来信"
            result = JSONObject("""{"remaining":30,"items":[],"sources":[{"provider_id":"old","ok":true}]}""")
        }
        compose.setContent { MaterialTheme { Surface { Column(Modifier.fillMaxSize().padding(16.dp)) {
            NovelReaderSourcesPanel(repo, publication(), "山海来信", "当前章", true, state) { _, _ -> }
        } } } }
        waitText("继续搜索 30 源")
        compose.onNodeWithText("继续搜索 30 源").assertIsDisplayed().performClick()
        compose.waitUntil(10_000) { state.jobState == "succeeded" }
        val body = JSONObject(requests.single { it.first == "/api/v1/search-jobs" }.second)
        assertEquals(listOf("old"), body.novelStrings("exclude_ids"))
        assertEquals(setOf("old", "new"), state.result!!.novelObjects("sources").map { it.getString("provider_id") }.toSet())
    }

    @Test fun sourceSelectionShowsTargetContentsAndOnlyExplicitChapterMovesReading() {
        handler = { request -> if (request.route() == "/api/v1/works/work") json("""{"id":"work","versions":[{"id":"v1","state":"ready","label":"主书源"},{"id":"v2","state":"ready","label":"备用书源"}]}""")
            else if (request.route()!!.contains("/open")) json("""{"version_id":"v2","quality":"approximate","mapping_basis":"title","position":{"chapter_id":"next"}}""")
            else json("""{"version_id":"v2","total":1,"offset":0,"limit":100,"next_offset":null,"items":[{"id":"next","title":"山海来信","ordinal":8,"readable":true}]}""") }
        val repo = repository(); val state = NovelReaderSourceState(); var opened = ""
        compose.setContent { MaterialTheme { Surface { Column(Modifier.fillMaxSize().padding(16.dp)) {
            NovelReaderSourcesPanel(repo, publication(), "示例小说", "山海来信", true, state) { version, id -> opened = "$version/$id" }
        } } } }
        waitText("备用书源")
        screenshot("novel-reader-sources-320")
        compose.onNodeWithText("备用书源").performClick()
        waitText("从同名章开头读")
        assertEquals("", opened)
        compose.onNodeWithText("从同名章开头读").performClick()
        assertEquals("v2/next", opened)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        waitText("搜索其他书源")
        assertNull(state.selectedVersion)
        assertFalse(requests.any { it.first.contains("progress") })
    }

    private fun scrollToItem(key: String, label: String) {
        // A running search can resize the controls. Target the key, then wait for the
        // dispatched scroll and the new item's layout instead of scanning viewports.
        val list = compose.onNode(hasScrollToKeyAction())
        val item = compose.onNodeWithText(label)
        list.performScrollToKey(key)
        compose.waitUntil(10_000) { item.isDisplayed() }
        item.assertIsDisplayed()
    }

    private fun showTrialAction(source: String) =
        scrollToItem("result:" + novelSourceIdentity(JSONObject(source)), "试读并核对章节")

    @Test fun partialSearchResultsCanOpenTheirDirectoryWhileOtherSourcesAreStillSearching() {
        val source = """{"provider_id":"s","provider_name":"备用站点","bookUrl":"https://example.com/book","name":"山海来信","author":"行舟","capabilities":["detail","toc","chapter"],"auto_bind":{"status":"bound","work_id":"work","binding_id":"b"}}"""
        handler = { request -> when (request.route()) {
            "/api/v1/works/work" -> json("""{"id":"work","title":"山海来信","author":"行舟","versions":[{"id":"v1","label":"主书源","state":"ready"},{"id":"v2","label":"备用书源","state":"ready"}]}""")
            "/api/v1/integration" -> json("""{"capabilities":{"source_search_modes":true,"source_intake_reuse":true,"source_search_auto_bind":true}}""")
            "/api/v1/search-jobs" -> json("""{"job_id":"search"}""")
            "/api/v1/jobs/search" -> json("""{"state":"running","result":{"items":[$source]}}""")
            "/api/v1/source-previews" -> json("""{"toc":{"items":[{"title":"核对章","chapter_url":"https://example.com/1"}]}}""")
            "/api/v1/source-results/collect" -> json("""{"work_id":"work","binding_id":"b","job_id":"toc"}""")
            "/api/v1/jobs/toc" -> json("""{"state":"succeeded","result":{"version_id":"v2"}}""")
            else -> json("""{"version_id":"v2","total":0,"offset":0,"limit":100,"next_offset":null,"items":[]}""")
        } }
        val repo = repository(); val state = NovelReaderSourceState()
        compose.setContent { MaterialTheme { Surface { Column(Modifier.fillMaxSize().padding(16.dp)) {
            NovelReaderSourcesPanel(repo, publication(), "山海来信", "当前章", true, state) { _, _ -> fail("Search must not start reading") }
        } } } }
        waitText("主书源")
        compose.onNodeWithText("搜索可用书源").performScrollTo().performClick()
        compose.waitUntil(10_000) { state.result?.novelObjects("items")?.size == 1 }
        assertFalse(JSONObject(requests.single { it.first == "/api/v1/search-jobs" }.second).has("work_id"))
        showTrialAction(source)
        compose.onNodeWithText("试读并核对章节").performClick()
        // The underlying button also contains “核对章”. Wait for the actual chapter in the dialog.
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("核对章").fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodes(hasText("关联并选章") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        assertFalse(requests.any { it.first.endsWith("/collect") || it.first == "/api/v1/jobs/toc" })
        compose.onNodeWithText("关联并选章").assertIsEnabled().performClick()
        waitText("续读此来源")
        val body = JSONObject(requests.single { it.first == "/api/v1/source-results/collect" }.second)
        assertEquals("work", body.getString("work_id")); assertFalse(body.has("create_new"))
        assertEquals("v2", state.selectedVersion)
        assertEquals("running", state.jobState)
        assertFalse(requests.any { it.first.contains("progress") || it.first == "/api/v1/works" })
    }

    @Test fun stoppingSearchRetainsResultsAndFilteringDoesNotLaunchAnotherSearch() {
        val source = """{"provider_id":"s","provider_name":"备用站点","bookUrl":"https://example.com/book","name":"山海来信","author":"另一作者","capabilities":["detail","toc","chapter"]}"""
        val result = """"result":{"items":[$source],"sources":[{"provider_id":"s","ok":true,"auto_bind_complete":false}]}"""
        handler = { request -> when (request.route()) {
            "/api/v1/works/work" -> json("""{"id":"work","title":"山海来信","author":"行舟","versions":[]}""")
            "/api/v1/integration" -> json("""{"capabilities":{"source_search_auto_bind":true}}""")
            "/api/v1/search-jobs" -> json("""{"job_id":"search"}""")
            "/api/v1/jobs/search" -> json("""{"state":"running",$result}""")
            "/api/v1/jobs/search/cancel" -> json("""{"state":"cancelled",$result}""")
            else -> json("{}")
        } }
        val repo = repository(); val state = NovelReaderSourceState()
        compose.setContent { MaterialTheme { Surface { Column(Modifier.fillMaxSize().padding(16.dp)) {
            NovelReaderSourcesPanel(repo, publication(), "山海来信", "当前章", true, state) { _, _ -> fail("Filtering must not open a book") }
        } } } }
        waitText("搜索可用书源")
        compose.onNodeWithText("搜索可用书源").performScrollTo().performClick()
        compose.waitUntil(10_000) { state.result?.novelObjects("items")?.size == 1 }
        showTrialAction(source)
        compose.onNodeWithText("停止搜索").assertIsDisplayed().performClick()
        waitText("搜索已停止，已返回结果保留")
        compose.onNodeWithText("只看同名同作者").performScrollTo().performClick()
        waitText("暂无同名同作者结果")
        compose.onNodeWithText("试读并核对章节").assertDoesNotExist()
        compose.onNodeWithText("只看同名同作者").performScrollTo().performClick()
        showTrialAction(source)
        assertEquals(1, requests.count { it.first == "/api/v1/search-jobs" })
        assertEquals(1, requests.count { it.first.endsWith("/cancel") })
        assertFalse(requests.any { it.first.endsWith("/collect") })
        assertEquals("cancelled", state.jobState)
        compose.onNodeWithText("书名或作者").performScrollTo().performTextReplacement("不同关键词")
        compose.onNodeWithText("重试未完成的 1 个来源").performScrollTo().performClick()
        compose.waitUntil(10_000) { requests.count { it.first == "/api/v1/search-jobs" } == 2 }
        val retry = JSONObject(requests.last { it.first == "/api/v1/search-jobs" }.second)
        assertEquals("山海来信", retry.getString("q"))
        assertEquals(listOf("s"), retry.novelStrings("provider_ids"))
        assertEquals(1, state.result!!.novelObjects("items").size)
    }

    @Test fun interruptedSearchResumesTheSameJobAndRetainsPartialResults() {
        var polls = 0
        handler = { request -> when (request.route()) {
            "/api/v1/works/work" -> json("""{"id":"work","title":"山海来信","author":"行舟","versions":[]}""")
            "/api/v1/search-jobs" -> json("""{"job_id":"search"}""")
            "/api/v1/jobs/search" -> when (++polls) {
                1 -> json("""{"state":"running","result":{"items":[{"name":"已返回作品"}]}}""")
                2 -> json("""{"detail":{"message":"暂时断网"}}""").setResponseCode(503)
                else -> json("""{"state":"succeeded","result":{"items":[{"name":"已返回作品"},{"name":"后续作品"}]}}""")
            }
            else -> json("{}")
        } }
        val repo = repository(); val state = NovelReaderSourceState()
        compose.setContent { MaterialTheme { Surface { Column(Modifier.fillMaxSize().padding(16.dp)) {
            NovelReaderSourcesPanel(repo, publication(), "山海来信", "当前章", true, state) { _, _ -> }
        } } } }
        waitText("搜索可用书源")
        compose.onNodeWithText("搜索可用书源").performScrollTo().performClick()
        waitText("继续获取结果")
        assertEquals(1, state.result!!.novelObjects("items").size)
        compose.onNodeWithText("继续获取结果").performScrollTo().performClick()
        compose.waitUntil(10_000) { state.jobState == "succeeded" }
        assertEquals(2, state.result!!.novelObjects("items").size)
        assertEquals(1, requests.count { it.first == "/api/v1/search-jobs" })
    }

    @Test fun aPartialDownloadHasRetryAndNeverClaimsOfflineFullBook() {
        var retries = 0
        val task = NovelDownloadTask(novelScope(c), "work", "v1", "示例", state = "partial", completed = 8, total = 10, failed = 2)
        compose.setContent { MaterialTheme { Surface { Column(Modifier.fillMaxWidth().padding(16.dp)) {
            NovelDownloadProgress(task, true, true, {}, { retries++ })
        } } } }
        compose.onNodeWithText("部分章节失败 · 8 / 10 章 · 2 章失败").assertIsDisplayed()
        compose.onNodeWithText("全本已下载").assertDoesNotExist()
        compose.onNodeWithText("重试未完成章节").performClick()
        assertEquals(1, retries)
        screenshot("novel-download-partial-320")
    }

    @Test fun anIncompleteSourceAndRangeRemainDifferentFromAFullBook() {
        val task = NovelDownloadTask(novelScope(c), "work", "v1", "示例", state = "completed", completed = 100, total = 100, versionComplete = false)
        compose.setContent { MaterialTheme { Surface { Column(Modifier.fillMaxWidth().padding(16.dp)) {
            NovelDownloadProgress(task, true, true, {}, {})
        } } } }
        compose.onNodeWithText("所选目录已下载 · 100 / 100 章").assertIsDisplayed()
        compose.onNodeWithText("书源目录尚不完整，已下载当前版本全部可读章节。").assertIsDisplayed()
        compose.onNodeWithText("全本已下载").assertDoesNotExist()
    }

    @Test fun downloadOptionsValidateRangeAndKeepWifiDefaultAtCompactWidth() {
        val repo = repository()
        compose.setContent { MaterialTheme { Surface { Column(Modifier.fillMaxSize().padding(8.dp)) {
            NovelDownloadPanel(repo, c, novelScope(c), "work", "v1", 29)
        } } } }
        compose.onNodeWithText("下载全本").assertIsDisplayed()
        compose.onNode(isToggleable()).assertIsOn()
        compose.onNodeWithText("选择范围").performClick()
        compose.onNodeWithText("缓存", substring = false).assertIsNotEnabled()
        compose.onNodeWithText("结束序号").performTextInput("20")
        compose.onNodeWithText("缓存", substring = false).assertIsNotEnabled()
        compose.onNodeWithText("结束序号").performTextClearance()
        compose.onNodeWithText("结束序号").performTextInput("80")
        compose.onNodeWithText("缓存", substring = false).assertIsEnabled()
        screenshot("novel-download-options-320")
        assertTrue(requests.isEmpty())
    }

    @Test fun pickedDownloadRangeUsesDirectoryPositionsIncludingVolumeHeadings() {
        handler = { json("""{
            "schema":"shadow.novel.reading/v1","work_id":"work","version_id":"v1","version_complete":true,
            "title":"测试书","total":4,"offset":0,"next_offset":null,"items":[
                {"id":"a","title":"首章","ordinal":10,"readable":true,"href":"chapters/a.xhtml"},
                {"id":"v","title":"分卷","ordinal":40,"readable":false},
                {"id":"b","title":"中间章","ordinal":90,"readable":true,"href":"chapters/b.xhtml"},
                {"id":"c","title":"末章","ordinal":120,"readable":true,"href":"chapters/c.xhtml"}
            ]}""") }
        val repo = repository()
        runBlocking { repo.cache.directory(c, "work", "v1") }
        compose.setContent { MaterialTheme { Column(Modifier.fillMaxSize()) {
            NovelDownloadPanel(repo, c, novelScope(c), "work", "v1", 0)
        } } }
        waitText("已缓存 4 节目录")
        compose.onNodeWithText("选择范围").performClick()
        compose.onNodeWithText("点选起始章").performClick()
        waitText("中间章")
        compose.onNodeWithText("分卷").assertDoesNotExist()
        compose.onNodeWithText("中间章").performClick()
        compose.onNodeWithText("起始序号").assertTextContains("3")
        compose.onNodeWithText("点选结束章").performClick()
        waitText("末章")
        compose.onNodeWithText("末章").performClick()
        compose.onNodeWithText("结束序号").assertTextContains("4")
        assertEquals(1, requests.size)
    }

    @Test fun workDirectoryUsesTheAnchoredPageToLocateDownloadsEvenAfterFiltering() {
        handler = { request ->
            if (request.requestUrl?.queryParameter("q").isNullOrBlank()) json("""{"version_id":"v1","total":150,"offset":100,"limit":100,
                "next_offset":null,"items":[{"id":"heading","title":"第二卷","ordinal":900,"readable":false},
                    {"id":"saved","title":"云中来信","ordinal":999,"readable":true}]}""")
            else json("""{"version_id":"v1","total":1,"offset":0,"limit":100,"next_offset":null,
                "items":[{"id":"saved","title":"云中来信","ordinal":999,"readable":true}]}""")
        }
        val repo = repository()
        compose.setContent { MaterialTheme { Column(Modifier.fillMaxSize()) {
            NovelContentsPanel(repo, c, "work", "v1", true, {}, currentId = "saved", currentLabel = "上次读到")
        } } }
        waitText("上次读到")
        compose.onNodeWithText("102").assertIsDisplayed()
        assertTrue(requests.first().first.contains("anchor_id=saved"))
        compose.onNodeWithText("搜索全书章节标题").performTextInput("云中")
        compose.onNode(hasSetTextAction()).performImeAction()
        waitText("找到 1 项")
        compose.onNodeWithText("缓存与下载").performClick()
        compose.onNodeWithText("从当前缓存 50 节").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("选择范围").performScrollTo().performClick()
        compose.onNodeWithText("起始序号").performScrollTo().assertTextContains("102")
        assertEquals(2, requests.size)
    }

    @Test fun downloadedFilterSearchesAcrossLocalPagesWithoutNetworkAndCanReturnToFullDirectory() {
        handler = { json("""{"version_id":"v1","total":1,"offset":0,"limit":100,"next_offset":null,"items":[{"id":"remote","title":"联网目录","ordinal":0,"readable":true}]}""") }
        val rows = (1..220).map { JSONObject().put("id", "d$it").put("ordinal", it * 3).put("readable", true).put("title", "本机第${it}章") }
        val repo = repository()
        var opened: String? = null
        compose.setContent { MaterialTheme { Column(Modifier.fillMaxSize()) {
            NovelContentsPanel(repo, c, "work", "v1", true, { opened = it.getString("id") },
                downloadedChapters = { rows }, contentScope = null)
        } } }
        waitText("联网目录")
        val before = requests.size
        compose.onNodeWithContentDescription("更多目录操作").performClick()
        compose.onNodeWithText("只看已下载").performClick()
        waitText("已下载 · 220 项")
        compose.onNodeWithText("搜索已下载章节标题").performTextInput("220章")
        compose.onNode(hasSetTextAction()).performImeAction()
        waitText("本机第220章")
        compose.onNodeWithText("本机第220章").performClick()
        assertEquals("d220", opened)
        assertEquals(before, requests.size)
        compose.onNodeWithContentDescription("清除章节搜索").performClick()
        compose.onNodeWithContentDescription("更多目录操作").performClick()
        compose.onNodeWithText("显示完整目录").performClick()
        waitText("联网目录")
    }

    @Test @Config(qualifiers = "w640dp-h360dp-mdpi") fun downloadDialogScrollsAtLandscapeHeightAndClosingRestoresContents() {
        handler = { json("""{"version_id":"v1","total":1,"offset":0,"limit":100,"next_offset":null,"items":[{"id":"chapter","title":"山海来信","ordinal":0,"readable":true}]}""") }
        val repo = repository()
        compose.setContent { MaterialTheme { Surface { Column(Modifier.fillMaxSize().padding(8.dp)) {
            NovelContentsPanel(repo, c, "work", "v1", true, {}, Modifier.weight(1f))
        } } } }
        waitText("山海来信")
        compose.onNodeWithText("缓存与下载", substring = false).performClick()
        compose.onNodeWithText("下载全本").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("选择范围").performScrollTo().performClick()
        compose.onNodeWithText("结束序号").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("关闭缓存与下载").performScrollTo().performClick()
        compose.onNodeWithText("山海来信").assertIsDisplayed()
        compose.onNodeWithContentDescription("下一页目录").assertIsDisplayed()
    }
}

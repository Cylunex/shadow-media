package com.shadow.media

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.shadow.media.library.*
import com.shadow.media.ui.theme.ShadowMediaTheme
import kotlinx.coroutines.*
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
class NovelClientFlowTest {
    @get:Rule val compose = createMediaComposeRule()
    private val server = MockWebServer()
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    private var handler: (RecordedRequest) -> MockResponse = { MockResponse().setBody("{}") }
    private fun RecordedRequest.route(): String? = path?.let {
        if (requestUrl!!.encodedPath.startsWith("/novel/api/v1/jobs/")) it.substringBefore('?') else it
    }
    private val row = """{"provider_id":"s","provider_name":"原创来源","bookUrl":"https://example.com/book/1","name":"山海来信","author":"行舟","intro":"沿着来信寻找远方灯火。","capabilities":["search","detail","toc","chapter"]}"""
    @Before fun start() {
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse {
            requests += request.route().orEmpty() to request.body.clone().readUtf8()
            return handler(request)
        } }; server.start()
    }
    @After fun stop() { server.shutdown() }
    private fun json(value: String) = MockResponse().setBody(value)
    private val account by lazy {
        CatalogConnection(name = "原创书库", kind = CatalogKind.OPDS, url = server.url("/novel/").toString(), allowHttp = true)
    }
    private fun connection() = account
    @Test fun previewConnectionFailureContinuesOriginalJobWithoutAnotherSubmission() {
        var polls = 0
        handler = { request -> when (request.route()) {
            "/novel/api/v1/source-previews" -> json("""{"job_id":"preview"}""")
            "/novel/api/v1/jobs/preview" -> if (++polls == 1) MockResponse().setResponseCode(503)
                .setBody("""{"code":"source_unavailable","message":"连接暂时中断"}""")
                else json("""{"state":"succeeded","result":{"detail":{"intro":"恢复后的作品简介"}}}""")
            else -> modernResponse(request)
        } }
        val repo = repository(); val c = connection()
        compose.setContent { ShadowMediaTheme { Surface {
            NovelSourcePreviewSheet(repo, c, JSONObject(row), null, {}, {}, {}, {})
        } } }
        waitText("继续查看预览任务")
        compose.onNodeWithText("继续查看预览任务").performClick()
        waitText("恢复后的作品简介")
        assertEquals(1, requests.count { it.first == "/novel/api/v1/source-previews" })
        assertEquals(2, requests.count { it.first == "/novel/api/v1/jobs/preview" })
        assertTrue(requests.none { it.first.endsWith("/progress") || it.first.endsWith("/collect") })
    }
    @Test fun rankingsLoadAndOpenLocalWork() {
        handler = { request -> when {
            request.route() == "/novel/api/v1/rankings" -> json("""{"boards":[{"provider_id":"s","provider_name":"外部榜单","key":"heat","name":"总点击","period":"total"}]}""")
            request.route()!!.startsWith("/novel/api/v1/rankings/local?") -> json("""{"items":[{"rank":1,"work":{"id":"one","title":"山海来信","author":"行舟","availability":["online"]}}],"total":1,"offset":0,"limit":30,"categories":[]}""")
            request.route()!!.startsWith("/novel/api/v1/rankings/s/heat?") -> json("""{"name":"总点击","items":[{"index":0,"rank":1,"name":"远航","author":"行舟","work_id":"two"}],"total":1,"offset":0,"token":"snapshot"}""")
            else -> json("{}")
        } }
        val repo = repository(); val c = connection(); var opened = ""
        compose.setContent { ShadowMediaTheme { Surface { NovelRankingsScreen(repo, c, { opened = it }, {}, {}) } } }
        waitText("山海来信")
        compose.onNodeWithText("山海来信").performClick()
        assertEquals("one", opened)
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("选择榜单", substring = true) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("选择榜单", substring = true).performClick()
        waitText("外部榜单")
        compose.onNodeWithText("外部榜单", substring = true).performClick()
        waitText("远航")
        compose.onNodeWithText("山海来信").assertDoesNotExist()
        compose.onNodeWithText("远航").performClick()
        assertEquals("two", opened)
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("选择榜单", substring = true) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("选择榜单", substring = true).performClick()
        compose.onNodeWithText("我的书库 · 书库热榜", substring = true).performClick()
        waitText("山海来信")
    }
    @Test fun returningFromRankedWorkRestoresScrolledPosition() {
        val items = (0 until 30).joinToString(",") { """{"rank":${it + 1},"work":{"id":"$it","title":"山海来信$it","author":"行舟"}}""" }
        handler = { request -> if (request.route()!!.startsWith("/novel/api/v1/rankings/local?"))
            json("""{"items":[$items],"total":30,"offset":0,"categories":[]}""") else json("{}") }
        val repo = repository(); val c = connection(); var opened by mutableStateOf(false)
        compose.setContent { ShadowMediaTheme { Surface {
            val pages = rememberSaveableStateHolder()
            if (!opened) pages.SaveableStateProvider("rankings") { NovelRankingsScreen(repo, c, { opened = true }, {}, {}) }
            else TextButton(onClick = { opened = false }) { Text("返回榜单") }
        } } }
        waitText("山海来信0")
        compose.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToIndex(13)
        compose.onNodeWithText("山海来信12").assertIsDisplayed().performClick()
        compose.onNodeWithText("返回榜单").performClick()
        waitText("山海来信12")
        compose.onNodeWithText("山海来信12").assertIsDisplayed()
    }
    @Test fun rankingSelectionPersistsAndSourceSearchUsesOnlyTheBookTitle() {
        handler = { request -> when {
            request.route() == "/novel/api/v1/rankings" -> json("""{"boards":[{"provider_id":"s","provider_name":"外部榜单","key":"weekly","name":"周点击","period":"week"}]}""")
            request.route()!!.startsWith("/novel/api/v1/rankings/local?") -> json("""{"items":[],"total":0,"categories":[]}""")
            request.route()!!.startsWith("/novel/api/v1/rankings/s/weekly?") -> json("""{"name":"周点击","items":[{"index":0,"rank":1,"name":"远航","author":"行舟"}],"total":1}""")
            else -> json("{}")
        } }
        val repo = repository(); val c = connection(); var visible by mutableStateOf(true); var query = ""
        compose.setContent { ShadowMediaTheme { Surface { if (visible) NovelRankingsScreen(repo, c, {}, { query = it }, {}) } } }
        waitText("选择榜单")
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("选择榜单", substring = true) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("选择榜单", substring = true).performClick()
        waitText("外部榜单")
        compose.onNodeWithText("外部榜单", substring = true).performClick()
        waitText("远航")
        compose.onNodeWithText("找可读书源").performScrollTo().performClick()
        assertEquals("远航", query)
        compose.waitForIdle()
        compose.runOnIdle { visible = false }; compose.waitForIdle()
        compose.runOnIdle { visible = true }
        waitText("远航")
        compose.onAllNodesWithText("周点击").onFirst().assertIsDisplayed()
        assertTrue(requests.count { it.first.startsWith("/novel/api/v1/rankings/s/weekly?") } >= 2)
    }
    @Test fun rankingPickerSearchesAllSourcesAndOpensTheChosenEntryWithExactPageRetry() {
        var secondAttempts = 0
        val monthly = """{"provider_id":"s","provider_name":"原创来源","key":"month","kind":"排行榜","name":"月点击榜","period_label":"月榜","paginated":true,"cache_status":"cached"}"""
        val firstPage = (1..30).joinToString(",") { """{"provider_id":"other","provider_name":"其他来源","key":"m$it","name":"月点击分类 $it","period_label":"月榜"}""" }
        handler = { request ->
            val url = requireNotNull(request.requestUrl)
            when {
                url.encodedPath.endsWith("/rankings") -> json("""{"boards":[],"source_entries":[$firstPage],"source_entries_next_offset":30}""")
                url.encodedPath.endsWith("/rankings/source-entries") && url.queryParameter("q") == "月榜 点击" -> {
                    if (url.queryParameter("offset") == "30") json("""{"items":[$monthly],"offset":30,"next_offset":null}""")
                    else json("""{"items":[$firstPage],"offset":0,"next_offset":30}""")
                }
                url.encodedPath.endsWith("/source-browser/s/month") && url.queryParameter("page") == "2" ->
                    if (++secondAttempts == 1) json("""{"detail":"模拟分页失败"}""").setResponseCode(503)
                    else json("""{"items":[],"page":2,"stale":false}""")
                url.encodedPath.endsWith("/source-browser/s/month") -> json("""{"items":[$row],"page":1,"stale":false}""")
                else -> json("{}")
            }
        }
        val repo = repository(); val c = connection()
        var target by mutableStateOf<NovelBrowserState?>(null)
        compose.setContent { ShadowMediaTheme { Surface {
            val state = target
            val picker = remember { mutableStateOf<NovelRankingPickerState?>(null) }
            if (state == null) NovelRankingsScreen(repo, c, {}, {}, {}, onEntry = { target = NovelBrowserState(ranking = it) }, pickerState = picker)
            else NovelSourceBrowser(repo, c, state, {}, {})
        } } }
        waitText("选择榜单")
        compose.waitUntil(15_000) { compose.onAllNodes(hasText("书源排行榜") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("书源排行榜").performClick()
        compose.onNodeWithText("查找来源、榜名或分类").performTextInput("月榜 点击")
        compose.waitUntil(15_000) { requests.any { it.first.contains("/rankings/source-entries?") } }
        compose.waitForIdle()
        scrollTo("更多书源榜单")
        compose.onNodeWithText("更多书源榜单").performClick()
        compose.waitUntil(15_000) { requests.any { it.first.contains("offset=30") } }
        compose.waitForIdle()
        scrollTo("月点击榜")
        compose.onNodeWithText("月点击榜").performClick()
        waitText("山海来信")
        compose.onNodeWithText("下一页").performClick()
        waitText("重试")
        compose.onNodeWithText("重试").performScrollTo().performClick()
        waitText("第 2 页")
        compose.runOnIdle { assertEquals(false, target!!.backWithinBrowser()) }
        compose.runOnIdle { target = null }
        waitText("月榜 点击")
        compose.onNodeWithText("月点击榜").assertIsDisplayed()
        assertEquals(2, requests.count { it.first.contains("/rankings/source-entries?") })
        assertEquals(2, secondAttempts)
        assertEquals(1, requests.count { it.first.endsWith("/source-browser/s/month?page=1") })
        assertFalse(requests.any { it.first.contains("/source-browser?") || it.first.endsWith("/rankings/s/month") })
    }

    @Test fun discoveryUsesIndependentScopeAndBackReturnsToColumns() {
        handler = { request -> when {
            request.route()!!.startsWith("/novel/api/v1/source-browser?") -> json("""{"items":[{"id":"s","name":"原创来源","entry_count":1}]}""")
            request.route()!!.startsWith("/novel/api/v1/source-selection") -> json("""{"detail":"匹配超过 5000 条"}""").setResponseCode(400)
            request.route() == "/novel/api/v1/source-browser/s/entries" -> json("""{"items":[{"key":"fantasy","name":"幻想","kind":"分类"}]}""")
            request.route()!!.startsWith("/novel/api/v1/source-browser/s/fantasy?") -> json("""{"items":[$row],"stale":false}""")
            else -> json("{}")
        } }
        val repo = repository(); val c = connection(); val state = NovelBrowserState().apply { selectMode(true) }
        compose.setContent { ShadowMediaTheme { Surface { NovelSourceBrowser(repo, c, state, {}, {}) } } }
        waitText("原创来源 · 1 栏目")
        compose.onNodeWithText("原创来源 · 1 栏目").performScrollTo().performClick()
        waitText("分类 · 幻想")
        compose.onNodeWithText("分类 · 幻想").performClick()
        waitText("山海来信")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithText("原创来源 · 1 栏目").assertIsDisplayed()
        assertNull(state.entry)
        assertTrue(state.explore)
        val request = requests.first { it.first.startsWith("/novel/api/v1/source-browser?") }.first
        assertTrue(request.contains("mode=explore"))
        assertFalse(requests.any { it.first.startsWith("/novel/api/v1/source-selection") })
        assertEquals("", state.filter.capability)
        assertEquals("true", state.filter.exploreEnabled)
    }
    private fun repository() = NovelRepository(compose.activity, api = NovelApi(), connectionLoader = { listOf(account) })
    private fun waitText(value: String) = compose.waitUntil(15_000) { compose.onAllNodesWithText(value, substring = true).fetchSemanticsNodes().isNotEmpty() }
    private fun scrollTo(value: String) { compose.onAllNodes(hasScrollAction()).onLast().performScrollToNode(hasText(value, substring = true)) }
    private fun screenshot(name: String) {
        System.getenv("NATIVE_READER_SCREENSHOTS")?.let { folder ->
            val bitmap = compose.runOnIdle {
                val view = if (name == "novel-intake-choice-320") requireNotNull(org.robolectric.shadows.ShadowDialog.getLatestDialog().window).decorView
                    else compose.activity.window.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
            File(folder).mkdirs(); File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
        }
    }
    private fun browserResponse(request: RecordedRequest): MockResponse = when {
        request.route()!!.startsWith("/novel/api/v1/source-browser?") -> json("""{"items":[{"id":"s","name":"原创来源","search_paginated":true,"entry_count":1}]}""")
        request.route()!!.startsWith("/novel/api/v1/source-selection") -> json("""{"provider_ids":["s"]}""")
        request.route() == "/novel/api/v1/library/preferences" -> json("""{"search":{},"history":[]}""")
        request.route() == "/novel/api/v1/library/search-history" -> json("{}")
        request.route() == "/novel/api/v1/search-jobs" -> json("""{"job_id":"search"}""")
        request.route() == "/novel/api/v1/jobs/search" -> json("""{"state":"succeeded","result":{"items":[$row],"sources":[{"provider_id":"s","name":"原创来源","ok":true,"page":1,"raw_count":1,"count":1}]}}""")
        request.route() == "/novel/api/v1/source-previews" -> json("""{"job_id":null,"work_id":"canonical","message":"只读预览"}""")
        else -> json("{}")
    }
    @Test fun appliedScopeSurvivesNewBrowserAndIsUsedBeforeAutomaticSearch() {
        handler = { request -> if (request.route()!!.startsWith("/novel/api/v1/providers/catalog"))
            json("""{"items":[],"total":0,"groups":[{"id":"g","name":"常用分组"}],"facets":{"tags":[{"value":"精选"}]}}""")
            else browserResponse(request) }
        val repo = repository(); val c = connection()
        var state by mutableStateOf(NovelBrowserState())
        var visible by mutableStateOf(true)
        compose.setContent { ShadowMediaTheme { Surface {
            if (visible) NovelSourceBrowser(repo, c, state, {}, {}) else Text("已离开")
        } } }
        waitText("范围 · 1 源")
        compose.onNodeWithText("范围 · 1 源").performClick()
        waitText("精选")
        compose.onNodeWithText("常用分组").performScrollTo().performClick()
        compose.onNodeWithText("精选").performScrollTo().performClick()
        compose.onNodeWithText("应用 · 已选 0 源").performScrollTo().performClick()
        compose.runOnIdle { visible = false }
        waitText("已离开")
        compose.runOnIdle { state = NovelBrowserState().apply { requestSearch("山海") }; visible = true }
        waitText("山海来信")
        assertEquals(listOf("精选"), state.filter.tags)
        assertEquals(listOf("g"), state.filter.groups)
        val selection = requests.last { it.first.startsWith("/novel/api/v1/source-selection") }.first
        assertTrue(selection.contains("tag="))
        assertTrue(selection.contains("group_id=g"))
        val body = JSONObject(requests.single { it.first.endsWith("/search-jobs") }.second)
        assertEquals("山海", body.getString("q"))
        assertEquals("s", body.getJSONArray("provider_ids").getString(0))
        val store = NovelSourceScopeStore(compose.activity)
        val saved = requireNotNull(store.load("${c.id}:search"))
        assertEquals(state.filter, saved.filter)
        assertNull(store.load("another-connection:search"))
        assertNull(store.load("${c.id}:explore"))
        store.save("${c.id}:search", saved.copy(selected = setOf("s")))
        assertEquals(setOf("s"), NovelSourceScopeStore(compose.activity).load("${c.id}:search")?.selected)
    }

    private fun workSearchRequiresExplicitSelection(serverAuto: Boolean) {
        val result = JSONObject(row)
        val other = JSONObject(row).put("author", "另一作者").put("bookUrl", "https://example.com/book/other").put("name", "同名外的候选")
        if (serverAuto) result.put("auto_bind", JSONObject().put("status", "bound").put("work_id", "work").put("binding_id", "b"))
        handler = { request -> when (request.route()) {
            "/novel/api/v1/integration" -> json("""{"capabilities":{"source_search_modes":true,"source_intake_reuse":true,"source_search_auto_bind":$serverAuto,"source_version_prepare":$serverAuto,"source_preview_search_v1":$serverAuto}}""")
            "/novel/api/v1/jobs/search" -> json("""{"state":"succeeded","result":{"preview_only":$serverAuto,"items":[$other,$result]}}""")
            "/novel/api/v1/source-results/collect" -> if (serverAuto) json("""{"work_id":"work","binding_id":"b","version_id":"v2","job_id":null}""") else json("""{"work_id":"work","binding_id":"b","job_id":"toc"}""")
            "/novel/api/v1/jobs/toc" -> json("""{"state":"succeeded","result":{"version_id":"v2"}}""")
            "/novel/api/v1/source-previews" -> json("""{"message":"只读预览"}""")
            else -> browserResponse(request)
        } }
        val state = NovelBrowserState("山海来信")
        val target = JSONObject().put("id", "work").put("title", "山海来信").put("author", "行舟")
        var opened = ""
        val repo = repository(); val c = connection()
        compose.setContent { ShadowMediaTheme { Surface { NovelSourceBrowser(repo, c, state, {}, {}, bindingWork = target,
            onBound = { fail("Search must not bind a work") }, onRead = { opened = it.versionId }) } } }
        waitText("范围 · 1 源")
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.waitUntil(15_000) { state.searchJobState == "succeeded" && state.rows.size == 2 }
        assertFalse(requests.any { it.first.endsWith("/collect") })
        val body = JSONObject(requests.single { it.first.endsWith("/search-jobs") }.second)
        assertFalse(body.has("work_id"))
        assertEquals(serverAuto, body.optBoolean("preview_only"))
        compose.onNodeWithText("只看同名同作者").performScrollTo().performClick()
        compose.onNodeWithText("同名外的候选").assertDoesNotExist()
        compose.onNode(hasText("山海来信") and !hasSetTextAction()).performScrollTo().performClick()
        waitText("只读预览")
        assertFalse(requests.any { it.first.endsWith("/collect") || it.first.endsWith("/jobs/toc") })
        scrollTo("使用此来源继续阅读")
        compose.onNodeWithText("使用此来源继续阅读").performClick()
        compose.waitUntil(15_000) { opened == "v2" }
        assertEquals(1, requests.count { it.first.endsWith("/collect") })
        val collected = JSONObject(requests.single { it.first.endsWith("/collect") }.second)
        assertEquals("work", collected.getString("work_id"))
        assertEquals(serverAuto, collected.optBoolean("reuse_version"))
        if (serverAuto) assertFalse(requests.any { it.first.endsWith("/jobs/toc") })
        assertFalse(requests.any { it.first.contains("/progress") || it.first.contains("/chapters/") })
    }
    @Test fun legacySearchWaitsForExplicitSelectionToCollect() = workSearchRequiresExplicitSelection(false)
    @Test fun modernSearchUsesPreviewModeAndPreparesDirectoryOnlyOnRead() = workSearchRequiresExplicitSelection(true)

    @Test fun compactSearchOpensPreviewAndReturningFromCanonicalWorkRetainsResultsAndPreciseScope() {
        handler = ::browserResponse
        compose.activity.getSharedPreferences("appearance", 0).edit().putString("theme", "浅色").commit()
        val state = NovelBrowserState("山海")
        val repo = repository(); val c = connection()
        var show by mutableStateOf(true); var opened = ""
        compose.setContent { ShadowMediaTheme { Surface { if (show) NovelSourceBrowser(repo, c, state, { opened = it; show = false }, {})
            else TextButton(onClick = { show = true }) { Text("返回搜索结果") } } } }
        waitText("范围 · 1 源")
        compose.onNodeWithText("精确搜索", substring = false).performClick()
        compose.onNodeWithText("搜索", substring = false).performClick()
        waitText("山海来信")
        screenshot("novel-online-search-320")
        compose.onNodeWithText("山海来信").performClick()
        waitText("只读预览")
        scrollTo("打开已收录作品")
        compose.onNodeWithText("打开已收录作品").performClick()
        assertEquals("canonical", opened)
        compose.onNodeWithText("返回搜索结果").performClick()
        waitText("山海来信")
        assertTrue(state.precise)
        assertEquals(1, requests.count { it.first == "/novel/api/v1/search-jobs" })
        assertTrue(JSONObject(requests.single { it.first == "/novel/api/v1/search-jobs" }.second).getBoolean("precise"))
        assertFalse(requests.any { it.first.contains("collect") || it.first.contains("progress") })
    }
    @Test fun replacedSearchCancelsLateResponseWithoutMixingBooks() {
        val counter = java.util.concurrent.atomic.AtomicInteger()
        handler = { request -> when {
            request.route() == "/novel/api/v1/search-jobs" -> json("{\"job_id\":\"search${counter.incrementAndGet()}\"}")
            request.route() == "/novel/api/v1/jobs/search1" -> json("{\"state\":\"succeeded\",\"result\":{\"items\":[${row.replace("山海来信", "旧结果")}],\"sources\":[]}}").setBodyDelay(800, java.util.concurrent.TimeUnit.MILLISECONDS)
            request.route() == "/novel/api/v1/jobs/search2" -> json("{\"state\":\"succeeded\",\"result\":{\"items\":[${row.replace("山海来信", "新结果")}],\"sources\":[]}}")
            else -> browserResponse(request)
        } }
        val repo = repository(); val c = connection(); val state = NovelBrowserState("旧")
        compose.setContent { ShadowMediaTheme { Surface { NovelSourceBrowser(repo, c, state, {}, {}) } } }
        waitText("范围 · 1 源")
        compose.onNodeWithText("搜索", substring = false).performClick()
        compose.waitUntil(15_000) { requests.any { it.first == "/novel/api/v1/jobs/search1" } }
        compose.runOnIdle { state.keyword = "新" }
        compose.onNodeWithText("搜索", substring = false).performClick()
        waitText("新结果")
        compose.runOnIdle { assertEquals(listOf("新结果"), state.rows.map { it.optString("name") }) }
    }
    @Test fun sourceSelectionSurvivesPagesAndMultiGroupTagsArePassedTogether() {
        handler = { request -> when {
            request.route()!!.contains("providers/catalog") -> {
                val second = request.requestUrl!!.queryParameter("offset") == "40"
                json("{\"facets\":{\"tags\":[{\"value\":\"直连\"},{\"value\":\"稳定\"}]},\"total\":41,\"groups\":[{\"id\":\"g1\",\"name\":\"组甲\"},{\"id\":\"g2\",\"name\":\"组乙\"}],\"items\":[{\"id\":\"${if (second) "b" else "a"}\",\"name\":\"${if (second) "来源乙" else "来源甲"}\",\"enabled\":true}]}")
            }
            else -> json("{}")
        } }
        var chosen: Set<String> = emptySet(); var applied: NovelSourceFilter? = null
        val repo = repository(); val c = connection()
        compose.setContent { ShadowMediaTheme { Surface { NovelSourcePicker(repo, c, NovelSourceFilter(), emptySet(), {}, { f, ids -> applied = f; chosen = ids }) } } }
        waitText("来源甲")
        compose.onNodeWithText("组甲").performClick(); compose.onNodeWithText("组乙").performClick()
        compose.onNodeWithText("直连", substring = false).performClick()
        compose.onNodeWithText("稳定", substring = false).performClick()
        scrollTo("选择本页"); compose.onNodeWithText("选择本页").performClick()
        scrollTo("下一页"); compose.onNodeWithText("下一页").performClick()
        waitText("来源乙")
        scrollTo("选择本页"); compose.onNodeWithText("选择本页").performClick()
        scrollTo("应用 · 已选 2 源"); compose.onNodeWithText("应用 · 已选 2 源").performClick()
        assertEquals(setOf("a", "b"), chosen); assertEquals(listOf("g1", "g2"), applied!!.groups); assertEquals(listOf("直连", "稳定"), applied!!.tags)
        val second = requests.last { it.first.contains("providers/catalog") }.first
        assertTrue(second.contains("group_id=g1&group_id=g2")); assertTrue(second.contains("tag="))
    }
    @Test fun previewShowsCanonicalMetadataPartialTocAndFilterWithoutCollecting() {
        handler = { request -> when (request.route()) {
            "/novel/api/v1/source-previews" -> json("""{"job_id":"preview"}""")
            "/novel/api/v1/jobs/preview" -> json("""{"state":"succeeded","result":{"detail":{"name":"山海来信","word_count":"十万字","latest_chapter":"归来","source_updated_at":"今日","status":"连载"},"toc":{"items":[{"title":"初见"},{"title":"归来"}],"complete":false,"pages":3}}}""")
            else -> json("{}")
        } }
        val repo = repository(); val c = connection()
        compose.setContent { ShadowMediaTheme { Surface { NovelSourcePreviewSheet(repo, c, JSONObject(row), null, {}, {}, {}, {}) } } }
        waitText("字数：十万字")
        scrollTo("目录未完整加载")
        compose.onNodeWithText("目录未完整加载", substring = true).assertExists()
        scrollTo("过滤预览标题")
        compose.onNodeWithText("过滤预览标题").performTextInput("归")
        scrollTo("正序"); compose.onNodeWithText("正序").performClick()
        compose.onNodeWithText("倒序").assertExists()
        assertFalse(requests.any { it.first.contains("collect") || it.first.contains("chapters") || it.first.contains("progress") })
    }
    @Test fun recipeConflictKeepsDraftAndUsesExpectedRevision() {
        handler = { request -> when (request.method) {
            "GET" -> json("""{"revision":4,"recipe":{"name":"原始规则","baseUrl":"https://example.com"}}""")
            else -> MockResponse().setResponseCode(409).setBody("""{"detail":"规则已更新"}""")
        } }
        val repo = repository(); val c = connection()
        compose.setContent { ShadowMediaTheme { Surface { NovelRecipeEditor(repo, c, "s") {} } } }
        waitText("修订 4")
        val draft = """{"name":"我的修改","baseUrl":"https://example.com"}"""
        compose.onNode(hasSetTextAction()).performTextReplacement(draft)
        scrollTo("保存规则")
        compose.onNodeWithText("保存规则").performClick()
        waitText("数据已被更新")
        compose.onNode(hasSetTextAction()).assertTextContains(draft)
        val put = requests.first { it.second.contains("expected_revision") }
        assertEquals(4, JSONObject(put.second).getInt("expected_revision"))
    }
    @Test fun cancelledTaskCannotOverwriteAReplacementState() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val state = NovelTask(scope); var result = ""
            val gate = CompletableDeferred<Unit>()
            state.run { gate.await(); result = "old" }
            state.run { result = "new" }; gate.complete(Unit)
            assertEquals("new", result); assertFalse(state.busy)
        } finally { scope.cancel() }
    }
    @Test @Config(qualifiers = "w640dp-h360dp-mdpi") fun darkLandscapeWithKeyboardSizedViewportKeepsSearchAndScopeReachable() {
        handler = ::browserResponse
        compose.activity.getSharedPreferences("appearance", 0).edit().putString("theme", "深色").commit()
        val repo = repository(); val c = connection()
        compose.setContent { ShadowMediaTheme { Surface { Box(Modifier.height(220.dp).fillMaxWidth()) { NovelSourceBrowser(repo, c, NovelBrowserState("山海"), {}, {}) } } } }
        waitText("范围 · 1 源")
        compose.onNodeWithText("范围 · 1 源").assertIsDisplayed()
        scrollTo("搜索", false)
        compose.onNodeWithText("搜索", substring = false).assertIsDisplayed()
        screenshot("novel-online-landscape-keyboard-dark")
    }
    private fun modernResponse(request: RecordedRequest): MockResponse = if (request.route() == "/novel/api/v1/integration")
        json("""{"capabilities":{"source_search_modes":true,"source_chapter_open":true,"source_intake_reuse":true}}""") else browserResponse(request)

    @Test fun allModeSendsEntireSelectionAndShowsTruncation() {
        val ids = (1..25).map { "s$it" }
        handler = { request -> when {
            request.route()!!.startsWith("/novel/api/v1/source-browser?") -> json(JSONObject().put("items", org.json.JSONArray(ids.map { JSONObject().put("id", it).put("name", it) })).toString())
            request.route()!!.startsWith("/novel/api/v1/source-selection") -> json(JSONObject().put("provider_ids", org.json.JSONArray(ids)).toString())
            request.route() == "/novel/api/v1/jobs/search" -> json(JSONObject().put("state", "succeeded").put("result", JSONObject()
                .put("mode", "all").put("items", org.json.JSONArray().put(JSONObject(row)))
                .put("sources", org.json.JSONArray(ids.map { JSONObject().put("provider_id", it).put("ok", true).put("count", 200) }))
                .put("matched_count", 5001).put("truncated", true).put("remaining", 0).put("concurrency", 8)).toString())
            else -> modernResponse(request)
        } }
        val repo = repository(); val c = connection(); val state = NovelBrowserState("山海")
        compose.setContent { ShadowMediaTheme { Surface { NovelSourceBrowser(repo, c, state, {}, {}) } } }
        waitText("范围 · 25 源"); scrollTo("全部书源"); compose.onNodeWithText("全部书源", substring = false).performClick()
        scrollTo("搜索", false); compose.onNodeWithText("搜索", substring = false).performClick()
        waitText("结果已达服务端保留上限")
        val body = JSONObject(requests.single { it.first == "/novel/api/v1/search-jobs" }.second)
        assertEquals("all", body.getString("mode")); assertEquals(25, body.getJSONArray("provider_ids").length()); assertEquals(12, body.getInt("limit"))
        compose.runOnIdle { assertTrue(state.remaining.isEmpty()); assertTrue(state.pendingIds.isEmpty()); assertEquals(5001, state.matchedCount) }
        scrollTo("结果已达服务端保留上限"); screenshot("novel-search-all-truncated-320")
    }
    @Test fun preciseSearchPromotesExactMatchesAndKeepsStableSourceOrderAfterReplacement() {
        fun book(url: String, name: String) = JSONObject().put("provider_id", "one").put("bookUrl", url).put("name", name)
        val state = NovelBrowserState().apply {
            submitted = "龙门abc"
            searchOptions = searchOptions.copy(precise = true)
            baseRows = listOf(book("a", "其他书"), book("b", "旧标题"), book("c", "其余"))
        }
        val updates = org.json.JSONArray().put(book("d", "新书").put("author", "龙门ABC")).put(book("b", "龍門ＡＢＣ"))
        val job = JSONObject().put("state", "succeeded").put("result", JSONObject().put("items", updates))
        state.updateSearch(job)
        assertEquals(listOf("b", "d", "a", "c"), state.rows.map { it.getString("bookUrl") })
        assertEquals("龍門ＡＢＣ", state.rows.first().getString("name"))
        state.searchOptions = state.searchOptions.copy(precise = false)
        state.updateSearch(job)
        assertEquals(listOf("a", "b", "c", "d"), state.rows.map { it.getString("bookUrl") })
    }

    @Test fun largeSourceSnapshotReplacesOnlyReturnedSourcesAndPreservesUnfinishedOrder() {
        val state = NovelBrowserState()
        state.jobIds = (1..5000).map { "source-$it" }
        state.outsideIds = listOf("other")
        state.baseSources = state.jobIds.map { JSONObject().put("provider_id", it) }
        val returned = state.jobIds.filterIndexed { index, _ -> index % 2 == 0 }.reversed()
        val pending = state.jobIds.filterIndexed { index, _ -> index % 2 != 0 }
        val result = JSONObject().put("sources", org.json.JSONArray(returned.map {
            JSONObject().put("provider_id", it).put("ok", true)
        }))
        state.updateSearch(JSONObject().put("state", "running").put("result", result))
        assertEquals(pending, state.pendingIds)
        assertEquals(pending + returned, state.sources.map { it.getString("provider_id") })
        state.updateSearch(JSONObject().put("state", "succeeded").put("result", result))
        assertEquals(listOf("other") + pending, state.remaining)
        assertTrue(state.pendingIds.isEmpty())
    }

    @Test fun autoPauseAndCancellationKeepDifferentContinuationActionsWithoutDroppingResults() {
        val state = NovelBrowserState("山海")
        state.jobIds = listOf("s1", "s2", "s3")
        val result = JSONObject("""{"items":[$row],"sources":[{"provider_id":"s1","ok":true,"count":1}],"remaining":2}""")
        state.updateSearch(JSONObject().put("state", "cancelled").put("result", result))
        assertEquals(listOf("s2", "s3"), state.pendingIds); assertTrue(state.remaining.isEmpty()); assertEquals(1, state.rows.size)
        state.updateSearch(JSONObject().put("state", "succeeded").put("result", result))
        assertEquals(listOf("s2", "s3"), state.remaining); assertTrue(state.pendingIds.isEmpty()); assertEquals(1, state.rows.size)
    }
    @Test fun returningToResultsResumesOriginalSearchWithoutSubmittingAgain() {
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        handler = { request -> if (request.route() == "/novel/api/v1/jobs/search")
            json("{\"state\":\"${if (finished.get()) "succeeded" else "running"}\",\"result\":{\"items\":[$row],\"sources\":[]}}")
            else modernResponse(request)
        }
        val repo = repository(); val c = connection(); val state = NovelBrowserState("山海")
        var visible by mutableStateOf(true)
        compose.setContent { ShadowMediaTheme { Surface {
            if (visible) NovelSourceBrowser(repo, c, state, {}, {}) else TextButton(onClick = { visible = true }) { Text("返回任务") }
        } } }
        waitText("范围 · 1 源"); scrollTo("搜索", false); compose.onNodeWithText("搜索", substring = false).performClick()
        waitText("山海来信")
        compose.runOnIdle { visible = false }; waitText("返回任务"); finished.set(true)
        compose.onNodeWithText("返回任务").performClick()
        compose.waitUntil(15_000) { state.searchJobState == "succeeded" }
        assertEquals(1, requests.count { it.first == "/novel/api/v1/search-jobs" })
        assertTrue(requests.count { it.first == "/novel/api/v1/jobs/search" } >= 2)
        compose.runOnIdle { assertEquals(1, state.rows.size) }
    }
    @Test fun previewChapterClickCollectsCurrentWorkAndOpensExactVersionChapter() {
        val text = java.util.concurrent.atomic.AtomicReference("归来的旅人")
        handler = { request -> when (request.route()) {
            "/novel/api/v1/integration" -> json("""{"schema":"shadow.novel.integration/v1","api_version":1,"capabilities":{
                "epub_windows":true,"progress_sync":true,"chapters":true,"source_chapter_open":true,"source_intake_reuse":true}}""")
            "/novel/api/v1/chapters/c2?navigation=true" -> {
                val content = text.get()
                json(JSONObject().put("id", "c2").put("version_id", "fixed")
                    .put("content", content).put("text_hash", LibraryRepository.digest(content)).toString())
            }
            "/novel/api/v1/source-previews" -> json("""{"job_id":null,"toc":{"items":[{"title":"归来","chapter_url":"https://example.com/chapter/2?part=1"}],"complete":true}}""")
            "/novel/api/v1/source-results/collect" -> json("""{"work_id":"existing","binding_id":"binding","job_id":"toc"}""")
            "/novel/api/v1/jobs/toc" -> json("""{"state":"succeeded","result":{"version_id":"fixed"}}""")
            "/novel/api/v1/source-results/open-chapter" -> json("""{"work_id":"existing","version_id":"fixed","chapter_id":"c2"}""")
            else -> modernResponse(request)
        } }
        val repo = repository(); val c = connection(); var opening: NovelSourceOpening? = null
        compose.setContent { ShadowMediaTheme { Surface { NovelSourcePreviewSheet(repo, c, JSONObject(row), JSONObject("""{"id":"existing","title":"已有作品"}"""), {}, {}, {}, {}, onRead = { opening = it }) } } }
        waitText("完整目录预览"); scrollTo("归来"); compose.onNodeWithText("归来", substring = false).performClick()
        waitText("归来的旅人")
        assertNull(opening)
        text.set("修订后的正文")
        compose.onNodeWithText("确认阅读").performClick()
        waitText("正文已变化")
        assertNull(opening)
        compose.onNodeWithText("修订后的正文").assertIsDisplayed()
        compose.onNodeWithText("确认阅读").performClick()
        compose.waitUntil(15_000) { opening != null }
        assertEquals(NovelSourceOpening("existing", "fixed", "c2"), opening)
        assertEquals("existing", JSONObject(requests.single { it.first.endsWith("/collect") }.second).getString("work_id"))
        val resolved = JSONObject(requests.single { it.first.endsWith("/open-chapter") }.second)
        assertEquals("https://example.com/chapter/2?part=1", resolved.getString("chapter_url")); assertEquals("fixed", resolved.getString("version_id"))
        assertEquals(3, requests.count { it.first == "/novel/api/v1/chapters/c2?navigation=true" })
        assertFalse(requests.any { it.first.contains("/progress") })
    }
    @Test fun ambiguousReadWaitsForInlineWorkChoiceThenResumesTheSameAction() {
        handler = { request -> when (request.route()) {
            "/novel/api/v1/source-previews" -> json("""{"job_id":null,"message":"只读预览"}""")
            "/novel/api/v1/source-results/collect" -> if (!JSONObject(request.body.clone().readUtf8()).has("work_id"))
                MockResponse().setResponseCode(409).setBody("""{"detail":{"code":"choose_existing_work","candidates":[{"id":"chosen","title":"山海来信","author":"行舟","description":"库内已有简介"}]}}""")
                else json("""{"work_id":"chosen","binding_id":"binding","job_id":"toc"}""")
            "/novel/api/v1/jobs/toc" -> json("""{"state":"succeeded","result":{"version_id":"fixed"}}""")
            else -> modernResponse(request)
        } }
        val repo = repository(); val c = connection(); var opening: NovelSourceOpening? = null
        compose.setContent { ShadowMediaTheme { Surface { NovelSourcePreviewSheet(repo, c, JSONObject(row), null, {}, {}, {}, {}, onRead = { opening = it }) } } }
        waitText("只读预览"); scrollTo("阅读此来源"); compose.onNodeWithText("阅读此来源").performClick()
        waitText("选择已有作品"); assertNull(opening)
        assertEquals(1, requests.count { it.first.endsWith("/collect") })
        scrollTo("关联《山海来信》"); screenshot("novel-intake-choice-320")
        compose.onNodeWithText("关联《山海来信》", substring = true).performClick()
        compose.waitUntil(15_000) { opening != null }
        assertEquals(NovelSourceOpening("chosen", "fixed"), opening)
        val bodies = requests.filter { it.first.endsWith("/collect") }.map { JSONObject(it.second) }
        assertEquals(2, bodies.size); assertEquals("chosen", bodies.last().getString("work_id")); assertTrue(bodies.none { it.has("create_new") })
    }
    @Test fun independentCollectionIsOnlySentAfterExplicitChoice() {
        handler = { request -> when (request.route()) {
            "/novel/api/v1/source-previews" -> json("""{"job_id":null,"message":"只读预览"}""")
            "/novel/api/v1/source-results/collect" -> if (!JSONObject(request.body.clone().readUtf8()).optBoolean("create_new"))
                MockResponse().setResponseCode(409).setBody("""{"detail":{"code":"choose_existing_work","candidates":[{"id":"existing","title":"山海来信","author":""}]}}""")
                else json("""{"work_id":"separate"}""")
            else -> modernResponse(request)
        } }
        val repo = repository(); val c = connection()
        compose.setContent { ShadowMediaTheme { Surface { NovelSourcePreviewSheet(repo, c, JSONObject(row), null, {}, {}, {}, {}) } } }
        waitText("只读预览"); scrollTo("收录作品"); compose.onNodeWithText("收录作品", substring = false).performClick()
        waitText("选择已有作品"); scrollTo("作为独立作品收录"); compose.onNodeWithText("作为独立作品收录").performClick()
        compose.waitUntil(15_000) { requests.count { it.first.endsWith("/collect") } == 2 }
        val bodies = requests.filter { it.first.endsWith("/collect") }.map { JSONObject(it.second) }
        assertFalse(bodies.first().has("create_new")); assertTrue(bodies.last().getBoolean("create_new")); assertFalse(bodies.last().has("work_id"))
    }
    @Test fun metadataSourceWithTocNeverOffersChapterReading() {
        handler = { request -> if (request.route() == "/novel/api/v1/source-previews")
            json("""{"job_id":null,"toc":{"items":[{"title":"仅供浏览章节","chapter_url":"https://example.com/c"}],"complete":true}}""") else modernResponse(request)
        }
        val metadata = JSONObject(row).put("capabilities", org.json.JSONArray(listOf("search", "detail", "toc")))
        val repo = repository(); val c = connection()
        compose.setContent { ShadowMediaTheme { Surface { NovelSourcePreviewSheet(repo, c, metadata, null, {}, {}, {}, {}) } } }
        waitText("完整目录预览"); scrollTo("仅供浏览章节")
        compose.onNodeWithText("仅供浏览章节").assertHasNoClickAction()
        compose.onNodeWithText("阅读此来源").assertDoesNotExist()
        assertFalse(requests.any { it.first.endsWith("/collect") || it.first.endsWith("/open-chapter") })
    }
    private fun scrollTo(value: String, substring: Boolean) { compose.onAllNodes(hasScrollAction()).onLast().performScrollToNode(hasText(value, substring = substring)) }
}

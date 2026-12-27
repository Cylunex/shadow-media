package com.shadow.media

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import com.shadow.media.library.*
import com.shadow.media.ui.theme.ShadowMediaTheme
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w393dp-h852dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NovelModuleNavigationTest {
    @get:Rule val compose = createMediaComposeRule()
    private val server = MockWebServer()
    private var shelfDelayMillis = 0L
    private var partialPages = false
    private var failedRecommendations = false
    private val requests = CopyOnWriteArrayList<String>()
    private val books = """[{"id":"1","title":"山海来信","author":"行舟"},{"id":"2","title":"长夜与星河","author":"林间"},{"id":"3","title":"远山灯火","author":"西川"},{"id":"4","title":"群山之间","author":"行舟"},{"id":"5","title":"听风经过","author":"青禾"},{"id":"6","title":"春日手记","author":"北岛"}]"""
    @Before fun start() {
        if (!androidx.work.WorkManager.isInitialized()) {
            androidx.work.WorkManager.initialize(compose.activity.applicationContext, androidx.work.Configuration.Builder().build())
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request.path.orEmpty()
                val url = request.requestUrl!!
                if (failedRecommendations && url.encodedPath.endsWith("/city/home")) return MockResponse().setResponseCode(503)
                val body = when {
                    failedRecommendations && url.queryParameter("view") == "history" -> """{"items":[{"id":"h","title":"故园","availability":["local"]}]}"""
                    partialPages && url.encodedPath.endsWith("/works") && url.queryParameter("offset") == "6" ->
                        """{"total":8,"items":[{"id":"6","title":"春日手记"},{"id":"7","title":"又见青山"}]}"""
                    partialPages && url.encodedPath.endsWith("/works") -> """{"total":8,"items":$books}"""
                    url.encodedPath.endsWith("/me/updates") -> """{"items":[{"work_id":"1","title":"追更中的书","status":"disabled"}],"total":1}"""
                    request.requestUrl!!.encodedPath.endsWith("/source-browser") -> """{"items":[{"id":"s","name":"测试书源"}]}"""
                    request.requestUrl!!.encodedPath.endsWith("/search-jobs") -> """{"job_id":"search"}"""
                    request.requestUrl!!.encodedPath.endsWith("/jobs/search") -> """{"state":"succeeded","result":{"items":[{"provider_id":"s","bookUrl":"https://example.com/book","name":"在线来信","author":"行舟"}],"sources":[]}}"""
                    request.requestUrl!!.encodedPath.endsWith("/city/home") -> """{"total":6,"sections":[]}"""
                    request.requestUrl!!.encodedPath.endsWith("/works/1") -> """{"id":"1","title":"山海来信","author":"行舟","description":"群山深处的一封来信。"}"""
                    request.requestUrl!!.encodedPath.endsWith("/works") -> """{"total":6,"items":$books}"""
                    else -> "{}"
                }
                return MockResponse().setBody(body).also {
                    if (request.requestUrl!!.encodedPath.endsWith("/works")) it.setBodyDelay(shelfDelayMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
                }
            }
        }
        server.start()
    }
    @After fun stop() { server.shutdown() }
    private fun waitText(text: String) {
        try { compose.waitUntil(15_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() } }
        catch (failure: Throwable) { throw AssertionError("等待 $text；请求：$requests\n${compose.onRoot().printToString()}", failure) }
    }
    private fun screenshot(name: String) {
        System.getenv("NATIVE_READER_SCREENSHOTS")?.let { directory ->
            val bitmap = compose.runOnIdle { val view = compose.activity.window.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) } }
            File(directory).mkdirs()
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }
    private fun launch(theme: String) {
        val connection = CatalogConnection(name = "测试书库", kind = CatalogKind.OPDS, url = server.url("/novel/").toString(), allowHttp = true)
        val repository = NovelRepository(compose.activity, api = NovelApi(), connectionLoader = { listOf(connection) })
        compose.activity.getSharedPreferences("appearance", 0).edit().putString("theme", theme).commit()
        var destination by mutableStateOf(MediaDestination.SHELF)
        compose.setContent { ShadowMediaTheme {
            Scaffold(bottomBar = { MediaModuleNavigation(MediaModule.NOVEL, destination, { destination = it }) }) { padding ->
                Box(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                    NovelScreen(repository, {}, rootSection = destination, onLocalShelf = {}, onModule = {}, onGeneralSettings = {})
                }
            }
        } }
        waitText("山海来信")
        compose.waitUntil(15_000) { requests.any { it.contains("/navigation?") } }
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasContentDescription("刷新") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }
    @Test fun shelfOpensPersonalPagesAndLocalNotesWithoutCallingUnknownRoutes() {
        launch("浅色")
        compose.onNodeWithText("追更动态").performClick()
        waitText("追更中的书")
        compose.onNodeWithContentDescription("返回").performClick()
        waitText("山海来信")
        compose.onNodeWithText("阅读手记").performClick()
        waitText("本机书签与摘录")
        compose.onNodeWithText("本机书签与摘录").performClick()
        waitText("书签与摘录")
        compose.onNodeWithText("未知 Novel 页面").assertDoesNotExist()
        compose.onNodeWithContentDescription("返回").performClick()
        waitText("本机书签与摘录")
        compose.onNodeWithContentDescription("返回").performClick()
        compose.onNodeWithText("阅读日历").performClick()
        waitText("按北京时间记录保存位置")
        compose.waitUntil(5000) { requests.any { it.contains("/me/reading-calendar?") } }
    }

    @Test fun historyStillLoadsIfRecommendationsFail() {
        failedRecommendations = true
        launch("浅色")
        compose.onNodeWithTag("destination-CITY").performClick()
        waitText("故园")
        assertTrue(requests.any { it.contains("view=history&limit=6") })
    }

    @Test fun shortPageUsesActualOffsetAndResumeKeepsLoadedShelfWithoutRepeatingFacets() {
        partialPages = true
        shelfDelayMillis = 150L
        launch("浅色")
        val grid = compose.onNode(hasScrollToIndexAction() and hasScrollAction() and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        grid.performScrollToNode(hasText("加载更多", substring = true))
        compose.onNodeWithText("加载更多", substring = true).performClick()
        compose.waitUntil(5000) { requests.any { it.contains("offset=6&") } }
        // Receiving offset=6 on the server does not mean the new row has been composed yet.
        compose.waitUntil(15_000) {
            grid.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]("7") >= 0
        }
        grid.performScrollToKey("7")
        compose.onNodeWithText("又见青山").assertIsDisplayed()
        compose.onNodeWithText("加载更多", substring = true).assertDoesNotExist()
        compose.runOnIdle {
            val lifecycle = compose.activity.lifecycle as androidx.lifecycle.LifecycleRegistry
            lifecycle.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_PAUSE)
            lifecycle.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_RESUME)
        }
        compose.waitForIdle()
        compose.onNodeWithText("又见青山").assertIsDisplayed()
        assertEquals(1, requests.count { it.contains("/navigation?") })
        assertEquals(2, requests.count { it.contains("/works?") })
    }

    @Test fun cityOnlineSearchStartsImmediatelyAndReturningDoesNotRepeatIt() {
        launch("浅色")
        compose.onNodeWithTag("destination-CITY").performClick()
        waitText("今天，读点什么")
        compose.onNode(hasSetTextAction()).performTextInput("山海")
        compose.onNodeWithText("搜索在线书源").performClick()
        waitText("在线来信")
        assertEquals(1, requests.count { it.endsWith("/search-jobs") })
        compose.onNodeWithTag("destination-SHELF").performClick()
        waitText("山海来信")
        compose.onNodeWithTag("destination-CITY").performClick()
        waitText("在线来信")
        compose.waitForIdle()
        assertEquals(1, requests.count { it.endsWith("/search-jobs") })
    }
    @Test fun bottomPagesKeepTheirOwnHistoryWhenReturningFromDiscovery() {
        launch("深色")
        screenshot("media-novel-screen-dark-393")
        compose.onNodeWithText("山海来信").performClick()
        waitText("群山深处的一封来信。")
        compose.onNodeWithTag("destination-DISCOVERY").performClick()
        waitText("主题书单")
        compose.onNodeWithTag("destination-SHELF").performClick()
        waitText("群山深处的一封来信。")
        compose.onNodeWithContentDescription("返回").performClick()
        waitText("长夜与星河")
        compose.onNodeWithTag("destination-CITY").performClick()
        waitText("今天，读点什么")
        compose.onNodeWithTag("destination-SHELF").performClick()
        waitText("长夜与星河")
        compose.waitUntil(15_000) { requests.count { it.contains("/works?") && it.contains("view=shelf") } >= 2 }
        assertTrue(requests.any { it.contains("/city/home") })
    }
    @Test fun returningToShelfKeepsBooksInteractiveWhileRefreshingInTheBackground() {
        launch("浅色")
        compose.onAllNodesWithText("小说").assertCountEquals(0)
        compose.onNodeWithContentDescription("切换模块").assertIsDisplayed()
        compose.onNodeWithTag("destination-DISCOVERY").performClick()
        waitText("主题书单")
        val before = requests.count { it.contains("/works?") && it.contains("view=shelf") }
        shelfDelayMillis = 1500
        compose.onNodeWithTag("destination-SHELF").performClick()
        compose.waitUntil(5_000) { requests.count { it.contains("/works?") && it.contains("view=shelf") } > before }
        compose.onNodeWithText("山海来信").assertIsDisplayed().assertIsEnabled()
    }
    @Test @Config(qualifiers = "w320dp-h640dp-mdpi") fun compactScreenKeepsShelfAndToolsReachable() {
        launch("浅色")
        compose.onNodeWithContentDescription("全部筛选").assertIsDisplayed()
        compose.onNodeWithTag("destination-BOOK_SOURCES").assertIsDisplayed()
        screenshot("media-novel-screen-light-320")
        compose.onNodeWithContentDescription("书库选项").performClick()
        compose.onNodeWithText("本机书架与导入").assertIsDisplayed()
        compose.onNodeWithText("阅读历史").assertIsDisplayed()
    }
    @Test fun recentlyReadSelectionReachesServerAndRefreshesWhenReturningToShelf() {
        launch("浅色")
        compose.onNodeWithText("最近收录").performClick()
        compose.onNodeWithText("最近阅读").performClick()
        fun readingRequests() = requests.count { it.contains("/works?") && it.contains("view=shelf") && it.contains("sort=last_read") }
        compose.waitUntil(15_000) { readingRequests() > 0 }
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasContentDescription("刷新") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        val before = readingRequests()
        compose.runOnIdle {
            val lifecycle = compose.activity.lifecycle as androidx.lifecycle.LifecycleRegistry
            lifecycle.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_PAUSE)
            lifecycle.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_RESUME)
        }
        compose.waitUntil(15_000) { readingRequests() > before }
        compose.onNodeWithText("最近阅读").assertIsDisplayed()
    }

    @Test fun shelfReopeningRestoresSortAndUsesExactlyThreeColumns() {
        val c = CatalogConnection(name = "测试书库", kind = CatalogKind.OPDS, url = server.url("/").toString(), allowHttp = true)
        val repository = NovelRepository(compose.activity, api = NovelApi(), connectionLoader = { listOf(c) })
        var visible by mutableStateOf(true)
        compose.setContent { ShadowMediaTheme { if (visible) NovelScreen(repository, {}, rootSection = MediaDestination.SHELF) } }
        waitText("山海来信")
        compose.waitUntil(15_000) { compose.onAllNodes(hasContentDescription("刷新") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        val first = compose.onNodeWithText("山海来信").fetchSemanticsNode().boundsInRoot
        val second = compose.onNodeWithText("长夜与星河").fetchSemanticsNode().boundsInRoot
        val third = compose.onNodeWithText("远山灯火").fetchSemanticsNode().boundsInRoot
        val fourth = compose.onNodeWithText("群山之间").fetchSemanticsNode().boundsInRoot
        assertTrue(first.left < second.left && second.left < third.left)
        assertTrue(kotlin.math.abs(first.top - third.top) < 3)
        assertTrue(fourth.top > first.bottom)
        compose.onNodeWithText("最近收录").performClick()
        compose.onNodeWithText("最近阅读").performClick()
        fun sortedShelves() = requests.count { it.contains("/works?") && it.contains("view=shelf") && it.contains("sort=last_read") }
        compose.waitUntil(15_000) { sortedShelves() > 0 }
        val before = sortedShelves()
        compose.runOnIdle { visible = false }; compose.waitForIdle()
        compose.runOnIdle { visible = true }
        waitText("山海来信")
        assertTrue("Reopening must request the persisted shelf sort. Requests: $requests", sortedShelves() > before)
        compose.onNodeWithText("最近阅读").assertIsDisplayed()
        screenshot("shelf-three-columns-persistent-sort")
    }
}

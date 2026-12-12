package com.shadow.media

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.ui.theme.ShadowMediaTheme
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w320dp-h640dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MdcPlaylistTest {
    @get:Rule val compose = createMediaComposeRule()
    private val server = MockWebServer()
    private lateinit var p: MdcMediaProvider
    private val first = """{"name":"周末电影","revision":2,"total":3,"next_offset":2,"items":[
        {"id":"c","title":"风起时","year":2026,"actors":["云舟"],"rating_value":4.5,"rating_max":5},{"id":"a","title":"小城日记"}]}"""
    private val summary = """{"id":"list","name":"周末电影","work_count":2,"revision":2,"dynamic":false}"""

    @Before fun start() {
        server.start()
        p = MdcMediaProvider(CatalogConnection(name = "本机", kind = CatalogKind.OPDS,
            url = server.url("/services/mdc/").toString(), allowHttp = true, username = "owner"), OkHttpClient())
    }
    @After fun stop() = server.shutdown()
    private fun next() = requireNotNull(server.takeRequest(3, TimeUnit.SECONDS))
    private fun enqueue(body: String) = server.enqueue(MockResponse().setBody(body))
    private fun waitText(text: String) {
        compose.waitUntil(8_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun revisionChangeRestartsAtFirstPageWhileNetworkErrorsKeepOriginalOffset() = runBlocking {
        val shelf = MdcPlaylistShelf()
        val query = MdcListQuery("list", "夜色", true)
        enqueue(first)
        assertFalse(shelf.loadPage(p, query))
        assertEquals("夜色", next().requestUrl!!.queryParameter("q"))
        assertEquals(listOf("c", "a"), shelf.page!!.rows.map { it.key.itemId })
        assertEquals("4.5/5", shelf.page!!.rows.first().mdcRatingLabel())
        assertNull(shelf.page!!.rows.last().mdcRatingLabel())
        server.enqueue(MockResponse().setResponseCode(503))
        assertTrue(runCatching { shelf.loadPage(p, query, true) }.isFailure)
        val attempt = next()
        assertEquals("2", attempt.requestUrl!!.queryParameter("revision"))
        assertEquals("2", attempt.requestUrl!!.queryParameter("offset"))
        assertEquals(2, shelf.page!!.nextOffset)
        server.enqueue(MockResponse().setResponseCode(409))
        enqueue("""{"name":"周末电影","revision":3,"total":1,"items":[{"id":"b","title":"远方"}]}""")
        assertTrue(shelf.loadPage(p, query, true))
        assertEquals(attempt.path, next().path)
        assertNull(next().requestUrl!!.queryParameter("offset"))
        assertEquals("b", shelf.page!!.rows.single().key.itemId)
        assertFalse(shelf.loadPage(p, query, true))
        assertEquals(4, server.requestCount)
    }

    @Test fun appendKeepsOrderAndUsesServerOffsetsWhileLegacyListsUseOnlyExistingRoutes() = runBlocking {
        val shelf = MdcPlaylistShelf()
        val query = MdcListQuery("list", "", true)
        enqueue(first)
        enqueue("""{"name":"周末电影","revision":2,"total":3,"items":[{"id":"a","title":"小城日记"},{"id":"b","title":"山居"}]}""")
        shelf.loadPage(p, query)
        shelf.loadPage(p, query, true)
        assertEquals(listOf("c", "a", "b"), shelf.page!!.rows.map { it.key.itemId })
        next(); next()
        enqueue("""[{"id":"list","name":"上周","work_ids":["b","a"]}]""")
        shelf.refreshDirectory(p, false)
        enqueue("""[{"id":"b","title":"旧版一"},{"id":"a","title":"旧版二"}]""")
        shelf.loadPage(p, query.copy(modern = false))
        assertEquals("上周", shelf.page!!.name)
        assertEquals(listOf("b", "a"), shelf.page!!.rows.map { it.key.itemId })
        assertTrue(next().path!!.endsWith("/playlists?compact=true"))
        assertTrue(next().path!!.endsWith("/playlists/list/works"))
    }

    @Test fun dynamicListCreationRetriesTheSameRequestAndSavesRulesWithoutPageState() {
        server.enqueue(MockResponse().setResponseCode(503))
        enqueue(summary.replace("false", "true"))
        val rules = MdcWorkQuery("银幕", MdcFilters(status = "files", sort = "random", seed = 73))
        var saved by mutableStateOf<MdcListInfo?>(null)
        compose.setContent { ShadowMediaTheme {
            if (saved == null) MdcNewPlaylistDialog(p, rules = rules, dismiss = {}) { saved = it }
        } }
        compose.onNodeWithText("保存").performClick()
        waitText("MDC 请求失败（503）")
        compose.onNodeWithText("保存").performClick()
        compose.waitUntil(8_000) { saved != null }
        val initial = next()
        val retry = next()
        assertEquals("owner", retry.getHeader("X-Catalog-Owner"))
        assertNotNull(initial.requestUrl!!.queryParameter("request_id"))
        assertEquals(initial.path, retry.path)
        val payload = retry.body.readUtf8()
        assertEquals(initial.body.readUtf8(), payload)
        val filters = JSONObject(payload).getJSONObject("filters")
        assertEquals("银幕", filters.getString("q"))
        assertEquals(73, filters.getInt("seed"))
        assertEquals("files", filters.getString("availability"))
        assertFalse(filters.has("cursor"))
        assertFalse(filters.has("limit"))
    }

    @Test fun pickerTogglesOnlyOneWorkUsingTheLatestRevision() {
        enqueue("""{"items":[$summary]}""")
        enqueue("""{"id":"list","name":"周末电影","work_count":3,"revision":3,"contains_work":true}""")
        enqueue("""{"id":"list","name":"周末电影","work_count":2,"revision":4,"contains_work":false}""")
        val applied = mutableListOf<Boolean>()
        compose.setContent { ShadowMediaTheme { MdcPlaylistPicker(p, "movie", {}) { _, present -> applied += present } } }
        waitText("周末电影")
        compose.onNodeWithText("周末电影").performClick()
        waitText("3 部")
        compose.onNodeWithText("周末电影").performClick()
        waitText("2 部")
        assertEquals(listOf(true, false), applied)
        assertEquals("movie", next().requestUrl!!.queryParameter("work_id"))
        for (revision in 2..3) {
            val change = next()
            assertEquals("/services/mdc/api/media/v1/catalog/playlists/list/membership", change.path)
            val body = JSONObject(change.body.readUtf8())
            assertEquals(revision, body.getInt("revision"))
            assertEquals("movie", body.getString("work_id"))
            assertEquals(revision == 2, body.getBoolean("present"))
            assertFalse(body.has("work_ids"))
        }
    }

    @Test fun switchingSharedSpacesKeepsAccountAndPlaybackIdentityButDropsPrivateLists() = runBlocking {
        val account = p.connection.copy(id = "shared-mdc:example", username = "shared-owner")
        val base = MdcMediaProvider(account, OkHttpClient()) { "REPLACE_TEST_TOKEN" }
        val custom = base.forPlaylistSpace("web-owner")
        assertEquals(base.descriptor.id, custom.descriptor.id)
        assertSame(base, base.forPlaylistSpace(""))
        assertTrue(runCatching { base.forPlaylistSpace("bad/value") }.isFailure)
        val session = MdcCatalogState(this, null)
        val shelf = session.playlistShelfFor(custom.connection.username)
        enqueue("""{"items":[$summary]}""")
        shelf.refreshDirectory(custom, true)
        val request = next()
        assertEquals("web-owner", request.getHeader("X-Catalog-Owner"))
        assertEquals("Bearer REPLACE_TEST_TOKEN", request.getHeader("Authorization"))
        assertEquals("周末电影", shelf.directory!!.single().name)
        assertSame(shelf, session.playlistShelfFor("web-owner"))
        assertNull(session.playlistShelfFor("shared-owner").directory)
        enqueue("""{"items":[]}""")
        base.listDirectory(true)
        assertEquals("shared-owner", next().getHeader("X-Catalog-Owner"))
    }

    @Test fun sharedSpaceCanUseWebIdAndReturnToAccountDefault() {
        var selected by mutableStateOf("")
        compose.setContent { ShadowMediaTheme { MdcPlaylistSpace(selected) { selected = it } } }
        compose.onNodeWithText("统一账号片单 · 使用网页片单").performClick()
        compose.onNode(hasSetTextAction()).performTextInput("bad/key")
        compose.onNodeWithText("切换").assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextReplacement("web-space")
        compose.onNodeWithText("切换").performClick()
        compose.onNodeWithText("网页片单 · 切换空间").performClick()
        compose.onNodeWithText("恢复统一账号片单").performClick()
        assertEquals("", selected)
    }

    @Test fun narrowMemberPageSearchReachesTitlesOutsideTheFirstPage() {
        val shelf = MdcPlaylistShelf()
        enqueue(first)
        enqueue("""{"name":"周末电影","revision":2,"total":1,"items":[{"id":"b","title":"远方"}]}""")
        var text by mutableStateOf("")
        var opened = ""
        compose.setContent { ShadowMediaTheme { Surface(Modifier.fillMaxSize()) {
            MdcPlaylistPanel(p, shelf, true, "list", text, { text = it }, {},
                rememberLazyGridState(), null, true) { opened = it }
        } } }
        waitText("小城日记")
        compose.onNodeWithText("已显示 2 / 3 部").assertIsDisplayed()
        System.getenv("NATIVE_READER_SCREENSHOTS")?.let { dir ->
            val bitmap = compose.runOnIdle {
                val view = compose.activity.window.decorView
                Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
            }
            File(dir, "mdc-playlist-320.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        compose.onNode(hasSetTextAction()).performTextInput("远方")
        waitText("已显示 1 / 1 部")
        compose.onNodeWithText("风起时").assertDoesNotExist()
        compose.onAllNodesWithText("远方").filter(hasClickAction() and !hasSetTextAction()).onFirst().performClick()
        assertEquals("b", opened)
        next()
        assertEquals("远方", next().requestUrl!!.queryParameter("q"))
    }
}

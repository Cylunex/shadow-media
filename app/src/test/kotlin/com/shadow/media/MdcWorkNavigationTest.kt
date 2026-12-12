package com.shadow.media

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem
import com.shadow.media.ui.theme.ShadowMediaTheme
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w320dp-h640dp-mdpi", application = android.app.Application::class)
class MdcWorkNavigationTest {
    @get:Rule val compose = createMediaComposeRule()
    private val search = MdcWorkQuery("片名", MdcFilters(actor = "actor", sort = "random", seed = 42))
    private val shelf = MdcPlaylistShelf()
    private val works = listOf("b", "a", "c").map { UnifiedMediaItem(MediaKey("mdc:test", it), "电影 $it", "Movie") }

    private fun provider(server: MockWebServer) = MdcMediaProvider(CatalogConnection(id = "test",
        name = "测试", kind = CatalogKind.OPDS, url = server.url("/").toString(), allowHttp = true), OkHttpClient())

    @Test fun neighborsAndPickerFollowTheDisplayedOrderOnANarrowScreenWithoutWrapping() {
        var window by mutableStateOf(MdcWorkWindow(works, 0, 3, false))
        var busy by mutableStateOf(false)
        var loads = 0
        compose.setContent {
            ShadowMediaTheme {
                MdcWorkNavigation(window, null, busy, { loads++ }) { window = window.copy(index = it) }
            }
        }
        compose.onNodeWithText("1 / 3").assertIsDisplayed()
        compose.onNodeWithContentDescription("上一部作品").assertIsNotEnabled()
        compose.onNodeWithContentDescription("下一部作品").performClick()
        compose.runOnIdle { assertEquals("a", window.current.itemId) }
        compose.onNodeWithText("2 / 3").performClick()
        compose.onNodeWithText("电影 a").assertIsSelected()
        compose.onNodeWithText("电影 c").performClick()
        compose.onNodeWithContentDescription("下一部作品").assertIsNotEnabled()
        compose.onNodeWithContentDescription("上一部作品").performClick()
        compose.runOnIdle {
            assertEquals("a", window.current.itemId)
            assertEquals(0, loads)
            busy = true
            window = window.copy(index = 2, total = 5, more = true)
        }
        compose.onNodeWithContentDescription("上一部作品").assertIsNotEnabled()
        compose.onNodeWithContentDescription("下一部作品").assertIsNotEnabled()
        compose.onNodeWithText("3 / 5").assertIsNotEnabled()
        compose.runOnIdle { busy = false }
        compose.onNodeWithContentDescription("下一部作品").performClick()
        compose.runOnIdle { assertEquals(1, loads) }
    }

    @Test fun actorOrderAndSeedSurvivePageFailureAndDuplicateWorks() = runBlocking {
        MockWebServer().use { server ->
            val provider = provider(server)
            val state = MdcCatalogState(this, null)
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"b","title":"B"},{"id":"a","title":"A"}],"total":3,"next_cursor":"p2"}"""))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"a","title":"A"},{"id":"c","title":"C"}],"total":3}"""))
            state.loadWorks(provider, search)
            val start = works.first().key
            val current = works[1].key
            val first = requireNotNull(state.workWindow(start, search, shelf, null))
            assertNull(state.extendWorkWindow(provider, first, search, shelf, null))
            assertNull(state.workWindow(current.copy(providerId = "mdc:other"), search, shelf, null))
            assertNull(state.workWindow(current, search.copy(text = "other"), shelf, null))
            val last = requireNotNull(state.workWindow(current, search, shelf, null))
            assertTrue(last.more)
            assertEquals(1, server.requestCount)
            assertTrue(runCatching { state.extendWorkWindow(provider, last, search, shelf, null) }.isFailure)
            assertEquals(last, state.workWindow(current, search, shelf, null))
            val updated = requireNotNull(state.extendWorkWindow(provider, last, search, shelf, null))
            assertEquals("c", updated.items[updated.index + 1].key.itemId)
            assertFalse(updated.more)
            assertNull(state.extendWorkWindow(provider, last, search, shelf, null))
            assertEquals(3, server.requestCount)
            val requests = List(3) { JSONObject(server.takeRequest().body.readUtf8()) }
            assertTrue(requests.all { it.getString("q") == search.text && it.getInt("seed") == 42 &&
                it.getJSONArray("actors").getString(0) == "actor" })
            assertTrue(requests.drop(1).all { it.getString("cursor") == "p2" })
        }
    }

    @Test fun changedCatalogOrderNeverUsesTheOldPositionEvenIfTheSameWorkIsStillPresent() = runBlocking {
        MockWebServer().use { server ->
            val provider = provider(server)
            val state = MdcCatalogState(this, null)
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"a","title":"A"}],"total":2,"next_cursor":"p2"}"""))
            server.enqueue(MockResponse().setResponseCode(400))
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"a","title":"A"},{"id":"b","title":"B"}],"total":2}"""))
            state.loadWorks(provider, search)
            val last = requireNotNull(state.workWindow(works[1].key, search, shelf, null))
            assertNull(state.extendWorkWindow(provider, last, search, shelf, null))
            assertEquals(3, server.requestCount)
            assertEquals(2, state.rows.size)
        }
    }

    @Test fun playlistKeepsItsOwnQueryAndNeverFallsBackToTheCatalogOnRevisionChange() = runBlocking {
        MockWebServer().use { server ->
            val provider = provider(server)
            val state = MdcCatalogState(this, null).apply { rows = works; loadedQuery = search }
            val list = MdcListQuery("week", "周末", true)
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"a","title":"A"}],"total":3,"next_offset":1,"revision":4,"name":"片单"}"""))
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"b","title":"B"}],"total":3,"next_offset":2,"revision":4,"name":"片单"}"""))
            server.enqueue(MockResponse().setResponseCode(409))
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"c","title":"C"}],"total":1,"revision":5,"name":"片单"}"""))
            shelf.loadPage(provider, list)
            val a = works[1].key
            assertNull(state.workWindow(a, search, shelf, list.copy(text = "")))
            val first = requireNotNull(state.workWindow(a, search, shelf, list))
            assertEquals(0, first.index)
            val updated = requireNotNull(state.extendWorkWindow(provider, first, search, shelf, list))
            assertEquals("b", updated.items[1].key.itemId)
            val last = requireNotNull(state.workWindow(works[0].key, search, shelf, list))
            assertNull(state.extendWorkWindow(provider, last, search, shelf, list))
            assertNull(state.workWindow(last.current, search, shelf, list))
            assertEquals(4, server.requestCount)
            val pages = List(4) { requireNotNull(server.takeRequest().requestUrl) }
            assertTrue(pages.all { it.encodedPath.endsWith("/week/page") && it.queryParameter("q") == list.text })
            assertEquals(listOf(null, "1", "2", null), pages.map { it.queryParameter("offset") })
            assertEquals(listOf(null, "4", "4", null), pages.map { it.queryParameter("revision") })
        }
    }
}

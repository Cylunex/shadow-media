package com.shadow.media

import android.app.Application
import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.library.NovelApi
import com.shadow.media.library.NovelRepository
import com.shadow.media.library.novelObjects
import com.shadow.media.library.novelStrings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class NovelCatalogPagingTest {
    @Test fun pagingIndexesOnlyIncomingRowsAndKeepsBackStackAndServerOffsetsIndependent() {
        var lookups = 0
        val pages = NovelCatalogPages { lookups++; novelCatalogKey(it) }
        fun page(start: Int, ids: List<Int?>, total: Int = 10_000) = JSONObject()
            .put("offset", start).put("total", total)
            .put("items", org.json.JSONArray(ids.map { it?.let { id -> JSONObject().put("id", "id$id") } }))
        var shelf: JSONObject? = null
        for (i in 0 until 10_000 step 48) {
            shelf = pages.append(page(i, (i until minOf(i + 48, 10_000)).toList()), i, shelf)
        }
        assertEquals(10_000, lookups)
        assertEquals(10_000, requireNotNull(shelf).novelObjects("items").size)
        val original = pages.append(page(0, listOf(7, 3)), 0, null)
        val sorted = pages.append(page(0, listOf(2, 1)), 0, null)
        assertEquals(listOf("id2", "id1"), sorted.novelObjects("items").map(::novelCatalogKey))
        val more = pages.append(page(2, listOf(3, null, 2)), 2, original)
        assertEquals(5, more.nextNovelOffset())
        assertEquals(listOf("id7", "id3", "id2"), more.novelObjects("items").map(::novelCatalogKey))
        assertEquals(2, original.novelObjects("items").size)
        assertTrue(runCatching { pages.append(page(4, listOf(9)), 4, more) }.isFailure)
        val removed = pages.append(page(0, listOf(7), total = 1), 0, null)
        assertEquals(listOf("id7"), removed.novelObjects("items").map(::novelCatalogKey))
        assertNull(removed.nextNovelOffset())
    }

    @Test fun localRankingAndBooklistOverlapDoesNotReuseLazyKeysOrRepeatOffsets() {
        val first = JSONObject("""{"items":[{"rank":1,"work":{"id":"a"}},{"rank":2,"work":{"id":"b"}}],"total":4}""")
            .mergeNovelPage(0)
        assertEquals(2, first.nextNovelOffset())
        val next = JSONObject("""{"items":[{"rank":3,"work":{"id":"b"}},{"rank":4,"work":{"id":"c"}}],"total":5,"offset":2}""")
            .mergeNovelPage(2, first.novelObjects("items"))
        assertEquals(listOf("a", "b", "c"), next.novelObjects("items").map(::novelCatalogKey))
        assertEquals(4, next.nextNovelOffset())
        val end = JSONObject("""{"items":[],"offset":4,"total":5}""").mergeNovelPage(4, next.novelObjects("items"))
        assertNull(end.nextNovelOffset())
        assertEquals(3, end.novelObjects("items").size)
    }

    @Test fun identicalTitlesKeepDistinctWorkIdsAndOverlappingAuthorPagesKeepOneName() {
        val works = JSONObject("""{"items":[{"id":"1","title":"同名"},{"id":"2","title":"同名"}],"total":2}""")
            .mergeNovelPage(0)
        assertEquals(listOf("1", "2"), works.novelObjects("items").map(::novelCatalogKey))
        assertNull(works.nextNovelOffset())
        val page = JSONObject("""{"items":[{"name":"行舟"},{"name":"山海"}],"offset":1,"total":4}""")
            .mergeNovelPage(1, listOf(JSONObject("""{"name":"行舟"}""")))
        assertEquals(listOf("行舟", "山海"), page.novelObjects("items").map(::novelCatalogKey))
        assertEquals(3, page.nextNovelOffset())
        assertTrue(runCatching { page.mergeNovelPage(3) }.isFailure)
    }

    @Test fun shelfLastReadSortNeverReachesTheAuthorsEndpoint() {
        assertEquals("title", novelAuthorSort("last_read"))
        for (sort in listOf("title", "recent", "popularity")) assertEquals(sort, novelAuthorSort(sort))
    }

    @Test fun creatingABooklistWithItsFirstWorkUsesOneTransaction() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"id":"list-a","count":1}"""))
            val repo = NovelRepository(RuntimeEnvironment.getApplication(), api = NovelApi())
            val connection = CatalogConnection(name = "书库", kind = CatalogKind.OPDS,
                url = server.url("/novel/").toString(), allowHttp = true)
            repo.createBooklistWithWork(connection, "  主题书单  ", "work-a")
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/novel/api/v1/booklists", request.path)
            val body = JSONObject(request.body.readUtf8())
            assertEquals("主题书单", body.getString("title"))
            assertEquals(listOf("work-a"), body.novelStrings("work_ids"))
            assertEquals(1, server.requestCount)
        }
    }
}

package com.shadow.media

import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class MdcCatalogBrowseTest {
    private fun provider(server: MockWebServer) = MdcMediaProvider(CatalogConnection(
        name = "MDC", kind = CatalogKind.OPDS, url = server.url("/mdc/").toString(), allowHttp = true,
    ), OkHttpClient())

    @Test fun returningFromPlaybackKeepsPageAndCursorOnlyForTheSameConnection() = runBlocking {
        val session = MdcBrowseSession(this)
        val state = session.forConnection("a", null)
        state.cursor = "page-3"
        state.loadedQuery = MdcWorkQuery("title", MdcFilters(sort = "random", seed = 123))
        state.close()
        assertSame(state, session.forConnection("a", null))
        assertEquals("page-3", session.forConnection("a", null).cursor)
        assertNull(session.forConnection("b", null).loadedQuery)
        assertNull(session.forConnection("a", null).cursor)
    }

    @Test fun collaborationKeepsTheOriginalActorAndCombinesAvailabilityWithWanted() {
        val filters = MdcFilters(actor = "lead", status = "metadata", wanted = false).collaboration("guest", "Guest")
        val request = filters.request(" 片名 ")
        assertEquals("片名", request.getString("q"))
        assertEquals("metadata", request.getString("availability"))
        assertFalse(request.getBoolean("wanted"))
        assertEquals("""["lead","guest"]""", request.getJSONArray("actors").toString())
        assertTrue(request.getBoolean("actors_all"))
        val cleared = filters.collaboration("guest", "Guest").request("")
        assertEquals("""["lead"]""", cleared.getJSONArray("actors").toString())
        assertFalse(cleared.getBoolean("actors_all"))
        assertFalse(MdcFilters().request("").has("wanted"))
    }

    @Test fun classificationAndTagSelectionRemainDistinctAndDoNotExcludeTheSameTag() {
        val filters = MdcFilters().toggleTerm("languages", "lang-a", "A").toggleTerm("languages", "lang-b", "B")
            .toggleTerm("contents", "content", "Content").toggleTag("t1", "One").toggleTag("t2", "Two").copy(tagsAll = true)
        val request = filters.request("")
        assertEquals(2, request.getJSONArray("languages").length())
        assertEquals("content", request.getJSONArray("contents").getString(0))
        assertTrue(request.getBoolean("tags_all"))
        val excluded = filters.toggleTag("t1", "One", exclude = true).request("")
        assertEquals("t1", excluded.getJSONArray("exclude_tags").getString(0))
        assertEquals("""["t2"]""", excluded.getJSONArray("tags").toString())
        assertFalse(excluded.getBoolean("tags_all"))
    }

    @Test fun catalogBandsUseSecondsAndYearAndDurationUnknownDoNotOverlapRanges() {
        val years = listOf("unknown", "1999", "2000", "2009", "2010").map { MdcChoice(it, it) }
        assertEquals(listOf("2009", "2000"), mdcYears(years, "2000").map { it.id })
        val request = MdcFilters(duration = "30to60", decade = "2000", missing = "cover").request("")
        assertEquals(1800, request.getInt("duration_min"))
        assertEquals(3600, request.getInt("duration_max"))
        assertEquals(2009, request.getInt("year_to"))
        assertEquals("cover", request.getString("missing_metadata"))
        val unknown = MdcFilters(duration = "unknown", year = "2001", unknownYear = true).request("")
        assertTrue(unknown.getBoolean("unknown_duration"))
        for (key in listOf("duration_min", "duration_max", "year_from", "year_to")) assertFalse(unknown.has(key))
    }

    @Test fun worksUseTheSameShuffleAndFiltersOnRetryAndRejectChangedQueryCursors() = runBlocking {
        MockWebServer().use { server ->
            val provider = provider(server)
            val catalog = MdcCatalogState(this, null)
            val query = MdcWorkQuery("Test", MdcFilters(status = "files", wanted = true).reshuffle())
            server.enqueue(MockResponse().setBody("""{"total":2,"next_cursor":"next","items":[{"id":"1","title":"First","year":2020,"rating_value":8.5}]}"""))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setBody("""{"total":2,"next_cursor":null,"items":[{"id":"2","title":"Second"}]}"""))
            catalog.loadWorks(provider, query)
            assertEquals(2020, catalog.rows.single().year)
            assertEquals(8.5, catalog.rows.single().rating)
            catalog.loadWorks(provider, query.copy(text = "changed"), "next")
            assertEquals(1, server.requestCount)
            assertTrue(runCatching { catalog.loadWorks(provider, query, catalog.cursor) }.isFailure)
            assertEquals("next", catalog.failedCursor)
            catalog.loadWorks(provider, query, catalog.failedCursor)
            assertEquals(listOf("1", "2"), catalog.rows.map { it.key.itemId })
            assertEquals(query, catalog.loadedQuery)
            assertNull(catalog.cursor)
            val requests = List(3) { JSONObject(server.takeRequest().body.readUtf8()) }
            assertTrue(requests.all { it.getInt("seed") == query.filters.seed && it.getBoolean("wanted") })
            assertTrue(requests.drop(1).all { it.getString("cursor") == "next" })
            assertNotEquals(query.filters.seed, query.filters.reshuffle().seed)
        }
    }

    @Test fun peopleSearchRetriesTheFailedPageAndResetsOnceWhenTheServerIndexChanges() = runBlocking {
        MockWebServer().use { server ->
            val provider = provider(server)
            val catalog = MdcCatalogState(this, null)
            val query = MdcPeopleQuery(" alex ", "name")
            server.enqueue(MockResponse().setBody("""{"features":["people_cards_paged"]}"""))
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"actor-123456","name":"Alex","aliases":[],"same_name":true,
                "work_count":9,"revision":3,"image_url":"/api/media/v1/catalog/people/actor-123456/image?v=portrait42"}],"next_cursor":"page2"}"""))
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setResponseCode(400))
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"new","name":"Alex","aliases":["A"]}],"next_cursor":null}"""))
            catalog.loadPeople(provider, query)
            catalog.peoplePageJob!!.join()
            val person = catalog.people.single()
            assertTrue(person.displayName.contains("123456"))
            assertEquals(server.url("/mdc/api/media/v1/catalog/people/actor-123456/image?v=portrait42").toString(), person.imageUrl)
            catalog.loadPeople(provider, query, catalog.peopleCursor)
            catalog.peoplePageJob!!.join()
            assertNotNull(catalog.peopleError)
            assertEquals("page2", catalog.peopleCursor)
            assertEquals(person, catalog.people.single())
            catalog.loadPeople(provider, query, catalog.peopleCursor)
            catalog.peoplePageJob!!.join()
            assertEquals("new", catalog.people.single().id)
            assertNull(catalog.peopleCursor)
            assertNull(catalog.peopleError)
            assertEquals(5, server.requestCount)
            server.takeRequest()
            val urls = List(4) { server.takeRequest().requestUrl!! }
            assertTrue(urls.all { it.encodedPath.endsWith("/catalog/people-cards") && it.queryParameter("sort") == "name" &&
                it.queryParameter("q") == "alex" })
            assertEquals(listOf(null, "page2", "page2", null), urls.map { it.queryParameter("cursor") })
        }
    }

    @Test fun playlistsRequestCompactCountsAndPreserveManualOrder() = runBlocking {
        MockWebServer().use { server ->
            val provider = provider(server)
            server.enqueue(MockResponse().setBody("""[{"id":"list","name":"Test","work_ids":[],"work_count":245}]"""))
            server.enqueue(MockResponse().setBody("""[{"id":"2","title":"Second"},{"id":"1","title":"First"}]"""))
            assertEquals(245, provider.playlists().single().workCount)
            assertEquals("true", server.takeRequest().requestUrl!!.queryParameter("compact"))
            assertEquals(listOf("2", "1"), provider.playlistWorks("list").map { it.first })
        }
    }
}

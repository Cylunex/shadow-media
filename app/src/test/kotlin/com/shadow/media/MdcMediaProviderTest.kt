package com.shadow.media

import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.model.MediaKey
import com.shadow.media.provider.ProviderBrowseRequest
import com.shadow.media.provider.ProviderSearchRequest
import com.shadow.media.model.UnifiedPlaybackRequest
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@org.robolectric.annotation.Config(sdk = [28], application = android.app.Application::class)
@RunWith(RobolectricTestRunner::class)
class MdcMediaProviderTest {
    @Test fun expiredQueueRequestsCanRestartWithoutRetryingTheSameTicket() = runBlocking {
        MockWebServer().use { server ->
            val provider = MdcMediaProvider(CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/").toString(), token = "REPLACE_TEST", allowHttp = true), OkHttpClient())
            server.enqueue(MockResponse().setBody("""{"api_version":1,"features":["queue_v1"]}"""))
            repeat(3) { server.enqueue(MockResponse().setResponseCode(404)) }
            val first = runCatching { provider.queuePage(1, null) }.exceptionOrNull()
            assertTrue(first is IllegalStateException && first !is MdcStaleCursorException)
            val page = runCatching { provider.queuePage(1, "expired") }.exceptionOrNull()
            assertTrue(page is MdcStaleCursorException)
            val card = QueueCard("queue", "work", "expired", "Work", "library")
            assertTrue(runCatching { provider.queueResolve(card) }.exceptionOrNull() is MdcStaleCursorException)
            assertEquals(4, server.requestCount)
            assertEquals("/api/media/v1/capabilities", server.takeRequest().path)
        }
    }

    @Test fun queueSearchKeepsItsScopeAndDoesNotLeakIntoWorkDetails() = runBlocking {
        MockWebServer().use { server ->
            val provider = MdcMediaProvider(CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/").toString(), allowHttp = true), OkHttpClient())
            server.enqueue(MockResponse().setBody("""{"api_version":1,"features":["queue_v1","swipe_feed_retries_v1"]}"""))
            repeat(3) { server.enqueue(MockResponse().setBody("""{"items":[]}""")) }
            provider.queuePage(7, null, libraryOnly = true, query = "  ABC-123  ")
            provider.queuePage(7, "next", query = "ABC-123")
            provider.queuePage(7, null, workId = "work", query = "ABC-123")
            assertEquals("/api/media/v1/capabilities", server.takeRequest().path)
            val local = org.json.JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("library", local.getString("mode"))
            assertTrue(local.getBoolean("retryPages"))
            assertEquals("ABC-123", local.getString("query"))
            val more = org.json.JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("mixed", more.getString("mode"))
            assertEquals("next", more.getString("cursor"))
            assertEquals("ABC-123", more.getString("query"))
            val work = org.json.JSONObject(server.takeRequest().body.readUtf8())
            assertEquals("work", work.getString("workId"))
            assertFalse(work.has("query"))
        }
    }

    @Test fun mixedQueueUsesScopedStreamAndPreservesTheChosenVersion() = runBlocking {
        MockWebServer().use { server ->
            val provider = MdcMediaProvider(CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/mdc/").toString(), token = "REPLACE_TEST", allowHttp = true), OkHttpClient())
            server.enqueue(MockResponse().setBody("""{"api_version":1,"features":["queue_v1","tvbox_playback_policy_v1"]}"""))
            server.enqueue(MockResponse().setBody("""{"items":[
                {"id":"w","ticket":"one","title":"Work","site":"queue"},
                {"id":"w","ticket":"two","title":"Work","site":"queue"}
            ],"nextCursor":"more","failures":["other"]}"""))
            val page = provider.queuePage(1, null)
            assertEquals("more", page.next)
            assertEquals(1, page.failures)
            assertEquals("/mdc/api/media/v1/capabilities", server.takeRequest().path)
            val first = server.takeRequest()
            assertEquals("/mdc/api/media/v1/swipe/queue/page", first.path)
            assertFalse(org.json.JSONObject(first.body.readUtf8()).has("retryPages"))
            assertEquals("Bearer REPLACE_TEST", first.getHeader("Authorization"))
            val item = page.items.single()
            val path = "/api/media/v1/swipe/queue/file/one/cloud"
            server.enqueue(MockResponse().setBody("""{"episodes":[{"id":"cloud","title":"B"}],
                "chosen":{"id":"cloud","title":"B"},
                "qualities":[{"label":"B","url":"$path","mime_type":"video/mp4"}]}"""))
            val stream = provider.queueResolve(item, QueueChoice("cloud", null, "B")).streams.single().second
            val request = server.takeRequest()
            assertEquals("/mdc/api/media/v1/swipe/queue/resolve", request.path)
            val selection = org.json.JSONObject(request.body.readUtf8())
            assertEquals("locked", selection.getString("policy"))
            assertEquals("cloud", selection.getJSONObject("selection").getString("id"))
            assertEquals(server.url("/mdc$path").toString(), stream.url)
            assertEquals("Bearer REPLACE_TEST", stream.requestHeaders["Authorization"])
            assertTrue(stream.credentialOrigin != null)
            for (bad in listOf("https://example.com$path", "$path/../token", "/api/media/v1/swipe/session")) {
                assertTrue(runCatching { provider.swipeStream(bad, "video/mp4") }.isFailure)
            }
        }
    }

    @Test fun actorAndWarehouseDiscoveryShareOneSuccessfulRequestAfterTransientFailure() = runBlocking {
        MockWebServer().use { server ->
            val provider = MdcMediaProvider(CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/").toString(), allowHttp = true), OkHttpClient())
            server.enqueue(MockResponse().setResponseCode(503))
            assertTrue(runCatching { provider.features() }.isFailure)
            server.enqueue(MockResponse().setBody("""{"api_version":1,"features":["catalog","playback_plan","people_cards_paged","tvbox_v1"]}"""))
            server.enqueue(MockResponse().setBody("""{"items":[]}"""))
            val actor = async { provider.peoplePage("Demo") }
            val warehouse = async { MdcTvBoxProvider(provider).supported() }
            assertTrue(warehouse.await())
            assertTrue(actor.await().items.isEmpty())
            provider.checkConnection()
            assertEquals(3, server.requestCount)
            assertEquals(listOf("capabilities", "capabilities", "people-cards"),
                List(3) { server.takeRequest().requestUrl!!.pathSegments.last() })
        }
    }

    @Test fun unifiedSearchHonorsTheMdcQueryLimitAndStopsARepeatedCursor() = runBlocking {
        MockWebServer().use { server ->
            val provider = MdcMediaProvider(CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/").toString(), allowHttp = true), OkHttpClient())
            server.enqueue(MockResponse().setBody("""{"next_cursor":"same","items":[]}"""))
            val page = provider.search(ProviderSearchRequest("  " + "字".repeat(250), pageToken = "same"))
            assertNull(page.nextPageToken)
            assertEquals("字".repeat(200), server.takeRequest().requestUrl!!.queryParameter("q"))
        }
    }

    @Test fun playbackAndBindingsRejectAnotherLibraryAndKeepSubtitlesOffTheVideoHost() = runBlocking {
        MockWebServer().use { server ->
            val provider = MdcMediaProvider(CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/novel/services/mdc/").toString(), allowHttp = true, token = "REPLACE_TOKEN"), OkHttpClient())
            val other = MediaKey("mdc:other", "work")
            assertTrue(runCatching { provider.resolve(UnifiedPlaybackRequest(other)) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { provider.candidates(other, "A") }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { provider.bind(other, "item") }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(0, server.requestCount)
            val path = "/api/media/v1/works/work/subtitles/" + "a".repeat(32)
            server.enqueue(MockResponse().setBody("""{"sources":[
                {"version_id":"other","url":"https://example.com/other","playable_in_app":true},
                {"version_id":"cut","url":"https://example.com/cut","playable_in_app":true,"probe_ok":null}
            ],"subtitles":[{"url":"$path","label":"Demo"}]}"""))
            val key = MediaKey(provider.descriptor.id, "work:version:cut")
            val video = provider.resolve(UnifiedPlaybackRequest(key)).single()
            assertEquals("https://example.com/cut", video.url)
            assertTrue(video.requiredHeaders.isEmpty())
            assertNull(video.credentialOrigin)
            assertEquals("cut", server.takeRequest().requestUrl!!.queryParameter("version_id"))
            val track = video.subtitles.single()
            assertTrue(track.manualOnly)
            assertEquals(server.url("/novel/services/mdc$path").toString(), track.uri)
            assertEquals("Bearer REPLACE_TOKEN", track.requestHeaders["Authorization"])
        }
    }

    @Test fun cancellingASlowCatalogueRequestAllowsImmediateReload() = runBlocking {
        MockWebServer().use { server ->
            val provider = MdcMediaProvider(CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/").toString(), allowHttp = true), OkHttpClient())
            server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
            val stalled = launch(kotlinx.coroutines.Dispatchers.IO) { provider.browse(ProviderBrowseRequest()) }
            assertNotNull(server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS))
            withTimeout(3000) { stalled.cancelAndJoin() }
            server.enqueue(MockResponse().setBody("""{"items":[]}"""))
            assertTrue(provider.browse(ProviderBrowseRequest()).items.isEmpty())
        }
    }

    @Test fun discoveryIsolatesAccountsAndRevalidatesCachedServices() = runTest {
        val first = CatalogConnection(id = "one", name = "One", kind = CatalogKind.OPDS, url = "https://one.example.com/",
            oidcIssuer = "https://id.example.com", oidcSubject = "owner", oidcAuthState = "session")
        val second = first.copy(id = "two", name = "Two", url = "https://two.example.com/")
        var accounts = listOf(first, second)
        var firstStatus = 503
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val code = if (request.url.host == "one.example.com") firstStatus else 200
            val response = if (code == 200) """{"services":[{"id":"mdc","base_url":"https://${request.url.host}/services/mdc/"}]}""" else "{}"
            okhttp3.Response.Builder().request(request).protocol(okhttp3.Protocol.HTTP_1_1).code(code)
                .message("fixture").body(response.toResponseBody()).build()
        }.build()
        val api = com.shadow.media.library.NovelApi(client) { _, _ -> "session" }
        val novel = com.shadow.media.library.NovelRepository(org.robolectric.RuntimeEnvironment.getApplication(), api = api,
            connectionLoader = { accounts })
        val sessions = SharedMdcSessions(novel)
        fun ids() = sessions.connections().map { it.id }
        assertEquals(listOf("One"), sessions.discover())
        assertEquals(listOf("shared-mdc:two"), ids())
        firstStatus = 200
        assertTrue(sessions.discover().isEmpty())
        firstStatus = 503
        assertTrue(sessions.discover().isEmpty())
        assertEquals(listOf("One"), sessions.discover(force = true))
        assertEquals(listOf("shared-mdc:one", "shared-mdc:two"), ids())
        accounts = listOf(first.copy(oidcSubject = "different"), second)
        assertEquals(listOf("shared-mdc:two"), ids())
        firstStatus = 404
        assertTrue(sessions.discover().isEmpty())
        val manual = second.copy(id = "manual")
        val isolated = readMdcConnections({ listOf(manual) }, { error("locked") })
        assertEquals(listOf(manual), isolated.connections)
        assertEquals(listOf("统一账号"), isolated.failedAccounts)
        assertEquals(ids(), readMdcConnections({ error("locked") }, sessions::connections).connections.map { it.id })
    }

    @Test fun remoteSubtitlesUseOnlyThisWorkAndTheAuthenticatedGateway() = runTest {
        val connection = CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
            url = "https://example.com/library/", token = "REPLACE_TOKEN")
        val provider = MdcMediaProvider(connection, OkHttpClient())
        val key = com.shadow.media.model.MediaKey(provider.descriptor.id, "work1")
        val prefix = "/api/media/v1/works/work1/subtitles/"
        val hash = "a".repeat(32)
        val tracks = org.json.JSONArray()
        for (path in listOf(prefix + hash, prefix + "../other", prefix.replace("work1", "other") + hash,
                "https://other.example.com/" + hash)) tracks.put(org.json.JSONObject().put("url", path).put("label", "example.srt"))
        val track = provider.workSubtitles(key, org.json.JSONObject().put("subtitles", tracks)).single()
        assertEquals("https://example.com/library" + prefix + hash, track.uri)
        assertEquals("Bearer REPLACE_TOKEN", track.requestHeaders["Authorization"])
        assertEquals(connection.url, track.credentialOrigin)
    }
    @Test fun boundSubtitlesRejectOtherCutsAndEpisodesAndKeepLanguageAndAccessibility() = runTest {
        val connection = CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
            url = "https://example.com/library/", token = "REPLACE_TOKEN")
        val provider = MdcMediaProvider(connection, OkHttpClient())
        val key = com.shadow.media.model.MediaKey(provider.descriptor.id, "work1")
        val source = org.json.JSONObject("""{"version_id":"cut","season":2,"episodeNumber":1}""")
        val rows = org.json.JSONArray()
        val valid = org.json.JSONObject(source.toString()).put("url", "/api/media/v1/works/work1/subtitles/" + "a".repeat(32))
            .put("forced", true).put("language", "zh").put("hearing_impaired", true).put("default", false)
        rows.put(valid)
        for (field in listOf("version_id", "season", "episodeNumber", "work_id")) {
            rows.put(org.json.JSONObject(valid.toString()).put(field, "other"))
        }
        val plan = org.json.JSONObject().put("subtitles", rows)
        assertTrue(provider.workSubtitles(key, plan).isEmpty())
        val subtitle = provider.workSubtitles(key, plan, source).single()
        assertFalse(subtitle.manualOnly)
        assertEquals("zh", subtitle.language)
        assertTrue(subtitle.forced)
        assertTrue(subtitle.hearingImpaired)
        assertEquals(false, subtitle.default)
    }

    @Test fun `default filters remove all collection constraints`() {
        val active = MdcFilters(label = "label", platform = "platform", series = "series").request("sample")
        for (key in listOf("series", "platforms", "labels")) assertTrue(active.has(key))
        val cleared = MdcFilters().request("")
        for (key in listOf("series", "platforms", "labels", "actors", "year_from", "year_to")) assertFalse(cleared.has(key))
        assertEquals("", cleared.getString("q"))
    }

    @Test fun `shared account refreshes once for api and poster without storing a mobile token`() = runTest {
        MockWebServer().use { server ->
            val refreshes = mutableListOf<String?>()
            val connection = CatalogConnection(id = "shared-mdc:account", name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/novel/services/mdc/").toString(), allowHttp = true)
            val provider = MdcMediaProvider(connection, OkHttpClient()) { rejected ->
                refreshes.add(rejected); if (rejected != null) "fresh-session" else "existing-session"
            }
            server.enqueue(MockResponse().setResponseCode(401))
            server.enqueue(MockResponse().setBody("""{"items":[],"next_cursor":null}"""))
            provider.browse(ProviderBrowseRequest())
            assertEquals(listOf(null, "existing-session"), refreshes)
            assertEquals("Bearer existing-session", server.takeRequest().getHeader("Authorization"))
            assertEquals("Bearer fresh-session", server.takeRequest().getHeader("Authorization"))
            server.enqueue(MockResponse().setBody("poster"))
            provider.imageClient.newCall(okhttp3.Request.Builder()
                .url(server.url("/novel/services/mdc/api/media/v1/works/a/poster")).build()).execute().close()
            assertEquals("Bearer existing-session", server.takeRequest().getHeader("Authorization"))
            assertTrue(connection.token.isEmpty())
            assertTrue(connection.oidcAuthState.isEmpty())
            assertTrue(runCatching { provider.imageClient.newCall(okhttp3.Request.Builder()
                .url(server.url("/novel/auth/me")).build()).execute().close() }.isFailure)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun `shared service discovery rejects other origins paths and plain http`() {
        val account = CatalogConnection(id = "account", name = "Novel", kind = CatalogKind.OPDS,
            url = "https://example.com/novel/", oidcIssuer = "https://identity.example.com", oidcAuthState = "private")
        fun manifest(url: String) = org.json.JSONObject().put("services", org.json.JSONArray().put(
            org.json.JSONObject().put("id", "mdc").put("base_url", url)))
        val service = sharedMdcConnection(account, manifest("https://example.com/novel/services/mdc/"))!!
        assertEquals("shared-mdc:account", service.id)
        assertTrue(service.oidcAuthState.isEmpty())
        assertNull(sharedMdcConnection(account, org.json.JSONObject()))
        for (url in listOf("https://other.example.com/novel/services/mdc/", "https://example.com/other/",
            "http://example.com/novel/services/mdc/", "https://example.com/novel/services/mdc/?token=x")) {
            assertTrue(runCatching { sharedMdcConnection(account, manifest(url)) }.isFailure)
        }
    }

    @Test fun `expired shared session fails instead of falling back to a mobile credential`() = runTest {
        MockWebServer().use { server ->
            var attempts = 0
            val provider = MdcMediaProvider(CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/mdc/").toString(), allowHttp = true, token = "must-not-use"), OkHttpClient()) {
                attempts++
                throw java.io.IOException("signed out")
            }
            assertTrue(runCatching { provider.checkConnection() }.isFailure)
            assertEquals(1, attempts)
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `shared playlist namespace is valid stable across devices and isolated by identity`() {
        val account = CatalogConnection(id = "device-a", name = "Novel", kind = CatalogKind.OPDS,
            url = "https://example.com/novel/", oidcIssuer = "https://identity.example.com", oidcSubject = "owner")
        val manifest = org.json.JSONObject("""{"services":[{"id":"mdc","base_url":"https://example.com/novel/services/mdc/"}]}""")
        fun owner(c: CatalogConnection) = sharedMdcConnection(c, manifest)!!.username
        assertTrue(owner(account).matches(Regex("[A-Za-z0-9_-]{1,100}")))
        assertEquals(owner(account), owner(account.copy(id = "device-b", oidcAuthState = "refreshed")))
        assertNotEquals(owner(account), owner(account.copy(oidcSubject = "other")))
        assertNotEquals(owner(account), owner(account.copy(oidcIssuer = "https://other.example.com")))
    }

    @Test fun `prefix credentials cursor and exact playback target survive catalog mapping`() = runTest {
        MockWebServer().use { server ->
            val provider = MdcMediaProvider(CatalogConnection(
                id = "library-a", name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/mdc/").toString(), token = "REPLACE_TOKEN", allowHttp = true,
            ), OkHttpClient())
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"work-a","title":"A","code":"ABC-123","actors":["Actor"],"duration_ms":2000,"poster":"/api/media/v1/works/work-a/poster"}],"next_cursor":"cursor-a"}"""))
            val page = provider.browse(ProviderBrowseRequest())
            val browse = server.takeRequest()
            assertEquals("/mdc/api/media/v1/works", browse.requestUrl!!.encodedPath)
            assertEquals("Bearer REPLACE_TOKEN", browse.getHeader("Authorization"))
            assertEquals("cursor-a", page.nextPageToken)
            assertEquals(MediaKey("mdc:library-a", "work-a"), page.items.single().key)
            assertTrue(page.items.single().posterUrl!!.contains("/mdc/api/media/v1/works/"))
            server.enqueue(MockResponse().setBody("""{"server_id":"emby-a","item_id":"exact-id"}"""))
            assertEquals("emby-a" to "exact-id", provider.embyTarget(page.items.single().key))
            val resolve = server.takeRequest()
            assertEquals("POST", resolve.method)
            assertEquals("/mdc/api/media/v1/works/work-a/resolve", resolve.path)
            server.enqueue(MockResponse().setBody("""{"items":[],"next_cursor":null}"""))
            provider.browse(ProviderBrowseRequest(pageToken = page.nextPageToken))
            assertEquals("cursor-a", server.takeRequest().requestUrl!!.queryParameter("cursor"))
        }
    }

    @Test fun `redirect never forwards mobile credentials to another host`() = runTest {
        MockWebServer().use { origin -> MockWebServer().use { other ->
            val provider = MdcMediaProvider(CatalogConnection(
                name = "MDC", kind = CatalogKind.OPDS, url = origin.url("/").toString(),
                token = "REPLACE_TOKEN", allowHttp = true,
            ), OkHttpClient())
            origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/")))
            assertTrue(runCatching { provider.checkConnection() }.isFailure)
            assertEquals(0, other.requestCount)
        } }
    }
    @Test fun `online resume uses the key already saved for this connection and version`() {
        val key = externalHistoryKey("mdc:library-a", "work-a:version:disc-one")
        assertEquals("external:mdc:library-a:work-a:version:disc-one", key.stableId)
        assertNotEquals(key, externalHistoryKey("mdc:library-a", "work-a:version:disc-two"))
        assertNotEquals(key, externalHistoryKey("mdc:library-b", key.itemId))
        assertEquals("emby:owner:film", externalHistoryKey("emby:owner", "film").stableId)
    }

    @Test fun `recovery refreshes only the same confirmed version`() {
        val plan = org.json.JSONObject("""{"sources":[
            {"version_id":"cd2","source_id":"other","url":"https://example.com/two.m3u8","playable_in_app":true},
            {"version_id":"cd1","source_id":"original","url":"https://example.com/refreshed.m3u8","playable_in_app":true}
        ]}""")
        assertEquals("https://example.com/refreshed.m3u8",
            selectMdcRecoverySource(plan, "cd1", "original")!!.getString("url"))
        assertNull(selectMdcRecoverySource(plan, "director-cut", "original"))
    }

    @Test fun `connection preferences preserve identity and rotate it with credentials`() {
        val store = com.shadow.media.library.CatalogConnectionStore(
            org.robolectric.RuntimeEnvironment.getApplication(),
            "mdc-test-" + java.util.UUID.randomUUID(), "fixture",
            keyProvider = { javax.crypto.spec.SecretKeySpec(ByteArray(16) { 3 }, "AES") },
        )
        val connection = CatalogConnection(
            id = "connection", name = "MDC", kind = CatalogKind.OPDS,
            url = "https://example.com", token = "REPLACE_TOKEN", includeInSearch = true,
        )
        store.save(connection)
        assertTrue(store.load().single().includeInSearch)
        val edited = store.replace(connection, connection.copy(includeInSearch = false))
        assertEquals(connection.id, edited.id)
        assertFalse(store.load().single().includeInSearch)
        val rotated = store.replace(edited, edited.copy(token = "REPLACE_NEW_TOKEN"))
        assertNotEquals(edited.id, rotated.id)
    }

}

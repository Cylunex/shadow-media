package com.shadow.media

import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedPlaybackRequest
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
class PlaybackTransitionTest {
    @Test fun stalePlayerEventsCannotDriveTheSameItemOnAnotherAccountOrAnotherAttempt() {
        val entry = com.shadow.media.model.ExternalMediaEntry("same", "one", "film", "https://example.com/video")
        val state = MainUiState(screen = Screen.EXTERNAL_PLAYER, selectedExternalEntry = entry)
        assertTrue(state.ownsExternal(entry))
        assertFalse(state.ownsExternal(entry.copy()))
        assertFalse(state.ownsExternal(entry.copy(sourceId = "two")))
        assertFalse(state.copy(screen = Screen.HOME).ownsExternal(entry))
    }

    private fun provider(server: MockWebServer) = MdcMediaProvider(
        CatalogConnection(name = "MDC", kind = CatalogKind.OPDS, url = server.url("/").toString(), allowHttp = true),
        OkHttpClient())

    @Test fun watchAndDirectResolutionUseActualKeyAndKeepLegacyUnconfirmed() = runBlocking {
        for (proxy in listOf(true, false)) MockWebServer().use { server ->
            val tv = MdcTvBoxProvider(provider(server))
            val request = UnifiedPlaybackRequest(MediaKey(tv.descriptor.id, "site:show:a"))
            val url = if (proxy) "/api/media/v1/tvbox/stream/${"a".repeat(32)}/${"b".repeat(16)}" else "https://example.com/new"
            val payload = JSONObject().put("url", url).put("headers", JSONObject()).put("mime_type", "video/mp4")
            val capability = if (proxy) "tvbox_stream" else "tvbox_v1"
            server.enqueue(MockResponse().setBody("""{"features":["$capability","tvbox_playback_policy_v1"]}"""))
            server.enqueue(MockResponse().setBody(payload.toString()))
            val legacy = tv.resolveEpisode(request, emptySet(), true)
            assertEquals(request.key, legacy.key)
            assertFalse(legacy.confirmed)
            server.takeRequest()
            assertTrue(server.takeRequest().path!!.endsWith(if (proxy) "/watch" else "/resolve"))
            payload.put("requested_episode_id", "a").put("actual_source_id", "b").put("attempt_id", "try1")
                .put("chosen", JSONObject("""{"id":"b","line":"B","season":2,"number":5}"""))
                .put("fallback_reason", "unavailable")
            server.enqueue(MockResponse().setBody(payload.toString()))
            server.enqueue(MockResponse().setBody("""{
                "site_id":"site","id":"show","title":"剧集","episodes_complete":true,"episodes":[
                    {"id":"a","title":"第5集","line":"A","season":2,"number":5},
                    {"id":"b","title":"第5集","line":"B","season":2,"number":5}
                ]}"""))
            val switched = tv.resolveEpisode(request, emptySet(), true)
            assertTrue(switched.confirmed)
            assertEquals(request.key, switched.requested)
            assertEquals("site:show:b", switched.key.itemId)
            assertEquals("B", switched.line)
            assertEquals(setOf("site:show:a"), switched.failed)
            assertEquals("try1", switched.attemptId)
            server.takeRequest()
            assertEquals("/api/media/v1/tvbox/sites/site/items/show", server.takeRequest().path)
            server.enqueue(MockResponse().setBody(payload.toString()))
            assertTrue(runCatching { tv.resolveEpisode(request, emptySet(), false) }.isFailure)
            assertEquals("locked", JSONObject(server.takeRequest().body.readUtf8()).getString("policy"))
            payload.remove("actual_source_id")
            payload.getJSONObject("chosen").put("id", "wrong:parent")
            server.enqueue(MockResponse().setBody(payload.toString()))
            assertTrue(runCatching { tv.resolve(request) }.isFailure)
        }
    }

    @Test fun swipeRequiresActualEvidenceForTvBoxAndNeverSilentlyChangesALock() = runBlocking {
        MockWebServer().use { server ->
            val api = provider(server)
            val card = QueueCard("tvbox:site", "movie", "ticket", "电影", "站")
            val payload = JSONObject("""{
                "episodes":[{"id":"a","line":"A"},{"id":"b","line":"B"}],
                "chosen":{"id":"a","line":"A"},
                "qualities":[{"label":"A","url":"/api/media/v1/swipe/tvbox/stream/clip/sample","mime_type":"video/mp4"}]
            }""")
            server.enqueue(MockResponse().setBody(payload.toString()))
            assertFalse(api.queueResolve(card).confirmed)
            payload.put("chosen", JSONObject("""{"id":"b","line":"B"}""")).put("actual_source_id", "b")
                .put("requested_episode_id", "a").put("fallback_reason", "unavailable")
            server.enqueue(MockResponse().setBody(payload.toString()))
            val result = api.queueResolve(card)
            assertTrue(result.confirmed)
            assertTrue(result.label.startsWith("B"))
            assertTrue(result.streams.single().second.id.endsWith(":b"))
            server.enqueue(MockResponse().setBody("""{"features":["tvbox_playback_policy_v1"]}"""))
            server.enqueue(MockResponse().setBody(payload.toString()))
            assertTrue(runCatching { api.queueResolve(card, QueueChoice("a", null, "A")) }.isFailure)
            repeat(2) { server.takeRequest() }
            assertEquals("/api/media/v1/capabilities", server.takeRequest().path)
            assertEquals("locked", JSONObject(server.takeRequest().body.readUtf8()).getString("policy"))
        }
    }
}

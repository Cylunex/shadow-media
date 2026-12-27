package com.shadow.media

import android.content.Intent
import androidx.compose.ui.test.*
import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.model.ExternalMediaEntry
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

private const val PAGE = "https://example.com/videos/one"
private const val OFFICIAL = """{
    "chosen":{"id":"site-one-main","title":"来源一"},
    "episodes":[{"id":"site-one-main","title":"来源一"},{"id":"entry-two","title":"来源二"}],
    "qualities":[],"official_page":"$PAGE"
}"""

private fun MockWebServer.queueProvider() = MdcMediaProvider(
    CatalogConnection(name = "MDC", kind = CatalogKind.OPDS, url = url("/").toString(),
        token = "REPLACE_TEST", allowHttp = true),
    OkHttpClient(),
)

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class MdcQueueOfficialPageTest {
    private val card = QueueCard("queue", "one", "ticket", "作品", "来源")
    private val original = QueueChoice("local", null, "本地")
    private val online = QueueChoice("entry-one", null, "来源一")

    @Test fun manualPagePreservesTheAdmittedSlotAndNeverPromotesOrResumesAnExternalStream() = runBlocking {
        MockWebServer().use { server ->
            val provider = server.queueProvider()
            server.enqueue(MockResponse().setBody("""{"features":["tvbox_playback_policy_v1"]}"""))
            server.enqueue(MockResponse().setBody(OFFICIAL))
            val page = provider.queueResolve(card, online)
            assertFalse(page.confirmed)
            assertTrue(page.streams.isEmpty())
            assertEquals(PAGE, page.officialPage.toString())
            server.takeRequest()
            assertEquals("locked", JSONObject(server.takeRequest().body.readUtf8()).getString("policy"))

            val first = QueueSwitch().resolved(0, page, QueuePosition())
            assertNull(first.display)
            assertSame(page, first.controls)
            assertEquals(2, first.controls!!.choices.size)
            val entry = ExternalMediaEntry("local", "catalog", "作品", "https://example.com/video")
            val local = QueuePlayback(listOf(original, online), original, listOf("HD" to entry, "SD" to entry))
            val preparing = first.request(original).resolved(1, local, QueuePosition())
            val playing = preparing.presented(preparing.candidate!!, 80_000)
            val request = playing.request(online)
            val fallback = request.resolved(request.generation, page, QueuePosition(2_000))
            assertSame(playing.current, fallback.display)
            assertSame(local, fallback.controls)
            assertNull(fallback.candidate)
            assertNull(fallback.failure)
            assertSame(page.officialPage, fallback.officialPage)
            assertNull(fallback.quality(1, QueuePosition()).officialPage)
            val next = fallback.request(null)
            assertNull(next.officialPage)
            assertSame(next, next.resolved(request.generation, page, QueuePosition()))
            assertSame(playing.current, next.rejected(next.generation, false).display)
        }
    }

    @Test fun onlyTicketBoundSiteSelectionsCanOfferAnExternalPage() = runBlocking {
        MockWebServer().use { server ->
            val provider = server.queueProvider()
            server.enqueue(MockResponse().setBody("""{"features":[]}"""))
            for (payload in listOf(
                OFFICIAL.replace("site-one-main", "site-two-main"),
                OFFICIAL.replace(PAGE, "$PAGE?token=private"),
                JSONObject(OFFICIAL).put("requested_episode_id", "entry-two").toString(),
                JSONObject(OFFICIAL).put("chosen", JSONObject.NULL).toString(),
                JSONObject(OFFICIAL).put("episodes", org.json.JSONArray()).toString(),
            )) {
                server.enqueue(MockResponse().setBody(payload))
                assertTrue(runCatching { provider.queueResolve(card, online) }.isFailure)
            }
            server.enqueue(MockResponse().setBody(OFFICIAL.replace("site-one-main", "local")))
            assertTrue(runCatching { provider.queueResolve(card) }.isFailure)
        }
    }

    @Test fun directSiteRequiresTheOriginalCardAndHandlesTheExternalPlaybackResponse() = runBlocking {
        MockWebServer().use { server ->
            val provider = server.queueProvider()
            val tube = card.copy(site = "tube:sample")
            val main = """{"id":"main","title":"正片"}"""
            val response = """{"chosen":$main,"episodes":[$main],"qualities":[],"official_page":"$PAGE"}"""
            server.enqueue(MockResponse().setBody(response))
            assertEquals(PAGE, provider.queueResolve(tube).officialPage.toString())
            server.enqueue(MockResponse().setBody(response))
            assertTrue(runCatching { provider.queueResolve(tube.copy(id = "other")) }.isFailure)
            fun external(url: String) = MockResponse().setResponseCode(422)
                .setBody("""{"detail":{"code":"external_playback","page":"$url"}}""")
            server.enqueue(external(PAGE))
            val result = provider.queueResolve(tube)
            assertEquals(PAGE, result.officialPage.toString())
            assertFalse(result.confirmed)
            server.enqueue(external(PAGE))
            assertTrue(runCatching { provider.queueResolve(tube.copy(id = "other")) }.isFailure)
            for (path in listOf("video-12.htm", "video.12", "video.12/title")) {
                val url = "https://example.com/$path"
                server.enqueue(external(url))
                assertEquals(url, provider.queueResolve(tube.copy(id = "12")).officialPage.toString())
            }
            server.enqueue(external("$PAGE#private"))
            assertTrue(runCatching { provider.queueResolve(tube) }.isFailure)
            server.enqueue(external(PAGE))
            assertTrue(runCatching { provider.queueResolve(card) }.isFailure)
        }
    }

    @Test fun rejectsCredentialsAmbiguousUrlsAndNonPublicDestinations() {
        for (url in listOf(
            "javascript:bad", "http://example.com/one", "https://user:password@example.com/one",
            "https://@example.com/one", "https://example.com:8443/one", "https://localhost/one",
            "https://example.local/one", "https://127.0.0.1/one", "https://[::1]/one",
            "https://example.com\\@other.example.com/one", "https://example.com/videos/../one",
            "$PAGE?token=private", "$PAGE#private", "$PAGE%0d%0a", "$PAGE%5c", "$PAGE\n",
        )) assertTrue(url, runCatching { checkedQueuePage(url) }.isFailure)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w320dp-h640dp-mdpi", application = android.app.Application::class)
class MdcQueueOfficialPageScreenTest {
    @get:Rule val compose = createMediaComposeRule()

    @Test fun showsDomainBeforeUserActionAndKeepsThePickerAvailableWithoutPlayback() {
        MockWebServer().use { server ->
            val provider = server.queueProvider()
            server.enqueue(MockResponse().setBody("""{"features":["queue_v1"]}"""))
            server.enqueue(MockResponse().setBody("""{"items":[
                {"site":"queue","id":"work","ticket":"ticket","title":"作品"}
            ]}"""))
            server.enqueue(MockResponse().setBody(OFFICIAL))
            server.enqueue(MockResponse().setBody(OFFICIAL.replace("site-one-main", "site-two-main")
                .replace(PAGE, "https://other.example.com/videos/two")))
            var reports = 0
            compose.setContent {
                ShadowMediaTheme {
                    MdcQueueScreen(provider, null, {}) { _, _, _ -> reports++ }
                }
            }
            fun waitFor(text: String) = compose.waitUntil(10_000) {
                compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            }
            waitFor("example.com")
            val activity = shadowOf(compose.activity)
            assertNull(activity.nextStartedActivity)
            compose.onNodeWithText("选择线路 · 选集").performClick()
            compose.onNodeWithText("来源二").performClick()
            waitFor("other.example.com")
            compose.onNodeWithText("example.com").assertDoesNotExist()
            assertNull(activity.nextStartedActivity)
            compose.onNodeWithText("打开原站").performClick()
            val intent = requireNotNull(activity.nextStartedActivity)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertTrue(intent.hasCategory(Intent.CATEGORY_BROWSABLE))
            assertEquals("https://other.example.com/videos/two", intent.dataString)
            assertNull(intent.extras)
            assertEquals(0, reports)
            assertEquals(4, server.requestCount)
        }
    }
}

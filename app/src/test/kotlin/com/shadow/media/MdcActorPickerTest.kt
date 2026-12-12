package com.shadow.media

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.ui.theme.ShadowMediaTheme
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w320dp-h640dp-mdpi", application = android.app.Application::class)
class MdcActorPickerTest {
    @get:Rule val compose = createMediaComposeRule()
    private var filters by mutableStateOf(MdcFilters(actor = "lead"))

    private fun open(server: MockWebServer) {
        val provider = MdcMediaProvider(CatalogConnection(name = "MDC", kind = CatalogKind.OPDS,
            url = server.url("/").toString(), allowHttp = true), OkHttpClient())
        server.enqueue(MockResponse().setBody("""{"features":["people_cards_paged"]}"""))
        server.enqueue(MockResponse().setBody("""{"items":[{"id":"a","name":"甲","aliases":[]}],"next_cursor":"next+1="}"""))
        compose.setContent {
            ShadowMediaTheme { Column { MdcActorPicker(provider, filters) { filters = it } } }
        }
        compose.onNode(hasSetTextAction()).performTextInput("Alex")
        waitFor("加载更多演员")
        assertEquals("/api/media/v1/capabilities", server.takeRequest(1, TimeUnit.SECONDS)?.path)
        assertEquals("Alex", server.takeRequest(1, TimeUnit.SECONDS)?.requestUrl?.queryParameter("q"))
    }

    private fun waitFor(text: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun retryKeepsExistingActorsAndUsesTheOriginalCursor() {
        MockWebServer().use { server ->
            open(server)
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"a","name":"甲","aliases":[]},{"id":"b","name":"乙","aliases":[]}]}"""))
            compose.onNodeWithText("加载更多演员").performClick()
            waitFor("重试演员搜索")
            compose.onNodeWithText("甲").assertExists()
            compose.onNodeWithText("重试演员搜索").performClick()
            waitFor("乙")
            compose.onNodeWithText("甲").assertExists()
            compose.onNodeWithText("乙").performClick()
            compose.onNodeWithText("共同出演").performClick()
            assertEquals(mapOf("b" to "乙"), filters.otherActors)
            assertTrue(filters.actorsAll)
            repeat(2) {
                val url = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)?.requestUrl)
                assertEquals("Alex", url.queryParameter("q"))
                assertEquals("next+1=", url.queryParameter("cursor"))
            }
        }
    }

    @Test fun changingTheSearchAfterAPageFailureStartsFreshAndKeepsTheChosenActor() {
        MockWebServer().use { server ->
            open(server)
            server.enqueue(MockResponse().setResponseCode(503))
            server.enqueue(MockResponse().setBody("""{"items":[{"id":"c","name":"丙","aliases":[]}]}"""))
            compose.onNodeWithText("甲").performClick()
            compose.onNodeWithText("加载更多演员").performClick()
            waitFor("重试演员搜索")
            compose.onNode(hasSetTextAction()).performTextReplacement("Chris")
            waitFor("丙")
            compose.onNodeWithText("甲").assertDoesNotExist()
            compose.onNodeWithText("重试演员搜索").assertDoesNotExist()
            assertEquals(mapOf("a" to "甲"), filters.otherActors)
            assertEquals("next+1=", server.takeRequest(1, TimeUnit.SECONDS)?.requestUrl?.queryParameter("cursor"))
            val url = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)?.requestUrl)
            assertEquals("Chris", url.queryParameter("q"))
            assertNull(url.queryParameter("cursor"))
        }
    }
}

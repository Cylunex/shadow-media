package com.shadow.media

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import com.shadow.media.library.CatalogConnection
import com.shadow.media.library.CatalogKind
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem
import com.shadow.media.ui.theme.ShadowMediaTheme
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w320dp-h640dp-mdpi", application = android.app.Application::class)
class MdcWorkDialogsTest {
    @get:Rule val compose = createMediaComposeRule()

    @Test fun sourcePickerCanRestartOrResumeAndScrollToTheLastVersionOnANarrowScreen() {
        val sources = (1..20).map { JSONObject().put("label", "版本 $it").put("version_id", "$it") }
        val progress = listOf(MdcVersionProgress("1", 65_000, 600_000, false))
        var selected: Pair<String, Long?>? = null
        compose.setContent {
            ShadowMediaTheme {
                MdcSourceDialog(MdcWorkPlan(JSONObject(), sources), progress, false, null, {}, {}) { source, position ->
                    selected = source.getString("version_id") to position
                }
            }
        }
        compose.onNodeWithText("继续 1:05").performClick()
        assertEquals("1" to 65_000L, selected)
        compose.onNodeWithText("从头播放").performClick()
        assertEquals("1" to 0L, selected)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(19)
        compose.onNodeWithText("版本 20").performClick()
        assertEquals("20" to null, selected)
    }

    @Test fun missingVersionOffersManualDiscoveryAndShareUsesOnlyTheChosenPartsProgress() {
        val parts = listOf("cd1", "cd2").map { JSONObject().put("label", it).put("version_id", it) }
        val progress = listOf(MdcVersionProgress("cd1", 65_000, 600_000, false))
        var share: Pair<String, Long>? = null
        var choice by mutableStateOf(MdcWorkPlan(JSONObject(), emptyList(), versionMissing = true))
        compose.setContent {
            ShadowMediaTheme {
                MdcSourceDialog(choice, progress, false, null, {}, {},
                    onBrowse = { choice = MdcWorkPlan(JSONObject(), parts) },
                    onShare = { version, position -> share = version to position },
                    onPlay = { _, _ -> fail("分享版本不应开始播放") })
            }
        }
        compose.onNodeWithText("查找其他版本").performClick()
        compose.onNodeWithContentDescription("分享 cd1 的播放接力链接").performClick()
        assertEquals("cd1" to 65_000L, share)
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(1)
        compose.onNodeWithContentDescription("分享 cd2 的播放接力链接").performClick()
        assertEquals("cd2" to 0L, share)
    }

    @Test fun changingWorkDropsOldEmbyHitsAndBindsOnlyTheCurrentCandidate() {
        MockWebServer().use { server ->
            val provider = MdcMediaProvider(CatalogConnection(id = "one", name = "MDC", kind = CatalogKind.OPDS,
                url = server.url("/").toString(), allowHttp = true), OkHttpClient())
            server.enqueue(MockResponse().setBody("""[{"id":"old","title":"旧候选"}]"""))
            server.enqueue(MockResponse().setBody("""[{"id":"new","title":"新候选"}]"""))
            server.enqueue(MockResponse().setBody("""{"server_id":"s","item_id":"new"}"""))
            var work by mutableStateOf(UnifiedMediaItem(MediaKey("mdc:one", "first"), "First", "Movie"))
            var bound by mutableStateOf("")
            compose.setContent {
                ShadowMediaTheme { MdcBindingDialog(provider, work, {}, { bound = it }) }
            }
            fun waitFor(text: String) = compose.waitUntil(10_000) {
                compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            }
            waitFor("旧候选 · old")
            compose.runOnIdle { work = UnifiedMediaItem(MediaKey("mdc:one", "second"), "Second", "Movie") }
            waitFor("新候选 · new")
            compose.onNodeWithText("旧候选 · old").assertDoesNotExist()
            compose.onNodeWithText("新候选 · new").performClick()
            compose.waitUntil(10_000) { bound == "新候选" }
            assertEquals("/api/media/v1/works/first/emby-candidates?q=First", server.takeRequest(1, TimeUnit.SECONDS)?.path)
            assertEquals("/api/media/v1/works/second/emby-candidates?q=Second", server.takeRequest(1, TimeUnit.SECONDS)?.path)
            val request = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("/api/media/v1/works/second/binding", request.path)
            assertEquals("new", JSONObject(request.body.readUtf8()).getString("item_id"))
        }
    }
}

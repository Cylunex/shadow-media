package com.shadow.media.reading

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.shadow.media.library.LibraryRepository
import com.shadow.media.library.NovelRepository
import com.shadow.media.library.ProgressWriter
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w360dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeRevisitTest {
    // Keep recompositions triggered by Room callbacks on the test dispatcher.
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun strictRangeRejectsStaleTextRulesVersionAndBrokenUtf16() {
        val chapter = NativeTextChapter(NativeChapterRef("c", "章节", 1, "c.xhtml"),
            "甲".repeat(239) + "𫫇乙丙丁", "v", 3, rulesRevision = 2)
        val locator = chapter.locator(238).put("selection_end", 242).put("search_before", 243)
        assertEquals(RevisitSelection(238, 242, 243), chapter.revisitSelection(locator))
        assertEquals(listOf(0, 239), revisitOffsets(chapter.text))
        for (stale in listOf(chapter.copy(text = "前言" + chapter.text), chapter.copy(version = "other"),
            chapter.copy(rulesRevision = 3), chapter.copy(rulesWarning = "替换失败"))) {
            assertThrows(IllegalArgumentException::class.java) { stale.revisitSelection(locator) }
        }
        for (badEnd in listOf(237, 240, 244)) {
            assertThrows(IllegalArgumentException::class.java) {
                chapter.revisitSelection(locator.put("selection_end", badEnd))
            }
        }
    }

    @Test fun viewingAnEarlierChapterPreservesTheActiveWriterAndHidesTextPastTheSearchBoundary() {
        val context = compose.activity
        val library = LibraryRepository(context)
        val repository = NovelRepository(context, library)
        val file = File(context.cacheDir, "revisit.txt").apply {
            writeText("第一章\n旅人提灯前行。未读剧情\n第二章\n原来的位置")
        }
        val id = LibraryRepository.digest("revisit-test")
        val asset = runBlocking { library.importPrepared(id, "local", id, "旅人", "txt", file) }
        val source = NativeTextSource(library, repository)
        val first = runBlocking { source.chapter(asset, null, "c0.xhtml") }
        val original = runBlocking { source.chapter(asset, null, "c1.xhtml") }
        val previous = runBlocking {
            val session = ProgressWriter.begin(library, asset)
            ProgressWriter.save(library, session, "text", original.locator(4), .8)
            ProgressWriter.flush()
            library.dao.progress(asset.id) to library.dao.progressSession(asset.id)
        }
        val start = first.text.indexOf("提灯")
        val limit = first.text.indexOf("未读")
        val locator = first.canonicalLocator(start, limit).put("selection_end", start + 2)
            .put("search_before", limit).toString()
        var visible by mutableStateOf(true)
        val resumes = mutableListOf<NovelRepository.Prepared>()
        compose.setContent {
            MaterialTheme {
                if (visible) CachedRevisitDialog(repository, asset.id, locator, null, null, null,
                    onDismiss = { visible = false }, onContinued = { resumes += it })
            }
        }
        fun awaitContent() {
            // Let the separate Android dialog window finish its first layout before polling its text.
            compose.waitForIdle()
            compose.onNodeWithText("关闭").assertIsDisplayed()
            try {
                compose.waitUntil(10_000) {
                    compose.onAllNodesWithText("旅人提灯前行。").fetchSemanticsNodes().isNotEmpty()
                }
            } catch (error: ComposeTimeoutException) {
                throw AssertionError(compose.onAllNodes(isRoot(), useUnmergedTree = true).printToString(12), error)
            }
        }
        awaitContent()
        compose.onNodeWithText("未读剧情", substring = true).assertDoesNotExist()
        compose.onNodeWithText("旅人提灯前行。").performClick()
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("关闭").assertDoesNotExist()
        compose.runOnIdle { assertTrue(resumes.isEmpty()) }
        runBlocking {
            ProgressWriter.flush()
            assertEquals(previous, library.dao.progress(asset.id) to library.dao.progressSession(asset.id))
        }
        compose.runOnIdle { visible = true }
        awaitContent()
        compose.onNodeWithText("从此处续读").performClick()
        compose.waitUntil(10_000) { !visible }
        compose.runOnIdle {
            val anchor = JSONObject(requireNotNull(resumes.single().locator)).getJSONObject("native_text")
            assertEquals(first.ref.id, anchor.getString("chapter_id"))
            assertEquals(start, anchor.getInt("offset"))
        }
    }
}

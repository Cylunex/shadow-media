package com.shadow.media.reading

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class NativeReaderToolsTest {
    private fun chapter(index: Int, text: String) = NativeTextChapter(
        NativeChapterRef("c$index", "第 $index 章", index, "chapters/c$index.xhtml"), text, "v1", 5_000)
    private fun location(index: Int, offset: Int = 0) = NativeReaderLocation("window-$index", chapter(index, "正文".repeat(100)).locator(offset).toString())

    @Test fun revisitingAnOldPositionSplitsLongParagraphsWithoutSplittingSurrogatePairs() {
        val text = "字".repeat(239) + "𠀀" + "字".repeat(590) + "\n最后一段"
        val offsets = revisitOffsets(text)
        assertEquals(0, offsets.first())
        assertEquals(239, offsets[1])
        assertEquals(text.indexOf("最后一段"), offsets.last())
        assertTrue(offsets.none { text[it].isLowSurrogate() })
        assertTrue((offsets + text.length).zipWithNext().all { (a, b) -> b - a in 1..240 })
        assertTrue(revisitOffsets("").isEmpty())
    }

    @Test fun chineseSearchAndBackwardSearchKeepOriginalTextAndUtf16Locator() = runBlocking {
        val text = "𠀀😀前言 龍門ＡＢＣ 歸來，龙门abc 再現"
        val content = chapter(0, text)
        val entries = listOf(NativeSearchEntry("a", content.ref) { content })
        val forward = searchNativeText(entries, "龙门abc").last().hits
        assertEquals(2, forward.size)
        assertEquals(text.indexOf("龍門"), content.restore(JSONObject(forward[0].locator)))
        assertEquals(text.indexOf("龙门"), content.restore(JSONObject(forward[1].locator)))
        assertTrue(forward[0].preview.contains("龍門ＡＢＣ"))
        val backward = searchNativeText(entries, "龍門ＡＢＣ", before = 0 to text.indexOf("再現")).last().hits
        assertEquals(forward.map { content.restore(JSONObject(it.locator)) }.reversed(),
            backward.map { content.restore(JSONObject(it.locator)) })
        assertTrue(backward.none { "再現" in it.locator || "再現" in it.preview })
        assertEquals(text, content.text)
    }

    @Test fun expandingAndShorteningDisplayWordsUseCanonicalHalfOpenBoundaries() = runBlocking {
        val text = "😀甲乙𠀀心谜底"
        val projection = ChineseDictionary(mapOf("甲" to "第一句话", "乙𠀀" to "中")).project(text)
        val rendered = chapter(0, text).copy(text = projection.rendered, projection = projection)
        val entry = NativeSearchEntry("a", rendered.ref) { rendered }
        suspend fun find(query: String, displayOffset: Int): List<NativeSearchHit> {
            val current = rendered.searchBoundary(displayOffset)
            return searchNativeText(listOf(entry), query, before = current.position, current = current).last().hits
        }
        assertTrue(find("😀", 0).isEmpty())
        assertTrue(find("😀", 1).isEmpty())
        assertTrue(find("甲", rendered.text.indexOf("一")).isEmpty())
        assertTrue(find("甲乙", rendered.text.indexOf("中")).isEmpty())
        val cutoff = rendered.text.indexOf("心")
        assertTrue(find("𠀀心", cutoff).isEmpty())
        val hit = find("乙𠀀", cutoff).single()
        assertEquals("😀甲乙𠀀", hit.preview)
        assertFalse(hit.locator.contains("心"))
        val locator = JSONObject(hit.locator)
        assertEquals("乙𠀀", locator.getJSONObject("text").getString("after"))
        assertEquals(text.indexOf("乙"), locator.getJSONObject("native_text").getInt("offset"))
        assertEquals(text.indexOf("心"), locator.getInt("selection_end"))
        assertEquals(text.indexOf("心"), locator.getInt("search_before"))
        assertEquals(rendered.text.indexOf("中"), rendered.restore(locator))
    }

    @Test fun searchRejectsStaleOrAmbiguousCopiesOfTheCurrentChapter() = runBlocking {
        val content = chapter(0, "甲乙后文")
        val boundary = content.searchBoundary(2)
        val entries = listOf(
            content.copy(text = "甲乙已替换"),
            content.copy(version = "other"),
            content.copy(ref = content.ref.copy(id = "sibling")),
            content.copy(rulesRevision = content.rulesRevision + 1),
        ).map { row -> NativeSearchEntry("a", row.ref) { row } }
        val result = searchNativeText(entries, "甲", before = boundary.position, current = boundary).last()
        assertTrue(result.hits.isEmpty())
        assertEquals(entries.size, result.skipped)
    }

    @Test fun restoringAndRebindingSearchNeverWidensTheReadRangeOrReusesOldPreviews() = runBlocking {
        val content = chapter(0, "星光未读")
        val entry = NativeSearchEntry("a", content.ref) { content }
        val target = NativeSearchTarget("one", "work", "a", "revision", null, content.searchBoundary(2))
        val state = NativeSearchSession()
        state.query.value = "星光"
        state.executed = true
        state.includeFuture.value = true
        state.bind(target)
        assertFalse(state.includeFuture.value)
        assertTrue(state.executed)
        suspend fun run() {
            state.search(this@runBlocking) { listOf(entry) }
            withTimeout(5000) { while (state.searching) delay(1) }
        }
        run()
        state.preview = requireNotNull(state.result).hits.single()
        assertEquals("星光", state.preview?.preview)
        state.bind(target.copy(boundary = content.searchBoundary(0)))
        assertNull(state.preview)
        assertNull(state.result)
        run()
        assertTrue(requireNotNull(state.result).hits.isEmpty())
        state.edit("未读", true)
        run()
        assertEquals(1, requireNotNull(state.result).hits.size)
        state.bind(target.copy(scope = "two"))
        assertFalse(state.includeFuture.value)
        assertTrue(state.query.value.isEmpty())
        assertNull(state.result)
    }

    @Test fun changingTheQueryCancelsAPendingLoadAndDropsItsPreview() = runBlocking {
        val content = chapter(0, "星光")
        val state = NativeSearchSession()
        state.bind(NativeSearchTarget("one", "work", "a", "revision", null, content.searchBoundary(2)))
        state.edit("星", false)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        state.search(this) {
            listOf(NativeSearchEntry("a", content.ref) {
                started.complete(Unit)
                try { awaitCancellation() } finally { cancelled.complete(Unit) }
            })
        }
        withTimeout(5000) { started.await() }
        state.edit("光", false)
        withTimeout(5000) { cancelled.await() }
        assertFalse(state.searching)
        assertNull(state.result)
        assertNull(state.preview)
    }

    @Test fun overlappingMatchesAreReversedWithoutChangingTheirCountOrSplittingSurrogates() = runBlocking {
        for (word in listOf("哈", "😀")) {
            val content = chapter(0, word.repeat(5))
            val entry = NativeSearchEntry("a", content.ref) { content }
            suspend fun offsets(before: Pair<Int, Int>?) =
                searchNativeText(listOf(entry), word.repeat(2), before = before).last().hits.map {
                    JSONObject(it.locator).getJSONObject("native_text").getInt("offset")
                }
            val expected = (0..3).map { it * word.length }
            assertEquals(expected, offsets(null))
            assertEquals(expected.reversed(), offsets(0 to content.text.length))
        }
    }

    @Test fun backwardSelectionAndLongestAliasUseTheSameCanonicalHalfOpenOffsets() = runBlocking {
        val text = "甲𠀀长风。\n小风来。谜底"
        val content = chapter(0, text)
        val selected = requireNotNull(content.mentionQuery(9, 3))
        assertEquals(3, selected.boundary.position.second)
        assertEquals(9, selected.endExclusive)
        assertEquals("长风。\n小风", selected.original)
        assertNull(content.mentionQuery(2, 5))
        val entry = NativeSearchEntry("a", content.ref) { content }
        val previous = searchNativeText(listOf(entry), "长风", before = 0 to 11,
            aliases = listOf("小风", "长风。", "谜底")).last()
        assertEquals(listOf(7 to 9, 3 to 6), previous.hits.map {
            val locator = JSONObject(it.locator)
            locator.getJSONObject("native_text").getInt("offset") to locator.getInt("selection_end")
        })
        assertTrue(previous.hits.none { "谜底" in it.locator || "谜底" in it.preview })
    }

    @Test fun selectionLooksBackAtThreeDistinctLocalContextsWithoutReadingTheNextChapter() = runBlocking {
        val current = chapter(4, "这里有长风。长风之后是谜底")
        val query = requireNotNull(current.mentionQuery(8, 6))
        val loaded = mutableListOf<Int>()
        val entries = (0..5).map { number ->
            val content = when (number) {
                4 -> current
                3, 2 -> chapter(number, "同样的长风")
                else -> chapter(number, "第 $number 次长风")
            }
            NativeSearchEntry("local", content.ref) { loaded += number; content }
        }
        val result = earlierMentions(entries, query, false).last()
        assertEquals(listOf(4, 3, 2, 1), loaded)
        assertEquals(4, result.scanned)
        assertEquals(listOf("这里有长风。", "同样的长风", "第 1 次长风"), result.hits.map { it.preview })
        assertTrue(result.hits.none { "谜底" in it.locator })
        assertEquals(listOf("这里有长风。"), earlierMentions(entries, query, true).last().hits.map { it.preview })
    }

    @Test fun searchStopsLoadingChaptersAtTheResultLimitAndKeepsExactUnicodeAnchors() = runBlocking {
        val text = "𠀀😀开始" + "找到了𠀀".repeat(300)
        var loads = 0
        val content = chapter(0, text)
        val entries = listOf(NativeSearchEntry("a", content.ref) { loads++; content },
            NativeSearchEntry("b", chapter(1, "正文").ref) { loads++; error("Result limit must avoid this IO") })
        val result = searchNativeText(entries, " 找到了 ").last()
        assertTrue(result.complete)
        assertTrue(result.limited)
        assertEquals(200, result.hits.size)
        assertEquals(1, loads)
        assertEquals(1, result.scanned)
        result.hits.forEachIndexed { i, hit ->
            val offset = text.indexOf("找到了") + i * "找到了𠀀".length
            assertEquals(offset, content.restore(JSONObject(hit.locator)))
            assertTrue(hit.preview.length <= 120)
            assertFalse(hit.preview.first().isLowSurrogate())
            assertFalse(hit.preview.last().isHighSurrogate())
            assertTrue(hit.locator.length < 1000)
        }
    }

    @Test fun unreadableChapterDoesNotDiscardEarlierMatchesAndSearchIsCaseInsensitive() = runBlocking {
        val entries = (0..2).map { i -> NativeSearchEntry("a$i", chapter(i, "").ref) {
            if (i == 1) error("Damaged cached package")
            chapter(i, "Before NEEdle after needle")
        } }
        val batches = searchNativeText(entries, "needle").toList()
        assertFalse(batches.first().complete)
        assertEquals(2, batches.first().hits.size)
        val result = batches.last()
        assertEquals(4, result.hits.size)
        assertEquals(1, result.skipped)
        assertEquals(3, result.scanned)
        assertFalse(result.limited)
    }

    @Test fun cancellationInterruptsAnInFlightChapterLoadAndNeverLoadsTheRest() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var laterLoaded = false
        val task = launch {
            searchNativeText(listOf(
                NativeSearchEntry("a", chapter(0, "").ref) { started.complete(Unit); awaitCancellation() },
                NativeSearchEntry("b", chapter(1, "").ref) { laterLoaded = true; chapter(1, "needle") },
            ), "needle").collect()
        }
        started.await()
        task.cancelAndJoin()
        assertFalse(laterLoaded)
    }

    @Test fun blankSearchDoesNotReadAnyChapterAndNoMatchReportsCompletion() = runBlocking {
        var loaded = false
        val entry = NativeSearchEntry("a", chapter(0, "").ref) { loaded = true; chapter(0, "正文") }
        assertTrue(searchNativeText(listOf(entry), "  ").last().hits.isEmpty())
        assertFalse(loaded)
        val result = searchNativeText(listOf(entry), "不存在").last()
        assertTrue(result.complete)
        assertEquals(1, result.scanned)
        assertTrue(result.hits.isEmpty())
    }

    @Test fun jumpHistorySurvivesRecreationAndKeepsTheOriginalImmutableWindowAndOffset() {
        val original = location(20, 51)
        val history = NativeJumpHistory().remember(original, location(4999))
        val restored = NativeJumpHistory.restore(history.toJson())
        assertEquals(original, restored.locations.last())
        assertEquals(51, JSONObject(restored.locations.last().locator).getJSONObject("native_text").getInt("offset"))
        assertEquals(restored, restored.remember(location(1), location(1)))
        assertEquals(restored, restored.remember(original, location(30)))
        var bounded = NativeJumpHistory()
        repeat(50) { bounded = bounded.remember(location(it), location(it + 1)) }
        assertEquals(20, NativeJumpHistory.restore(bounded.toJson()).locations.size)
        assertEquals(location(30), bounded.locations.first())
        assertTrue(NativeJumpHistory.restore("invalid").locations.isEmpty())
    }

    @Test fun longNovelDirectoryOpensThePageContainingCurrentOrRequestedChapter() {
        assertEquals(4_900, nativeContentsOffset(4_999, 5_000))
        assertEquals(100, nativeContentsOffset(100, 5_000))
        assertEquals(0, nativeContentsOffset(99, 5_000))
        assertEquals(200, nativeContentsOffset(Int.MAX_VALUE, 250))
        assertEquals(0, nativeContentsOffset(-1, 0))
    }
}

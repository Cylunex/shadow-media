package com.shadow.media.reading

import org.junit.Assert.*
import org.junit.Test

class SpeechSentencesTest {
    @Test fun oneSetOfRangesDrivesSpeechNavigationAndHighlighting() {
        val text = "  Dr. Lin paid 1,234.56.   好？！\n“１，２３４．５６……”  末句"
        val sentences = SpeechSentences(text)
        assertEquals(listOf("Dr. Lin paid 1,234.56.", "好？！", "“１，２３４．５６……”", "末句"),
            sentences.chunks(0).map { text.substring(it) }.toList())
        val first = sentences.ranges.first()
        assertEquals(first, sentences.containing(text.indexOf("Lin")))
        assertEquals(first, sentences.containing(text.indexOf("好") - 1))
        assertEquals(text.indexOf("好"), sentences.step(text.indexOf("Lin"), 1))
        assertEquals(first.first, sentences.step(text.indexOf("好"), -1))
        assertEquals(text.length, sentences.step(text.indexOf("末句"), 1))
        assertEquals(text.indexOf("末句"), sentences.step(text.length, -1))
    }

    @Test fun longSentenceCanSpanEngineChunksWithoutSplittingEmojiOrChangingTheLogicalSentence() {
        val text = "甲".repeat(999) + "😀" + "乙".repeat(1000) + "。”下一句！"
        val sentences = SpeechSentences(text)
        val chunks = sentences.chunks(0).toList()
        assertEquals(2, sentences.ranges.size)
        assertTrue(chunks.size > 2)
        assertTrue(chunks.all { it.last - it.first < 1000 && !text[it.first].isLowSurrogate() && !text[it.last].isHighSurrogate() })
        assertEquals(text, chunks.joinToString("") { text.substring(it) })
        assertEquals(sentences.containing(0), sentences.containing(1800))
        assertEquals(text.indexOf("下一句"), sentences.step(800, 1))
        assertEquals(999, sentences.chunks(1000).first().first)
    }

    @Test fun noSpokenUnitsForWhitespaceAndNoAutomaticStartFromChapterEnd() {
        assertTrue(SpeechSentences(" \r\n  ").chunks(0).none())
        assertTrue(SpeechSentences("甲。").chunks(2).none())
    }

    @Test fun onlyTheNewestBookRequestMayStartOnceAndStoppingRevokesTheTicket() {
        val requests = NarrationRequests()
        val a = requests.reserve()
        val b = requests.reserve()
        assertTrue(requests.claim(b))
        assertFalse(requests.claim(a))
        assertFalse(requests.claim(b))
        val stopped = requests.reserve()
        requests.reserve()
        assertFalse(requests.claim(stopped))
    }

    @Test fun chapterEndAndTimerAreCheckedIndependentlyAtTheExactBoundary() {
        val state = NarrationState(playing = true, deadline = 5000, stopAtChapter = true)
        assertFalse(mayContinueNarration(state, true, 4999))
        assertTrue(mayContinueNarration(state, false, 4999))
        assertFalse(mayContinueNarration(state, false, 5000))
        assertFalse(mayContinueNarration(state.copy(stopAtChapter = false), true, 5000))
        assertFalse(mayContinueNarration(state.copy(playing = false), false, 1))
    }
}

package com.shadow.media

import com.shadow.media.model.LyricLine
import com.shadow.media.model.parseLyrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioLyricsPanelTest {
    @Test fun highlightsTheLastMatchingLineOnSeeksAndIgnoresPlainText() {
        val lines = parseLyrics("[00:03]末尾\n[00:01]原文\n[00:01]翻译")
        assertEquals(-1, lines.activeLyricIndex(999))
        assertEquals(1, lines.activeLyricIndex(1000))
        assertEquals(2, lines.activeLyricIndex(3000))
        assertEquals(2, lines.activeLyricIndex(Long.MAX_VALUE))
        assertEquals(1, lines.activeLyricIndex(2999))
        assertEquals(-1, parseLyrics("纯文本\n无时间轴").activeLyricIndex(1000))
        assertEquals(-1, emptyList<LyricLine>().activeLyricIndex(0))
    }

    @Test fun locatingAnEarlyLineDoesNotScanTheRemainingLyrics() {
        var reads = 0
        val lines = object : AbstractList<LyricLine>() {
            override val size = 32_768
            override fun get(index: Int): LyricLine {
                reads++
                return LyricLine(index * 1000L, "line")
            }
        }
        assertEquals(1, lines.activeLyricIndex(1700))
        assertTrue(reads <= 18)
    }
}

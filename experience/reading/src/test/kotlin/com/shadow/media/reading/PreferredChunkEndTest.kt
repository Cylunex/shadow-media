package com.shadow.media.reading

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class PreferredChunkEndTest {
    private fun compare(text: String, start: Int, end: Int) {
        val last = text.lastIndexOfAny(charArrayOf('。', '！', '？', '；'), end - 1)
        val expected = if (last >= end - 200 && last >= start) last + 1 else end
        assertEquals(expected, preferredChunkEnd(text, start, end))
    }

    @Test fun longParagraphReadsOnlyTwoHundredCharactersPerChunk() {
        val paragraph = "文".repeat(4096 * 64 + 1)
        var reads = 0
        val counting = object : CharSequence by paragraph {
            override fun get(index: Int): Char { reads++; return paragraph[index] }
        }
        for (end in 4096 until paragraph.length step 4096) {
            compare(paragraph, end - 4096, end)
            assertEquals(end, preferredChunkEnd(counting, end - 4096, end))
        }
        assertEquals(200 * 64, reads)
    }

    @Test fun windowEdgesAndRandomInputsPreserveOriginalBreaks() {
        for (position in listOf(3895, 3896, 3897, 4095, 4096)) {
            val text = "字".repeat(position) + "！" + "文".repeat(4100 - position)
            compare(text, 0, 4096)
            compare(text, 3897, 4096)
        }
        val random = Random(4096)
        repeat(1000) {
            val text = CharArray(random.nextInt(2, 8193)) { '字' }
            repeat(random.nextInt(80)) { text[random.nextInt(text.size)] = "。！？；，".random(random) }
            val start = random.nextInt(text.size - 1)
            compare(text.concatToString(), start, random.nextInt(start + 1, text.size))
        }
    }
}

package com.shadow.media.reading

/** Sentence and engine ranges are UTF-16 offsets into this exact revision of the chapter. */
internal class SpeechSentences(val text: String) {
    private val stops = "。！？!?.．…"
    private val closers = "”’」』）》】\"')]}〉"
    private val abbreviations = setOf("mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st")
    val ranges: List<IntRange> = buildList {
        var i = 0
        while (i < text.length) {
            while (i < text.length && text[i].isWhitespace()) i++
            if (i == text.length) break
            val start = i
            while (i < text.length && text[i] !in "\n\r") {
                val c = text[i++]
                if (c !in stops || internalPeriod(i - 1)) continue
                while (i < text.length && (text[i] in stops || text[i] in closers)) i++
                break
            }
            var end = i
            while (end > start && text[end - 1].isWhitespace()) end--
            if (end > start) add(start until end)
        }
    }

    private fun internalPeriod(point: Int): Boolean {
        if (text[point] !in ".．") return false
        if (text.getOrNull(point - 1)?.isDigit() == true && text.getOrNull(point + 1)?.isDigit() == true) return true
        var start = point
        while (start > 0 && text[start - 1].isLetter() && point - start <= 4) start--
        return text.substring(start, point).lowercase() in abbreviations
    }

    // Inter-sentence whitespace belongs to the preceding sentence but is never spoken alone.
    private fun index(offset: Int): Int {
        if (offset >= text.length) return ranges.size
        val found = ranges.binarySearchBy(offset) { it.first }
        return if (found >= 0) found else (-found - 2).coerceAtLeast(0)
    }

    fun containing(offset: Int): IntRange? = ranges.getOrNull(index(offset))

    fun step(offset: Int, direction: Int): Int {
        val index = index(safeTextOffset(text, offset))
        return if (direction > 0) ranges.getOrNull(index + 1)?.first ?: text.length
        else ranges.getOrNull((index - 1).coerceAtLeast(0))?.first ?: 0
    }

    fun chunks(offset: Int, limit: Int = 1000): Sequence<IntRange> = sequence {
        require(limit >= 2)
        val point = safeTextOffset(text, offset)
        for (i in index(point) until ranges.size) {
            val sentence = ranges[i]
            var start = maxOf(sentence.first, point)
            while (start <= sentence.last) {
                if (text[start].isWhitespace()) { start++; continue }
                var end = safeTextOffset(text, minOf(sentence.last + 1, start + limit))
                // Avoid sending a final utterance made solely of closing punctuation.
                if (end <= sentence.last && (text[end] in stops || text[end] in closers)) {
                    val earlier = safeTextOffset(text, end - 1)
                    if (earlier > start) end = earlier
                }
                yield(start until end)
                start = end
            }
        }
    }
}

internal fun narrationSentenceStep(text: String, offset: Int, direction: Int) =
    SpeechSentences(text).step(offset, direction)

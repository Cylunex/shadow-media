package com.shadow.media.reading

/** Earlier punctuation cannot be used for this chunk, even in a paragraph without breaks. */
internal fun preferredChunkEnd(text: CharSequence, start: Int, end: Int): Int {
    for (i in end - 1 downTo maxOf(start, end - 200)) {
        when (text[i]) {
            '。', '！', '？', '；' -> return i + 1
        }
    }
    return end
}

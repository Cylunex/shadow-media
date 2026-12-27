package com.shadow.media.library

/** Search-only folding. Every mapping keeps UTF-16 offsets in the original text. */
object SearchText {
    private class FoldTable {
        val basic = CharArray(Char.MAX_VALUE.code + 1) { it.toChar() }
        val supplementary = mutableMapOf<Int, Int>()
    }

    private val characters by lazy {
        val stream = checkNotNull(SearchText::class.java.getResourceAsStream("/com/shadow/media/search/TSCharacters.txt"))
        val raw = buildMap {
            stream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
                    val fields = line.split('\t')
                    val source = fields[0]
                    val target = fields[1].substringBefore(' ')
                    if (source.codePointCount(0, source.length) == 1 && target.codePointCount(0, target.length) == 1 && source.length == target.length)
                        put(source.codePointAt(0), target.codePointAt(0))
                }
            }
            for (code in 0xFF01..0xFF5E) put(code, code - 0xFEE0)
            put(0x3000, 0x20)
        }
        FoldTable().apply {
            for ((source, value) in raw) {
                var target = value
                if (target in raw) {
                    val visited = mutableSetOf(source)
                    while (target in raw && visited.add(target)) target = raw.getValue(target)
                }
                if (Character.isBmpCodePoint(source)) basic[source] = target.toChar()
                else supplementary[source] = target
            }
        }
    }

    fun fold(text: String): String {
        if (text.isEmpty()) return text
        val table = characters
        var result: StringBuilder? = null
        var start = 0
        var offset = 0
        while (offset < text.length) {
            val code = text.codePointAt(offset)
            val mapped = if (Character.isBmpCodePoint(code)) table.basic[code].code else table.supplementary[code] ?: code
            val end = offset + Character.charCount(code)
            if (mapped != code) {
                if (result == null) result = StringBuilder(text.length)
                result.append(text, start, offset).appendCodePoint(mapped)
                start = end
            }
            offset = end
        }
        return result?.append(text, start, text.length)?.toString() ?: text
    }

    fun contains(text: String, query: String): Boolean = fold(text).contains(fold(query.trim()), ignoreCase = true)
}

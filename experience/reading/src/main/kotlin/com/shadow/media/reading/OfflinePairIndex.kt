package com.shadow.media.reading

import android.content.Context
import com.shadow.media.library.LibraryRepository
import com.shadow.media.library.SearchText
import java.io.File
import java.io.IOException
import java.util.zip.CRC32
import kotlinx.coroutines.*

/**
 * Per-range pair membership filter. A collision can only cost an extra exact search.
 * The index contains neither quotes nor locators and is disposable on any read failure.
 */
internal class OfflinePairIndex(context: Context, scope: String) {
    private val directory = File(context.cacheDir, "reader-pairs-v1")
    private val account = LibraryRepository.digest(scope)
    var filtered = 0
        private set
    private var writes = 0

    private fun slot(a: Char, b: Char): Int {
        val pair = (a.uppercaseChar().lowercaseChar().code shl 16) or b.uppercaseChar().lowercaseChar().code
        val mixed = pair * -1640531527
        return (mixed xor (mixed ushr 16)) and 65535
    }

    private suspend fun build(text: String): ByteArray {
        val bits = ByteArray(8192)
        val folded = SearchText.fold(text)
        for (i in 1 until folded.length) {
            if (i % 4096 == 0) currentCoroutineContext().ensureActive()
            val key = slot(folded[i - 1], folded[i])
            val offset = key ushr 3
            bits[offset] = (bits[offset].toInt() or (1 shl (key and 7))).toByte()
        }
        return bits
    }

    private fun read(file: File): ByteArray? {
        if (file.length() != 8200L) return null
        return java.io.DataInputStream(file.inputStream().buffered()).use { input ->
            val crc = input.readLong()
            val bytes = ByteArray(8192)
            input.readFully(bytes)
            bytes.takeIf { CRC32().apply { update(bytes) }.value == crc }
        }
    }

    private fun publish(file: File, bytes: ByteArray) {
        directory.mkdirs()
        val tmp = File.createTempFile("pairs-", ".part", directory)
        try {
            val crc = CRC32().apply { update(bytes) }.value
            java.io.DataOutputStream(tmp.outputStream().buffered()).use { it.writeLong(crc); it.write(bytes) }
            if (read(tmp)?.contentEquals(bytes) != true) return
            tmp.renameTo(file)
            if (writes++ % 64 == 0) trim()
        } finally { tmp.delete() }
    }

    private fun trim() {
        val pages = directory.listFiles { file -> file.extension == "idx" } ?: return
        if (pages.size <= 2048) return
        pages.sortedBy { it.lastModified() }.take(pages.size - 1984).forEach { it.delete() }
    }

    suspend fun mayMatch(work: String, chapter: NativeTextChapter, start: Int, body: String,
        terms: List<String>): Boolean {
        // Single characters and supplementary case mappings always take the exact path.
        if (body.length < 512 || terms.any { it.length < 2 || it.any { ch -> Character.isSurrogate(ch) } }) return true
        val key = LibraryRepository.digest(listOf("fold1/pairs1", account, work, chapter.version, chapter.ref.id,
            chapter.rulesRevision, chapter.textHash, start, LibraryRepository.digest(body)).joinToString("\u0000"))
        val file = File(directory, "$key.idx")
        return try {
            val bits = withContext(Dispatchers.IO) { read(file) } ?: build(body).also { built ->
                currentCoroutineContext().ensureActive()
                withContext(Dispatchers.IO) { publish(file, built) }
            }
            terms.any { term ->
                (1 until term.length).all { i ->
                    val keyBit = slot(term[i - 1], term[i])
                    bits[keyBit ushr 3].toInt() and (1 shl (keyBit and 7)) != 0
                }
            }.also { if (!it) filtered++ }
        } catch (_: IOException) { true }
        catch (_: SecurityException) { true }
    }
}

package com.shadow.media.reading

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.shadow.media.database.LibraryAssetEntity
import com.shadow.media.database.NovelPublicationEntity
import com.shadow.media.library.*

internal class NativeChapterTooLong : IllegalArgumentException("此章节超过 512,000 个 UTF-16 单元，请先在 Novel 中拆分章节")

internal data class NativeChapterRef(val id: String, val title: String, val ordinal: Int, val href: String, val readable: Boolean = true, val rowOffset: Int = ordinal)

internal data class NativeTextChapter(
    val ref: NativeChapterRef,
    val text: String,
    val version: String,
    val total: Int,
    val legacyHref: String? = null,
    val legacyStart: Int = 0,
    val legacyLength: Int = text.length,
    val originalText: String? = null,
    val rulesWarning: String = "",
    val projection: ChineseProjection? = null,
    val rulesRevision: Int = 0,
) {
    private val canonicalText = projection?.original ?: text
    val textHash = LibraryRepository.digest(canonicalText)
    val sentences by lazy { SpeechSentences(text) }
    val layoutHash = if (projection == null) textHash else LibraryRepository.digest(text)
    fun canonicalOffset(offset: Int, end: Boolean = false): Int =
        projection?.canonical(offset, end) ?: safeTextOffset(text, offset)
    fun locator(offset: Int): JSONObject = canonicalLocator(canonicalOffset(offset))
    fun canonicalLocator(offset: Int, endExclusive: Int = canonicalText.length): JSONObject {
        val safe = safeTextOffset(canonicalText, offset)
        val end = safeTextOffset(canonicalText, minOf(safe + 80, endExclusive.coerceAtLeast(safe)))
        return JSONObject().put("href", ref.href).put("type", "application/xhtml+xml").put("title", ref.title)
            .put("locations", JSONObject().put("progression", safe.toDouble() / canonicalText.length.coerceAtLeast(1)))
            .put("native_text", JSONObject().put("schema", 1).put("chapter_id", ref.id).put("version_id", version)
                .put("text_hash", textHash).put("offset", safe).put("rules_revision", rulesRevision))
            .put("text", JSONObject().put("after", canonicalText.substring(safe, end)))
    }
    fun restore(locator: JSONObject?): Int {
        if (locator == null) return 0
        val anchor = locator.optJSONObject("native_text")
        if (anchor != null && anchor.optInt("schema") == 1 && anchor.optString("chapter_id") == ref.id &&
            anchor.optString("version_id") == version && anchor.optString("text_hash") == textHash) {
            val offset = anchor.optInt("offset", 0)
            return projection?.display(offset) ?: safeTextOffset(text, offset)
        }
        // Removing an ad above the viewport changes offsets, but a unique surviving quote is exact.
        if (anchor?.optString("chapter_id") == ref.id && anchor.optString("version_id") == version) {
            val quote = locator.optJSONObject("text")?.optString("after").orEmpty()
            if (quote.length >= 4) {
                val found = canonicalText.indexOf(quote)
                if (found >= 0 && canonicalText.indexOf(quote, found + 1) < 0)
                    return projection?.display(found) ?: safeTextOffset(text, found)
            }
        }
        val ratio = locator.optJSONObject("locations")?.optDouble("progression", 0.0) ?: 0.0
        val fraction = ratio.takeIf { it.isFinite() }.orZero().coerceIn(0.0, 1.0)
        val oldSection = legacyHref != null && locator.optString("href").substringAfterLast('/') == legacyHref
        val target = if (oldSection) (legacyLength * fraction).toInt() - legacyStart else (text.length * fraction).toInt()
        return safeTextOffset(text, target)
    }
}
private fun Double?.orZero() = this ?: 0.0
internal fun safeTextOffset(text: String, offset: Int): Int {
    var safe = offset.coerceIn(0, text.length)
    if (safe in 1 until text.length && text[safe].isLowSurrogate() && text[safe - 1].isHighSurrogate()) safe--
    return safe
}

/** TXT is decoded directly; Novel's immutable EPUB window is only a transport/cache container. */
internal class NativeTextSource(private val library: LibraryRepository, private val novel: NovelRepository) {
    fun searchWindows(pub: NovelPublicationEntity) = novel.dao.searchWindows(pub.scope, pub.workId, pub.versionId)

    // Immutable transport windows can be reused without repeatedly opening ZIP/XML on chapter jumps.
    private val parsed = android.util.LruCache<String, NativeTextChapter>(4)
    private data class LocalBook(val id: String, val revision: String, val encoding: String, val chapters: List<NativeTextChapter>)
    @Volatile private var localBook: LocalBook? = null
    suspend fun local(asset: LibraryAssetEntity): List<NativeTextChapter> = withContext(Dispatchers.IO) {
        val encoding = library.textEncoding(asset.id)
        localBook?.takeIf { it.id == asset.id && it.revision == asset.revision && it.encoding == encoding }
            ?.let { return@withContext it.chapters }
        val file = library.localFile(asset)
        require(file.length() <= 32L * 1024 * 1024) { "TXT 大于 32 MiB，请拆分后导入" }
        val text = TextPublication.decode(file.readBytes(), encoding.takeUnless { it == "自动" })
        val chapters = parseTxt(text, asset.revision)
        ensureActive()
        localBook = LocalBook(asset.id, asset.revision, encoding, chapters)
        chapters
    }
    fun invalidate() { localBook = null; parsed.evictAll() }
    private suspend fun purify(chapter: NativeTextChapter, scope: String?): NativeTextChapter {
        val settings = novel.textRules(scope)
        val result = NovelTextRules.apply(chapter.text, settings)
        // Keep paragraph joining identical to the Web character anchors.
        val body = result.text.lineSequence().filter { it.isNotBlank() }.joinToString("\n")
        return chapter.copy(text = body, originalText = chapter.text, rulesWarning = result.warning,
            rulesRevision = settings.optInt("revision"))
    }
    private fun JSONObject.chapterRef() = NativeChapterRef(
        getString("id"), optString("title"), getInt("ordinal"), getString("href"), rowOffset = novelRowOffset(),
    )

    suspend fun searchEntries(
        asset: LibraryAssetEntity,
        publication: NovelPublicationEntity?,
    ): List<NativeSearchEntry> = withContext(Dispatchers.IO) {
        if (publication == null) return@withContext local(asset).map { content ->
            NativeSearchEntry(asset.id, content.ref) { purify(content, null) }
        }
        val scope = publication.scope
        val version = publication.versionId
        val entries = linkedMapOf<String, NativeSearchEntry>()
        // Validate each package once. Retain only the coordinates required to load each chapter.
        for (window in novel.dao.searchPackages(scope, publication.workId, version)) {
            ensureActive()
            val item = window.asset
            if (!runCatching { library.localFile(item).isFile }.getOrDefault(false)) continue
            val mapping = runCatching { NovelPublicationMap(JSONObject(window.mappingJson)) }.getOrNull() ?: continue
            // The scoped database row can retain a verified alias for the canonical package work.
            if (mapping.versionId != version) continue
            val total = mapping.json.optInt("total", -1)
            if (total <= 0) continue
            for (json in mapping.chapters) {
                if (json.optInt("ordinal", -1) < 0) continue
                val ref = json.chapterRef()
                entries.getOrPut(ref.id) {
                    NativeSearchEntry(item.id, ref) {
                        withContext(Dispatchers.IO) { readChapter(item, scope, version, ref, total) }
                    }
                }
            }
        }
        entries.values.sortedBy { it.ref.ordinal }
    }

    suspend fun chapter(asset: LibraryAssetEntity, publication: NovelPublicationEntity?, href: String?, legacyRatio: Double? = null): NativeTextChapter = withContext(Dispatchers.IO) {
        if (publication == null) {
            val all = local(asset)
            val path = href?.substringAfterLast('/')?.substringBefore('#')
            val legacy = all.filter { it.legacyHref == path }
            if (legacyRatio != null && legacy.isNotEmpty()) {
                val oldOffset = (legacy.first().legacyLength * legacyRatio.coerceIn(0.0, 1.0)).toInt()
                legacy.lastOrNull { it.legacyStart <= oldOffset }?.let { return@withContext purify(it, null) }
            }
            return@withContext purify(all.firstOrNull { it.ref.href == path } ?: all.first(), null)
        }
        val mapping = NovelPublicationMap(JSONObject(publication.mappingJson))
        val ref = href?.let(mapping::chapterForHref) ?: mapping.chapters.first()
        readChapter(asset, publication.scope, publication.versionId, ref.chapterRef(), mapping.json.getInt("total"))
    }

    private suspend fun readChapter(
        asset: LibraryAssetEntity,
        scope: String,
        version: String,
        ref: NativeChapterRef,
        total: Int,
    ): NativeTextChapter {
        val cacheKey = "${asset.id}:${asset.revision}:${ref.id}"
        parsed.get(cacheKey)?.let { return purify(it, scope) }
        val xml = SafeArchives.xml(SafeArchives.read(library.localFile(asset), ref.href))
        val paragraphs = xml.getElementsByTagNameNS("*", "p")
        val body = (0 until paragraphs.length).joinToString("\n") { paragraphs.item(it).textContent }
        require(body.isNotBlank()) { "此章节没有可读正文" }
        if (body.length > 512_000) throw NativeChapterTooLong()
        val raw = NativeTextChapter(ref, body, version, total)
        parsed.put(cacheKey, raw)
        return purify(raw, scope)
    }

    companion object {
        private val heading = Regex("^\\s*(第[零〇一二三四五六七八九十百千万两0-9]+[章节卷回部].{0,60}|序章|前言|楔子|后记|尾声|Chapter\\s+\\d+.{0,60})\\s*$", RegexOption.IGNORE_CASE)
        fun parseTxt(text: String, revision: String): List<NativeTextChapter> {
            // Keep legacy cN hrefs and the original converter's section boundary for old progress.
            val sections = mutableListOf<Pair<String, String>>()
            var title = "正文"
            var escapedSize = 0
            val buffer = StringBuilder()
            fun flush() { if (buffer.isNotEmpty()) { sections += title to buffer.toString(); buffer.clear(); escapedSize = 0 } }
            text.lineSequence().forEach { line ->
                if (heading.matches(line)) { flush(); title = line.trim() }
                buffer.append(line).append('\n')
                escapedSize += line.sumOf { when (it) { '&' -> 5; '<', '>' -> 4; '"' -> 6; else -> 1 } } + 8
                if (escapedSize >= 48_000) { flush(); title = "$title · 续" }
            }
            flush()
            require(sections.any { it.second.isNotBlank() }) { "TXT 没有可读正文" }
            val readable = sections.withIndex().filter { it.value.second.isNotBlank() }
            val chunks = readable.flatMap { indexed ->
                val (name, body) = indexed.value
                val legacyHref = "c${indexed.index}.xhtml"
                buildList {
                    var start = 0; var part = 0
                    while (start < body.length) {
                        val end = safeTextOffset(body, (start + 48_000).coerceAtMost(body.length))
                        val suffix = if (part == 0) "" else "-part$part"
                        val ref = NativeChapterRef("c${indexed.index}$suffix", if (part == 0) name else "$name · 续 $part", 0, "c${indexed.index}$suffix.xhtml")
                        add(NativeTextChapter(ref, body.substring(start, end), revision, 0, legacyHref, start, body.length))
                        start = end; part++
                    }
                }
            }
            return chunks.mapIndexed { ordinal, chapter -> chapter.copy(ref = chapter.ref.copy(ordinal = ordinal, rowOffset = ordinal), total = chunks.size) }
        }
    }
}

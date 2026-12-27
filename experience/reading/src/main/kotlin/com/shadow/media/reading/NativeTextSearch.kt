package com.shadow.media.reading

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import com.shadow.media.library.SearchText

internal data class NativeSearchEntry(
    val assetId: String,
    val ref: NativeChapterRef,
    val load: suspend () -> NativeTextChapter,
)

/** Half-open boundary in the purified chapter, before display script conversion. */
internal data class NativeSearchBoundary(
    val chapterId: String,
    val version: String,
    val rulesRevision: Int,
    val textHash: String,
    val position: Pair<Int, Int>,
) {
    fun accepts(content: NativeTextChapter): Boolean {
        if (version != content.version || rulesRevision != content.rulesRevision) return false
        if (content.ref.ordinal == position.first || content.ref.id == chapterId) {
            return content.ref.id == chapterId && content.ref.ordinal == position.first && textHash == content.textHash
        }
        return true
    }
}

internal fun NativeTextChapter.searchBoundary(displayOffset: Int) = NativeSearchBoundary(
    ref.id, version, rulesRevision, textHash, ref.ordinal to canonicalOffset(displayOffset),
)

internal data class NativeMentionQuery(
    val boundary: NativeSearchBoundary,
    val endExclusive: Int,
    val original: String,
    val displayed: String,
)

internal fun NativeTextChapter.mentionQuery(anchor: Int, focus: Int): NativeMentionQuery? {
    val start = minOf(anchor, focus)
    val end = maxOf(anchor, focus)
    if (start >= end || safeTextOffset(text, start) != start || safeTextOffset(text, end) != end) return null
    val boundary = searchBoundary(start)
    val stop = canonicalOffset(end, end = true)
    val original = (projection?.original ?: text).substring(boundary.position.second, stop)
    return if (original.isBlank()) null else NativeMentionQuery(boundary, stop, original, text.substring(start, end))
}

/** Results retain a short preview and a character locator, never an entire chapter. */
internal data class NativeSearchHit(val assetId: String, val title: String, val locator: String, val preview: String)
internal data class NativeSearchResult(
    val hits: List<NativeSearchHit> = emptyList(),
    val scanned: Int = 0,
    val total: Int = 0,
    val skipped: Int = 0,
    val complete: Boolean = false,
    val limited: Boolean = false,
    val uncovered: Int = 0,
    val overLimit: Int = 0,
)

internal data class NativeSearchResume(val chapter: String, val hash: String, val offset: Int)

internal fun searchNativeText(
    entries: List<NativeSearchEntry>, query: String, limit: Int = 200,
    before: Pair<Int, Int>? = null, current: NativeSearchBoundary? = null,
    aliases: List<String> = emptyList(), distinctContexts: Boolean = false,
    confirmed: ReaderAnnotations? = null,
    pairIndex: OfflinePairIndex? = null, work: String = "", resume: NativeSearchResume? = null,
) = flow {
    require(limit > 0)
    require(before == null || current == null || before == current.position)
    val terms = (listOf(query) + aliases).map { SearchText.fold(it.trim()) }
        .filter { it.isNotEmpty() }.distinct().sortedByDescending { it.length }
    val contexts = if (distinctContexts) hashSetOf<String>() else null
    val hits = mutableListOf<NativeSearchHit>()
    val seen = hashSetOf<Triple<String, Int, Int>>()
    var scanned = 0
    var skipped = 0
    var uncovered = 0
    var overLimit = 0
    val ordered = if (before == null) entries else entries.filter { it.ref.ordinal <= before.first }.sortedByDescending { it.ref.ordinal }
    val selected = if (resume == null) ordered else {
        require(before == null)
        val index = ordered.indexOfFirst { it.ref.id == resume.chapter }
        require(index >= 0) { "章节已变化，请重新搜索" }
        ordered.drop(index)
    }
    val byOrdinal by lazy(LazyThreadSafetyMode.NONE) { selected.associateBy { it.ref.ordinal } }
    val overlap = (terms.firstOrNull()?.length ?: 1) - 1
    if (terms.isNotEmpty()) for (entry in selected) {
        currentCoroutineContext().ensureActive()
        val previousHits = hits.size
        val content = try {
            entry.load().also {
                require(it.ref.id == entry.ref.id && it.ref.ordinal == entry.ref.ordinal && current?.accepts(it) != false)
            }
        }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: NativeChapterTooLong) { overLimit++; null }
        catch (_: Exception) { skipped++; null }
        if (resume != null && entry.ref.id == resume.chapter)
            require(content?.textHash == resume.hash) { "检索正文已更新，请重新搜索" }
        if (content != null) {
            val canonical = content.projection?.original ?: content.text
            val cut = before?.takeIf { entry.ref.ordinal == it.first }?.let { safeTextOffset(canonical, it.second) }
            val upper = cut ?: canonical.length
            // Only a split of the same original TXT chapter may supply the right overlap.
            val next = if (overlap <= 0 || content.legacyHref == null || upper < canonical.length ||
                content.legacyStart + (content.originalText ?: canonical).length >= content.legacyLength) null
            else try {
                byOrdinal[content.ref.ordinal + 1]?.takeIf { it.assetId == entry.assetId }?.let { it.load() }?.takeIf {
                    current?.accepts(it) != false && content.contiguousWith(it)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
            val tail = next?.let { chapter ->
                val original = chapter.projection?.original ?: chapter.text
                val confirmedEnd = if (confirmed == null) original.length
                    else confirmed.covered(chapter).firstOrNull { it.first == 0 }?.let { it.last + 1 } ?: 0
                val cutoff = before?.takeIf { it.first == chapter.ref.ordinal }?.second ?: original.length
                original.take(safeTextOffset(original, minOf(overlap, confirmedEnd, cutoff)))
            }.orEmpty()
            val verified = confirmed?.covered(content) ?: listOf(0 until upper)
            if (verified.isEmpty()) uncovered++
            for (range in if (before == null) verified else verified.asReversed()) {
                val lower = range.first
                val ceiling = minOf(upper, range.last + 1)
                if (lower >= ceiling || lower < 0 || ceiling > canonical.length ||
                    safeTextOffset(canonical, lower) != lower || safeTextOffset(canonical, ceiling) != ceiling) continue
                val body = canonical.substring(lower, ceiling)
                val searchable = if (ceiling == canonical.length && tail.isNotEmpty()) body + tail else body
                if (pairIndex?.mayMatch(work, content, lower, searchable, terms) == false) continue
                val folded = SearchText.fold(searchable)
                var cursor = when {
                    before != null -> folded.lastIndex
                    resume != null && resume.chapter == content.ref.id -> {
                        require(resume.offset in canonical.indices && safeTextOffset(canonical, resume.offset) == resume.offset)
                        (resume.offset + Character.charCount(canonical.codePointAt(resume.offset)) - lower).coerceAtLeast(0)
                    }
                    else -> 0
                }
                while (cursor in folded.indices) {
                    currentCoroutineContext().ensureActive()
                    // The longest term wins at a shared start, independent of traversal direction.
                    val (index, term) = when {
                        before == null -> folded.findAnyOf(terms, cursor, ignoreCase = true)
                        else -> folded.findLastAnyOf(terms, cursor, ignoreCase = true)
                    } ?: break
                    cursor = if (before == null) index + Character.charCount(folded.codePointAt(index))
                        else if (index == 0) -1 else safeTextOffset(folded, index - 1)
                    if (safeTextOffset(searchable, index) != index || safeTextOffset(searchable, index + term.length) != index + term.length) continue
                    val match = lower + index
                    if (match >= ceiling) continue
                    if (!seen.add(Triple(content.ref.id, match, match + term.length))) continue
                    val start = safeTextOffset(searchable, (index - 20).coerceAtLeast(0))
                    val end = safeTextOffset(searchable, (start + 120).coerceAtMost(searchable.length))
                    val preview = searchable.substring(start, end)
                    if (contexts != null && !contexts.add(preview)) continue
                    // The quote inside the locator is part of the result too. Clip it before serialization.
                    val stop = match + term.length
                    val locator = content.canonicalLocator(match, ceiling).put("selection_end", minOf(stop, ceiling))
                    if (stop > ceiling && next != null) {
                        val right = stop - ceiling
                        val continuation = next.canonicalLocator(0, right).put("selection_end", right)
                        if (confirmed != null || before != null) {
                            continuation.put("search_before", right).put("title", "第 ${next.ref.ordinal + 1} 项")
                        }
                        locator.put("continued_match", continuation)
                    }
                    if (cut != null || confirmed != null) locator.put("search_before", ceiling)
                    if (confirmed != null) locator.put("search_after", lower)
                    val label = if (confirmed != null || before != null) "第 ${entry.ref.ordinal + 1} 项" else entry.ref.title
                    if (confirmed != null || before != null) locator.put("title", label)
                    hits += NativeSearchHit(entry.assetId, label, locator.toString(), preview)
                    if (hits.size == limit) {
                        emit(NativeSearchResult(hits.toList(), scanned + 1, selected.size, skipped, complete = true, limited = true,
                            uncovered = uncovered, overLimit = overLimit))
                        return@flow
                    }
                }
            }
        }
        scanned++
        if (scanned % 10 == 0 || hits.size != previousHits)
            emit(NativeSearchResult(hits.toList(), scanned, selected.size, skipped, uncovered = uncovered, overLimit = overLimit))
    }
    emit(NativeSearchResult(hits.toList(), scanned, selected.size, skipped, complete = true, uncovered = uncovered, overLimit = overLimit))
}.flowOn(Dispatchers.Default)

internal fun NativeTextChapter.contiguousWith(next: NativeTextChapter) =
    legacyHref != null && legacyHref == next.legacyHref && legacyLength == next.legacyLength &&
        ref.ordinal + 1 == next.ref.ordinal && version == next.version && rulesRevision == next.rulesRevision &&
        legacyStart + (originalText ?: text).length == next.legacyStart &&
        (originalText ?: text).lastOrNull()?.isWhitespace() == false &&
        (next.originalText ?: next.text).firstOrNull()?.isWhitespace() == false

internal fun earlierMentions(entries: List<NativeSearchEntry>, query: NativeMentionQuery, thisChapter: Boolean) =
    searchNativeText(
        if (thisChapter) entries.filter { it.ref.id == query.boundary.chapterId } else entries,
        query.original, limit = 3, before = query.boundary.position, current = query.boundary,
        aliases = listOf(query.displayed), distinctContexts = true,
    )

internal const val NATIVE_CONTENTS_PAGE_SIZE = 100
internal fun nativeContentsOffset(ordinal: Int, total: Int): Int =
    ordinal.coerceIn(0, (total - 1).coerceAtLeast(0)) / NATIVE_CONTENTS_PAGE_SIZE * NATIVE_CONTENTS_PAGE_SIZE

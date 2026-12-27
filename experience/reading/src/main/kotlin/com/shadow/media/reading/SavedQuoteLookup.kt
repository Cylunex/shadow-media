package com.shadow.media.reading

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.shadow.media.database.ContentAnnotationEntity
import com.shadow.media.library.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.UUID

private data class QuoteMatch(val asset: String, val chapter: String, val locator: String,
    val preview: String, val original: Boolean)

/** Candidate offsets always address the current purified original. Matching never edits the old note. */
@Composable
fun SavedQuoteLookup(repository: NovelRepository, scope: String, work: String, note: ContentAnnotationEntity) {
    var open by remember(scope, work, note.id, note.locatorJson) { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("在本机重新核对原句") }
    if (!open) return

    key(scope, work, note.id, note.locatorJson) {
        val context = LocalContext.current
        val library = remember { LibraryRepository(context) }
        val jobs = rememberCoroutineScope()
        val locator = remember { runCatching { JSONObject(note.locatorJson) }.getOrElse { JSONObject() } }
        val anchor = locator.optJSONObject("native_text")
        val version = anchor?.optString("version_id").orEmpty()
        val quote = locator.optString("original_quote", note.note)
        var nearby by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(true) }
        var status by remember { mutableStateOf("") }
        var matches by remember(nearby) { mutableStateOf<List<QuoteMatch>>(emptyList()) }
        var selected by remember(nearby) { mutableStateOf<QuoteMatch?>(null) }
        LaunchedEffect(nearby) {
            busy = true
            try {
                val found = withContext(Dispatchers.IO) {
                    val pub = requireNotNull(repository.dao.publication(note.assetId))
                    require(pub.scope == scope && pub.workId == work && pub.versionId == version && quote.isNotBlank())
                    val id = requireNotNull(anchor).getString("chapter_id")
                    val row = requireNotNull(NovelPublicationMap(JSONObject(pub.mappingJson)).chapter(id))
                    val ordinal = row.novelRowOffset()
                    val source = NativeTextSource(library, repository)
                    val entries = source.searchEntries(requireNotNull(library.dao.asset(note.assetId)), pub)
                        .filter { it.ref.id == id || nearby && kotlin.math.abs(it.ref.rowOffset - ordinal) == 1 }
                        .sortedBy { it.ref.id != id }
                    val result = mutableListOf<QuoteMatch>()
                    for (entry in entries) {
                        ensureActive()
                        val chapter = try { entry.load() }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { continue }
                        if (chapter.rulesWarning.isNotBlank() || chapter.version != version || chapter.ref.id != entry.ref.id) continue
                        val text = chapter.text
                        val start = anchor.getInt("offset")
                        val exact = entry.ref.id == id && anchor.optString("text_hash") == chapter.textHash &&
                            locator.optInt("selection_end") == start + quote.length && text.startsWith(quote, start)
                        var at = if (exact) start else text.indexOf(quote)
                        while (at >= 0 && result.size < 20) {
                            val end = at + quote.length
                            if (safeTextOffset(text, at) == at && safeTextOffset(text, end) == end) {
                                val target = chapter.canonicalLocator(at).put("selection_end", end).put("original_quote", quote)
                                val preview = text.substring(safeTextOffset(text, at - 20), safeTextOffset(text, end + 20))
                                result += QuoteMatch(entry.assetId, chapter.ref.title, target.toString(), preview, exact)
                            }
                            if (exact) return@withContext result
                            at = text.indexOf(quote, at + Character.charCount(text.codePointAt(at)))
                        }
                    }
                    result
                }
                matches = found
                status = when {
                    found.isEmpty() -> "可查缓存中没有完全相同的原句，原摘录已保留"
                    found.first().original -> "原位置与原句一致"
                    found.size == 1 -> "找到一处相同原句，请核对上下文"
                    else -> "有多处相同原句，请手动选择。最多显示 20 处。"
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status = "缓存或原文位置不可用，原摘录已保留" }
            finally { busy = false }
        }
        AlertDialog(onDismissRequest = { open = false }, title = { Text("核对本版原文") }, text = {
            Column {
                if (busy) LinearProgressIndicator() else Text(status)
                LazyColumn(Modifier.heightIn(max = 340.dp)) {
                    items(matches) { match ->
                        Text(match.chapter)
                        Text(match.preview)
                        TextButton(enabled = !busy, onClick = { selected = match }) { Text("只读核对") }
                    }
                }
                if (!nearby && matches.none { it.original }) TextButton(enabled = !busy, onClick = { nearby = true }) {
                    Text("同时查目录前后各一项")
                }
            }
        }, confirmButton = { TextButton(onClick = { open = false }) { Text("关闭") } })
        selected?.let { match ->
            CachedRevisitDialog(repository, match.asset, match.locator, scope, work, version, onDismiss = { selected = null },
                canContinue = false, navigation = { enabled ->
                    if (!match.original) TextButton(enabled = enabled && !busy, onClick = {
                        if (busy) return@TextButton
                        busy = true
                        jobs.launch {
                            try {
                                val target = repository.revisitCached(scope, work, version, match.asset, match.locator)
                                val point = JSONObject(match.locator)
                                val chapter = NativeTextSource(library, repository).chapter(target.prepared.asset,
                                    target.publication, point.getString("href"))
                                chapter.revisitSelection(point)
                                library.dao.putAnnotation(note.copy(id = UUID.randomUUID().toString(),
                                    assetId = target.prepared.asset.id, locatorJson = match.locator, createdAt = System.currentTimeMillis()))
                                status = "已另存新位置，原摘录未改动"
                                selected = null
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { status = "位置已变化，未另存"; selected = null }
                            finally { busy = false }
                        }
                    }) { Text("确认另存新位置") }
                })
        }
    }
}

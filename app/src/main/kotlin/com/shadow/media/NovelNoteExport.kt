package com.shadow.media

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.shadow.media.database.ContentAnnotationEntity
import com.shadow.media.library.LibraryRepository
import com.shadow.media.library.NovelPublicationMap
import com.shadow.media.library.NovelRepository
import com.shadow.media.library.novelRowOffset
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.*
import org.json.JSONObject

private const val NOTE_LIMIT = 8 * 1024 * 1024
private data class NoteDraft(val source: Uri?, val markdown: String, val difference: String, val summary: String)
private data class NoteLine(val work: String, val title: String, val version: String, val chapter: Int,
    val offset: Int, val note: ContentAnnotationEntity, val markdown: String)

private fun literal(value: String) = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    .replace("\r\n", "\n").replace('\r', '\n').replace("\n", "<br>")
    .map { if (it in "\\[]|*_~`") "\\$it" else it.toString() }.joinToString("")

private suspend fun noteMarkdown(repository: NovelRepository, scope: String,
    notes: List<ContentAnnotationEntity>, titles: Map<String, String>): String {
    val rows = mutableListOf<NoteLine>()
    val zone = ZoneId.systemDefault()
    var bytes = 0
    for ((asset, group) in notes.groupBy { it.assetId }) {
        currentCoroutineContext().ensureActive()
        val pub = requireNotNull(repository.dao.publication(asset)?.takeIf { it.scope == scope }) { "书库已变化，请重新打开摘录" }
        val mapping = NovelPublicationMap(JSONObject(pub.mappingJson))
        val chapters = mapping.chapters.associateBy { it.getString("id") }
        val title = titles[asset].orEmpty().ifBlank { "未命名作品" }
        for (note in group) {
            val locator = JSONObject(note.locatorJson)
            val native = locator.optJSONObject("native_text")
            val chapter = native?.optString("chapter_id")?.let(chapters::get) ?: mapping.chapterForHref(locator.optString("href"))
            val ordinal = chapter?.novelRowOffset() ?: Int.MAX_VALUE
            val offset = native?.optInt("offset", -1) ?: -1
            val quote = locator.opt("original_quote") as? String ?: ""
            val annotation = if (quote == note.note) "" else note.note
            val date = Instant.ofEpochMilli(note.createdAt).atZone(zone).toLocalDate()
            val uri = Uri.Builder().scheme("shadowmedia").authority("saved").appendPath("quote").appendPath(note.id).build()
            val link = if (uri.localMediaLink() != null) "[只读回看]($uri)" else "无本机链接"
            val where = chapter?.optString("title").orEmpty().ifBlank { "位置待核对" } +
                if (offset < 0) "" else " · $offset"
            val line = "| ${literal(title)} | ${literal(pub.versionId)} | ${literal(where)} | ${literal(quote)} | ${literal(annotation)} | $date | $link |"
            bytes += line.toByteArray().size + 1
            require(bytes < NOTE_LIMIT) { "摘录较多，请按作品或关键词分批导出" }
            rows += NoteLine(pub.workId, title, pub.versionId, ordinal, offset, note, line)
        }
    }
    return buildString {
        appendLine("## 本机阅读摘录")
        appendLine()
        appendLine("| 作品 | 版本 | 章节及原文偏移 | 原句 | 批注或显示文本 | 日期 | 本机链接 |")
        appendLine("| --- | --- | --- | --- | --- | --- | --- |")
        rows.sortedWith(compareBy({ it.title }, { it.work }, { it.version }, { it.chapter }, { it.offset },
            { it.note.createdAt }, { it.note.id })).forEach { appendLine(it.markdown) }
    }
}

private fun mergeNotes(source: Uri?, original: String, body: String, tag: String): NoteDraft {
    val prefix = "<!-- shadow-media:begin "
    val end = "<!-- shadow-media:end -->"
    val updated = prefix + tag + " " + LibraryRepository.digest(body) + " -->\n" + body + end
    val start = original.indexOf(prefix)
    if (!original.contains("<!-- shadow-media")) {
        return NoteDraft(source, original + (if (original.isEmpty()) "" else "\n\n") + updated + "\n",
            body.take(1200), "将新增摘录区，保留已有文字")
    }
    val finish = original.indexOf(end)
    require(start >= 0 && finish > start && start == original.lastIndexOf(prefix) && finish == original.lastIndexOf(end) &&
        original.split("<!-- shadow-media").size == 3) { "摘录区标记损坏或重复，已停止合并" }
    val line = original.substring(start, finish).substringBefore('\n')
    val match = requireNotNull(Regex("""<!-- shadow-media:begin ([a-f0-9]{64}) ([a-f0-9]{64}) -->""").matchEntire(line)) {
        "无法识别摘录区，已停止合并"
    }
    require(match.groupValues[1] == tag) { "所属账号或作品范围不同，请另存为新文档" }
    val previous = original.substring(start + line.length + 1, finish)
    val edited = LibraryRepository.digest(previous) != match.groupValues[2]
    val old = previous.lines().toSet()
    val fresh = body.lines().toSet()
    val removed = old - fresh
    val added = fresh - old
    val preview = (removed.take(5).map { "− " + it.take(240) } + added.take(5).map { "+ " + it.take(240) }).joinToString("\n")
    val warning = if (edited) "摘录区内有手写改动，新副本会替换这部分内容。原文件保留。\n" else ""
    return NoteDraft(source, original.replaceRange(start, finish + end.length, updated), preview,
        warning + "摘录区减少 ${removed.size} 行，增加 ${added.size} 行。区外文字保留。")
}

/** Uses a new SAF document for every export. The input document is never opened for writing. */
@Composable internal fun NovelNoteExport(repository: NovelRepository, scope: String, work: String?,
    notes: List<ContentAnnotationEntity>, titles: Map<String, String>, filtered: Boolean) = key(scope, work) {
    val resolver = LocalContext.current.contentResolver
    val jobs = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<NoteDraft?>(null) }
    var message by remember { mutableStateOf("") }
    fun prepare(uri: Uri?) {
        if (busy || notes.isEmpty()) return
        busy = true
        jobs.launch {
            try {
                draft = withContext(Dispatchers.IO) {
                    val original = if (uri == null) "" else requireNotNull(resolver.openInputStream(uri)).use { input ->
                        val buffer = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(8192)
                        while (true) {
                            ensureActive()
                            val n = input.read(chunk)
                            if (n < 0) break
                            require(buffer.size() + n <= NOTE_LIMIT) { "请选择 8 MiB 以内的 Markdown 文档" }
                            buffer.write(chunk, 0, n)
                        }
                        buffer.toByteArray().decodeToString(throwOnInvalidSequence = true)
                    }
                    val body = noteMarkdown(repository, scope, notes, titles)
                    val tag = LibraryRepository.digest(com.shadow.media.model.scopedContentId(scope, work.orEmpty(),
                        if (filtered) "filtered" else "all"))
                    mergeNotes(uri, original, body, tag).also { require(it.markdown.toByteArray().size <= NOTE_LIMIT) { "文档过大，请分批导出" } }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: "无法合并摘录" }
            finally { busy = false }
        }
    }
    val select = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) prepare(it) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val snapshot = draft
        draft = null
        if (uri != null && snapshot != null && !busy) {
            busy = true
            jobs.launch {
                try {
                    withContext(Dispatchers.IO) {
                        require(uri != snapshot.source) { "请选择新文件" }
                        requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(snapshot.markdown.toByteArray()) }
                    }
                    message = "已另存为 Markdown 副本"
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { message = "未确认写入完成，请检查新副本" }
                finally { busy = false }
            }
        }
    }
    Row {
        TextButton(enabled = !busy && notes.isNotEmpty(), onClick = { prepare(null) }) { Text("导出 ${notes.size} 条") }
        if (!filtered) TextButton(enabled = !busy && notes.isNotEmpty(),
            onClick = { select.launch(arrayOf("text/*", "application/octet-stream")) }) { Text("合并到 Markdown 副本") }
    }
    if (busy) LinearProgressIndicator()
    if (message.isNotEmpty()) Text(message)
    draft?.let { preview ->
        AlertDialog(onDismissRequest = { draft = null }, title = { Text("确认导出本机摘录") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(preview.summary)
                Text("包含所选原句、批注、位置和本机回看链接。以下仅预览部分内容。")
                Text(preview.difference)
            } },
            confirmButton = { TextButton(onClick = { create.launch("阅读摘录.md") }) { Text("另存副本") } },
            dismissButton = { TextButton(onClick = { draft = null }) { Text("取消") } })
    }
}

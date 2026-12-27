package com.shadow.media.reading

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import com.shadow.media.database.NovelPublicationEntity
import com.shadow.media.library.LibraryRepository
import com.shadow.media.library.LibraryResources
import com.shadow.media.library.NovelRepository
import com.shadow.media.library.novelId
import com.shadow.media.library.novelObjects
import com.shadow.media.library.novelStrings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Offsets are always in the purified original, independent of display script or page breaks. */
internal class ReaderAnnotations(context: Context, book: String) {
    private val prefs = context.getSharedPreferences("reader_marks_v1", Context.MODE_PRIVATE)
    private val scope = LibraryRepository.digest(book)
    private fun key(chapter: NativeTextChapter) = LibraryRepository.digest(listOf(scope, chapter.version,
        chapter.ref.id, chapter.textHash, chapter.rulesRevision).joinToString("\u0000"))

    private fun ranges(id: String) = prefs.getStringSet(id, null).orEmpty().mapNotNull {
        val start = it.substringBefore(':').toIntOrNull() ?: return@mapNotNull null
        val end = it.substringAfter(':').toIntOrNull() ?: return@mapNotNull null
        if (start >= 0 && end > start) start until end else null
    }.sortedBy { it.first }

    fun covered(chapter: NativeTextChapter): List<IntRange> {
        val key = key(chapter)
        return mergeRanges(ranges("read.$key") + ranges("listen.$key"))
    }

    fun heard(chapter: NativeTextChapter, span: IntRange) = ranges("listen." + key(chapter)).any {
        it.first <= span.first && it.last >= span.last
    }

    fun recordListening(chapter: NativeTextChapter, span: IntRange) =
        updateRanges("listen." + key(chapter), span, true)

    fun cover(chapter: NativeTextChapter, span: IntRange, read: Boolean) =
        updateRanges("read." + key(chapter), span, read)

    private fun updateRanges(id: String, span: IntRange, read: Boolean) {
        val intervals = if (read) ranges(id) + listOf(span) else ranges(id).flatMap {
            listOf(it.first..minOf(it.last, span.first - 1), maxOf(it.first, span.last + 1)..it.last)
        }
        prefs.edit { putStringSet(id, mergeRanges(intervals).mapTo(mutableSetOf()) { "${it.first}:${it.last + 1}" }) }
    }

    private fun mergeRanges(intervals: List<IntRange>): List<IntRange> {
        val merged = mutableListOf<IntRange>()
        for (part in intervals.filterNot { it.isEmpty() }.sortedBy { it.first }) {
            val last = merged.lastOrNull()
            if (last != null && part.first <= last.last + 1) merged[merged.lastIndex] = last.first..maxOf(last.last, part.last)
            else merged.add(part)
        }
        return merged
    }

    fun voice(chapter: NativeTextChapter, span: IntRange, name: String?) {
        val id = "voice." + key(chapter)
        val values = prefs.getStringSet(id, null).orEmpty().filterNot { value ->
            val start = value.substringBefore(':').toIntOrNull() ?: return@filterNot true
            val end = value.substringAfter(':').substringBefore(':').toIntOrNull() ?: return@filterNot true
            span.first < end && start <= span.last
        }.toMutableSet()
        if (name != null) values.add("${span.first}:${span.last + 1}:$name")
        prefs.edit { putStringSet(id, values) }
    }

    fun voices(chapter: NativeTextChapter): List<Pair<IntRange, String>> =
        prefs.getStringSet("voice." + key(chapter), null).orEmpty().mapNotNull {
            val fields = it.split(':', limit = 3)
            if (fields.size != 3) return@mapNotNull null
            val start = fields[0].toIntOrNull() ?: return@mapNotNull null
            val end = fields[1].toIntOrNull() ?: return@mapNotNull null
            if (start < 0 || end <= start || end > chapter.text.length ||
                safeTextOffset(chapter.text, start) != start || safeTextOffset(chapter.text, end) != end) null
            else (start until end) to fields[2]
        }.sortedBy { it.first.first }

    fun words(global: Boolean) = prefs.getStringSet(if (global) "global" else "words.$scope", null).orEmpty()
    fun toggle(word: String, global: Boolean) {
        val existing = words(global)
        prefs.edit {
            putStringSet(if (global) "global" else "words.$scope", if (word in existing) existing - word else existing + word)
        }
    }
}

internal val dialoguePattern = Regex("“[^”\\n]+”|「[^」\\n]+」|『[^』\\n]+』|\"[^\"\\n]+\"")

internal fun SpeechSentences.voicedChunks(offset: Int, manual: List<Pair<IntRange, String>>, dialogue: Boolean) = sequence {
    val quotes = if (dialogue) dialoguePattern.findAll(text).map { it.range }.toList() else emptyList()
    var quote = 0
    var role = 0
    for (chunk in chunks(offset)) {
        var start = chunk.first
        while (start <= chunk.last) {
            while (quote < quotes.size && quotes[quote].last < start) quote++
            while (role < manual.size && manual[role].first.last < start) role++
            val assigned = manual.getOrNull(role)
            val spoken = quotes.getOrNull(quote)
            var end = chunk.last + 1
            fun bound(range: IntRange) { end = minOf(end, if (range.first > start) range.first else range.last + 1) }
            assigned?.first?.let(::bound)
            spoken?.let(::bound)
            val name = when {
                assigned != null && start in assigned.first -> assigned.second
                spoken != null && start in spoken -> ""
                else -> null
            }
            yield((start until end) to name)
            start = end
        }
    }
}

@Composable internal fun ReaderSelectionOptions(book: String, chapter: NativeTextChapter, selection: NativeMentionQuery,
    repository: NovelRepository, publication: NovelPublicationEntity?,
    close: () -> Unit, refresh: () -> Unit) {
    val context = LocalContext.current
    val marks = remember(book) { ReaderAnnotations(context, book) }
    val speech by ReaderNarrationService.state.collectAsState()
    val span = selection.boundary.position.second until selection.endExclusive
    val word = selection.displayed
    AlertDialog(onDismissRequest = close, title = { Text("选文设置") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(word.take(100))
            TextButton(onClick = { marks.cover(chapter, span, true); refresh(); close() }) { Text("标为已读（仅此选区）") }
            TextButton(onClick = { marks.cover(chapter, span, false); refresh(); close() }) { Text("撤销此段已读") }
            if (publication != null && !LibraryResources.offlineOnly && chapter.rulesWarning.isBlank()) {
                key(book, publication.scope, selection) {
                    OnlineSelectionActions(repository, publication, chapter, selection, marks.heard(chapter, span))
                }
            }
            if (word.length <= 48 && '\n' !in word) for (global in listOf(false, true)) {
                val action = if (word in marks.words(global)) "取消" else "添加"
                TextButton(onClick = { marks.toggle(word, global); refresh(); close() }) {
                    Text(action + (if (global) "全局" else "本书") + "关键词分色")
                }
            }
            Text("为本次选中的原文指定音色，下次朗读生效")
            TextButton(onClick = { marks.voice(chapter, span, null); close() }) { Text("取消指定") }
            if (speech.voices.isEmpty()) Text("可在朗读面板刷新本机离线音色")
            speech.voices.forEach { (name, language) ->
                TextButton(onClick = { marks.voice(chapter, span, name); close() }) { Text("$language · $name") }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("关闭") } })
}

@Composable private fun OnlineSelectionActions(repository: NovelRepository, pub: NovelPublicationEntity,
    chapter: NativeTextChapter, selection: NativeMentionQuery, heard: Boolean) {
    val jobs = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var page by remember { mutableStateOf<JSONObject?>(null) }
    var range by remember { mutableStateOf("confirmed") }
    var direction by remember { mutableStateOf("reverse") }
    var aliases by remember { mutableStateOf(false) }
    var person by remember { mutableStateOf<String?>(null) }
    var people by remember { mutableStateOf<JSONObject?>(null) }
    var existingPerson by remember { mutableStateOf("") }
    var groups by remember { mutableStateOf<JSONObject?>(null) }
    var recap by remember { mutableStateOf<JSONObject?>(null) }
    var features by remember { mutableStateOf<JSONObject?>(null) }
    var verifiedFragment by remember { mutableStateOf<String?>(null) }
    fun resetQuery() { page = null; groups = null; status = ""; person = null; people = null }
    fun perform(block: suspend () -> String) {
        if (busy) return
        busy = true
        jobs.launch {
            try {
                check(pub.versionId == chapter.version && selection.boundary.accepts(chapter))
                status = block()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { status = e.message ?: "在线操作未完成" }
            finally { busy = false }
        }
    }
    fun search(cursor: JSONObject?) = perform {
        if (cursor == null) page = null
        groups = null
        val result = repository.evidence.search(pub.scope, pub.workId, pub.versionId, chapter.ref.id,
            chapter.textHash, selection.boundary.position.second, selection.original, cursor, direction, range, aliases, person)
        page = result
        "已查 ${result.optInt("checked")} · 未知 ${result.optInt("unknown")} · 不可用 ${result.optInt("unavailable")}" +
            " · 超限 ${result.optInt("over_limit")} · 规则回退 ${result.optInt("rule_fallback")}" +
            if (result.optBoolean("truncated")) " · 未查完" else ""
    }
    fun shelf(after: JSONObject?) = perform {
        page = null
        if (after == null) groups = null
        val result = repository.evidence.shelf(pub.scope, selection.original, after)
        groups = result
        "书架已确认范围 · 已查 ${result.optInt("checked")} · 不可用 ${result.optInt("unavailable")}"
    }
    fun addName(id: String?, otherVersion: Boolean = false) = perform {
        val saved = repository.evidence.alias(pub.scope, pub.workId, pub.versionId, chapter.ref.id,
            chapter.textHash, selection.boundary.position.second, selection.original, id, otherVersion)
        resetQuery()
        existingPerson = ""
        aliases = true
        person = saved
        "称呼已保存，检索时仍按所选范围核对"
    }
    fun verifyFragment(row: JSONObject, version: String) = perform {
        val text = repository.evidence.cachedText(pub.scope, version, row.getString("chapter_id"))
            ?: error("当前章节没有可用缓存，未请求补抓")
        val match = row.novelId("match") ?: row.getString("quote")
        val start = if (row.has("offset")) row.getInt("offset") else row.getInt("start")
        val stop = row.getInt("end")
        val before = row.novelId("before").orEmpty()
        val after = row.novelId("after").orEmpty()
        val left = start - before.length
        val right = stop + after.length
        check(LibraryRepository.digest(text) == row.getString("text_hash") && start >= before.length &&
            stop in start..text.length && right in stop..text.length && stop - start == match.length &&
            listOf(left, start, stop, right).all { safeTextOffset(text, it) == it } &&
            text.substring(left, right) == before + match + after) { "缓存原文已变化，请重新检索" }
        // Preserve the clipped result. Never fill holes with text from the full chapter.
        verifiedFragment = before + "【" + match + "】" + after
        "已核对缓存原文"
    }
    verifiedFragment?.let { fragment ->
        AlertDialog(onDismissRequest = { verifiedFragment = null }, title = { Text("只读核对原文") },
            text = { Text(fragment, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { verifiedFragment = null }) { Text("返回") } })
    }
    val caps = features
    if (caps == null) {
        TextButton(enabled = !busy, onClick = { perform {
            val connection = repository.connection(pub.scope)
            val available = repository.discover(connection).getJSONObject("capabilities")
            check(repository.connection(pub.scope) == connection)
            require(listOf("read_intervals_v1", "reading_recap_v1", "evidence_search_v1", "library_evidence_search_v1")
                .any { available.optBoolean(it) }) { "当前服务未提供在线选文功能" }
            features = available
            ""
        } }) { Text(if (busy) "正在读取服务能力" else "查看在线检索与读听选项") }
        if (status.isNotBlank()) Text(status)
        return
    }
    Text("下列操作仅在点击后连接当前 Novel 服务。撤销本机已读不会撤销服务端记录。", style = MaterialTheme.typography.bodySmall)
    if (caps.optBoolean("read_intervals_v1")) TextButton(enabled = !busy, onClick = { perform {
        repository.evidence.confirm(pub.scope, pub.workId, pub.versionId, chapter.ref.id, chapter.textHash,
            selection.boundary.position.second, selection.endExclusive)
        "服务端已确认选区读过"
    } }) { Text("仅提交此选区的已读范围") }
    if (heard && caps.optBoolean("read_intervals_v1")) TextButton(enabled = !busy, onClick = { perform {
        repository.evidence.confirm(pub.scope, pub.workId, pub.versionId, chapter.ref.id, chapter.textHash,
            selection.boundary.position.second, selection.endExclusive, listening = true)
        "服务端已确认此选区的听读记录"
    } }) { Text("仅提交此选区已播完的听读范围") }
    if (caps.optBoolean("reading_recap_v1")) TextButton(enabled = !busy, onClick = { perform {
        recap = null
        val result = repository.evidence.recap(pub.scope, pub.workId)
        when (result.optString("state")) {
            "ready" -> {
                recap = result
                if (result.optBoolean("truncated")) "已确认范围的部分片段" else "仅回顾在线进度前已确认的读听片段"
            }
            "unavailable" -> "原文暂不可核对"
            else -> "在线进度附近还没有可核对的片段"
        }
    } }) { Text("回顾已确认的读听片段") }
    recap?.let { result ->
        for (piece in result.novelObjects("passages") + result.novelObjects("excerpts")) {
            val quote = piece.novelId("quote") ?: continue
            if (piece.optInt("start", -1) >= 0 && piece.optInt("end") - piece.optInt("start") == quote.length)
                TextButton(enabled = !busy && caps.optBoolean("excerpt_ranges_v1"), onClick = {
                    verifyFragment(piece, piece.optString("version_id"))
                }) { Text(quote, style = MaterialTheme.typography.bodyMedium) }
        }
        TextButton(onClick = { recap = null }) { Text("收起回顾") }
    }
    if (selection.original.length <= 200) {
        if (caps.optBoolean("evidence_search_v1")) {
            Row {
                listOf("confirmed" to "已确认", "before" to "前文", "all" to "全书").forEach { (mode, label) ->
                    TextButton(enabled = !busy && range != mode, onClick = {
                        resetQuery(); range = mode; direction = if (mode == "all") "forward" else "reverse"
                    }) { Text(if (range == mode) "✓ $label" else label) }
                }
            }
            Row {
                if (caps.optBoolean("evidence_direction_v1")) TextButton(enabled = !busy, onClick = {
                    resetQuery(); direction = if (direction == "reverse") "forward" else "reverse"
                }) { Text(if (direction == "reverse") "逆序" else "正序") }
                if (caps.optBoolean("evidence_aliases_v1")) TextButton(enabled = !busy, onClick = { resetQuery(); aliases = !aliases }) {
                    Text(if (aliases) "含人物称呼" else "只查原词")
                }
            }
            TextButton(enabled = !busy, onClick = { search(null) }) {
                Text(when (range) {
                    "before" -> "发送选词，查本版选区前的全文"
                    "all" -> "发送选词，查全书（含未读）"
                    else -> "发送选词，查本版已确认读听范围"
                })
            }
            page?.let { result ->
                if (result.optBoolean("needs_selection")) {
                    Text("称呼对应多人，请选择")
                    for (candidate in result.novelObjects("candidates")) {
                        val id = candidate.novelId("person_id") ?: continue
                        TextButton(enabled = !busy, onClick = { person = id; search(null) }) {
                            Text(candidate.novelStrings("terms").joinToString("、") + " · " + id.take(6))
                        }
                    }
                    return@let
                }
                val rows = result.novelObjects("items")
                if (rows.isEmpty()) Text("本次范围没有匹配")
                for (row in rows) TextButton(enabled = !busy && caps.optBoolean("excerpt_ranges_v1"),
                    onClick = { verifyFragment(row, pub.versionId) }) {
                    Text(row.optString("before") + row.optString("match") + row.optString("after"))
                }
                result.optJSONObject("continuation")?.let { cursor ->
                    TextButton(enabled = !busy, onClick = { search(cursor) }) { Text("下一批") }
                }
            }
        }
        if (caps.optBoolean("library_evidence_search_v1"))
            TextButton(enabled = !busy, onClick = { shelf(null) }) { Text("发送选词，查在线书架已确认读听范围") }
        groups?.let { result ->
            for (group in result.novelObjects("groups")) {
                Text(group.optString("title"), style = MaterialTheme.typography.titleSmall)
                for (row in group.novelObjects("items")) TextButton(enabled = !busy && caps.optBoolean("excerpt_ranges_v1"),
                    onClick = { verifyFragment(row, row.optString("version_id")) }) {
                    Text(row.optString("before") + row.optString("match") + row.optString("after"))
                }
            }
            if (result.novelObjects("groups").isEmpty()) Text("本批没有匹配")
            result.optJSONObject("next_after")?.let { next ->
                TextButton(enabled = !busy, onClick = { shelf(next) }) { Text("继续查书架") }
            }
        }
        if (caps.optBoolean("evidence_aliases_v1")) TextButton(enabled = !busy, onClick = { perform {
            val result = repository.evidence.people(pub.scope, pub.workId, pub.versionId, chapter.ref.id,
                chapter.textHash, selection.boundary.position.second)
            people = result
            if (result.optBoolean("incomplete")) "部分称呼缺少可核对的原文" else "仅列出已确认范围内的称呼"
        } }) { Text("选择人物并记录此称呼") }
        people?.let { result ->
            TextButton(enabled = !busy, onClick = { addName(null) }) { Text("提交选词和区间，创建新人物") }
            if (caps.optBoolean("work_person_ids_v1")) {
                OutlinedTextField(existingPerson, { existingPerson = it.trim().take(128) }, enabled = !busy,
                    label = { Text("同一作品其他版本的人物编号") }, singleLine = true)
                TextButton(enabled = !busy && existingPerson.isNotBlank(), onClick = { addName(existingPerson, true) }) {
                    Text("复用编号，以当前版本原文核对称呼")
                }
            }
            for (row in result.novelObjects("people")) {
                val id = row.novelId("person_id") ?: continue
                androidx.compose.foundation.text.selection.SelectionContainer { Text(id) }
                TextButton(enabled = !busy, onClick = { addName(id) }) {
                    Text("添加到 " + row.novelObjects("aliases").mapNotNull { it.novelId("term") }
                        .distinct().joinToString("、") + " · " + id.take(6))
                }
            }
        }
    }
    if (busy) LinearProgressIndicator()
    if (status.isNotBlank()) Text(status)
}

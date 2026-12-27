package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.shadow.media.library.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun NovelNoteChecks(repository: NovelRepository, scope: String, work: String, id: String,
    locator: JSONObject, versions: List<String>) {
    val original = locator.optJSONObject("native_text")?.novelId("version_id") ?: return
    val quote = locator.novelId("original_quote") ?: return
    var open by remember(scope, id, locator) { mutableStateOf(false) }
    TextButton(onClick = { open = true }) { Text("核对在线摘录与修订") }
    if (!open) return
    val jobs = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var matches by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var preview by remember { mutableStateOf("") }
    var history by remember { mutableStateOf<JSONObject?>(null) }
    var restore by remember { mutableStateOf<JSONObject?>(null) }
    var current by remember { mutableStateOf<JSONObject?>(null) }
    var draft by remember { mutableStateOf("") }
    var dirty by remember { mutableStateOf(false) }
    val api = repository.evidence
    fun perform(action: suspend () -> String) {
        if (busy) return
        busy = true
        message = ""
        jobs.launch {
            try { message = action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = e.message ?: "未能核对，已保留本机记录" }
            finally { busy = false }
        }
    }
    fun load(offset: Int) = perform {
        val previous = history
        val result = api.noteHistory(scope, id, offset)
        if (offset > 0 && (previous == null || previous.optLong("head") != result.getLong("head") ||
                previous.optDouble("expected_updated_at") != result.getDouble("expected_updated_at"))) {
            history = null
            error("笔记已变化，请从最新修订重新查看")
        }
        history = result
        if (result.getDouble("expected_updated_at") == 0.0) "在线笔记已删除"
        else if (result.novelObjects("items").isEmpty()) "尚无历史修订" else "以下是在线历史修订"
    }
    AlertDialog(onDismissRequest = { open = false }, title = { Text("核对在线摘录") },
        confirmButton = { TextButton(onClick = { open = false }) { Text("关闭") } },
        text = {
            Column {
                if (busy) LinearProgressIndicator()
                if (message.isNotBlank()) Text(message)
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { Text(quote); Text("查找只读缓存，不会移动书签或更新进度。") }
                    item {
                        TextButton(enabled = !busy, onClick = { perform {
                            val live = api.currentNote(scope, work, id, locator)
                            if (!dirty) draft = live.optString("text")
                            current = live
                            if (dirty) "草稿保留，请对照最新批注再保存" else "已核对原句和位置"
                        } }) { Text("读取在线批注") }
                        current?.let { note ->
                            Text(if (note.optJSONObject("excerpt")?.optString("status") == "verified")
                                "原文已核实" else "服务端尚未核实原文")
                            Text("在线批注 · " + note.optString("text").ifEmpty { "空" })
                            OutlinedTextField(draft, {
                                if (it.length <= 4000) { draft = it; dirty = it != note.optString("text") }
                            }, enabled = !busy, label = { Text("编辑批注，原句不变") })
                            TextButton(enabled = !busy && dirty, onClick = { perform {
                                val result = api.annotate(scope, work, id, locator, note, draft)
                                current = result
                                history = null
                                draft = result.optString("text")
                                dirty = false
                                "批注已保存"
                            } }) { Text("保存到在线账号") }
                            if (note.optJSONObject("excerpt")?.optString("status") == "pending") {
                                TextButton(enabled = !busy && !dirty, onClick = { perform {
                                    api.verifyNote(scope, id, note.getDouble("updated_at"))
                                    current = null
                                    history = null
                                    "服务端已核实原句，请重新读取批注"
                                } }) { Text("重新核对待验证原句") }
                            }
                        }
                    }
                    items((listOf(original) + versions).distinct()) { version ->
                        TextButton(enabled = !busy, onClick = { perform {
                            matches = emptyList()
                            preview = ""
                            val result = api.locate(scope, id, version)
                            if (result.optString("action") !in setOf("preview", "choose")) "未能定位，保留原位置"
                            else {
                                matches = result.novelObjects("items").filter {
                                    it.novelId("version_id") == version && it.novelId("quote") == quote &&
                                        it.optInt("start", -1) >= 0 && it.optInt("end") - it.optInt("start") == quote.length
                                }
                                when {
                                    matches.isEmpty() -> "与本机原句不一致，保留原位置"
                                    result.optBoolean("truncated") -> "仅列出部分位置，请选择"
                                    matches.size > 1 -> "原句重复，请选择位置"
                                    else -> "找到原句，可预览上下文"
                                }
                            }
                        } }) { Text(if (version == original) "核对原版位置" else "在版本 ${version.take(12)} 中查找") }
                    }
                    items(matches) { row ->
                        TextButton(enabled = !busy, onClick = { perform {
                            preview = ""
                            val text = api.cachedText(scope, row.getString("version_id"), row.getString("chapter_id"))
                                ?: error("服务端无此缓存，原位置保持不变")
                            val a = row.getInt("start")
                            val b = row.getInt("end")
                            check(LibraryRepository.digest(text) == row.getString("text_hash") && b <= text.length &&
                                text.substring(a, b) == quote) { "原文已变化，请重新定位" }
                            val left = text.offsetByCodePoints(a, -minOf(80, text.codePointCount(0, a)))
                            val right = text.offsetByCodePoints(b, minOf(80, text.codePointCount(b, text.length)))
                            preview = text.substring(left, a) + "【" + quote + "】" + text.substring(b, right)
                            "只读预览"
                        } }) { Text("预览原文 · ${row.optInt("start")}–${row.optInt("end")}") }
                    }
                    if (preview.isNotBlank()) item { Text(preview) }
                    item { TextButton(enabled = !busy, onClick = { load(0) }) { Text("读取最新修订与历史") } }
                    history?.let { page ->
                        items(page.novelObjects("items")) { row ->
                            val snapshot = row.optJSONObject("snapshot") ?: return@items
                            Text("修订 ${row.optLong("id")} · ${row.optString("action")}")
                            snapshot.optJSONObject("excerpt")?.novelId("quote")?.let { Text(it) }
                            snapshot.novelId("text")?.let { Text(it) }
                            if (snapshot.novelId("work_id") == work) {
                                TextButton(enabled = !busy && !dirty, onClick = { restore = row }) { Text("恢复这次修订…") }
                            }
                        }
                        val next = page.optInt("next_offset", -1)
                        if (next > 0) item { TextButton(enabled = !busy, onClick = { load(next) }) { Text("更早修订") } }
                    }
                }
            }
        })
    restore?.let { row ->
        val page = history ?: return@let
        AlertDialog(onDismissRequest = { restore = null }, title = { Text("恢复线上修订 ${row.optLong("id")}？") },
            text = { Text("这将替换或还原在线笔记。本机摘录和阅读位置保持不变。") },
            confirmButton = { TextButton(enabled = !busy, onClick = {
                restore = null
                perform {
                    history = null
                    current = null
                    matches = emptyList()
                    preview = ""
                    api.restore(scope, id, work, page, row)
                    "在线笔记已恢复"
                }
            }) { Text("确认恢复") } },
            dismissButton = { TextButton(onClick = { restore = null }) { Text("取消") } })
    }
}

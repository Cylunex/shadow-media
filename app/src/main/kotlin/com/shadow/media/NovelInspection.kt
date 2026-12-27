package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.shadow.media.library.*
import org.json.JSONArray
import org.json.JSONObject

private val healthLabels = mapOf("missing" to "未找到", "unregistered" to "未登记", "duplicates" to "重复文件",
    "missing_cover" to "缺封面", "metadata_conflict" to "资料冲突", "catalog_anomaly" to "目录异常",
    "unchecked" to "尚未核对", "changed" to "文件已变化")

private fun scannable(path: String) = path.length in 1..2048 && path.none { it == '\\' || it == ':' || it.isISOControl() } &&
    path.split('/').none { it.isBlank() || it == "." || it == ".." } && !path.endsWith("/")

@Composable internal fun NovelInspection(repository: NovelRepository, connection: CatalogConnection) {
    val task = rememberNovelTask()
    var kind by remember { mutableStateOf("") }
    var page by remember { mutableStateOf<JSONObject?>(null) }
    var offset by remember { mutableIntStateOf(0) }
    var pending by remember { mutableStateOf<String?>(null) }
    var scan by remember { mutableStateOf(false) }
    val position = rememberLazyListState()
    fun load(section: String, start: Int = 0) = task.run {
        task.message = null
        page = null
        pending = null
        kind = section
        scan = false
        repository.requireConnected(connection)
        val manifest = repository.discover(connection)
        val caps = manifest.getJSONObject("capabilities")
        repository.requireConnected(connection)
        val query = listOf("offset" to start.toString(), "limit" to "20")
        val result = when (section) {
            "health" -> {
                check(caps.optBoolean("library_health_v1")) { "服务尚未支持书库检查" }
                scan = caps.optBoolean("scoped_scan_v1")
                repository.live(connection, listOf("library", "health"), listOf("limit" to "100"))
            }
            "detached" -> {
                check(caps.optBoolean("detached_records_v1")) { "服务尚未提供未匹配资料" }
                repository.live(connection, listOf("me", "detached-records"), query)
            }
            else -> {
                check(caps.optBoolean("discovery_evidence_v1") &&
                    manifest.optJSONObject("links")?.novelId("source_health")?.endsWith("/api/v1/city/source-health") == true) {
                    "服务尚未提供分环境书源状态"
                }
                repository.live(connection, listOf("city", "source-health"), query)
            }
        }
        repository.requireConnected(connection)
        offset = start
        page = result
        position.scrollToItem(0)
    }
    pending?.let { path ->
        AlertDialog(onDismissRequest = { pending = null }, title = { Text("重新扫描这个文件？") },
            text = { Text("只向当前 Novel 服务提交所选路径。扫描可能更新文件登记和目录。\n$path") },
            confirmButton = { TextButton(enabled = !task.busy, onClick = {
                pending = null
                task.run {
                    task.message = null
                    require(scannable(path))
                    repository.requireFeature(connection, "scoped_scan_v1")
                    val receipt = repository.mutate(connection, listOf("library", "scan", "scopes"), "POST",
                        JSONObject().put("paths", JSONArray().put(path)))
                    repository.requireConnected(connection)
                    page = null
                    task.message = "扫描 ${receipt.getInt("scanned")} · 导入 ${receipt.getInt("imported")} · 更新 ${receipt.getInt("updated")} · 错误 ${receipt.getInt("errors")}。请重新核对书库。"
                }
            }) { Text("确认扫描") } }, dismissButton = { TextButton(onClick = { pending = null }) { Text("取消") } })
    }
    LazyColumn(state = position, contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Text("只查看当前服务的记录。查看书源状态不会发起站点探测。")
            TextButton(enabled = !task.busy, onClick = { load("health") }) { Text("只读核对书库文件") }
            TextButton(enabled = !task.busy, onClick = { load("sources") }) { Text("书源状态与运行环境") }
            TextButton(enabled = !task.busy, onClick = { load("detached") }) { Text("未匹配的个人资料") }
            NovelTaskStatus(task)
        }
        val result = page ?: return@LazyColumn
        if (kind == "health") {
            val counts = result.optJSONObject("counts") ?: return@LazyColumn
            val details = result.optJSONObject("items") ?: return@LazyColumn
            item {
                Text("检查文件 ${result.optInt("files")} 个")
                if (result.optBoolean("truncated")) Text("各类仅展示前 ${result.optInt("limit_per_kind")} 条")
            }
            for ((code, label) in healthLabels) {
                item { Text("$label · ${counts.optInt(code)}", style = MaterialTheme.typography.titleMedium) }
                items(details.novelObjects(code)) { row ->
                    val file = row.novelId("file")
                    Text(file ?: row.novelId("root") ?: row.novelStrings("files").joinToString("\n"))
                    row.novelId("reason")?.let { Text(it) }
                    if (scan && file != null && scannable(file) && code in setOf("changed", "unregistered", "catalog_anomaly")) {
                        TextButton(enabled = !task.busy, onClick = { pending = file }) { Text("仅扫描该文件…") }
                    }
                }
            }
        } else {
            val rows = result.novelObjects("items")
            if (rows.isEmpty()) item { Text("当前没有记录") }
            items(rows) { row ->
                Card { Column(Modifier.fillMaxWidth().padding(12.dp)) {
                    if (kind == "detached") {
                        Text(when (row.optString("reason")) {
                            "missing" -> "未找到作品"
                            "ambiguous" -> "匹配到多个作品"
                            "conflict" -> "个人资料冲突"
                            else -> "尚未匹配"
                        })
                        var reveal by remember(row) { mutableStateOf(false) }
                        TextButton(onClick = { reveal = !reveal }) { Text(if (reveal) "收起" else "查看个人资料，可能含剧透") }
                        if (reveal) Text(row.optJSONObject("record")?.toString(2).orEmpty())
                    } else {
                        Text(row.optString("name") + " · " + (row.novelId("site_key") ?: "未核实站点"))
                        Text("环境 ${row.optString("environment")} · 规则 ${row.optInt("revision")}")
                        if (!row.optBoolean("enabled")) Text("已停用")
                        if (row.optBoolean("discovery_only")) Text("仅提供发现信息")
                        val stages = row.optJSONObject("stages")
                        for ((stage, title) in listOf("search" to "搜索", "detail" to "详情", "toc" to "目录", "chapter" to "正文")) {
                            val detail = stages?.optJSONObject(stage) ?: continue
                            val state = when (detail.optString("state")) {
                                "passed" -> "有可用结果"
                                "empty" -> "返回空结果"
                                "restricted" -> "访问受限"
                                "failed" -> "请求失败"
                                "unsupported" -> "不支持"
                                else -> "未核实"
                            }
                            Text(listOfNotNull(title, state, detail.novelId("reason")).joinToString(" · "))
                        }
                    }
                } }
            }
            item {
                Row {
                    if (offset > 0) TextButton(onClick = { load(kind, (offset - 20).coerceAtLeast(0)) }) { Text("上一页") }
                    val next = result.optInt("next_offset", -1)
                    if (next > offset) TextButton(onClick = { load(kind, next) }) { Text("下一页") }
                }
            }
        }
    }
}

package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import com.shadow.media.library.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal suspend fun NovelRepository.requireConnected(connection: CatalogConnection) {
    currentCoroutineContext().ensureActive()
    check(!LibraryResources.offlineOnly && this.connection(novelScope(connection)) == connection) { "连接已更换，请返回重试" }
}

internal suspend fun NovelRepository.requireFeature(connection: CatalogConnection, feature: String) {
    requireConnected(connection)
    val manifest = discover(connection)
    requireConnected(connection)
    check(manifest.getJSONObject("capabilities").opt(feature) == true) { "当前服务暂不提供这项功能" }
}

@Composable internal fun NovelFollowInterval(repository: NovelRepository, connection: CatalogConnection,
    binding: String, enabled: Boolean) {
    var show by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    TextButton(enabled = enabled, onClick = { show = true }) { Text("设置追更间隔") }
    if (result.isNotEmpty()) Text(result)
    if (!show) return
    val task = rememberNovelTask()
    var value by remember { mutableStateOf("3600") }
    val seconds = value.toIntOrNull()
    AlertDialog(onDismissRequest = { show = false }, title = { Text("追更间隔") },
        text = {
            Column {
                Text("输入 300 至 604800 秒，输入 0 恢复自动排程。")
                OutlinedTextField(value, { value = it.filter(Char::isDigit).take(6) }, enabled = !task.busy, singleLine = true)
                NovelTaskStatus(task)
            }
        },
        confirmButton = { TextButton(enabled = enabled && !task.busy && seconds != null &&
            (seconds == 0 || seconds in 300..604800), onClick = { task.run {
            val interval = requireNotNull(seconds)
            repository.requireFeature(connection, "follow_schedule_v1")
            val saved = repository.mutate(connection, listOf("bindings", binding, "schedule"), "PUT",
                JSONObject().put("interval_seconds", interval))
            repository.requireConnected(connection)
            check(saved.getInt("interval_seconds") == interval)
            val due = java.text.DateFormat.getDateTimeInstance().format(java.util.Date((saved.getDouble("next_due") * 1000).toLong()))
            result = (if (interval == 0) "已恢复自动排程" else "每 $interval 秒检查") + " · 下次预计 $due"
            show = false
        } }) { Text("保存") } },
        dismissButton = { TextButton(onClick = { show = false }) { Text("取消") } })
}

@Composable internal fun NovelTocReview(repository: NovelRepository, connection: CatalogConnection, work: String,
    version: String, enabled: Boolean, open: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    TextButton(enabled = enabled, onClick = { show = true }) { Text("预演分章") }
    if (!show) return
    val task = rememberNovelTask()
    var review by remember { mutableStateOf<JSONObject?>(null) }
    fun request(rule: String) = JSONObject().put("version_id", version).put("rule", rule)
    fun preview(rule: String) = task.run {
        review = null
        repository.requireFeature(connection, "custom_toc_v1")
        val report = repository.liveToc(connection, work, request(rule))
        repository.requireConnected(connection)
        check(report.getString("version_id") == version && report.getString("rule") == rule &&
            report.getString("preview_token").matches(Regex("[0-9a-f]{64}"))) { "目录预演已变化" }
        review = report
    }
    val page = review
    val allowed = page != null && page.opt("can_apply") == true && page.optJSONArray("references") != null &&
        page.novelObjects("references").all { it.optString("status") == "exact" }
    AlertDialog(onDismissRequest = { show = false }, title = { Text("单书分章预演") },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text("确认后会切换在线版本并迁移可定位的阅读记录。原离线文件保留。")
                    TextButton(enabled = !task.busy, onClick = { preview("numeric-v1") }) { Text("识别数字标题") }
                    TextButton(enabled = !task.busy, onClick = { preview("builtin") }) { Text("预演恢复内置目录") }
                    NovelTaskStatus(task)
                }
                if (page != null) {
                    items(listOf("current", "proposed")) { side ->
                        val part = page.optJSONObject(side) ?: return@items
                        Text((if (side == "current") "当前" else "预演") + " · ${part.optInt("count")} 章")
                        for (sample in part.novelObjects("sample")) Text("${sample.optInt("ordinal") + 1}  ${sample.optString("title")}")
                    }
                    item { Text(if (allowed) "定位已核对" else "无法安全应用，保留当前目录") }
                    items(page.novelObjects("references")) { ref ->
                        Text(ref.optString("kind") + " · " + if (ref.optString("status") == "exact")
                            "可定位到第 ${ref.optInt("ordinal") + 1} 章" else "待核对 " + ref.optString("reason"))
                    }
                }
            }
        }, confirmButton = { TextButton(enabled = enabled && allowed && !task.busy, onClick = { task.run {
            val report = requireNotNull(page)
            review = null
            repository.requireFeature(connection, "custom_toc_v1")
            val result = repository.mutate(connection, listOf("works", work, "toc-apply"), "POST",
                request(report.getString("rule")).put("preview_token", report.getString("preview_token")))
            repository.requireConnected(connection)
            val applied = requireNotNull(result.novelId("applied_version_id"))
            show = false
            open(applied)
        } }) { Text("确认应用并查看新目录") } },
        dismissButton = { TextButton(onClick = { show = false }) { Text("取消") } })
}

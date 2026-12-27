package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.shadow.media.library.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date

private fun JSONObject.observationDate(key: String): String {
    val seconds = optDouble(key)
    return if (seconds.isFinite() && seconds > 0)
        DateFormat.getDateInstance().format(Date((seconds * 1000).toLong())) else "未知"
}

private fun latestForumMetrics(rows: List<JSONObject>): List<JSONObject> {
    val seen = mutableSetOf<List<String>>()
    return rows.sortedByDescending { it.optDouble("observed_at", 0.0) }.filter { row ->
        val thread = row.optJSONObject("thread") ?: return@filter true
        val identity = listOf(thread.novelId("site"), thread.novelId("board"), thread.novelId("tid"),
            row.novelId("metric")).filterNotNull()
        identity.size != 4 || seen.add(identity + row.novelId("scale").orEmpty())
    }
}

@Composable
internal fun NovelEvidenceCharts(repository: NovelRepository, connection: CatalogConnection, provider: String?,
    onWork: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    TextButton(onClick = { show = true }) { Text("榜单依据") }
    if (!show) return
    var mode by remember { mutableStateOf(if (provider != null) "coverage" else "history") }
    var offset by remember { mutableIntStateOf(0) }
    var work by remember { mutableStateOf<JSONObject?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var caps by remember { mutableStateOf<JSONObject?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val choices = listOfNotNull(if (provider != null) "coverage" to "跨榜覆盖" else null,
        "history" to "历史", "trend" to "近期", "cross" to "跨站", "favorites" to "收藏",
        "engagement" to "互动", "cold" to "冷门")
    LaunchedEffect(retry) {
        failure = null
        try {
            val features = repository.discover(connection).getJSONObject("capabilities")
            if (mode == "coverage" && !features.optBoolean("ranking_coverage_v1")) mode = "history"
            caps = features
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failure = e.message ?: "无法读取服务能力" }
    }
    AlertDialog(onDismissRequest = { if (work != null) work = null else show = false },
        title = { Text(work?.optString("title") ?: "榜单依据", maxLines = 2) },
        confirmButton = { TextButton(onClick = { show = false }) { Text("关闭") } },
        dismissButton = { if (work != null) TextButton(onClick = { work = null }) { Text("返回榜单") } },
        text = {
            Column {
                failure?.let { Text(it); TextButton(onClick = { retry++ }) { Text("重试") } }
                val features = caps ?: return@Column
                if (work == null) LazyRow {
                    items(choices) { (key, name) ->
                        val available = features.optBoolean(if (key == "coverage") "ranking_coverage_v1" else "discovery_evidence_v1")
                        TextButton(enabled = available && mode != key, onClick = { mode = key; offset = 0 }) {
                            Text(if (mode == key) "✓ $name" else name)
                        }
                    }
                }
                val target = work?.novelId("id")
                val verified = features.optBoolean("verified_site_filter_v1")
                key(mode, offset, target, features) {
                    var result by remember { mutableStateOf<JSONObject?>(null) }
                    var problem by remember { mutableStateOf<String?>(null) }
                    LaunchedEffect(Unit) {
                        try {
                            fun current() = check(!LibraryResources.offlineOnly &&
                                repository.connection(novelScope(connection)) == connection) { "连接已变化" }
                            current()
                            val params = listOf("days" to "180") + if (verified) listOf("verified_only" to "true") else emptyList()
                            val response = when {
                                mode == "coverage" && provider != null && features.optBoolean("ranking_coverage_v1") ->
                                    repository.live(connection, listOf("providers", provider, "ranking-coverage"))
                                !features.optBoolean("discovery_evidence_v1") -> error("当前服务未提供榜单依据")
                                target != null -> repository.live(connection, listOf("works", target, "signals"), params)
                                else -> repository.live(connection, listOf("city", "selection"), params +
                                    listOf("mode" to mode, "view" to "city", "offset" to offset.toString(),
                                        "limit" to "20", "include_tiers" to "false")).also {
                                        if (verified) check(it.getJSONObject("chart").opt("verified_only") == true) {
                                            "未能确认榜单站点筛选范围"
                                        }
                                    }
                            }
                            ensureActive()
                            current()
                            result = response
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { problem = e.message ?: "暂时无法取得榜单" }
                    }
                    val page = result
                    when {
                        problem != null -> { Text(problem.orEmpty()); TextButton(onClick = { retry++ }) { Text("重试") } }
                        page == null -> LinearProgressIndicator()
                        mode == "coverage" -> CoverageRows(page)
                        target != null -> SignalRows(page, verified) { show = false; onWork(target) }
                        else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            item {
                                val chart = page.optJSONObject("chart")
                                Text(if (chart?.optBoolean("verified_only") == true) "仅核实站点" else "站点未统一核实")
                                if (chart != null) Text("观测期 ${chart.observationDate("first_at")} 至 ${chart.observationDate("last_at")} · 统计于 ${chart.observationDate("as_of")}")
                                Text("共 ${page.optInt("total")} 部")
                            }
                            val rows = page.novelObjects("items")
                            items(rows) { row ->
                                Card(enabled = row.novelId("id") != null, onClick = { work = row }) {
                                    Column(Modifier.fillMaxWidth().padding(10.dp)) {
                                        Text(row.optString("title"))
                                        Text(row.optString("reason"), style = MaterialTheme.typography.bodySmall)
                                    }
                                }
                            }
                            item {
                                Row {
                                    if (offset > 0) TextButton(onClick = { offset = (offset - 20).coerceAtLeast(0) }) { Text("上一页") }
                                    if (rows.isNotEmpty() && offset + rows.size < page.optInt("total"))
                                        TextButton(onClick = { offset += rows.size }) { Text("下一页") }
                                }
                            }
                        }
                    }
                }
            }
        })
}

@Composable private fun CoverageRows(page: JSONObject) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("${page.optInt("slots")} 个榜位 · ${page.optInt("unique_entries")} 条去重记录 · ${page.optInt("linked_works")} 部已关联作品") }
        items(page.novelObjects("boards")) { row ->
            Text(row.optString("name") + " · " + (NOVEL_RANKING_PERIODS[row.optString("period")] ?: "榜期未知"))
            Text("采到 ${row.optInt("count")} 项 · ${row.observationDate("fetched_at")}")
            if (row.optString("rank_basis") == "first_page_order") Text("仅首页顺序")
            if (row.optBoolean("sampling_interrupted")) Text("采样中断")
        }
    }
}

@Composable private fun SignalRows(page: JSONObject, verified: Boolean, open: () -> Unit) {
    val rows = remember(page) { latestForumMetrics(page.novelObjects("metrics")) }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            TextButton(onClick = open) { Text("作品详情") }
            Text("近 180 天 · 已核实 ${page.optInt("verified_sites")} 站 · 口径未知 ${page.optInt("unmatched")} 条")
            if (!verified) Text("旧服务未提供统一站点筛选，以下仅展示各来源记录。")
        }
        items(rows) { row ->
            val board = row.optJSONObject("board")
            val trend = row.optJSONObject("trend")
            val name = when (val metric = row.optString("metric")) {
                "reads" -> "阅读"; "replies" -> "回复"; "favorites" -> "收藏"; "likes" -> "点赞"
                "rank" -> if (board?.optString("rank_basis") == "first_page_order") "首页顺序" else "排名"
                "heat" -> "热度"; else -> metric
            }
            HorizontalDivider()
            Text((row.novelId("site_key") ?: row.optString("source")) + " · " + row.observationDate("observed_at"))
            row.optJSONObject("thread")?.let { Text("版块 ${it.optString("board")} · 帖号 ${it.optString("tid")}") }
            row.novelId("poster")?.let { Text("发帖人 $it") }
            Text("$name ${row.optString("value")} · 样本 ${row.optInt("samples")}" +
                when (row.optInt("samples")) { 0, 1 -> " · 不足以比较"; in 2..9 -> " · 可信度低"; else -> "" })
            when {
                board?.optBoolean("sampling_interrupted") == true || trend?.optString("state") == "gap" -> Text("采样中断，暂无趋势")
                trend?.optString("state") == "compared" -> Text("较上次变化 ${trend.optString("delta")}")
                else -> Text("暂无可比变化")
            }
        }
    }
}

package com.shadow.media

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.shadow.media.library.*
import com.shadow.media.reading.NovelRevisitDialog
import java.time.YearMonth
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

internal val novelPersonalSections = mapOf("updates" to "追更动态", "calendar" to "阅读日历", "journal" to "阅读手记")

@Composable
internal fun NovelPersonalLinks(enabled: Boolean, onPage: (String) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(novelPersonalSections.entries.toList()) { (section, label) ->
            TextButton(enabled = enabled, onClick = { onPage(section) }) { Text(label) }
        }
    }
}

@Composable
internal fun NovelPersonalScreen(
    repository: NovelRepository, connection: CatalogConnection, section: String, work: String,
    onWork: (String) -> Unit, onRead: (String, String?, String?) -> Unit, onLocal: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var draft by rememberSaveable { mutableStateOf("") }
    var text by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf("all") }
    var month by rememberSaveable { mutableStateOf(YearMonth.now(ZoneOffset.ofHours(8)).toString()) }
    var day by rememberSaveable { mutableIntStateOf(0) }
    var offset by rememberSaveable { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var action by remember { mutableStateOf(false) }
    var revisit by remember { mutableStateOf<NovelRevisit?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val query = NovelPersonalQuery(section, work, text, filter, month, day)
    var page by remember(query, offset) { mutableStateOf<JSONObject?>(null) }
    var error by remember(query, offset) { mutableStateOf<String?>(null) }
    var loading by remember(query, offset) { mutableStateOf(true) }
    val label = when (section) {
        "updates" -> "搜索追更或书源"
        "journal" -> "搜索笔记或短评"
        else -> "书名、作者或章名"
    }

    fun runAction(block: suspend () -> Unit) {
        if (action) return
        action = true
        message = null
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = novelToolError(e) }
            finally { action = false }
        }
    }
    val checks = remember { mutableStateMapOf<String, String>() }
    val checking = remember { mutableStateMapOf<String, Boolean>() }
    fun checkUpdates(binding: String, activeJob: String?) {
        if (checking[binding] == true) return
        checking[binding] = true
        message = null
        scope.launch {
            try {
                val job = activeJob ?: checks[binding] ?: repository.mutate(connection,
                    listOf("bindings", binding, "refresh"), "POST").getString("job_id").also { checks[binding] = it }
                repository.sourceSearch.awaitJob(connection, job) { status ->
                    if (status.optString("state") in setOf("succeeded", "failed", "cancelled")) checks.remove(binding)
                }
                message = "已检查追更"
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (e is NovelApiException && e.status == 404) checks.remove(binding)
                message = novelToolError(e)
            } finally {
                checking.remove(binding)
                refresh++
            }
        }
    }

    var pendingExport by rememberSaveable { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        if (pendingExport && uri != null) runAction {
            repository.tools.exportJournal(connection, query) {
                requireNotNull(context.contentResolver.openOutputStream(uri, "wt")) { "文件无法写入" }
            }
            message = "已导出当前筛选的全部手记"
        }
        pendingExport = false
    }
    // Keep private records in memory only. Do not cache journal text, receipts or source failures on disk.
    LaunchedEffect(connection.id, query, offset, refresh) {
        loading = true
        error = null
        try {
            val result = repository.live(connection, query.path, query.parameters(offset))
            if (offset > 0 && offset >= query.pageTotal(result)) offset = 0 else page = result
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = novelToolError(e) }
        finally { loading = false }
    }
    var returning by remember { mutableStateOf(false) }
    LifecycleResumeEffect(connection.id) {
        if (returning) refresh++
        onPauseOrDispose { returning = !pendingExport }
    }
    val enabled = !action && !pendingExport
    fun submit() {
        val next = draft.trim()
        if (next == text && offset == 0) refresh++
        text = next
        offset = 0
        day = 0
        message = null
    }
    fun preview(row: JSONObject) = runAction {
        revisit = repository.revisit(connection, row, historical = section == "calendar")
    }
    revisit?.let { target ->
        NovelRevisitDialog(repository, target, { revisit = null }, {
            revisit = null
            onRead(target.publication.workId, null, null)
        })
    }

    val data = page
    val list = key(query, offset) { rememberLazyListState() }
    Column(Modifier.fillMaxSize()) {
        if (loading || action) LinearProgressIndicator(Modifier.fillMaxWidth())
        message?.let { Text(it, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium) }
        LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item(key = "search") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    data?.novelId("work_title")?.let { Text(it, style = MaterialTheme.typography.titleMedium) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            NovelSearchField(draft, { if (enabled) draft = it.take(200) }, enabled,
                                ::submit, label, onClear = { draft = ""; submit() })
                        }
                        IconButton(enabled = enabled && !loading, onClick = { refresh++ }) {
                            Icon(Icons.Rounded.Refresh, "刷新" + novelPersonalSections.getValue(section))
                        }
                    }
                    if (section != "calendar") {
                        val options = if (section == "updates") listOf("all" to "全部", "new" to "有新章", "issues" to "需处理")
                        else listOf("all" to "全部", "notes" to "笔记", "bookmarks" to "书签",
                            "reviews" to "短评", "like" to "喜欢", "dislike" to "不感兴趣")
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            items(options) { (kind, name) ->
                                val count = data?.optJSONObject("counts")?.optInt(kind)
                                FilterChip(filter == kind, enabled = enabled, onClick = {
                                    filter = kind
                                    offset = 0
                                    message = null
                                }, label = { Text(name + (count?.let { " $it" } ?: "")) })
                            }
                        }
                    }
                    if (section == "journal") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(enabled = enabled, onClick = onLocal) { Text("本机书签与摘录") }
                        TextButton(enabled = enabled && data != null && query.pageTotal(data) > 0, onClick = {
                            pendingExport = true
                            save.launch("reading-journal.md")
                        }) { Text("导出 Markdown") }
                    }
                }
            }
            error?.let { failure ->
                item { Text(failure, color = MaterialTheme.colorScheme.error) }
                item { OutlinedButton(enabled = !loading, onClick = { refresh++ }) { Text("重试") } }
            }
            if (section == "calendar") item(key = "calendar") {
                NovelCalendar(month, day, data, enabled, onMonth = {
                    month = it
                    day = 0
                    offset = 0
                }, onDay = {
                    day = if (it == day) 0 else it
                    offset = 0
                })
            }
            if (data != null) {
                when (section) {
                    "updates" -> items(data.novelObjects("items"), key = { "update:" + it.getString("work_id") }) { row ->
                        val binding = row.novelId("binding_id").orEmpty()
                        val active = row.novelId("active_job_id")?.takeIf { row.optString("status") in setOf("queued", "running") }
                        NovelUpdateCard(row, enabled, onWork, onRead, checking[binding] == true, active != null || binding in checks) {
                            checkUpdates(binding, active)
                        }
                    }
                    "calendar" -> items(data.novelObjects("items")) { row ->
                        NovelVisitCard(row, enabled, onWork, ::preview)
                    }
                    "journal" -> {
                        items(data.novelObjects("notes")) { row -> NovelJournalCard(row, enabled, onWork, ::preview) }
                        items(data.novelObjects("reactions")) { row -> NovelReactionCard(row, enabled, onWork) }
                    }
                }
                val total = query.pageTotal(data)
                val limit = data.optInt("limit", 30).coerceAtLeast(1)
                if (total == 0 && !loading) item {
                    Text(if (text.isNotBlank()) "没有找到相关记录" else when (section) {
                        "calendar" -> if (day == 0) "本月暂无阅读记录" else "当天暂无阅读记录"
                        "journal" -> "暂无符合条件的手记"
                        else -> when (filter) {
                            "new" -> "暂时没有新章节"
                            "issues" -> "目前没有需要处理的来源"
                            else -> "在书架作品的详情页开启追更后，可在这里查看动态。"
                        }
                    }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (offset > 0 || offset + limit < total) item {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        TextButton(enabled = enabled && offset > 0, onClick = { offset = (offset - limit).coerceAtLeast(0) }) { Text("上一页") }
                        Text("${offset / limit + 1} / ${(total - 1) / limit + 1}")
                        TextButton(enabled = enabled && offset + limit < total, onClick = { offset += limit }) { Text("下一页") }
                    }
                }
            }
        }
    }
}

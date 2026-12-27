@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import com.shadow.media.library.*
import com.shadow.media.reading.ReaderModalBottomSheet
import kotlinx.coroutines.*
import org.json.JSONObject

internal class NovelRankingPickerState(val sourcesOnly: Boolean = false, val initialPage: NovelRankingEntries? = null) {
    var query by mutableStateOf("")
        private set
    var loadedPage by mutableStateOf<NovelRankingEntries?>(null)
    val list = LazyListState()

    fun search(value: String) {
        if (value.trim() != query.trim()) {
            loadedPage = null
            list.requestScrollToItem(0)
        }
        query = value
    }
}

/** Native discovery only. Neither server page URLs nor external site pages are navigation targets. */
@Composable internal fun NovelRankingsScreen(repository: NovelRepository, connection: CatalogConnection, onWork: (String) -> Unit, onSearch: (String) -> Unit, onLogin: () -> Unit, onExplore: () -> Unit = {}, onEntry: (NovelRankingEntry) -> Unit = {},
    pickerState: MutableState<NovelRankingPickerState?> = remember(connection.id) { mutableStateOf(null) }) {
    val scope = rememberCoroutineScope()
    val preferences = androidx.compose.ui.platform.LocalContext.current.getSharedPreferences("novel_rankings_ui", 0)
    val saved = remember(connection.id) { runCatching { JSONObject(preferences.getString(connection.id, "{}") ?: "{}") }.getOrDefault(JSONObject()) }
    val snapshots = remember(connection.id) { mutableMapOf<NovelRankingSelection, NovelRankingPage>() }
    val positions = remember(connection.id) { mutableMapOf<NovelRankingSelection, Pair<Int, Int>>() }
    var provider by rememberSaveable(connection.id) { mutableStateOf(saved.optString("provider", "local")) }
    var kind by rememberSaveable(connection.id) { mutableStateOf(saved.optString("kind", "heat")) }
    var boardKey by rememberSaveable(connection.id) { mutableStateOf(saved.optString("key")) }
    var period by rememberSaveable(connection.id) { mutableStateOf(saved.optString("period", "total")) }
    var category by rememberSaveable(connection.id) { mutableStateOf(saved.optString("category")) }
    var picker by pickerState
    var index by remember(connection) { mutableStateOf<JSONObject?>(null) }
    var indexError by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var snapshot by remember(connection.id) { mutableStateOf<NovelRankingPage?>(null) }
    var loading by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var sourceEditor by remember { mutableStateOf(false) }
    var authenticationRequired by remember { mutableStateOf(false) }
    val boards = remember(index) { NovelRankingBoard.parse(index ?: JSONObject()) }
    val sourceEntries = remember(index) { index?.takeIf { it.has("source_entries") }?.let { NovelRankingEntries.from(it, index = true) } }
    val selection = NovelRankingSelection(provider, kind, boardKey, period, category).resolved(boards)
    LaunchedEffect(connection.id, selection, index) {
        if (index != null && (selection.local || selection.key.isNotBlank())) {
            val saved = JSONObject().put("provider", selection.provider).put("kind", selection.kind)
                .put("key", selection.key).put("period", selection.period).put("category", selection.category)
            preferences.edit { putString(connection.id, saved.toString()) }
        }
    }
    val listState = rememberSaveable(connection.id, selection, saver = androidx.compose.foundation.lazy.LazyListState.Saver) {
        androidx.compose.foundation.lazy.LazyListState(positions[selection]?.first ?: 0, positions[selection]?.second ?: 0)
    }
    DisposableEffect(selection, listState) { onDispose { positions[selection] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset } }
    SideEffect { snapshot?.let { snapshots[it.selection] = it } }
    val page = snapshot?.forSelection(selection)
    val external = boards.filter { it.providerId == provider }
    val editable = !LibraryResources.offlineOnly && page?.has("_cached_at") != true

    suspend fun fetch(selected: NovelRankingSelection, previous: JSONObject? = null): JSONObject {
        val offset = if (previous == null) 0 else previous.nextNovelOffset() ?: return previous
        val (path, query) = selected.request(offset)
        val next = repository.get(connection, path, query)
        if (previous != null && !sameNovelRankingSnapshot(previous, next, selected.local)) {
            val latest = fetch(selected)
            listState.scrollToItem(0)
            notice = "榜单已更新，已返回最新榜单开头"
            return latest
        }
        return next.mergeNovelPage(offset, previous?.novelObjects("items").orEmpty()) {
            if (selected.local) it.getJSONObject("work").getString("id") else it.getInt("index").toString()
        }
    }
    val pendingRefresh = remember(connection) { mutableStateMapOf<NovelRankingSelection, String>() }
    suspend fun refreshBoard(selected: NovelRankingSelection) {
        working = true
        try {
            var id = pendingRefresh[selected]
            var message: String? = null
            if (id == null) {
                val result = repository.mutate(connection, listOf("rankings", selected.provider, selected.key, "refresh"), "POST")
                id = result.novelId("job_id")
                message = result.novelId("message")
                if (id != null) pendingRefresh[selected] = id
            }
            if (id != null) {
                notice = "正在更新榜单，保留上次结果…"
                repository.sourceSearch.awaitJob(connection, id) { status ->
                    if (status.optString("state") in setOf("succeeded", "failed", "cancelled")) pendingRefresh.remove(selected)
                }
            }
            val current = fetch(selected)
            snapshot = NovelRankingPage(selected, current)
            notice = if (current.novelId("error") != null) null else message ?: "榜单已更新"
        } finally { working = false }
    }

    fun operation(block: suspend () -> Unit) {
        if (working || loading) return
        scope.launch {
            working = true; error = null
            try { block() }
            catch (e: NovelJobPendingException) { notice = e.message }
            catch (e: TimeoutCancellationException) { notice = "服务端仍在更新，稍后点刷新查看；已保留当前榜单" }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { authenticationRequired = e is NovelApiException && e.status == 401; error = e.message ?: "操作失败，请重试" }
            finally { working = false }
        }
    }
    LaunchedEffect(connection.id, reload) {
        try { index = repository.get(connection, listOf("rankings")); indexError = null }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { authenticationRequired = e is NovelApiException && e.status == 401; indexError = e.message ?: "榜单来源读取失败" }
    }
    LaunchedEffect(connection.id, selection, reload) {
        if (!selection.local && selection.key.isBlank()) {
            snapshot = null; loading = false
            error = if (index != null) "此来源已停用或没有可用榜单，请切换来源。" else null
            return@LaunchedEffect
        }
        snapshot = snapshots[selection]; loading = snapshot == null; error = null; notice = null
        try {
            val result = fetch(selection)
            // Publish before awaiting any list layout: the loading branch contains no LazyColumn.
            snapshot = NovelRankingPage(selection, result); loading = false
            val current = result
            if (!selection.local && !LibraryResources.offlineOnly && !current.has("_cached_at") && current.optBoolean("stale") &&
                System.currentTimeMillis() / 1000 - current.optDouble("attempted_at", 0.0) > 30) {
                if (current.novelObjects("items").isEmpty()) refreshBoard(selection)
                else notice = "榜单有待更新内容，点刷新获取。"
            }
        } catch (e: TimeoutCancellationException) { notice = "服务端仍在更新，稍后点刷新查看；已保留当前榜单" }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { authenticationRequired = e is NovelApiException && e.status == 401; error = e.message ?: "榜单读取失败，请重试" }
        finally { loading = false; working = false }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !working && !loading, onClick = { picker = NovelRankingPickerState(initialPage = sourceEntries) }, modifier = Modifier.weight(1f)) {
                Text("选择榜单 · " + if (selection.local) "我的书库" else boards.firstOrNull { it.providerId == selection.provider }?.providerName.orEmpty(), maxLines = 1)
            }
            TextButton(enabled = !working && (index != null || indexError != null), onClick = {
                if (sourceEntries != null) picker = NovelRankingPickerState(true, sourceEntries) else onExplore()
            }) { Text("书源排行榜") }
            if (!LibraryResources.offlineOnly) key(connection, selection.provider) {
                NovelEvidenceCharts(repository, connection, selection.provider.takeUnless { selection.local }, onWork)
            }
        }
        if (selection.local) {
            RankingChoices(kind, NOVEL_LOCAL_RANKINGS.toList(), !working) { kind = it }
            if (page?.novelObjects("categories")?.isNotEmpty() == true) RankingChoices(category,
                listOf("" to "全部分类") + page!!.novelObjects("categories").map { it.getString("id") to it.optString("name") }, !working) { category = it }
        } else {
            LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(NOVEL_RANKING_PERIODS.toList()) { (id, label) ->
                    FilterChip(selection.period == id, enabled = !working && external.any { it.period == id },
                        onClick = { period = id; boardKey = "" }, label = { Text(label) })
                }
            }
            RankingChoices(selection.key, external.filter { it.period == selection.period }.map { it.key to listOf(it.name, it.category).filter(String::isNotBlank).joinToString(" · ") }, !working) { boardKey = it }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(enabled = !loading && !working && !LibraryResources.offlineOnly, onClick = {
                if (selection.local || page?.has("_cached_at") == true) scope.launch { listState.scrollToItem(0); reload++ } else operation { refreshBoard(selection) }
            }) { Text(if (working) "更新中…" else if (pendingRefresh.containsKey(selection)) "继续查看榜单任务" else "刷新榜单") }
            TextButton(enabled = page != null && !loading, onClick = { scope.launch { listState.scrollToItem(0) } }) { Text("回到榜首") }
            TextButton(enabled = !working && !LibraryResources.offlineOnly, onClick = { sourceEditor = true; error = null }) { Text("添加来源") }
        }
        if (loading || working) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (page == null) Column(Modifier.weight(1f).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(if (loading) "正在读取榜单…" else "暂无可用榜单，可切换来源或刷新。", style = MaterialTheme.typography.bodyMedium)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            indexError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (authenticationRequired && connection.oidcIssuer.isNotBlank()) TextButton(onClick = onLogin) { Text("重新登录统一账号") }
            if (!loading) TextButton(onClick = { reload++ }) { Text("重试") }
        } else LazyColumn(Modifier.weight(1f), state = listState, contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (selection.local) NOVEL_LOCAL_RANKINGS[selection.kind].orEmpty() else page?.optString("name").orEmpty(),
                        Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)

                }
                Text(if (selection.local) "仅统计自己的书库与评分 · 总榜"
                    else if (page?.optString("rank_basis") == "first_page_order") "首页顺序 · 不代表完整榜单"
                    else "${NOVEL_RANKING_PERIODS[selection.period] ?: "榜期未知"} · 保留来源原始排名与指标",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                page?.let {
                    Text("${it.optString("metric")} · ${it.optInt("total")} 本", style = MaterialTheme.typography.labelMedium)
                    if (it.optDouble("fetched_at", 0.0) > 0) Text("获取于 ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date((it.optDouble("fetched_at") * 1000).toLong()))}${if (it.optBoolean("stale")) " · 缓存待更新" else ""}", style = MaterialTheme.typography.bodySmall)
                    if (it.has("_cached_at")) Text("本机缓存 · 联网后可刷新", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
                    if (it.optString("error").isNotBlank()) Text("${it.optString("error")}；已保留上次结果", color = MaterialTheme.colorScheme.error)
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (authenticationRequired && connection.oidcIssuer.isNotBlank()) TextButton(onClick = onLogin) { Text("重新登录统一账号") }
                notice?.let { Text(it, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall) }
                indexError?.let { Text("榜单来源暂不可用：$it", style = MaterialTheme.typography.bodySmall) }
            }
            if (!loading && page?.novelObjects("items").isNullOrEmpty()) item {
                Text(if (selection.local) "这个榜单还没有作品，试试其他分类或榜单。" else "尚无榜单结果，可刷新获取；来源失败时不会生成虚构排名。")
            }
            items(page?.novelObjects("items").orEmpty(), key = { if (selection.local) it.getJSONObject("work").getString("id") else it.getInt("index").toString() }) { row ->
                val work = if (selection.local) row.getJSONObject("work") else JSONObject().put("title", row.optString("name"))
                    .put("author", row.optString("author")).put("description", row.optString("intro"))
                val workId = if (selection.local) work.getString("id") else row.optString("work_id").takeUnless { it == "null" }.orEmpty()
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(row.optInt("rank").toString(), Modifier.widthIn(min = 28.dp).padding(top = 16.dp), style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold, color = if (row.optInt("rank") <= 3) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    Column(Modifier.weight(1f)) {
                        NovelWorkCard(work, !loading) { if (workId.isNotBlank()) onWork(workId) else onSearch(row.optString("name")) }
                        if (!selection.local) Text(listOf(row.optString("score"), when {
                            page?.optBoolean("sampling_interrupted") == true || row.optBoolean("sampling_interrupted") ||
                                row.optJSONObject("trend")?.optString("state") == "gap" -> "采样中断，暂无趋势"
                            !row.isNull("change") -> row.optInt("change").let { if (it > 0) "↑ $it" else if (it < 0) "↓ ${-it}" else "排名持平" }
                            row.optBoolean("new_entry") -> "上次未上榜"
                            else -> "首次观测"
                        }).filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 6.dp))
                        if (selection.local && !row.isNull("rating")) Text("我的评分 ${row.optInt("rating")} / 5", style = MaterialTheme.typography.labelMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (workId.isNotBlank()) TextButton(enabled = editable && !working && !(work.optBoolean("on_shelf") || row.optBoolean("on_shelf")), onClick = { operation {
                                repository.mutate(connection, listOf("me", "books", workId), "PATCH", JSONObject().put("on_shelf", true))
                                notice = "已加入书架"
                                work.put("on_shelf", true); row.put("on_shelf", true); snapshot = NovelRankingPage(selection, JSONObject(page!!.toString()))
                            } }) { Text(if (work.optBoolean("on_shelf") || row.optBoolean("on_shelf")) "已在书架" else "加入书架") }
                            else TextButton(enabled = editable && !working && page?.optString("token").orEmpty().length == 64, onClick = { operation {
                                try {
                                    val result = repository.mutate(connection, listOf("rankings", selection.provider, selection.key, "collect"), "POST",
                                        JSONObject().put("token", page!!.getString("token")).put("index", row.getInt("index")))
                                    onWork(result.getString("work_id"))
                                } catch (e: NovelApiException) {
                                    if (e.status != 409) throw e
                                    val latest = fetch(selection); listState.scrollToItem(0); snapshot = NovelRankingPage(selection, latest)
                                    notice = "榜单已更新，请在最新榜单中重新选择作品"
                                }
                            } }) { Text("收录资料") }
                            if (!selection.local) TextButton(onClick = { onSearch(row.optString("name")) }) { Text("找可读书源") }
                        }
                    }
                }
            }
            if (page?.nextNovelOffset() != null) item {
                OutlinedButton(enabled = !loading && !working, modifier = Modifier.fillMaxWidth(), onClick = { operation {
                    snapshot = NovelRankingPage(selection, fetch(selection, page))
                } }) { Text("加载更多") }
            }
            if (selection.local && index != null && boards.isEmpty() && sourceEntries?.items.isNullOrEmpty() && indexError == null) item {
                Text("还没有配置外部榜单；已在 Novel 配置的榜单会显示在上方来源中。", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    picker?.let { state -> NovelRankingPicker(boards, selection, { picker = null }, { chosen ->
        provider = chosen.provider; kind = chosen.kind; boardKey = chosen.key; period = chosen.period; category = chosen.category; picker = null
    }, sourceEntries ?: state.initialPage, state, { term, offset ->
        val query = listOf("q" to term, "offset" to offset.toString(), "limit" to "30")
        NovelRankingEntries.from(repository.get(connection, listOf("rankings", "source-entries"), query))
    }, onEntry) }
    if (sourceEditor) RankingSourceSheet(working, error, onDismiss = { sourceEditor = false }, onSave = { body -> operation {
        val result = repository.mutate(connection, listOf("rankings", "websites"), "POST", body)
        index = repository.get(connection, listOf("rankings"))
        sourceEditor = false
        if (result.optBoolean("enabled")) { provider = result.getString("provider_id"); boardKey = ""; period = "total"; category = "" }
        else notice = "榜单已保存；该来源目前停用，已有启用状态已保留"
    } })
}

@Composable private fun RankingChoices(selected: String, options: List<Pair<String, String>>, enabled: Boolean, onSelect: (String) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(options, key = { it.first }) { (id, label) -> FilterChip(selected == id, enabled = enabled, onClick = { onSelect(id) }, label = { Text(label) }) }
    }
}

@Composable private fun RankingSourceSheet(busy: Boolean, error: String?, onDismiss: () -> Unit, onSave: (JSONObject) -> Unit) {
    val values = remember { mutableStateMapOf("name" to "", "base_url" to "", "total" to "", "month" to "", "week" to "", "day" to "") }
    var template by remember { mutableStateOf("qidian") }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(Modifier.imePadding(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text("添加榜单来源", style = MaterialTheme.typography.titleLarge); Text("填入自己的榜单地址。只提供公开静态榜单的来源适用，未提供的榜期留空。", style = MaterialTheme.typography.bodySmall) }
            error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
            items(listOf("name" to "来源名称", "base_url" to "站点地址")) { (key, label) ->
                OutlinedTextField(values[key].orEmpty(), { values[key] = it }, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    placeholder = if (key == "base_url") ({ Text("https://example.com") }) else null)
            }
            item { RankingChoices(template, listOf("qidian" to "图文榜", "biquge" to "通用列表"), !busy) { template = it } }
            items(NOVEL_RANKING_PERIODS.toList()) { (key, label) ->
                OutlinedTextField(values[key].orEmpty(), { values[key] = it }, label = { Text("${label}地址") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            }
            item { Button(enabled = !busy && values["name"].orEmpty().isNotBlank() && values["base_url"].orEmpty().isNotBlank() &&
                NOVEL_RANKING_PERIODS.keys.any { values[it].orEmpty().isNotBlank() }, onClick = { onSave(JSONObject(values.toMap()).put("template", template)) },
                modifier = Modifier.fillMaxWidth()) { Text(if (busy) "正在保存…" else "保存榜单来源") } }
        }
    }
}

@Composable internal fun NovelRankingPicker(boards: List<NovelRankingBoard>, selected: NovelRankingSelection,
    onDismiss: () -> Unit, onSelect: (NovelRankingSelection) -> Unit, firstPage: NovelRankingEntries? = null,
    state: NovelRankingPickerState = remember { NovelRankingPickerState() }, loadEntries: suspend (String, Int) -> NovelRankingEntries = { _, _ -> NovelRankingEntries(emptyList(), null) },
    onEntry: (NovelRankingEntry) -> Unit = {}) {
    val sourcesOnly = state.sourcesOnly
    val term = state.query.trim()
    val filter = remember(term) { NovelDiscoveryQuery(term) }
    var offset by remember(term, firstPage) { mutableIntStateOf(0) }
    var retry by remember(term, firstPage) { mutableIntStateOf(0) }
    val initial = remember(term, firstPage) {
        if (term.isEmpty()) firstPage else firstPage?.let { page ->
            NovelRankingEntries(page.items.filter { filter.matches(it.providerName, it.name, "排行榜", it.periodLabel) }, null)
        }
    }
    val entries = state.loadedPage ?: initial
    var loading by remember(term, firstPage) { mutableStateOf(false) }
    var failure by remember(term, firstPage) { mutableStateOf<String?>(null) }
    LaunchedEffect(term, firstPage, offset, retry) {
        if (firstPage?.nextOffset == null || (offset == 0 && (term.isEmpty() || state.loadedPage != null))) return@LaunchedEffect
        loading = true; failure = null
        try {
            if (offset == 0) delay(200)
            val page = loadEntries(term, offset)
            val rows = if (offset == 0) page.items else (entries?.items.orEmpty() + page.items).distinctBy { it.providerId to it.key }
            state.loadedPage = page.copy(items = rows)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { failure = e.message ?: "书源榜单读取失败" }
        finally { loading = false }
    }
    ReaderModalBottomSheet(onDismissRequest = onDismiss, heightFraction = .85f) {
        Column(Modifier.fillMaxSize()) {
            Text(if (sourcesOnly) "书源排行榜" else "选择排行榜", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(state.query, { state.search(it.take(100)) }, Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                singleLine = true, label = { Text("查找来源、榜名或分类") })
            LazyColumn(state = state.list, contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val matches = if (sourcesOnly) emptyList() else boards.filter {
                    filter.matches(it.providerName, it.name, it.category, NOVEL_RANKING_PERIODS[it.period].orEmpty(), it.metric)
                }
                items(matches, key = { it.providerId + ":" + it.key }) { board ->
                    OutlinedCard(onClick = { onSelect(NovelRankingSelection(provider = board.providerId, key = board.key, period = board.period)) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp)) {
                            Text(board.name + if (selected.provider == board.providerId && selected.key == board.key) " · 当前" else "", style = MaterialTheme.typography.titleSmall)
                            Text(listOf(board.providerName, NOVEL_RANKING_PERIODS[board.period].orEmpty(), board.category).filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                val local = if (sourcesOnly) emptyList() else NOVEL_LOCAL_RANKINGS.toList().filter { (_, name) ->
                    filter.matches("我的书库", name, NOVEL_RANKING_PERIODS.getValue("total"))
                }
                items(local, key = { "local:" + it.first }) { (kind, name) ->
                    OutlinedCard(onClick = { onSelect(NovelRankingSelection(kind = kind)) }, modifier = Modifier.fillMaxWidth()) {
                        Text("我的书库 · $name${if (selected.local && selected.kind == kind) " · 当前" else ""}", Modifier.padding(16.dp))
                    }
                }
                items(entries?.items.orEmpty(), key = { "entry:" + it.providerId + ":" + it.key }) { entry ->
                    OutlinedCard(onClick = { onEntry(entry) }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp)) {
                            Text(entry.name, style = MaterialTheme.typography.titleSmall)
                            val status = when (entry.cacheStatus) {
                                "cached" -> if (entry.refreshFailed) "更新失败，可读上次结果" else "已有榜单内容"
                                "failed" -> "上次获取失败"
                                "unfetched" -> "待获取"
                                else -> ""
                            }
                            Text(listOf(entry.providerName, entry.periodLabel, status).filter(String::isNotBlank).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                failure?.let { message -> item { Text(message); TextButton(onClick = { retry++ }) { Text("重试书源榜单") } } }
                entries?.nextOffset?.takeIf { !loading && failure == null }?.let { next -> item {
                    OutlinedButton(onClick = { offset = next }, modifier = Modifier.fillMaxWidth()) { Text("更多书源榜单") }
                } }
                if (matches.isEmpty() && local.isEmpty() && entries?.items.isNullOrEmpty() && !loading && failure == null) item {
                    Text(if (term.isBlank()) "当前书源没有可浏览的排行榜。" else "没有匹配榜单，试试来源名称或其他关键词。")
                }
            }
        }
    }
}

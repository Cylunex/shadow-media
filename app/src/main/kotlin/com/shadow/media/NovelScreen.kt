@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.shadow.media

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.core.content.edit
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import com.shadow.media.library.*
import com.shadow.media.reading.ReaderActivity
import com.shadow.media.reading.NovelContentsPanel

private data class NovelRoute(val kind: String, val id: String = "", val name: String = "", val version: String = "", val ranking: NovelRankingEntry? = null)
private data class NovelDestination(val route: NovelRoute, val query: NovelQuery, val search: String, val data: JSONObject?, val navigation: JSONObject, val offset: Int)
private data class NovelEdit(val title: String, val fields: List<Pair<String, String>>, val save: suspend (Map<String, String>) -> Unit)

private fun novelRootRoute(section: MediaDestination?): NovelRoute = when (section) {
    MediaDestination.SHELF -> NovelRoute("works", "shelf")
    MediaDestination.DISCOVERY -> NovelRoute("discovery")
    MediaDestination.BOOK_SOURCES -> NovelRoute("sources")
    else -> NovelRoute("home")
}

@Composable internal fun NovelScreen(repository: NovelRepository, onBack: () -> Unit,
    rootSection: MediaDestination? = null, onLocalShelf: (() -> Unit)? = null,
    onModule: ((MediaModule) -> Unit)? = null, onModuleTools: (() -> Unit)? = null,
    onGeneralSettings: (() -> Unit)? = null, homeContinue: @Composable () -> Unit = {}) {
    val context = LocalContext.current
    val displayPreferences = remember(context) { NovelLibraryPreferences(context.getSharedPreferences("novel_library_ui", 0)) }
    val scope = rememberCoroutineScope()
    var connections by remember { mutableStateOf<List<CatalogConnection>>(emptyList()) }
    var connection by remember { mutableStateOf<CatalogConnection?>(null) }
    var route by remember { mutableStateOf(novelRootRoute(rootSection)) }
    var stack by remember { mutableStateOf<List<NovelDestination>>(emptyList()) }
    var query by remember { mutableStateOf(NovelQuery()) }
    var search by remember { mutableStateOf("") }
    var data by remember { mutableStateOf<JSONObject?>(null) }
    var navigation by remember { mutableStateOf(JSONObject()) }
    var offset by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var connectionEditor by remember { mutableStateOf(false) }
    var editingConnection by remember { mutableStateOf<CatalogConnection?>(null) }
    var filter by remember { mutableStateOf(false) }
    var pageTools by remember { mutableStateOf(false) }
    var sourceSearch by remember(connection?.id, route) { mutableStateOf(false) }
    val workSourceStates = remember(connection?.id) { mutableMapOf<String, NovelBrowserState>() }
    var editor by remember { mutableStateOf<NovelEdit?>(null) }
    var undoOperation by remember(connection?.id) { mutableStateOf<String?>(null) }
    var memberships by remember { mutableStateOf<List<JSONObject>?>(null) }
    var membershipOffset by remember { mutableIntStateOf(0) }
    var membershipTotal by remember { mutableIntStateOf(0) }
    var deletedLists by remember { mutableStateOf(false) }
    var disconnectedDownloads by remember { mutableStateOf<List<com.shadow.media.database.LibraryAssetEntity>>(emptyList()) }
    val pageStates = rememberSaveableStateHolder()
    val browserState = remember(connection?.id) { NovelBrowserState() }
    val rankingPicker = remember(connection?.id) { mutableStateOf<NovelRankingPickerState?>(null) }
    val rankingBrowsers = remember(connection?.id) { mutableMapOf<NovelRankingEntry, NovelBrowserState>() }
    val rootStacks = remember(connection?.id) { mutableMapOf<MediaDestination, List<NovelDestination>>() }
    val rootStates = remember(connection?.id) { mutableMapOf<MediaDestination, NovelDestination>() }
    var recentBooks by remember(connection?.id) { mutableStateOf(emptyList<JSONObject>()) }
    var recentLists by remember(connection?.id) { mutableStateOf(emptyList<JSONObject>()) }
    var homeRefresh by remember(connection?.id) { mutableIntStateOf(0) }
    var homeHistoryUnavailable by remember(connection?.id) { mutableStateOf(false) }
    var historyRefresh by remember(connection?.id) { mutableIntStateOf(0) }
    val showingHistory = route.kind == "works" && route.id == "history"
    var localRecent by remember(connection?.id, route) { mutableStateOf(emptyList<JSONObject>()) }
    val includeSynced = LibraryResources.offlineOnly || (route.kind == "home" && homeHistoryUnavailable) ||
        (showingHistory && (data?.has("_cached_at") == true || (data == null && error != null)))
    LaunchedEffect(connection?.id, route, historyRefresh, includeSynced) {
        val c = connection ?: return@LaunchedEffect
        if (route.kind != "home" && !showingHistory) return@LaunchedEffect
        try {
            val books = repository.localHistory(novelScope(c), includeSynced, limit = if (showingHistory) 30 else 6)
            ensureActive()
            if (connection?.id == c.id) localRecent = books
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* The server list remains usable if local storage is unavailable. */ }
    }
    val homeRecent = remember(recentBooks, localRecent) { novelRecentWithLocal(recentBooks, localRecent) }
    // Personal rows load independently. A slow or unavailable recommendation feed must not hide history.
    LaunchedEffect(connection?.id, homeRefresh) {
        val c = connection ?: return@LaunchedEffect
        if (homeRefresh == 0) return@LaunchedEffect
        suspend fun rows(path: String, parameters: List<Pair<String, String>>, apply: (List<JSONObject>) -> Unit) {
            try {
                val response = repository.get(c, listOf(path), parameters)
                val items = response.novelObjects("items")
                ensureActive()
                if (path == "works") homeHistoryUnavailable = response.has("_cached_at")
                apply(items.distinctBy { it.getString("id") })
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (path == "works") homeHistoryUnavailable = true }
        }
        launch { rows("works", listOf("view" to "history", "limit" to "6")) { recentBooks = it.filter(::novelCanRead) } }
        launch { rows("booklists", listOf("limit" to "3")) { recentLists = it } }
    }
    var previousRoot by remember { mutableStateOf(rootSection) }
    var refreshRoot by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }
    LaunchedEffect(rootSection) {
        if (rootSection != null && previousRoot != rootSection) {
            job?.cancelAndJoin(); busy = false
            previousRoot?.let { rootStates[it] = NovelDestination(route, query, search, data, navigation, offset); rootStacks[it] = stack }
            val restored = rootStates[rootSection]
            route = restored?.route ?: novelRootRoute(rootSection)
            query = restored?.query ?: NovelQuery(); search = restored?.search.orEmpty()
            // Restore content and scroll position immediately; revalidate the first page in place.
            data = restored?.data; navigation = restored?.navigation ?: JSONObject(); offset = restored?.offset ?: 0
            if (data != null && offset == 0) refreshRoot++
            stack = rootStacks[rootSection].orEmpty(); error = null; message = null; previousRoot = rootSection
        }
    }
    val login = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        try {
            connections = repository.availableConnections()
            if (result.resultCode == android.app.Activity.RESULT_OK) {
                connection = connections.singleOrNull { it.id == result.data?.getStringExtra("connectionId") }
                route = novelRootRoute(rootSection); stack = emptyList(); data = null; error = null; connectionEditor = false
                NovelRepository.schedule(context)
            }
        } catch (e: Exception) { error = e.message }
    }
    fun signIn(name: String, url: String, previous: CatalogConnection?) {
        try {
            val value = CatalogConnection(name = name, kind = CatalogKind.OPDS, url = url)
            require(value.base().isHttps) { "统一认证需要 HTTPS 地址" }
            login.launch(Intent(context, NovelLoginActivity::class.java).putExtra("name", name).putExtra("url", url)
                .putExtra("connectionId", previous?.id))
        } catch (e: Exception) { error = e.message }
    }
    fun execute(block: suspend () -> Unit) {
        if (busy) return
        job = scope.launch {
            busy = true; error = null
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Novel 操作失败，请重试" }
            finally { busy = false }
        }
    }
    suspend fun load(next: Boolean = false) {
        val c = connection ?: return
        if (!next && (route.kind == "home" || showingHistory)) historyRefresh++
        if (route.kind == "works" && route.id == "shelf") {
            val restored = displayPreferences.restore(c.id, route.id, query)
            if (restored != query) { query = restored; data = null; return }
        }
        val requestedRoute = route
        val requestedQuery = query
        if (route.kind == "offline") { disconnectedDownloads = repository.downloaded(novelScope(c)); data = JSONObject(); return }
        val start = if (next) data?.optInt("_next", offset + PAGE) ?: (offset + PAGE) else 0
        val pagination = listOf("offset" to start.toString(), "limit" to PAGE.toString())
        val result = when (route.kind) {
            "home" -> {
                homeRefresh++
                repository.get(c, listOf("city", "home"))
            }
            "rankings", "contents", "sources", "tools", "discovery", "notes", in novelPersonalSections -> JSONObject()
            "works" -> repository.get(c, listOf("works"), query.copy(view = route.id).parameters() + pagination)
            "authors" -> repository.get(c, listOf("authors"), listOf("q" to search) + pagination)
            "author" -> repository.get(c, listOf("authors", "detail"), listOf("name" to route.name, "q" to search, "sort" to query.sort, "serial_status" to query.serialStatus) + pagination)
            "lists" -> repository.get(c, listOf("booklists"), listOf("q" to search, "deleted" to deletedLists.toString()) + pagination)
            "list" -> repository.get(c, listOf("booklists", route.id), listOf("q" to search) + pagination)
            "work" -> repository.get(c, listOf("works", route.id))
            else -> error("未知 Novel 页面")
        }
        currentCoroutineContext().ensureActive()
        if (connection?.id != c.id || route != requestedRoute || query != requestedQuery) return
        if (requestedRoute.kind == "works") {
            val raw = result.novelObjects("items").size
            result.put("_has_more", raw > 0 && start + raw < result.optInt("total"))
            result.put("_next", start + raw)
        }
        if (next) {
            val combined = JSONArray()
            val combinedRows = data?.novelObjects("items").orEmpty() + result.novelObjects("items")
            val rows = if (requestedRoute.kind == "works") combinedRows.distinctBy { it.getString("id") } else combinedRows
            rows.forEach(combined::put)
            result.put("items", combined)
        }
        if (requestedRoute.kind == "work") result.novelId("id")?.let { route = requestedRoute.copy(id = it) }
        data = result; offset = start
        if (route.kind == "works" && !next) {
            val facets = try { repository.get(c, listOf("navigation"), requestedQuery.copy(view = requestedRoute.id).parameters()) }
                catch (e: CancellationException) { throw e } catch (_: Exception) { JSONObject() }
            if (connection?.id == c.id && route == requestedRoute && query == requestedQuery) navigation = facets
        }
    }
    fun rememberSearch(keyword: String) {
        val c = connection ?: return
        val term = keyword.trim().take(200)
        if (term.isBlank()) return
        scope.launch {
            try { repository.mutate(c, listOf("library", "search-history"), "POST", JSONObject().put("q", term)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (connection?.id == c.id) message = "搜索历史未保存：${novelToolError(e)}" }
        }
    }
    fun updateQuery(value: NovelQuery) {
        val c = connection
        val next = if (c != null && route.kind == "works") {
            if (value.group == query.group && value.ungrouped == query.ungrouped) {
                displayPreferences.save(c.id, route.id, value); value.copy(view = route.id)
            } else displayPreferences.restore(c.id, route.id, value)
        } else value
        if (query != next) { query = next; data = null }
    }
    fun navigate(target: NovelRoute, nextQuery: NovelQuery = query, nextSearch: String = "", allowWhileBusy: Boolean = false) {
        if (busy && !allowWhileBusy) return
        if (target == route) {
            search = nextSearch
            if (query == nextQuery) execute { load() } else updateQuery(nextQuery)
            return
        }
        stack = stack + NovelDestination(route, query, search, data, navigation, offset)
        route = target; query = nextQuery; search = nextSearch; data = null; navigation = JSONObject(); error = null; message = null
    }
    fun back() {
        if (route.kind == "sources") {
            val state = route.ranking?.let { rankingBrowsers[it] } ?: browserState
            if (state.backWithinBrowser()) return
            route.ranking?.let { rankingBrowsers.remove(it) }
        }
        job?.cancel(); busy = false; error = null; message = null
        if (stack.isNotEmpty()) { val previous = stack.last(); route = previous.route; query = previous.query; search = previous.search; stack = stack.dropLast(1); data = previous.data; navigation = previous.navigation; offset = previous.offset }
        else if (connection != null) { connection = null; data = null }
        else onBack()
    }
    fun open(work: String, version: String? = null, chapter: String? = null) = execute {
        try {
            val prepared = repository.prepare(requireNotNull(connection), work, version, chapter)
            context.startActivity(Intent(context, ReaderActivity::class.java).putExtra("assetId", prepared.asset.id).putExtra("novelLocator", prepared.locator))
        } catch (e: NovelVersionSelectionRequired) {
            navigate(NovelRoute("contents", e.workId, version = e.versionId), allowWhileBusy = true)
            message = e.message
        }
    }
    suspend fun change(path: List<String>, method: String, body: JSONObject? = null) {
        repository.mutate(requireNotNull(connection), path, method, body)
        load(); message = "已保存"
    }
    LaunchedEffect(Unit) { try {
        connections = repository.availableConnections()
        if (rootSection != null) {
            val last = context.getSharedPreferences("novel_library_ui", 0).getString("module_connection", null)
            val selected = connections.firstOrNull { it.id == last } ?: connections.singleOrNull()
            // Restore a reopened shelf before its first request, without a second effect/recomposition.
            if (selected != null && route.kind == "works" && route.id == "shelf")
                query = displayPreferences.restore(selected.id, route.id, query)
            connection = selected
        }
    } catch (e: Exception) { error = e.message } }
    LaunchedEffect(connection?.id) {
        val activeId = connection?.id ?: return@LaunchedEffect
        if (rootSection != null) context.getSharedPreferences("novel_library_ui", 0)
            .edit { putString("module_connection", activeId) }
    }
    LaunchedEffect(connection?.id, route, query, deletedLists, data == null) {
        if (connection != null && data == null) { while (busy) delay(40); execute { load() } }
    }
    LaunchedEffect(refreshRoot, rootSection) {
        if (refreshRoot == 0 || data == null || offset != 0 || busy) return@LaunchedEffect
        refreshing = true
        try { load() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "刷新失败，已保留原有内容" }
        finally { refreshing = false }
    }
    DisposableEffect(Unit) { onDispose { job?.cancel() } }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, connection, route) {
        // Lifecycle replays ON_RESUME when attaching to an already visible page. That is not
        // a return from the reader and must not start a second, blocking load on every tab switch.
        var initialResume = true
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME && connection != null) {
            if (initialResume) { initialResume = false; return@LifecycleEventObserver }
            NovelRepository.schedule(context)
            if (showingHistory && offset != 0) historyRefresh++
            if (!busy && (route.kind in setOf("work", "home", "offline") ||
                route.kind == "works" && offset == 0 && route.id in setOf("shelf", "history"))) execute { load() }
        } }
        lifecycle.addObserver(observer); onDispose { lifecycle.removeObserver(observer) }
    }
    BackHandler(onBack = ::back)
    val c = connection
    val editable = data?.has("_cached_at") != true && !LibraryResources.offlineOnly
    CompositionLocalProvider(LocalNovelArtwork provides c?.let { NovelArtwork(repository, it) }) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopAppBar(title = { Row(verticalAlignment = Alignment.CenterVertically) { Text(if (c == null) { if (rootSection == null) "Shadow Novel" else "连接小说服务" } else when (route.kind) {
            "work" -> data?.optString("title") ?: "作品"; "author" -> route.name; "list" -> data?.optString("title") ?: "书单"; "contents" -> "版本目录"
            "sources" -> route.ranking?.name ?: "在线找书"; "tools" -> "书库工具"; "home" -> "书城"; "lists" -> "我的书单"; "rankings" -> "排行榜"; "offline" -> "离线阅读"; "discovery" -> "发现"
            "works" -> if (route.id == "shelf") "我的书架" else if (route.id == "history") "阅读历史" else if (route.id == "trash") "已删除作品" else "发现好书"; "notes" -> "本机书签与摘录"; else -> novelPersonalSections[route.kind] ?: c.name
        }, maxLines = 1, style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.weight(1f, fill = false))
        } },
            expandedHeight = 56.dp,
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background), navigationIcon = {
            if (rootSection == null || stack.isNotEmpty()) IconButton(onClick = ::back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") }
        }, actions = {
            if (c == null) IconButton(onClick = { editingConnection = null; connectionEditor = true }) { Icon(Icons.Rounded.Add, "添加 Novel") }
            else if (route.kind !in novelPersonalSections && route.kind !in setOf("rankings", "contents", "sources", "tools", "discovery", "notes")) IconButton(enabled = !busy, onClick = { execute { load() } }) { Icon(Icons.Rounded.Refresh, "刷新") }
            Box {
                IconButton(onClick = { pageTools = true }) { Icon(Icons.Rounded.MoreHoriz, "书库选项") }
                DropdownMenu(pageTools, { pageTools = false }) {
                    onModuleTools?.let { tools -> DropdownMenuItem(text = { Text("小说设置") }, onClick = { pageTools = false; tools() }) }
                    if (rootSection != null && c != null) DropdownMenuItem(text = { Text("切换小说服务") }, onClick = {
                        pageTools = false; job?.cancel(); busy = false; connection = null; data = null; stack = emptyList()
                    })
                    if (rootSection != null && c != null) {
                        DropdownMenuItem(enabled = !busy, text = { Text("阅读历史") }, onClick = { pageTools = false; navigate(NovelRoute("works", "history"), NovelQuery()) })
                        DropdownMenuItem(enabled = !busy, text = { Text("离线阅读") }, onClick = { pageTools = false; navigate(NovelRoute("offline")) })
                    }
                    if (onLocalShelf != null) DropdownMenuItem(text = { Text("本机书架与导入") }, onClick = { pageTools = false; onLocalShelf() })
                    if (c != null && route.kind != "tools") DropdownMenuItem(enabled = !busy, text = { Text("书库工具") }, onClick = { pageTools = false; navigate(NovelRoute("tools")) })
                }
            }
            if (onModule != null && stack.isEmpty()) ModuleSwitcher(MediaModule.NOVEL, onModule)
        })
        if (rootSection != null && stack.isEmpty() && route == novelRootRoute(rootSection)) homeContinue()
        Box(Modifier.fillMaxWidth().height(2.dp)) {
            if (busy || refreshing) LinearProgressIndicator(Modifier.fillMaxSize())
        }
        error?.let { Text(it, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), color = MaterialTheme.colorScheme.error) }
        if (error != null && c?.oidcIssuer?.isNotBlank() == true) TextButton(enabled = !busy, onClick = { signIn(c.name, c.url, c) }) { Text("重新登录统一账号") }
        message?.let { Text(it, Modifier.padding(horizontal = 20.dp), color = MaterialTheme.colorScheme.primary) }
        undoOperation?.let { operation -> TextButton(enabled = !busy && c != null, onClick = { execute {
            repository.mutate(requireNotNull(c), listOf("operations", operation, "undo"), "POST")
            undoOperation = null; load(); message = "已撤销整理"
        } }) { Text("撤销上次整理") } }
        if (c == null) LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text("连接自己的小说服务，在这里找书、管理书单与排行榜，接着上次的位置继续读。") }
            items(connections, key = { it.id }) { item -> Card {
                Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !busy, onClick = { execute { repository.discover(item); connection = item; route = if (rootSection != null) novelRootRoute(rootSection) else when (context.getSharedPreferences("novel_library_ui", android.content.Context.MODE_PRIVATE).getString("default:${item.id}", "home")) {
                        "shelf" -> NovelRoute("works", "shelf"); "sources" -> NovelRoute("sources"); "offline" -> NovelRoute("offline"); else -> NovelRoute("home")
                    }; data = null; stack = emptyList(); NovelRepository.schedule(context) } }, modifier = Modifier.weight(1f)) { Text(item.name) }
                    TextButton(enabled = !busy, onClick = { connection = item; route = NovelRoute("offline"); data = null; stack = emptyList() }) { Text("离线") }
                    if (item.oidcIssuer.isNotBlank()) TextButton(enabled = !busy, onClick = {
                        if (item.oidcAuthState.isBlank()) signIn(item.name, item.url, item)
                        else execute { repository.oidc.logout(item); connections = repository.availableConnections(); message = "已退出统一账号；离线内容保留" }
                    }) { Text(if (item.oidcAuthState.isBlank()) "登录" else "退出") }
                    IconButton(onClick = { editingConnection = item; connectionEditor = true }) { Icon(Icons.Rounded.Edit, "编辑连接") }
                    IconButton(onClick = { try { repository.store.remove(item.id); connections = repository.availableConnections(); message = "连接已移除；下载与待同步进度保留在本机阅读书架" } catch (e: Exception) { error = e.message } }) { Icon(Icons.Rounded.LinkOff, "移除连接") }
                }
            } }
        } else {
            val roots = listOf("书城" to NovelRoute("home"), "书架" to NovelRoute("works", "shelf"), "书单" to NovelRoute("lists"), "排行" to NovelRoute("rankings"))
            val root = stack.firstOrNull()?.route ?: route
            val tab = when { root.kind == "rankings" -> 3; root.kind in setOf("lists", "list") -> 2; root.kind == "offline" || root.kind == "works" && root.id in setOf("shelf", "history") -> 1; else -> 0 }
            if (rootSection == null) PrimaryScrollableTabRow(selectedTabIndex = tab, edgePadding = 20.dp) {
                roots.forEachIndexed { i, (title, target) -> Tab(selected = i == tab, enabled = !busy,
                    onClick = { stack = emptyList(); search = ""; query = NovelQuery(); if (route == target) execute { load() } else { route = target; data = null } }, text = { Text(title) }) }
            }
            if (rootSection == null && route.kind in setOf("works", "authors", "lists", "offline")) LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(if (route.kind == "works") listOf("历史", "离线") else listOf("分类找书", "搜索", "作家", "历史", "离线")) { label -> AssistChip(enabled = !busy, onClick = {
                    when (label) {
                        "分类找书" -> { navigate(NovelRoute("works", "city"), NovelQuery()); filter = true }
                        "搜索" -> navigate(NovelRoute("works", "search"), NovelQuery())
                        "作家" -> navigate(NovelRoute("authors"))
                        "历史" -> navigate(NovelRoute("works", "history"), NovelQuery())
                        else -> navigate(NovelRoute("offline"))
                    }
                }, label = { Text(label) }) }
            }
            if (data?.has("_cached_at") == true) Text("本机缓存 · ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(data!!.getLong("_cached_at")))}", Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.bodySmall)
            if (route.kind in setOf("authors", "author", "lists", "list")) Row(Modifier.padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(search, { search = it }, Modifier.weight(1f), placeholder = { Text("搜索服务端全部内容") }, singleLine = true)
                TextButton(enabled = !busy, onClick = { execute { load() } }) { Text("搜索") }
            }
            pageStates.SaveableStateProvider("${c.id}:${route}") {
            if (route.kind == "discovery") NovelDiscoveryHome(repository, c, { navigate(NovelRoute("work", it)) }, { navigate(NovelRoute("list", it)) },
                onBrowse = { navigate(NovelRoute("works", "city"), novelSectionQuery(it)) }) { section ->
                when (section) {
                    "排行榜" -> navigate(NovelRoute("rankings"))
                    "书源栏目" -> { browserState.selectMode(true); navigate(NovelRoute("sources")) }
                    "主题书单" -> navigate(NovelRoute("lists"))
                    "作家" -> navigate(NovelRoute("authors"))
                    else -> navigate(NovelRoute("works", "city"))
                }
            }
            else if (route.kind in novelPersonalSections) NovelPersonalScreen(repository, c, route.kind, route.id,
                onWork = { navigate(NovelRoute("work", it)) }, onRead = ::open,
                onLocal = { navigate(NovelRoute("notes", route.id)) })
            else if (route.kind == "notes") NovelNotesLibrary(repository, novelScope(c), route.id.takeIf(String::isNotBlank))
            else if (route.kind == "offline") NovelOfflineLibrary(repository, novelScope(c)) { asset -> execute {
                val publication = requireNotNull(repository.dao.publication(asset.id)?.takeIf { it.scope == novelScope(c) }) {
                    "此版本已从本机移除，请刷新离线书库"
                }
                val prepared = repository.resumeCached(publication, pinVersion = true)
                if (prepared == null) {
                    navigate(NovelRoute("contents", publication.workId, version = publication.versionId), allowWhileBusy = true)
                    message = "上次阅读的章节不在本机，可从目录另选已下载章节"
                } else {
                    context.startActivity(Intent(context, ReaderActivity::class.java)
                        .putExtra("assetId", prepared.asset.id).putExtra("novelLocator", prepared.locator))
                }
            } }
            else if (route.kind == "sources") {
                val ranking = route.ranking
                val state = ranking?.let { rankingBrowsers.getOrPut(it) { NovelBrowserState(ranking = it) } } ?: browserState
                NovelSourceBrowser(repository, c, state, onWork = { navigate(NovelRoute("work", it)) }, onManage = { navigate(NovelRoute("tools", "sources")) },
                    onRead = { open(it.workId, it.versionId, it.chapterId) },
                    onSearchAuthor = if (ranking == null) null else { author -> browserState.requestSearch(author); navigate(NovelRoute("sources")) })
            }
            else if (route.kind == "tools") NovelToolsScreen(repository, c, onWork = { navigate(NovelRoute("work", it)) }, initialPage = route.id, onSearch = {
                rememberSearch(it); navigate(NovelRoute("works", "search"), NovelQuery(q = it), it)
            })
            else if (route.kind == "rankings") NovelRankingsScreen(repository, c, onWork = { navigate(NovelRoute("work", it)) }, onSearch = { title -> browserState.requestSearch(title); navigate(NovelRoute("sources")) }, onLogin = { signIn(c.name, c.url, c) },
                onExplore = { browserState.selectMode(true); browserState.discoveryKind = "排行榜"; browserState.entry = null; navigate(NovelRoute("sources")) },
                onEntry = { navigate(NovelRoute("sources", ranking = it)) }, pickerState = rankingPicker) else if (route.kind == "contents") {
                val fromWork = stack.lastOrNull()?.takeIf { it.route.kind == "work" && it.data?.novelId("id") == route.id }?.data
                val fromOffline = stack.lastOrNull()?.route?.kind == "offline"
                val current = fromWork?.let { novelWorkProgress(repository, c, it)?.chapterInVersion(route.version) }
                key(current) {
                    NovelContentsPanel(repository, c.takeUnless { fromOffline }, route.id, route.version, !busy, onOpen = { row ->
                        val chapter = row.getString("id")
                        if (!fromOffline) open(route.id, route.version, chapter.takeUnless { it == current })
                        else execute {
                            val prepared = requireNotNull(repository.cachedChapter(novelScope(c), route.id, route.version, chapter)) { "此章节尚未下载或缓存已损坏" }
                            context.startActivity(Intent(context, ReaderActivity::class.java)
                                .putExtra("assetId", prepared.asset.id).putExtra("novelLocator", prepared.locator))
                        }
                    }, contentScope = novelScope(c),
                        currentId = current, currentLabel = "上次读到",
                        modifier = Modifier.weight(1f).fillMaxWidth().imePadding().padding(horizontal = 20.dp))
                }
            } else if (route.kind == "works") {
                NovelWorksPage(route.id, query, search, navigation, data, busy,
                    onSearch = { search = it }, onSubmit = { rememberSearch(search); if (query.q != search.trim()) { query = query.copy(q = search.trim()); data = null } else execute { load() } },
                    onQuery = ::updateQuery, onFilter = { filter = true }, onMore = { execute { load(true) } },
                    onWork = { navigate(NovelRoute("work", it)) }, onRead = { open(it) },
                    onPersonal = { navigate(NovelRoute(it)) }, localHistory = localRecent,
                    onUpdates = { work -> execute {
                        val summary = repository.get(c, listOf("works", work, "reading-summary"))
                        val unread = summary.opt("unread_chapters")?.takeUnless { it == JSONObject.NULL }
                        message = "新增 ${summary.optInt("new_chapters")} 章" + (unread?.let { " · 还有 $it 章未读" } ?: "")
                        val chapter = summary.novelId("first_new_chapter_id")
                        val version = summary.novelId("version_id")
                        if (chapter != null && version != null) {
                            val prepared = repository.prepare(c, work, version, chapter)
                            context.startActivity(Intent(context, ReaderActivity::class.java).putExtra("assetId", prepared.asset.id).putExtra("novelLocator", prepared.locator))
                        }
                    } },
                    onBulk = { ids, action, value, tags ->
                        if (action == "refresh_following") check(repository.live(c, listOf("integration")).optJSONObject("capabilities")?.optBoolean("shelf_refresh_following") == true) { "请更新 Novel 服务以检查所选追更来源" }
                        val result = if (action == "download") {
                            val work = ids.single()
                            val opening = repository.get(c, listOf("works", work, "open"), listOf("compact" to "true"))
                            val title = data?.novelObjects("items")?.firstOrNull { it.optString("id") == work }?.optString("title").orEmpty().ifBlank { "小说" }
                            repository.downloads.start(novelScope(c), work, opening.getString("version_id"), title, wifiOnly = true)
                            JSONObject()
                        } else if (action == "booklist") repository.mutate(c, listOf("booklists", value, "items", "bulk"), "POST", JSONObject().put("work_ids", JSONArray(ids))) else repository.tools.bulkBooks(c, ids, action, value, tags)
                        undoOperation = result.novelId("operation_id"); load(); message = if (action == "refresh_following")
                            "新建 ${result.optInt("queued")} 项，复用 ${result.optInt("reused")} 项，跳过 ${result.optInt("skipped")} 本"
                        else if (action == "delete") "已删除 ${result.optInt("changed")} 本，可在书城的已删除列表恢复" else if (action == "restore") "已恢复 ${result.optInt("changed")} 本" else "已整理 ${ids.size} 本作品"
                    })
            } else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (route.kind == "home") {
                    item {
                        NovelHomeHeader(data?.optInt("total"), search, { search = it }, !busy,
                            onSubmit = { val term = search.trim(); rememberSearch(term); navigate(NovelRoute("works", "search"), NovelQuery(q = term), term) },
                            onBrowse = { action -> when (action) {
                                "authors" -> navigate(NovelRoute("authors"))
                                else -> {
                                    val selection = when (action) {
                                        "completed" -> NovelQuery(serialStatus = "completed", availability = "readable")
                                        "popular" -> NovelQuery(sort = "popularity")
                                        else -> NovelQuery()
                                    }
                                    navigate(NovelRoute("works", "city"), selection); filter = action == "category"
                                }
                            } })
                    }
                    item { LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item { FilledTonalButton(enabled = !busy, onClick = { browserState.requestSearch(search); navigate(NovelRoute("sources")) }) { Text("搜索在线书源") } }
                        item { TextButton(enabled = !busy, onClick = { browserState.selectMode(true); navigate(NovelRoute("sources")) }) { Text("书源发现") } }
                        item { TextButton(enabled = !busy, onClick = { navigate(NovelRoute("works", "city"), NovelQuery()) }) { Text("管理作品") } }
                        item { TextButton(enabled = !busy, onClick = { navigate(NovelRoute("works", "trash"), NovelQuery()) }) { Text("已删除") } }
                    } }
                    if (homeRecent.isNotEmpty()) item(key = "recent") {
                        NovelRecentBooks(homeRecent, !busy, onRead = { open(it) }, onDetail = { navigate(NovelRoute("work", it)) },
                            onHistory = { navigate(NovelRoute("works", "history"), NovelQuery()) })
                    }
                    item(key = "personal") { NovelPersonalLinks(!busy) { navigate(NovelRoute(it)) } }
                    if (recentLists.isNotEmpty()) {
                        item { Text("我的主题书单", style = MaterialTheme.typography.titleLarge) }
                        item { LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(recentLists, key = { it.getString("id") }) { list ->
                                Box(Modifier.width(300.dp)) { NovelBooklistCard(list, !busy, { navigate(NovelRoute("list", list.getString("id"))) }) }
                            }
                        } }
                    }
                }
                if (route.kind == "offline") {
                    item { Text("已下载的章节窗口可离线阅读；不代表已下载全书。", style = MaterialTheme.typography.bodySmall) }
                    items(disconnectedDownloads, key = { it.id }) { asset -> Card(onClick = { context.startActivity(Intent(context, ReaderActivity::class.java).putExtra("assetId", asset.id)) }) { Text(asset.title, Modifier.fillMaxWidth().padding(20.dp)) } }
                }
                if (route.kind == "home") data?.novelObjects("sections")?.forEach { section ->
                    item { Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(section.optString("title"), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                        TextButton(enabled = !busy, onClick = {
                            val selection = novelSectionQuery(section)
                            navigate(NovelRoute("works", "city"), selection, selection.q)
                        }) { Text("全部 ${section.optInt("total")}") }
                    } }
                    item(key = "section:${section.optString("id")}") { NovelBookStrip(section.novelObjects("items"), !busy) { navigate(NovelRoute("work", it)) } }
                }
                if (route.kind == "home" && !busy && data != null && data!!.novelObjects("sections").isEmpty()) item {
                    Text("书城里还没有作品，收录到 Novel 的作品会出现在这里。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (route.kind == "work") data?.let { work ->
                    val workId = work.novelId("id")
                    if (workId == null) {
                        item { Text("作品资料不完整，请刷新后重试。", color = MaterialTheme.colorScheme.error) }
                        return@let
                    }
                    item {
                        fun editWork() {
                            editor = NovelEdit("编辑作品资料", listOf("书名" to work.optString("title"), "作者" to work.optString("author"),
                                "简介" to work.optString("description"), "别名" to work.optString("aliases"))) { values ->
                                change(listOf("works", workId, "metadata"), "PATCH", JSONObject().put("title", values.getValue("书名"))
                                    .put("author", values.getValue("作者")).put("description", values.getValue("简介")).put("aliases", values.getValue("别名")))
                            }
                        }
                        fun deleteOrRestore() = execute {
                            val deleted = !work.isNull("deleted_at")
                            val result = repository.tools.bulkBooks(c, listOf(workId), if (deleted) "restore" else "delete")
                            undoOperation = result.novelId("operation_id")
                            load()
                            message = if (deleted) "作品已恢复" else "作品已删除，可在书城的已删除列表恢复"
                        }
                        NovelWorkDetails(repository, c, work, !busy,
                            actions = NovelWorkActions(
                                onShelf = if (editable) ({ execute { change(listOf("me", "books", workId), "PATCH", JSONObject().put("on_shelf", !work.optBoolean("on_shelf"))) } }) else null,
                                onCalendar = { navigate(NovelRoute("calendar", workId)) },
                                onJournal = { navigate(NovelRoute("journal", workId)) },
                                onNotes = { navigate(NovelRoute("notes", workId)) },
                                onEdit = if (editable) ::editWork else null,
                                onDeleteOrRestore = if (editable) ::deleteOrRestore else null),
                            onRead = { open(workId) }, onAuthor = { navigate(NovelRoute("author", name = work.getString("author"))) },
                            onSearch = { sourceSearch = true },
                            onChapter = { version, chapter -> open(workId, version, chapter) },
                            onFullContents = { navigate(NovelRoute("contents", workId, version = it)) })
                    }
                    item {
                        Text("我的阅读", style = MaterialTheme.typography.titleMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (work.novelObjects("versions").none { it.novelId("id") != null })
                                FilterChip(work.optBoolean("on_shelf"), enabled = editable && !busy, onClick = { execute { change(listOf("me", "books", workId), "PATCH", JSONObject().put("on_shelf", !work.optBoolean("on_shelf"))) } }, label = { Text(if (work.optBoolean("on_shelf")) "已在书架" else "加入书架") })
                            TextButton(enabled = editable && !busy, onClick = { execute { val result = repository.get(c, listOf("booklists"), listOf("work_id" to route.id, "limit" to PAGE.toString())); memberships = result.novelObjects("items"); membershipOffset = 0; membershipTotal = result.optInt("total") } }) { Text("加入书单") }
                            TextButton(enabled = editable && !busy, onClick = { editor = NovelEdit("个人阅读资料", listOf("分组" to work.optString("group_name"), "标签（逗号分隔）" to work.novelStrings("tags").joinToString(","))) { values -> change(listOf("me", "books", route.id), "PATCH", JSONObject().put("group_name", values.getValue("分组")).put("tags", JSONArray(splitTags(values.getValue("标签（逗号分隔）"))))) } }) { Text("分组与标签") }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf("want" to "想读", "reading" to "在读", "read" to "已读", "paused" to "暂停").forEach { (value, title) ->
                            FilterChip(work.optString("reading_status") == value, enabled = editable && !busy, onClick = { execute { change(listOf("me", "books", route.id), "PATCH", JSONObject().put("reading_status", value)) } }, label = { Text(title) })
                        } }
                        if (!work.isNull("following_binding_id")) TextButton(enabled = editable && !busy, onClick = { execute { change(listOf("me", "books", route.id), "PATCH", JSONObject().put("following_binding_id", JSONObject.NULL)) } }) { Text("停止追更 · ${work.optInt("update_count")} 章更新") }
                    }
                    item { Text("版本与目录", style = MaterialTheme.typography.titleLarge) }
                    items(work.novelObjects("versions")) { version -> Card { Column(Modifier.fillMaxWidth().padding(16.dp)) {
                        Text(version.optString("label"), style = MaterialTheme.typography.titleMedium)
                        Text(listOf(when (version.optString("state")) { "ready" -> "可阅读"; "missing" -> "原文件不可用"; "disabled" -> "书源已停用"; else -> "等待获取" },
                            if (version.optString("format") == "online") "在线章节" else version.optString("format").uppercase()).joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        FlowRow {
                            if (!version.isNull("id") && version.optString("id").isNotBlank()) {
                                TextButton(enabled = !busy, onClick = { navigate(NovelRoute("contents", workId, version = version.getString("id"))) }) { Text("完整目录") }
                                TextButton(enabled = !busy, onClick = { open(workId, version.getString("id")) }) { Text("阅读此版本") }
                            }
                            if (!version.isNull("binding_id") && version.optString("binding_id").isNotBlank()) {
                                TextButton(enabled = editable && !busy, onClick = { execute { change(listOf("me", "books", route.id), "PATCH", JSONObject().put("following_binding_id", version.getString("binding_id"))) } }) { Text("追更此来源") }
                                TextButton(enabled = editable && !busy, onClick = { execute { repository.mutate(c, listOf("bindings", version.getString("binding_id"), "refresh"), "POST"); message = "已提交目录检查，稍后刷新版本" } }) { Text("检查目录") }
                            }
                        }
                    } } }
                    if (work.novelObjects("versions").isEmpty()) item { Text("此作品尚无可读内容。资料保留在书城，可先加入书架。") }
                    item { Text("所属书单", style = MaterialTheme.typography.titleMedium) }
                    items(work.novelObjects("booklists")) { list -> TextButton(enabled = !busy, onClick = { navigate(NovelRoute("list", list.getString("id"))) }) { Text(list.optString("title")) } }
                }
                if (route.kind == "author") data?.let { author -> item {
                    Text(author.optString("biography").ifBlank { "暂无作家简介" }); Text("${author.optJSONObject("stats")?.optInt("works") ?: 0} 部作品 · ${author.optJSONObject("stats")?.optInt("readable") ?: 0} 部可读 · ${author.optJSONObject("stats")?.optInt("completed") ?: 0} 部完结", style = MaterialTheme.typography.bodySmall)
                    Text(author.novelObjects("categories").joinToString(" · ") { "${it.optString("name")} ${it.optInt("count")}" }, style = MaterialTheme.typography.bodySmall)
                    NovelChoices("作品排序", query.sort, listOf("title" to "书名", "recent" to "最近", "popularity" to "热度")) { updateQuery(query.copy(sort = it)) }
                    NovelChoices("连载状态", query.serialStatus, listOf("" to "全部", "ongoing" to "连载", "completed" to "完结", "hiatus" to "停更")) { updateQuery(query.copy(serialStatus = it)) }
                    TextButton(enabled = editable && !busy, onClick = { editor = NovelEdit("编辑作家简介", listOf("简介" to author.optString("biography"))) { values -> change(listOf("authors", "profile"), "PATCH", JSONObject().put("name", route.name).put("biography", values.getValue("简介"))) } }) { Text("编辑简介") }
                } }
                if (route.kind == "lists") item { Row {
                    TextButton(enabled = editable && !busy, onClick = { editor = NovelEdit("新建书单", listOf("名称" to "", "简介" to "")) { values -> change(listOf("booklists"), "POST", JSONObject().put("title", values.getValue("名称")).put("description", values.getValue("简介"))) } }) { Text("新建书单") }
                    FilterChip(deletedLists, enabled = !busy, onClick = { deletedLists = !deletedLists; data = null }, label = { Text("已删除") })
                } }
                if (route.kind == "list") data?.let { list -> item {
                    Text(list.optString("description").ifBlank { "暂无书单简介" })
                    Row {
                        TextButton(enabled = editable && !busy, onClick = { editor = NovelEdit("编辑书单", listOf("名称" to list.optString("title"), "简介" to list.optString("description"))) { values -> change(listOf("booklists", route.id), "PATCH", JSONObject().put("title", values.getValue("名称")).put("description", values.getValue("简介"))) } }) { Text("编辑书单") }
                        TextButton(enabled = editable && !busy, onClick = { execute { repository.mutate(c, listOf("booklists", route.id), "DELETE"); route = NovelRoute("lists"); data = null; message = "书单已移至已删除，可恢复" } }) { Text("删除书单") }
                    }
                } }
                items(data?.novelObjects("items").orEmpty(), key = { item -> item.optString("id").ifBlank { item.optString("name").ifBlank { item.optJSONObject("work")?.optString("id").orEmpty() } } }) { item ->
                    when (route.kind) {
                        "author" -> NovelWorkCard(item, enabled = !busy) { navigate(NovelRoute("work", item.getString("id"))) }
                        "authors" -> Card(onClick = { navigate(NovelRoute("author", name = item.getString("name"))) }, enabled = !busy) { Column(Modifier.fillMaxWidth().padding(18.dp)) { Text(item.getString("name"), style = MaterialTheme.typography.titleMedium); Text("${item.optInt("work_count")} 部作品"); if (item.optString("biography").isNotBlank()) Text(item.optString("biography"), maxLines = 3) } }
                        "lists" -> NovelBooklistCard(item, !busy, { if (!deletedLists) navigate(NovelRoute("list", item.getString("id"))) }) {
                            if (deletedLists) TextButton(enabled = editable && !busy, onClick = { execute { change(listOf("booklists", item.getString("id"), "restore"), "POST") } }) { Text("恢复书单") }
                        }
                        "list" -> Column {
                            val work = item.getJSONObject("work"); val path = listOf("booklists", route.id, "items", work.getString("id"))
                            NovelWorkCard(work, enabled = !busy) { navigate(NovelRoute("work", work.getString("id"))) }
                            if (item.optString("note").isNotBlank()) Text(item.optString("note"), Modifier.padding(12.dp))
                            FlowRow {
                                TextButton(enabled = editable && !busy, onClick = { editor = NovelEdit("推荐语", listOf("推荐语" to item.optString("note"))) { values -> change(path, "PATCH", JSONObject().put("note", values.getValue("推荐语"))) } }) { Text("编辑推荐语") }
                                TextButton(enabled = editable && !busy, onClick = { execute { change(path, "PATCH", JSONObject().put("move", "up")) } }) { Text("上移") }
                                TextButton(enabled = editable && !busy, onClick = { execute { change(path, "PATCH", JSONObject().put("move", "down")) } }) { Text("下移") }
                                TextButton(enabled = editable && !busy, onClick = { execute { change(path, "PATCH", JSONObject().put("move", "first")) } }) { Text("移至首位") }
                                TextButton(enabled = editable && !busy, onClick = { execute { change(path, "PATCH", JSONObject().put("move", "last")) } }) { Text("移至末尾") }
                                TextButton(enabled = editable && !busy, onClick = { execute { change(path, "DELETE") } }) { Text("移出") }
                            }
                        }
                    }
                }
                if (route.kind in setOf("authors", "author", "lists", "list")) {
                    if (!busy && data != null && data!!.novelObjects("items").isEmpty()) item {
                        Text(when (route.kind) { "lists" -> if (deletedLists) "没有已删除的书单" else "还没有书单，点新建书单，收藏同一主题下的好书。"; "list" -> "书单里还没有作品，可在作品详情里加入书单。"; else -> "这里暂时没有内容，试试其他分类或关键词。" }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    item { Text("共 ${data?.optInt("total") ?: 0} 项", style = MaterialTheme.typography.bodySmall) }
                    if ((data?.novelObjects("items")?.size ?: 0) < (data?.optInt("total") ?: 0)) item { OutlinedButton(enabled = !busy, onClick = { execute { load(true) } }, modifier = Modifier.fillMaxWidth()) { Text("加载更多") } }
                }
            }
            }
        }
    }
    }
    if (connectionEditor) NovelConnectionEditor(editingConnection, busy, error, onDismiss = { connectionEditor = false }, onLogin = { name, url -> signIn(name, url, editingConnection) }, onSave = { edited -> execute {
        repository.discover(edited)
        repository.store.replace(editingConnection, edited); connections = repository.availableConnections(); connectionEditor = false; message = "Novel 连接已验证"
    } })
    if (filter) NovelFilterSheet(query.copy(view = if (route.kind == "works") route.id else query.view), navigation, onDismiss = { filter = false }, onApply = { updateQuery(it); filter = false })
    if (sourceSearch && c != null && route.kind == "work") data?.let { work ->
        NovelSourceSearchSheet(repository, c, work,
            state = workSourceStates.getOrPut(work.getString("id")) { NovelBrowserState(work.optString("title").take(200)) },
            onRead = { sourceSearch = false; open(it.workId, it.versionId, it.chapterId) },
            onDismiss = { sourceSearch = false; execute { load() } }, onWork = { sourceSearch = false; navigate(NovelRoute("work", it)) }, onBound = {
            sourceSearch = false
            execute { load(); message = "已关联来源，可查看作品资料与可用版本" }
        })
    }
    editor?.let { edit -> NovelEditSheet(edit, busy, error, navigation, onDismiss = { editor = null }, onSave = { values -> execute { edit.save(values); editor = null } }) }
    memberships?.let { lists -> ModalBottomSheet(onDismissRequest = { memberships = null }) { LazyColumn(contentPadding = PaddingValues(20.dp)) {
        item {
            Text("选择书单", style = MaterialTheme.typography.titleLarge)
            var name by remember { mutableStateOf("") }
            OutlinedTextField(name, { name = it.take(128) }, singleLine = true, label = { Text("新书单名称") })
            TextButton(enabled = !busy && name.isNotBlank(), onClick = { execute {
                val created = repository.mutate(requireNotNull(c), listOf("booklists"), "POST", JSONObject().put("title", name.trim()).put("description", ""))
                val id = created.getString("id")
                repository.mutate(requireNotNull(c), listOf("booklists", id, "items", route.id), "PUT")
                memberships = null; load(); message = "已新建书单并加入作品"
            } }) { Text("新建并加入") }
        }
        error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        items(lists, key = { it.getString("id") }) { list -> TextButton(enabled = !busy, onClick = { execute {
            repository.mutate(requireNotNull(c), listOf("booklists", list.getString("id"), "items", route.id), if (list.optBoolean("contains")) "DELETE" else "PUT")
            memberships = memberships?.map { current -> if (current.getString("id") == list.getString("id")) JSONObject(current.toString()).put("contains", !list.optBoolean("contains")) else current }
            load()
        } }) { Text((if (list.optBoolean("contains")) "✓ " else "+ ") + list.optString("title")) } }
        if (lists.size < membershipTotal) item { TextButton(enabled = !busy, onClick = { execute {
            val next = membershipOffset + PAGE
            val result = repository.get(requireNotNull(c), listOf("booklists"), listOf("work_id" to route.id, "offset" to next.toString(), "limit" to PAGE.toString()))
            memberships = lists + result.novelObjects("items"); membershipOffset = next
        } }) { Text("更多书单") } }
        if (lists.isEmpty()) item { Text("输入名称即可新建书单并加入这本书。") }
    } } }
}

private const val PAGE = 48
private fun splitTags(text: String) = text.split(',', '，').map(String::trim).filter(String::isNotBlank).distinct()

@Composable private fun NovelConnectionEditor(existing: CatalogConnection?, busy: Boolean, operationError: String?, onDismiss: () -> Unit, onLogin: (String, String) -> Unit, onSave: (CatalogConnection) -> Unit) {
    var name by remember { mutableStateOf(existing?.name ?: "Shadow Novel") }
    var url by remember { mutableStateOf(existing?.url.orEmpty()) }
    var username by remember { mutableStateOf(existing?.username.orEmpty()) }
    var password by remember { mutableStateOf(existing?.password.orEmpty()) }
    var token by remember { mutableStateOf(existing?.token.orEmpty()) }
    var allowHttp by remember { mutableStateOf(existing?.allowHttp ?: false) }
    var error by remember { mutableStateOf<String?>(null) }
    var unified by remember { mutableStateOf(existing == null || existing.oidcIssuer.isNotBlank()) }
    ModalBottomSheet(onDismissRequest = onDismiss) { LazyColumn(Modifier.imePadding(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("Novel 连接", style = MaterialTheme.typography.titleLarge) }
        item { OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("名称") }) }
        item { OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text("服务根地址") }, placeholder = { Text("https://example.com/novel/") }) }
        item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = unified, onClick = { unified = true }, label = { Text("统一账号") })
            FilterChip(selected = !unified, onClick = { unified = false }, label = { Text("手动凭据") })
        } }
        if (unified) {
            item { Text("在系统浏览器中登录统一账号，登录后自动返回；同一账号续期保留下载和待同步进度。") }
            item { Button(enabled = !busy, onClick = { onLogin(name.trim().ifBlank { "Shadow Novel" }, url.trim()) }, modifier = Modifier.fillMaxWidth()) { Text("登录统一账号") } }
        } else {
        item { OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth(), label = { Text("Basic 用户名（可选）") }) }
        item { OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), label = { Text("Basic 密码") }, visualTransformation = PasswordVisualTransformation()) }
        item { OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), label = { Text("Bearer Token（可选，优先于 Basic）") }, visualTransformation = PasswordVisualTransformation()) }
        item { Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(allowHttp, { allowHttp = it }); Text("允许 HTTP 明文连接（含凭据）") } }
        item { Text("修改地址或凭据会建立新账号作用域；旧下载和待同步进度保留。仅改名不影响同步。", style = MaterialTheme.typography.bodySmall) }
        (error ?: operationError)?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        item { Button(enabled = !busy, onClick = { try {
            require(name.isNotBlank()) { "请输入名称" }
            val value = CatalogConnection(existing?.id ?: java.util.UUID.randomUUID().toString(), name.trim(), CatalogKind.OPDS, url.trim(), username, password, token.trim(), allowHttp)
            value.base(); onSave(value)
        } catch (e: Exception) { error = e.message } }, modifier = Modifier.fillMaxWidth()) { Text(if (busy) "正在验证…" else "验证并保存") } }
        }
    } }
}

@Composable private fun NovelEditSheet(edit: NovelEdit, busy: Boolean, error: String?, navigation: JSONObject, onDismiss: () -> Unit, onSave: (Map<String, String>) -> Unit) {
    val values = remember(edit) { mutableStateMapOf(*edit.fields.toTypedArray()) }
    ModalBottomSheet(onDismissRequest = onDismiss) { LazyColumn(Modifier.imePadding(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text(edit.title, style = MaterialTheme.typography.titleLarge) }
        error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        items(edit.fields) { (key, _) ->
            when (key) {
                "分组" -> NovelValuePicker("分组", navigation.novelStrings("groups"), listOf(values[key].orEmpty()).filter(String::isNotBlank), single = true, allowCreate = true) { values[key] = it.firstOrNull().orEmpty() }
                "标签（逗号分隔）" -> NovelValuePicker("标签", navigation.novelStrings("tags"), splitTags(values[key].orEmpty()), allowCreate = true) { values[key] = it.joinToString(",") }
                else -> OutlinedTextField(values[key].orEmpty(), { values[key] = it }, Modifier.fillMaxWidth(), label = { Text(key) }, minLines = if (key in setOf("简介", "推荐语")) 4 else 1)
            }
        }
        item { Button(enabled = !busy, onClick = { onSave(values.toMap()) }, modifier = Modifier.fillMaxWidth()) { Text("保存") } }
    } }
}

@Composable private fun NovelFilterSheet(query: NovelQuery, navigation: JSONObject, onDismiss: () -> Unit, onApply: (NovelQuery) -> Unit) {
    var value by remember { mutableStateOf(query) }
    var tags by remember { mutableStateOf(query.personalTags.joinToString(",")) }
    var popularity by remember { mutableStateOf(query.minPopularity) }
    val facets = navigation.optJSONObject("facets") ?: JSONObject()
    fun toggle(list: List<String>, id: String) = if (id in list) list - id else list + id
    ModalBottomSheet(onDismissRequest = onDismiss) { LazyColumn(Modifier.imePadding(), contentPadding = PaddingValues(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { Text("筛选与排序", style = MaterialTheme.typography.titleLarge) }
        item { NovelChoices("排序", value.sort, novelSortOptions(query.view)) { value = value.copy(sort = it) } }
        item { Text("分类（可多选）"); FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { facets.novelObjects("categories").forEach { category -> val id = category.getString("id"); FilterChip(id in value.categories, onClick = { value = value.copy(categories = toggle(value.categories, id)) }, label = { Text("${category.optString("name")} ${category.optInt("count")}") }) } } }
        item {
            Row { Switch(value.allGenres, { value = value.copy(allGenres = it) }); Text("匹配全部所选题材", Modifier.padding(12.dp)) }
            NovelGenrePicker(facets.novelObjects("genre_tags").map { it.optString("value") }, value.genres, value.excluded) { included, excluded -> value = value.copy(genres = included, excluded = excluded) }
        }
        item { FilterChip(value.precise, onClick = { value = value.copy(precise = !value.precise) }, label = { Text("精确搜索书名、作者或分类") }) }
        item { NovelChoices("字数", if (value.unknownWords) "unknown" else value.minWords + ":" + value.maxWords,
            listOf(":" to "不限", ":300000" to "30万以内", "300000:1000000" to "30–100万", "1000000:" to "100万以上", "unknown" to "未知字数")) { range ->
            val bounds = range.split(":")
            value = value.copy(minWords = if (range == "unknown") "" else bounds[0], maxWords = if (range == "unknown") "" else bounds.getOrElse(1) { "" }, unknownWords = range == "unknown")
        } }
        item { NovelChoices("最近更新", value.updatedDays, listOf("" to "不限", "1" to "一天内", "7" to "七天内", "30" to "一月内")) { value = value.copy(updatedDays = it) } }
        item { NovelChoices("最低热度", popularity, listOf("" to "不限", "40" to "40", "60" to "60", "80" to "80")) { popularity = it } }
        item { NovelChoices("连载", value.serialStatus, listOf("" to "全部", "ongoing" to "连载", "completed" to "完结", "hiatus" to "停更", "unknown" to "未知")) { value = value.copy(serialStatus = it) } }
        if (query.view == "shelf") item { FilterChip(value.hasUpdates, onClick = { value = value.copy(hasUpdates = !value.hasUpdates) }, label = { Text("只看有新章节的作品") }) }
        item { NovelChoices("内容", value.availability, listOf("" to "全部", "readable" to "可读", "local" to "本地版本", "online" to "在线版本", "cached" to "服务端已缓存", "metadata_only" to "仅资料")) { value = value.copy(availability = it) } }
        item { NovelChoices("个人状态", value.status, listOf("" to "全部", "want" to "想读", "reading" to "在读", "read" to "已读", "paused" to "暂停")) { value = value.copy(status = it) } }
        item { NovelValuePicker("个人分组", navigation.novelStrings("groups"), listOf(value.group).filter(String::isNotBlank), single = true) { value = value.copy(group = it.firstOrNull().orEmpty()) } }
        item { NovelValuePicker("个人标签", navigation.novelStrings("tags"), splitTags(tags)) { tags = it.joinToString(",") } }
        item { OutlinedTextField(popularity, { popularity = it.filter { char -> char.isDigit() || char == '.' } }, Modifier.fillMaxWidth(), label = { Text("最低热度 0–100（可留空）") }) }
        item { Row { TextButton(onClick = { value = NovelQuery(view = query.view, q = query.q, sort = query.sort); tags = ""; popularity = "" }) { Text("重置") }
            Button(enabled = popularity.isBlank() || popularity.toDoubleOrNull()?.let { it in 0.0..100.0 } == true, onClick = { onApply(value.copy(personalTags = splitTags(tags), minPopularity = popularity)) }) { Text("应用筛选") } } }
    } }
}
@Composable private fun NovelChoices(title: String, selected: String, choices: List<Pair<String, String>>, onSelect: (String) -> Unit) {
    Text(title); FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { choices.forEach { (id, text) -> FilterChip(selected == id, { onSelect(id) }, label = { Text(text) }) } }
}

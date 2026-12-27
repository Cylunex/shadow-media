@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.shadow.media

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.unit.dp
import com.shadow.media.model.UnifiedMediaPage
import com.shadow.media.ui.isTelevision
import com.shadow.media.ui.shadowTvFocus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

@Composable
internal fun VideoWarehouseScreen(state: MainUiState, viewModel: MainViewModel, onBack: () -> Unit) {
    var providers by remember { mutableStateOf(emptyList<MdcTvBoxProvider>()) }
    var loading by remember { mutableStateOf(true) }
    var importing by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf("") }
    var discoveryAttempt by remember { mutableIntStateOf(0) }
    var discoveryError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(viewModel, discoveryAttempt) {
        loading = true
        discoveryError = null
        val checked = mutableSetOf<com.shadow.media.library.CatalogConnection>()
        val available = mutableListOf<MdcTvBoxProvider>()
        val failures = mutableListOf<String>()
        suspend fun checkConnections(connections: List<com.shadow.media.library.CatalogConnection>) {
            for (connection in connections.filter(checked::add)) {
                val candidate = MdcTvBoxProvider(viewModel.mdcProvider(connection))
                try {
                    if (candidate.supported()) {
                        available += candidate
                        providers = available.toList()
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { failures += connection.name }
            }
        }
        try {
            providers = emptyList()
            checkConnections(viewModel.knownMdcConnections().connections)
            val discovery = viewModel.discoverMdcConnections(force = discoveryAttempt > 0)
            val active = discovery.connections.map { it.id }.toSet()
            available.removeAll { it.connection.id !in active }
            providers = available.toList()
            failures += discovery.failedAccounts
            checkConnections(discovery.connections)
            discoveryError = failures.distinct().takeIf { it.isNotEmpty() }?.joinToString(prefix = "未能连接：")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { discoveryError = e.message ?: "服务发现失败" }
        finally { loading = false }
    }
    val discoveryStatus: @Composable () -> Unit = {
        discoveryError?.let { TextButton(onClick = { discoveryAttempt++ }) { Text("$it · 重试") } }
    }
    val provider = providers.firstOrNull { it.descriptor.id == selected } ?: providers.firstOrNull()
    when {
        loading && provider == null && !importing -> {
            BackHandler(onBack = onBack)
            Column(Modifier.fillMaxSize().statusBarsPadding()) {
                TopAppBar(
                    title = { Text("影视仓") },
                    navigationIcon = { TextButton(onClick = onBack) { Text("返回") } },
                    actions = { TextButton(onClick = { importing = true }) { Text("导入片源") } },
                )
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        provider == null || importing -> ExternalSourcesScreen(
            state, viewModel,
            onBack = if (provider == null) onBack else { { importing = false } },
            discoveryStatus = discoveryStatus,
            onBrowseMdc = provider?.let { { importing = false } },
        )
        else -> androidx.compose.runtime.key(provider.descriptor.id) {
            MdcTvBoxScreen(provider, viewModel, onBack, onImport = { importing = true }) {
                discoveryStatus()
                if (providers.size > 1) ChoiceMenu(
                    provider.descriptor.name,
                    providers.map { MdcTvBoxChoice(it.descriptor.id, it.descriptor.name) },
                ) { selected = it }
            }
        }
    }
}

@Composable
internal fun MdcTvBoxScreen(
    provider: MdcTvBoxProvider,
    viewModel: MainViewModel,
    onBack: () -> Unit,
    onImport: (() -> Unit)? = null,
    connectionSelector: @Composable () -> Unit = {},
) {
    val loader = rememberMdcImageLoader(provider.mdc)
    val scroll = rememberLazyGridState()
    var sites by remember { mutableStateOf(emptyList<MdcTvBoxChoice>()) }
    var groups by remember { mutableStateOf(emptyList<MdcTvBoxGroup>()) }
    var warehouse by rememberSaveable(provider.descriptor.id) { mutableStateOf("") }
    var everywhere by rememberSaveable(provider.descriptor.id) { mutableStateOf(false) }
    var categories by remember { mutableStateOf(emptyList<MdcTvBoxChoice>()) }
    var site by rememberSaveable(provider.descriptor.id) { mutableStateOf("") }
    var category by rememberSaveable(provider.descriptor.id) { mutableStateOf("") }
    var input by rememberSaveable { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    val pages = remember(provider, site, category, query, warehouse, everywhere, reload) { TvBoxPages() }
    val television = isTelevision()
    val focus = remember(pages) { FocusRequester() }
    var lastCard by rememberSaveable(provider.descriptor.id, site, category, query, warehouse, everywhere) { mutableStateOf<String?>(null) }
    var savedDepth by rememberSaveable { mutableIntStateOf(0) }
    var savedOffset by rememberSaveable { mutableIntStateOf(0) }
    // Capture only on re-entry. Appending results must not steal focus after the user moves.
    var restore by remember(pages) { mutableStateOf(lastCard) }
    var request by remember(pages) { mutableStateOf<String?>("1") }
    var partial by remember(pages) { mutableStateOf<UnifiedMediaPage?>(null) }
    var pageError by remember(pages) { mutableStateOf<String?>(null) }
    var sitesLoading by remember { mutableStateOf(true) }
    val loading = sitesLoading || (site.isNotEmpty() && request != null && pageError == null)
    val currentGroup = groups.firstOrNull { it.id == warehouse }
    val visibleSites = remember(sites, warehouse, currentGroup) {
        if (warehouse.isBlank()) sites else {
            val byId = sites.associateBy { it.id }
            currentGroup?.sites.orEmpty().distinct().mapNotNull(byId::get)
        }
    }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(provider, reload) {
        sitesLoading = true
        error = null
        try {
            val result = provider.sites()
            ensureActive()
            sites = result
            groups = provider.groups()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message }
        finally { sitesLoading = false }
    }

    LaunchedEffect(visibleSites, sitesLoading) {
        if (!sitesLoading && visibleSites.none { it.id == site }) {
            site = visibleSites.firstOrNull()?.id.orEmpty()
            category = ""
        }
    }

    LaunchedEffect(provider, site, reload) {
        categories = emptyList()
        if (site.isEmpty()) return@LaunchedEffect
        try {
            val result = provider.categories(site)
            ensureActive()
            categories = result
            if (category.isNotEmpty() && result.none { it.id == category }) category = ""
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message }
    }

    LaunchedEffect(pages) { if (restore == null) scroll.scrollToItem(0) }
    LaunchedEffect(pages, request, visibleSites, sitesLoading) {
        val token = request ?: return@LaunchedEffect
        if (site.isEmpty() || sitesLoading || visibleSites.none { it.id == site }) return@LaunchedEffect
        partial = null
        pageError = null
        pages.lastRequested = token
        try {
            val result = if (everywhere && query.isNotBlank()) provider.searchSites(visibleSites, query, token, pages.cursors) { partial = it }
            else provider.items(site, category, token, query)
            ensureActive()
            pages.record(token, result)
            partial = null
            request = null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { pageError = e.message ?: "影片加载失败"; request = null }
    }
    val next = pages.next
    LaunchedEffect(pages, next, request, pageError, restore) {
        val id = restore
        if (request != null || pageError != null) return@LaunchedEffect
        if (id != null) {
            val index = pages.items.indexOfFirst { it.key.stableId == id }
            if (index >= 0) {
                // Selector, optional error, search controls and any per-page retry rows precede the cards.
                val headers = 2 + (if (error != null) 1 else 0) + pages.failed.size
                scroll.scrollToItem(headers + index, -savedOffset)
                if (television) {
                    snapshotFlow { scroll.layoutInfo.visibleItemsInfo.any { it.key == id } }.first { it }
                    focus.requestFocus()
                }
            } else if (pages.allowAutoLoad && next != null && pages.depth < savedDepth) {
                request = next
                return@LaunchedEffect
            }
            restore = null
            lastCard = null
            return@LaunchedEffect
        }
        if (next == null || !pages.allowAutoLoad) return@LaunchedEffect
        snapshotFlow { scroll.layoutInfo.visibleItemsInfo.any { it.key == "warehouse-footer" } }.first { it }
        request = next
    }

    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopAppBar(
            title = { Text("影视仓") },
            navigationIcon = { TextButton(onClick = onBack) { Text("返回") } },
            actions = {
                TextButton(onClick = { reload++ }) { Text("刷新") }
                if (onImport != null) TextButton(onClick = onImport) { Text("导入片源") }
            },
        )
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyVerticalGrid(
            columns = GridCells.Adaptive(136.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
            state = scroll, contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) { Column { connectionSelector() } }
            error?.let { message -> item(span = { GridItemSpan(maxLineSpan) }) { Text(message, color = MaterialTheme.colorScheme.error) } }
            if (sites.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Column {
                if (groups.isNotEmpty() || warehouse.isNotBlank()) ChoiceMenu(currentGroup?.name ?: if (warehouse.isBlank()) "全部仓库" else "仓库不可用",
                    listOf(MdcTvBoxChoice("", "全部仓库")) + groups.map { MdcTvBoxChoice(it.id, it.name) }) {
                    warehouse = it; category = ""
                }
                Row {
                    ChoiceMenu(visibleSites.firstOrNull { it.id == site }?.name ?: "站点", visibleSites) {
                        site = it; category = ""; categories = emptyList()
                    }
                    ChoiceMenu(categories.firstOrNull { it.id == category }?.name ?: "全部分类",
                        listOf(MdcTvBoxChoice("", "全部分类")) + categories) { category = it }
                }
                OutlinedTextField(input, { input = it.take(200) }, label = { Text("片名") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                Row {
                    Button(onClick = { everywhere = false; query = input.trim() }) { Text("搜索本站") }
                    TextButton(onClick = { everywhere = true; query = input.trim() }) { Text("搜索当前仓库") }
                }
            } }
            if (!loading && error == null && sites.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Text("还没有站点。在 MDC 网页导入后刷新。") }
            if (!loading && sites.isNotEmpty() && visibleSites.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { Text("这个仓库暂无可用站点。") }
            pages.failed.forEach { (token, sites) -> item(span = { GridItemSpan(maxLineSpan) }) {
                TextButton(enabled = request == null, onClick = { request = token }) {
                    Text("第 $token 页未响应站点：${sites.joinToString("、")} · 重试")
                }
            } }
            if (!loading && pageError == null && pages.isEmptyResult && pages.next == null) item(span = { GridItemSpan(maxLineSpan) }) { Text("没有找到影片") }
            items((pages.items + partial?.items.orEmpty()).distinctBy { it.key }, key = { it.key.stableId }) { item ->
                val id = item.key.stableId
                val target = if (id == restore) Modifier.focusRequester(focus) else Modifier
                androidx.compose.material3.Card(onClick = {
                    lastCard = id
                    savedDepth = pages.depth + if (request == null) 0 else 1
                    savedOffset = scroll.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }?.offset?.y ?: 0
                    viewModel.openUnifiedItem(item)
                }, modifier = target.fillMaxWidth().shadowTvFocus()) {
                    Column(Modifier.fillMaxWidth().padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (loader != null) MdcArtwork(item.posterUrl, item.title, loader, Modifier.fillMaxWidth().aspectRatio(.68f))
                        Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 2,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        listOfNotNull(item.year?.toString(), item.subtitle).joinToString(" · ")
                            .takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 2) }
                    }
                }
            }
            if (site.isNotEmpty()) item(key = "warehouse-footer", span = { GridItemSpan(maxLineSpan) }) {
                val failure = pageError
                when {
                    failure != null -> TextButton(onClick = { request = pages.lastRequested }) { Text("$failure · 重试") }
                    pages.lastPage != null -> TextButton(enabled = next != null && request == null, onClick = { request = next }) {
                        Text(when {
                            next != null -> "已到第 ${pages.lastPage} 页 · 加载更多"
                            pages.failed.isNotEmpty() -> "部分站点待重试"
                            else -> "已到第 ${pages.lastPage} 页 · 全部加载完成"
                        })
                    }
                }
            }
        }
    }
}

internal class TvBoxPages {
    val cursors = MdcSiteCursors()
    private var results by mutableStateOf<Map<String, UnifiedMediaPage>>(emptyMap())
    var lastRequested = "1"
    val lastPage get() = results.keys.lastOrNull()
    val depth get() = results.size
    val next get() = cursors.next ?: results.values.lastOrNull()?.nextPageToken?.takeUnless(results::containsKey)
    val items by androidx.compose.runtime.derivedStateOf { results.values.flatMap { it.items }.distinctBy { it.key } }
    val failed by androidx.compose.runtime.derivedStateOf { results.filterValues { it.failedSources.isNotEmpty() }.mapValues { it.value.failedSources } }
    val isEmptyResult get() = results.isNotEmpty() && items.isEmpty() && failed.isEmpty()
    var allowAutoLoad by mutableStateOf(true)
        private set

    fun record(token: String, page: UnifiedMediaPage) {
        val old = results[token]
        val rows = if (old == null) page.items else (old.items + page.items).distinctBy { it.key }
        val previousKeys = results.filterKeys { it != token }.values.flatMap { it.items }.mapTo(hashSetOf()) { it.key }
        results = results + (token to page.copy(items = rows))
        if (token == lastPage) allowAutoLoad = page.failedSources.isEmpty() && rows.any { it.key !in previousKeys }
    }
}

@Composable
internal fun ChoiceMenu(label: String, choices: List<MdcTvBoxChoice>, select: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val trigger = remember { FocusRequester() }
    val tv = isTelevision()
    fun close() {
        expanded = false
        if (tv) trigger.requestFocus()
    }
    TextButton(onClick = { expanded = true }, modifier = Modifier.focusRequester(trigger)) { Text(label) }
    DropdownMenu(expanded, onDismissRequest = { close() }) {
        choices.forEach { choice ->
            DropdownMenuItem(text = { Text(choice.name) }, onClick = { close(); select(choice.id) })
        }
    }
}

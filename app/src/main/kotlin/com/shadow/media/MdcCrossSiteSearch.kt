package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shadow.media.model.UnifiedMediaItem
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private enum class SearchAction { SEARCH, MORE, RETRY }

private suspend fun <T> Semaphore.request(block: suspend () -> T): T? = withPermit {
    try {
        withTimeoutOrNull(12_000) { block() }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

@Composable internal fun MdcCrossSiteSearch(work: UnifiedMediaItem, vm: MainViewModel, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var query by remember(work.key) { mutableStateOf(work.externalIds["code"] ?: work.title) }
    var submitted by remember(work.key) { mutableStateOf(query) }
    var attempt by remember { mutableIntStateOf(0) }
    val results = remember(work.key, submitted, attempt) { CrossSiteResults() }
    val discovered = remember(results) { mutableSetOf<String>() }
    val unreachable = remember(results) { mutableStateListOf<String>() }
    var action by remember(results) { mutableStateOf<SearchAction?>(SearchAction.SEARCH) }
    var error by remember(results) { mutableStateOf<String?>(null) }
    var choices by remember(results) { mutableStateOf(emptyList<UnifiedMediaItem>()) }
    var resolving by remember(results) { mutableStateOf(false) }
    val health by vm.sourceHealth.collectAsState()
    val searching = action != null
    LaunchedEffect(results, action) {
        val operation = action ?: return@LaunchedEffect
        val limit = Semaphore(4)
        val term = submitted
        error = null
        try {
            coroutineScope {
                fun fetch(request: SitePage) = launch {
                    val result = limit.request {
                        val provider = requireNotNull(vm.artworkProvider(request.providerId))
                        MdcTvBoxProvider(provider).items(request.site, "", request.page.toString(), term)
                    }
                    results.complete(request, result)
                }
                if (operation == SearchAction.MORE) {
                    results.more.forEach { fetch(it) }
                    return@coroutineScope
                }
                results.failed.forEach { fetch(it) }
                if (operation == SearchAction.RETRY && unreachable.isEmpty()) return@coroutineScope
                val discovery = vm.discoverMdcConnections(force = operation == SearchAction.RETRY)
                unreachable.clear()
                unreachable.addAll(discovery.failedAccounts)
                discovery.connections.forEach { connection ->
                    val provider = MdcTvBoxProvider(vm.mdcProvider(connection))
                    val id = provider.descriptor.id
                    if (id in discovered) return@forEach
                    launch {
                        val sites = limit.request { if (provider.supported()) provider.sites() else emptyList() }
                        if (sites == null) {
                            unreachable += connection.name
                            return@launch
                        }
                        discovered += id
                        sites.distinctBy { it.id }.forEach { site ->
                            fetch(SitePage(id, site.id, connection.name + " · " + site.name))
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (unreachable.isEmpty()) unreachable += "片库"
            error = e.message
        } finally {
            action = null
        }
    }
    val metrics = remember(health) { health.associateBy { it.sourceKey } }
    fun metric(row: SiteMatch) = metrics[row.item.key.providerId + ":site:" + row.site]
    val ordered by remember(results, metrics, work.title) {
        derivedStateOf {
            val latency = results.hits.map { it.item.key.providerId to it.site }.distinct()
                .associateWith { (provider, site) -> vm.siteResolveMs(provider, site) ?: Long.MAX_VALUE }
            results.hits.sortedWith(compareBy<SiteMatch>(
                { !it.item.title.equals(submitted, true) && !it.item.title.equals(work.title, true) },
                { metric(it)?.consecutiveFailures ?: 0 },
                { metric(it)?.averageFirstFrameMs ?: Long.MAX_VALUE },
                { latency[it.item.key.providerId to it.site] },
                { it.item.title }, { it.item.key.stableId },
            ))
        }
    }
    val failed = unreachable + results.failed.map { it.name }
    AlertDialog(onDismissRequest = onClose, title = { Text("影视仓跨站找片") }, text = {
        Column {
            OutlinedTextField(query, { query = it.take(200) }, label = { Text("番号或片名") }, singleLine = true)
            Row {
                TextButton(enabled = query.isNotBlank() && !resolving, onClick = { submitted = query.trim(); attempt++ }) { Text("搜索") }
                if (work.title != submitted) TextButton(enabled = !resolving, onClick = { query = work.title; submitted = query; attempt++ }) { Text("按片名搜索") }
            }
            if (searching || resolving) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it) }
            if (choices.isEmpty()) {
                if (failed.isNotEmpty()) Text("未响应：" + failed.distinct().joinToString("、"),
                    maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                if (!searching) Row {
                    if (failed.isNotEmpty()) TextButton(enabled = !resolving, onClick = { action = SearchAction.RETRY }) {
                        Text("重试失败站点")
                    }
                    if (results.more.isNotEmpty()) TextButton(enabled = !resolving, onClick = { action = SearchAction.MORE }) {
                        Text("加载更多")
                    }
                }
            }
            if (!searching && ordered.isEmpty() && failed.isEmpty() && results.more.isEmpty()) Text("没有匹配的影片")
            key(results) { LazyColumn(Modifier.heightIn(max = 420.dp)) {
                if (choices.isNotEmpty()) {
                    item { TextButton(onClick = { choices = emptyList() }) { Text("返回匹配影片") } }
                    items(choices, key = { it.key.stableId }) { episode ->
                        TextButton(onClick = { onClose(); vm.playUnifiedItem(episode) }) { Text(episode.title + " · " + episode.subtitle.orEmpty()) }
                    }
                } else items(ordered, key = { it.item.key.stableId }) { row ->
                    TextButton(enabled = !resolving, onClick = { scope.launch {
                        error = null
                        resolving = true
                        try {
                            val provider = requireNotNull(vm.artworkProvider(row.item.key.providerId)) { "影视仓连接已移除" }
                            val episodes = MdcTvBoxProvider(provider).detail(row.item.key).children
                            if (episodes.size == 1) { onClose(); vm.playUnifiedItem(episodes.single()) }
                            else if (episodes.isNotEmpty()) choices = episodes else error = "该站点未提供分集"
                        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
                        finally { resolving = false }
                    } }) { Column {
                        Text(row.item.title); Text(row.name, style = MaterialTheme.typography.bodySmall)
                        vm.siteResolveMs(row.item.key.providerId, row.site)?.let { Text("解析 " + it + " ms", style = MaterialTheme.typography.bodySmall) }
                        metric(row)?.let { Text("播放成功 " + it.successes + " 次 · 失败 " + it.failures + " 次", style = MaterialTheme.typography.bodySmall) }
                    } }
                }
            } }
        }
    }, confirmButton = { TextButton(onClick = onClose) { Text("关闭") } })
}

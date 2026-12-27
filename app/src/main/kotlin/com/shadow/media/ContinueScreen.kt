@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.shadow.media

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.paging.*
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import com.shadow.media.library.novelScope
import com.shadow.media.database.*
import com.shadow.media.model.*

@Composable internal fun rememberContinueProviders(container: AppContainer, state: MainUiState): kotlinx.coroutines.flow.Flow<List<String>> {
    val activeAccount = state.session?.providerId
    return remember(container, state.providerDescriptors, activeAccount) {
        val visible = state.providerDescriptors.map { it.id }.filterNot {
            it.startsWith("mdc:") || it.startsWith("emby:") && it != activeAccount
        } + "local"
        combine(container.novel.store.connectedProviderIds(::novelScope),
            container.catalogs.store.connectedProviderIds(container.catalogs::providerId)) { books, catalogs ->
            (visible + books + catalogs).distinct()
        }.distinctUntilChanged()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable internal fun HomeContinue(
    container: AppContainer, state: MainUiState, module: MediaModule, onContinue: (ContinueRow) -> Unit, onAll: () -> Unit,
) {
    val context = LocalContext.current
    val providers = rememberContinueProviders(container, state)
    key(providers, module) {
        val latest = remember(container, providers, module) {
            val dao = ShadowMediaDatabase.create(context).libraryStateDao()
            providers.flatMapLatest { dao.latestContinuing(it, module.assetKinds.toList()) }.distinctUntilChanged()
        }.collectAsStateWithLifecycle(initialValue = null)
        latest.value?.let { HomeContinueRow(it, onContinue, onAll) }
    }
}

@Composable internal fun HomeContinueRow(row: ContinueRow, onContinue: (ContinueRow) -> Unit, onAll: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { onContinue(row) }, modifier = Modifier.weight(1f)) {
                Column(Modifier.fillMaxWidth()) {
                    Text(if (row.kind == "MUSIC") "最近收听" else "继续上次 · ${continueKind(row.kind)}",
                        style = MaterialTheme.typography.labelMedium)
                    Text(row.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            TextButton(onClick = onAll) { Text("查看全部") }
        }
    }
}

private fun continueKind(kind: String) = when (kind) {
    "BOOK" -> "阅读"
    "COMIC" -> "漫画"
    "AUDIOBOOK" -> "听书"
    "MUSIC" -> "最近收听"
    "PODCAST" -> "播客"
    else -> "影视"
}

@OptIn(ExperimentalCoroutinesApi::class)
@Composable internal fun ContinueScreen(container: AppContainer, onBack: () -> Unit, onOpen: (LibraryAssetEntity) -> Unit, onContinue: (ContinueRow) -> Unit,
    module: MediaModule? = null, state: MainUiState = MainUiState()) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val dao = remember { ShadowMediaDatabase.create(context).libraryStateDao() }
    val scope = rememberCoroutineScope()
    val providers = rememberContinueProviders(container, state)
    val rows = remember(dao, providers, module) {
        if (module == null) Pager(PagingConfig(30, enablePlaceholders = false)) { dao.continuing() }.flow
        else providers.flatMapLatest { visible -> Pager(PagingConfig(30, enablePlaceholders = false)) {
            dao.continuing(visible, module.assetKinds.toList())
        }.flow }
    }.collectAsLazyPagingItems()
    val accounts = remember(module, state.session, state.savedSessions) {
        followingAccounts(module, state).associateBy { it.providerId }
    }
    val following = remember(accounts) { mutableStateMapOf<String, List<MediaItem>?>() }
    val marks = remember(context) { EpisodeWatchMarks(context) }
    val calendar by produceState<List<Pair<com.shadow.media.model.EmbySession, MediaItem>>>(emptyList(), accounts) {
        value = emptyList()
        value = withContext(Dispatchers.IO) {
            accounts.flatMap { (id, account) ->
                (container.episodeCalendar.entries(id) + marks.localEpisodes(id)).map { account to it }
            }
        }
    }
    var markRevision by remember(accounts) { mutableIntStateOf(0) }
    var filter by remember(accounts) { mutableStateOf(FollowingFilter.PENDING) }
    var retry by remember(accounts) { mutableIntStateOf(0) }
    LaunchedEffect(accounts, retry) {
        val limit = Semaphore(3)
        accounts.forEach { (id, account) ->
            if (following[id] == null) launch {
                following[id] = limit.withPermit {
                    try {
                        withTimeoutOrNull(15_000) {
                            loadFollowingEpisodes(account, container.embyRepository, container.localMediaState, marks)
                        }
                    } catch (_: Exception) {
                        ensureActive()
                        null
                    }
                }
            }
        }
    }
    val nextLoading = following.size < accounts.size
    val nextFailure = following.values.any { it == null }
    val nextEpisodes = accounts.flatMap { (id, account) -> following[id].orEmpty().map { account to it } } +
        calendar.filter { accounts[it.first.providerId] == it.first }
    val visibleEpisodes = remember(nextEpisodes, marks, filter, markRevision) {
        followingRows(nextEpisodes, marks, filter)
    }
    var association by remember { mutableStateOf<LibraryAssetEntity?>(null) }
    Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 20.dp)) {
        Row { TextButton(onClick = onBack) { Text("返回") }; Text(module?.let { "${it.title}继续记录" } ?: "继续播放与阅读", Modifier.padding(12.dp), style = MaterialTheme.typography.headlineSmall) }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(vertical = 12.dp)) {
            if (accounts.isNotEmpty()) item {
                Text("下一集", style = MaterialTheme.typography.titleMedium)
                if (nextEpisodes.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FollowingFilter.entries.forEach { option ->
                            FilterChip(selected = option == filter, onClick = { filter = option }, label = { Text(option.label) })
                        }
                    }
                    Text("显示 Emby 下一集、本机追剧日历和标记过的分集。标记仅存本机，续播位置保持不变。", style = MaterialTheme.typography.bodySmall)
                    if (visibleEpisodes.isEmpty() && !nextLoading) Text(when (filter) {
                        FollowingFilter.THIS_WEEK -> "暂无已确认在本周播出的分集，日期未知的分集可在待看中查看。"
                        FollowingFilter.PENDING -> "暂时没有待看分集"
                        FollowingFilter.WATCHED -> "暂无标记为已看的分集"
                    })
                }
                if (nextLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (nextFailure && !nextLoading) TextButton(onClick = {
                    following.filterValues { it == null }.keys.forEach(following::remove)
                    retry++
                }) { Text("下一集加载失败，重试") }
            }
            items(visibleEpisodes, key = { "next:${it.key}" }) { episode ->
                val (account, item) = episode
                Card { Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(item.name, style = MaterialTheme.typography.titleMedium)
                    Text(listOfNotNull(item.seriesName, item.seasonNumber?.let { "第 ${it} 季" },
                        item.episodeNumber?.let { "第 ${it} 集" }, episode.date?.let { "$it 播出" }).joinToString(" · "))
                    Text("Emby · ${account.userName}", style = MaterialTheme.typography.bodySmall)
                    FlowRow {
                        val notAired = episode.date != null && !episodeHasAired(item.premiereDate, java.time.LocalDate.now())
                        TextButton(enabled = !notAired, onClick = { onContinue(ContinueRow("next:${account.providerId}:${item.id}", null, account.providerId, item.id, item.name, "EPISODE", 0, item.runTimeTicks?.div(10000), 0.0, 0)) }) { Text(if (notAired) "尚未播出" else "播放本集") }
                        if (item.type == "Episode" && item.id.isNotBlank()) TextButton(enabled = !notAired || episode.watched, onClick = {
                            marks.markEpisodes(account.providerId, listOf(item), !episode.watched)
                            markRevision++
                        }) { Text(if (episode.watched) "撤销已看" else "标为已看") }
                    }
                } }
            }
            when (rows.loadState.refresh) {
                is LoadState.Error -> item { TextButton(onClick = rows::retry) { Text("继续记录读取失败，重试") } }
                is LoadState.Loading -> if (!nextLoading && rows.itemCount == 0) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                is LoadState.NotLoading -> if (rows.itemCount == 0 && nextEpisodes.isEmpty() && !nextLoading && !nextFailure) {
                    item { Text("打开内容后，继续位置会显示在这里。") }
                }
            }
            items(rows.itemCount, key = rows.itemKey { it.rowId }) { index ->
                val row = rows[index] ?: return@items
                val fraction = row.progression
                val assetId = row.assetId
                Card { Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(row.title, style = MaterialTheme.typography.titleMedium)
                    Text(continueKind(row.kind), style = MaterialTheme.typography.labelMedium)
                    val source = container.providerRegistry.provider(row.providerId)?.descriptor?.name
                        ?: if (row.providerId == "local") "本机" else "已保存来源"
                    Text(source, style = MaterialTheme.typography.bodySmall)
                    if (fraction != null) {
                        LinearProgressIndicator(progress = { fraction.toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp))
                        Text("${(fraction.coerceIn(0.0, 1.0) * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
                    } else if (row.kind != "MUSIC") Text("总进度未知 · 可恢复已保存位置", style = MaterialTheme.typography.bodySmall)
                    FlowRow {
                        TextButton(onClick = { onContinue(row) }) { Text(if (row.kind == "MUSIC") "播放" else "继续") }
                        if (assetId != null) TextButton(onClick = { scope.launch { association = container.library.dao.asset(assetId) } }) { Text("作品与其他版本") }
                    }
                } }
            }
        }
    }
    association?.let { asset -> WorkAssociationSheet(container, asset, onDismiss = { association = null }, onOpen = { association = null; onOpen(it) }) }
}

@Composable internal fun WorkAssociationSheet(container: AppContainer, asset: LibraryAssetEntity, onDismiss: () -> Unit, onOpen: (LibraryAssetEntity) -> Unit) {
    val context = LocalContext.current
    val dao = remember { ShadowMediaDatabase.create(context).libraryStateDao() }
    val scope = rememberCoroutineScope()
    var workId by remember(asset.id) { mutableStateOf<String?>(null) }
    var selecting by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var message by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(asset.id) { workId = dao.rendition(asset.id)?.workId }
    val editions by remember(workId) { workId?.let(dao::editions) ?: flowOf(emptyList()) }.collectAsStateWithLifecycle(emptyList())
    val candidates = remember(query) { Pager(PagingConfig(30, enablePlaceholders = false)) {
        container.library.dao.shelf(ContentKind.entries.map { it.name }, "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%", false, false, true)
    }.flow }.collectAsLazyPagingItems()
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(20.dp)) {
            Text("作品与版本", style = MaterialTheme.typography.titleLarge)
            Text("${asset.title} · ${asset.format.uppercase()}", style = MaterialTheme.typography.titleMedium)
            Text("关联只把版本放在一起；每个版本保留各自的阅读或播放位置。", Modifier.padding(vertical = 12.dp), style = MaterialTheme.typography.bodyMedium)
            message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            FlowRow {
                TextButton(onClick = { selecting = !selecting }) { Text(if (selecting) "返回已关联版本" else "关联已有版本") }
                if (workId != null) TextButton(onClick = { scope.launch {
                    dao.unlink(asset.id); dao.cleanEmptyWorks(); workId = null
                } }) { Text("解除当前版本关联") }
            }
            if (selecting) {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("搜索已加入书库的版本") })
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(candidates.itemCount, key = candidates.itemKey { it.asset.id }) { index ->
                        val target = candidates[index]?.asset ?: return@items
                        TextButton(enabled = target.id != asset.id, onClick = { scope.launch {
                            try {
                                dao.associate(asset.id, target.id, target.title)
                                dao.collect(asset.id); dao.collect(target.id)
                                workId = dao.rendition(asset.id)?.workId; selecting = false
                            } catch (e: CancellationException) { throw e } catch (_: Exception) { message = "关联失败，条目可能已经移除" }
                        } }, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth()) { Text(target.title); Text("${target.kind} · ${target.format.uppercase()}", style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                }
            } else {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    items(editions, key = { it.id }) { edition ->
                        TextButton(onClick = { onOpen(edition) }, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth()) { Text(edition.title); Text(edition.format.uppercase(), style = MaterialTheme.typography.labelSmall) }
                        }
                    }
                    if (editions.isEmpty()) item { Text("尚未关联其他版本") }
                }
            }
        }
    }
}

package com.shadow.media.reading

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.shadow.media.library.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal enum class ContentsPosition { CURRENT_CHAPTER, PAGE_START }

/**
 * Shared by book details and the native reader. Browsing never writes reading progress.
 * currentOrdinal is the zero-based position in the full directory, including volume headings.
 */
@Composable
fun NovelContentsPanel(
    repository: NovelRepository, connection: CatalogConnection?, workId: String, versionId: String,
    enabled: Boolean, onOpen: (JSONObject) -> Unit, modifier: Modifier = Modifier,
    currentId: String? = null, currentOrdinal: Int? = null,
    downloadedChapters: suspend () -> List<JSONObject> = { emptyList() },
    contentScope: String? = connection?.let(::novelScope),
    retainedPages: MutableMap<Pair<NovelContentsQuery, String?>, JSONObject>? = null,
    currentLabel: String = "正在阅读",
    onFullContents: (() -> Unit)? = null,
) {
    val preview = onFullContents != null
    val limit = if (preview) 5 else 100
    key(connection?.id, contentScope, workId, versionId, limit) {
        var term by rememberSaveable { mutableStateOf("") }
        var descending by rememberSaveable { mutableStateOf(false) }
        var offset by rememberSaveable { mutableIntStateOf((currentOrdinal ?: 0).coerceAtLeast(0) / limit * limit) }
        var anchorId by rememberSaveable { mutableStateOf(currentId) }
        var positionInitialized by rememberSaveable { mutableStateOf(currentId != null) }
        var locatedRow by rememberSaveable(currentId) { mutableStateOf<Int?>(null) }
        val query = NovelContentsQuery(versionId, term, descending, offset, limit)
        var onlyDownloads by rememberSaveable { mutableStateOf(false) }
        val pageKey = query to anchorId
        var page by remember(pageKey, onlyDownloads) { mutableStateOf<JSONObject?>(retainedPages?.get(pageKey).takeUnless { onlyDownloads }) }
        var loading by remember(pageKey, onlyDownloads) { mutableStateOf(true) }
        var error by remember(pageKey, onlyDownloads) { mutableStateOf<String?>(null) }
        var retry by remember { mutableIntStateOf(0) }
        var showDownloads by rememberSaveable { mutableStateOf(false) }
        val cacheUpdates by repository.cache.changes.collectAsState()
        suspend fun downloadedRows() = withContext(Dispatchers.IO) {
            if (contentScope != null) repository.cache.chapters(contentScope, workId, versionId) else downloadedChapters()
        }
        // A book preview only needs badges for its visible rows, even with thousands of local chapters.
        val previewPage = page.takeIf { preview }
        val inventory = produceState<Result<List<JSONObject>>?>(null, contentScope, cacheUpdates, retry, previewPage) {
            value = null
            if (preview && previewPage == null) return@produceState
            value = try {
                if (previewPage != null && contentScope != null) {
                    val rows = previewPage.novelObjects("items")
                    val available = repository.cache.chapterWindows(contentScope, workId, versionId, rows.map { it.getString("id") })
                    Result.success(rows.filter { it.getString("id") in available })
                } else Result.success(downloadedRows())
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Result.failure(e) }
        }
        val downloaded = remember(inventory.value) {
            inventory.value?.getOrNull().orEmpty().mapTo(mutableSetOf()) { it.getString("id") }
        }
        suspend fun cachedChapters() = if (preview) downloadedRows()
            else snapshotFlow { inventory.value }.filterNotNull().first().getOrThrow()
        LaunchedEffect(currentId) {
            if (!positionInitialized && currentId != null) { anchorId = currentId; positionInitialized = true }
        }
        LaunchedEffect(query, retry, anchorId, onlyDownloads, if (onlyDownloads) inventory.value else null) {
            loading = true; error = null
            try {
                if (onlyDownloads) {
                    val rows = cachedChapters()
                    page = withContext(Dispatchers.Default) { novelOfflineContents(rows, query, anchorId) }
                    return@LaunchedEffect
                }
                try {
                    requireNotNull(connection) { "连接已移除" }
                    page = repository.get(connection, listOf("works", workId, "contents"), query.parameters() + listOfNotNull(anchorId?.let { "anchor_id" to it })).also {
                        require(it.optString("version_id") == versionId) { "目录版本已变化，请返回作品重新选择" }
                    }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    val saved = contentScope?.let { repository.cache.savedDirectory(it, workId, versionId) }
                    val cached = if (saved == null) cachedChapters() else emptyList()
                    if (saved == null && cached.isEmpty()) throw e
                    page = withContext(Dispatchers.Default) {
                        saved?.let { novelSavedDirectoryContents(it, query, anchorId) } ?: novelOfflineContents(cached, query, anchorId)
                    }
                    error = if (e is NovelApiException && e.status in setOf(401, 403)) "登录已失效，当前显示本机目录" else if (saved == null) "暂时无法获取完整目录，当前仅显示本机已下载目录" else null
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "目录加载失败，请重试" }
            finally {
                if (!onlyDownloads) page?.let { retainedPages?.put(pageKey, it) }
                if (retainedPages != null && retainedPages.size > 12) retainedPages.keys.firstOrNull { it != pageKey }?.let(retainedPages::remove)
                loading = false
            }
        }
        LaunchedEffect(page, currentId) {
            val result = page ?: return@LaunchedEffect
            if (currentId == null || currentOrdinal != null || query.q.isNotBlank() || result.optBoolean("_downloaded_only")) return@LaunchedEffect
            val index = result.novelObjects("items").indexOfFirst { it.optString("id") == currentId }
            if (index >= 0) {
                val position = result.optInt("offset", query.offset) + index
                val total = result.optInt("total")
                if (position in 0 until total) locatedRow = if (query.descending) total - position - 1 else position
            }
        }
        val currentRow = currentOrdinal ?: locatedRow
        Column(modifier) {
            if (contentScope != null && !preview) {
                TextButton(onClick = { showDownloads = !showDownloads }) { Icon(Icons.Rounded.Download, null); Spacer(Modifier.width(6.dp)); Text(if (showDownloads) "收起缓存与下载" else "缓存与下载") }
                if (showDownloads) Dialog(onDismissRequest = { showDownloads = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
                    Surface(shape = MaterialTheme.shapes.extraLarge, modifier = Modifier.fillMaxWidth(.94f).widthIn(max = 560.dp)
                        .heightIn(max = with(androidx.compose.ui.platform.LocalDensity.current) { LocalWindowInfo.current.containerSize.height.toDp() * .9f }).imePadding()) {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { IconButton(onClick = { showDownloads = false }) { Icon(Icons.Rounded.Close, "关闭缓存与下载") } }
                            NovelDownloadPanel(repository, connection, contentScope, workId, versionId, currentRow)
                        }
                    }
                }
            }
            NovelContentsBody(query, page, loading, error, downloaded, currentId, currentRow, enabled,
                onQuery = { next, position ->
                    term = next.q; descending = next.descending; offset = next.offset
                    anchorId = currentId.takeIf { position == ContentsPosition.CURRENT_CHAPTER }
                }, onRetry = { retry++ }, onOpen = { id ->
                    val chapter = page?.novelObjects("items")?.firstOrNull { it.optString("id") == id }
                        ?: page?.optJSONObject("latest")?.takeIf { it.optString("id") == id }
                    chapter?.let(onOpen)
                }, currentLabel = currentLabel, onlyDownloads = onlyDownloads, onFullContents = onFullContents, onToggleDownloads = {
                    onlyDownloads = !onlyDownloads
                    offset = 0
                    anchorId = null
                })
        }
    }
}

@Composable
internal fun ColumnScope.NovelContentsBody(
    query: NovelContentsQuery, page: JSONObject?, loading: Boolean, error: String?, downloaded: Set<String>,
    currentId: String?, currentOrdinal: Int?, enabled: Boolean,
    onQuery: (NovelContentsQuery, ContentsPosition) -> Unit, onRetry: () -> Unit, onOpen: (String) -> Unit,
    currentLabel: String = "正在阅读",
    onlyDownloads: Boolean = false, onToggleDownloads: (() -> Unit)? = null,
    onFullContents: (() -> Unit)? = null,
) {
    var draft by rememberSaveable(query.q) { mutableStateOf(query.q) }
    var jump by rememberSaveable { mutableStateOf(false) }
    var number by rememberSaveable { mutableStateOf("") }
    var more by remember { mutableStateOf(false) }
    var pendingPosition by rememberSaveable { mutableStateOf<ContentsPosition?>(ContentsPosition.CURRENT_CHAPTER) }
    val focus = LocalFocusManager.current
    val list = rememberLazyListState()
    val entries = page?.novelObjects("items").orEmpty()
    val localOnly = page?.optBoolean("_downloaded_only") == true
    val total = page?.optInt("total") ?: 0
    if (!localOnly && page != null) {
        val all = page.optInt("version_total", -1)
        val readable = page.optInt("readable_total", -1)
        val other = page.optInt("other_total", -1)
        if (all >= 0 && readable >= 0 && other >= 0 && all.toLong() == readable.toLong() + other)
            Text("本版 $all 项 · 可读 $readable 章 · 其他 $other 项", style = MaterialTheme.typography.labelSmall)
    }
    val start = page?.optInt("offset") ?: query.offset
    val pages = ((total - 1).coerceAtLeast(0) / query.limit) + 1
    val target = number.toIntOrNull()?.takeIf { it in 1..pages }
    val next = page?.let(::novelContentsNext)
    fun navigate(to: NovelContentsQuery, position: ContentsPosition = ContentsPosition.PAGE_START) {
        focus.clearFocus()
        pendingPosition = position
        onQuery(to, position)
    }
    fun search() { navigate(query.search(draft)) }
    fun go() { target?.let { navigate(query.copy(offset = (it - 1) * query.limit)); jump = false } }
    LaunchedEffect(query, loading, page != null, pendingPosition) {
        val position = pendingPosition ?: return@LaunchedEffect
        if (loading || page == null) return@LaunchedEffect
        val index = if (position == ContentsPosition.CURRENT_CHAPTER) entries.indexOfFirst { it.optString("id") == currentId } else 0
        if (onFullContents == null) list.scrollToItem(index.coerceAtLeast(0))
        pendingPosition = null
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (localOnly) "已下载 · $total 项" else if (query.q.isNotBlank()) "找到 $total 项" else "共 $total 项",
            Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (currentOrdinal != null || currentId != null) TextButton(onClick = { draft = ""; navigate(query.locate(currentOrdinal ?: 0), ContentsPosition.CURRENT_CHAPTER) }) { Text("当前章") }
        TextButton(onClick = { navigate(query.reverse()) }) { Text(if (query.descending) "倒序" else "正序") }
        Box {
            IconButton(onClick = { more = true }) { Icon(Icons.Rounded.MoreVert, "更多目录操作") }
            DropdownMenu(more, onDismissRequest = { more = false }) {
                if (onToggleDownloads != null && onFullContents == null) DropdownMenuItem(text = { Text(if (onlyDownloads) "显示完整目录" else "只看已下载") }, onClick = {
                    more = false
                    pendingPosition = ContentsPosition.PAGE_START
                    onToggleDownloads()
                })
                DropdownMenuItem(text = { Text("跳转页码") }, onClick = { more = false; jump = true })
                DropdownMenuItem(text = { Text("目录首页") }, onClick = { more = false; navigate(query.copy(offset = 0)) })
                DropdownMenuItem(text = { Text("目录末页") }, enabled = total > 0, onClick = { more = false; navigate(query.copy(offset = (pages - 1) * query.limit)) })
                DropdownMenuItem(text = { Text("刷新目录") }, enabled = !loading, onClick = { more = false; onRetry() })
            }
        }
    }
    if (jump) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(number, { number = it.filter(Char::isDigit).take(7) }, Modifier.weight(1f), singleLine = true,
            label = { Text("页码（1–$pages）") }, isError = number.isNotEmpty() && target == null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Go), keyboardActions = KeyboardActions(onGo = { go() }),
            trailingIcon = { IconButton(onClick = { jump = false; focus.clearFocus() }) { Icon(Icons.Rounded.Close, "收起页码跳转") } })
        FilledTonalButton(enabled = !loading && target != null, onClick = { go() }) { Text("跳转") }
    } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        OutlinedTextField(draft, { draft = it.take(200) }, Modifier.weight(1f), singleLine = true,
            leadingIcon = { Icon(Icons.Rounded.Search, null) }, placeholder = { Text(if (localOnly) "搜索已下载章节标题" else "搜索全书章节标题") },
            trailingIcon = { if (draft.isNotEmpty() || query.q.isNotEmpty()) IconButton(onClick = { draft = ""; navigate(query.search("")) }) { Icon(Icons.Rounded.Close, "清除章节搜索") } },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { search() }))
        TextButton(onClick = { search() }) { Text("查找") }
    }
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
    if (error != null) Row(verticalAlignment = Alignment.CenterVertically) {
        Text(error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        TextButton(enabled = !loading, onClick = onRetry) { Text("重试") }
    } else if (page?.has("_directory_cached") == true) Text("完整目录已缓存 · 未下载章节需联网获取", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    else if (page?.has("_cached_at") == true) Text("缓存目录 · 联网后可刷新", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    @Composable fun chapterRow(index: Int, entry: JSONObject) {
        val id = entry.getString("id")
        val active = id == currentId
        val readable = entry.optBoolean("readable")
        val missingDownload = localOnly && readable && id !in downloaded
        Surface(onClick = { focus.clearFocus(); onOpen(id) }, enabled = enabled && !loading && readable && !missingDownload,
            modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp),
            color = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface) {
            Row(Modifier.heightIn(min = if (onFullContents == null) 60.dp else 48.dp).padding(horizontal = 12.dp, vertical = if (onFullContents == null) 12.dp else 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                // Server ordinals may be sparse. A filtered page without row offsets has no reliable book-wide number.
                val number = when {
                    entry.optInt("row_offset", -1) >= 0 -> entry.getInt("row_offset") + 1
                    localOnly || query.q.isNotBlank() -> null
                    query.descending -> total - start - index
                    else -> start + index + 1
                }
                if (number != null) Text(number.toString(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    entry.optJSONObject("source_meta")?.let { meta ->
                        if (meta.optBoolean("vip")) Text(if (meta.optBoolean("paid")) "VIP · 已购" else "VIP · 正文可用性待获取", style = MaterialTheme.typography.labelSmall)
                    }
                    Text(entry.optString("title"), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal)
                    if (missingDownload) Text("本机缓存已移除", style = MaterialTheme.typography.labelSmall)
                    else if (active || !readable) Text(if (active) currentLabel else "不可读项", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
                if (id in downloaded) Icon(Icons.Rounded.OfflinePin, "已下载", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    val empty = !loading && page != null && entries.isEmpty()
    @Composable fun emptyState() {
        ReaderEmptyState(Icons.Rounded.SearchOff, "没有匹配的章节", if (localOnly && query.q.isBlank()) "此版本暂无已下载章节。" else if (query.q.isBlank()) "此版本暂无目录，可返回选择其他版本。" else "试试更短的章节名，或清除关键词。")
    }
    if (onFullContents != null) {
        // Keep a single vertical scroll owner on the work detail page.
        if (empty) emptyState()
        entries.take(query.limit).forEachIndexed { index, entry -> chapterRow(index, entry) }
        TextButton(onClick = onFullContents, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text("完整目录与下载")
        }
    } else {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, overscrollEffect = null,
            contentPadding = PaddingValues(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (empty) item { emptyState() }
            itemsIndexed(entries, key = { _, row -> row.getString("id") }) { index, entry -> chapterRow(index, entry) }
        }
    }
    HorizontalDivider()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        IconButton(enabled = !loading && start > 0, onClick = { navigate(query.copy(offset = (start - query.limit).coerceAtLeast(0))) }) { Icon(Icons.Rounded.ChevronLeft, "上一页目录") }
        TextButton(enabled = page != null, onClick = { jump = !jump }) { Text("${if (total == 0) 0 else start / query.limit + 1} / ${if (total == 0) 0 else pages} 页") }
        page?.optJSONObject("latest")?.let { latest ->
            TextButton(enabled = enabled && !loading && latest.optBoolean("readable"), onClick = { focus.clearFocus(); onOpen(latest.getString("id")) }) { Text("读末章") }
        }
        IconButton(enabled = !loading && next != null, onClick = { next?.let { navigate(query.copy(offset = it)) } }) { Icon(Icons.Rounded.ChevronRight, "下一页目录") }
    }
}

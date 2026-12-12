package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

@Composable
internal fun MdcPlaylistPanel(
    provider: MdcMediaProvider, shelf: MdcPlaylistShelf, modern: Boolean,
    selected: String, text: String, changeText: (String) -> Unit, select: (String) -> Unit,
    scroll: LazyGridState, loader: MdcImageLoader?, list: Boolean, spaceAction: (@Composable () -> Unit)? = null,
    open: (String) -> Unit,
) {
    val root = selected.isBlank()
    val target = MdcListQuery(selected, if (modern) text.trim() else "", modern)
    val directory = shelf.directory
    val page = shelf.page?.takeIf { !root && it.query == target }
    var attempt by remember(target) { mutableIntStateOf(0) }
    var append by remember(target) { mutableStateOf(false) }
    var loading by remember(target) { mutableStateOf(false) }
    var error by remember(target) { mutableStateOf<String?>(null) }
    var message by remember(target) { mutableStateOf<String?>(null) }
    var creating by remember { mutableStateOf(false) }
    fun reload(more: Boolean = false) {
        append = more
        attempt++
    }
    LaunchedEffect(provider, target, attempt, shelf.generation) {
        if (attempt == 0 && (if (root) directory != null else page != null)) return@LaunchedEffect
        loading = true
        error = null
        try {
            if (root) shelf.refreshDirectory(provider, modern)
            else {
                if (attempt == 0 && target.text.isNotEmpty()) delay(300)
                val reset = shelf.loadPage(provider, target, append)
                if (reset) message = "片单已变更，已重新载入"
                if (reset || !append) scroll.scrollToItem(0)
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "片单读取失败" }
        finally { loading = false }
    }
    LaunchedEffect(target, page?.nextOffset, loading, error) {
        if (loading || error != null || page?.nextOffset == null) return@LaunchedEffect
        snapshotFlow {
            val info = scroll.layoutInfo
            scroll.firstVisibleItemIndex > 0 && (info.visibleItemsInfo.lastOrNull()?.index ?: -1) >= info.totalItemsCount - 5
        }.first { it }
        reload(true)
    }
    if (creating) MdcNewPlaylistDialog(provider, dismiss = { creating = false }) { saved ->
        creating = false
        shelf.invalidate(saved.id)
        changeText("")
        message = "已新建「${saved.name}」"
    }
    val visible = remember(directory, text) { directory?.filter { it.name.contains(text.trim(), ignoreCase = true) } }
    val name = if (root) "我的片单" else page?.name ?: directory?.find { it.id == selected }?.name ?: "片单作品"
    val single = !root && (list || !modern)
    LazyVerticalGrid(if (single) GridCells.Fixed(1) else GridCells.Adaptive(136.dp),
        state = scroll, contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item(key = "header", span = { GridItemSpan(maxLineSpan) }) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    if (!root) TextButton(onClick = { select("") }) { Text("所有片单") }
                    if (root && modern) TextButton(onClick = { creating = true }) { Text("新建片单") }
                    IconButton(onClick = { reload() }, enabled = !loading) { Icon(Icons.Rounded.Refresh, "刷新片单") }
                }
                if (root) spaceAction?.invoke()
                if (root || modern) MdcSearchField(text, if (root) "搜索片单" else "在片单内搜索", changeText) {
                    if (!root) reload()
                }
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error != null) {
                    Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { reload(append) }) { Text("重试") }
                }
                message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                if (root && visible != null && !loading && error == null && visible.isEmpty()) {
                    Text(when {
                        text.isNotBlank() -> "没有匹配的片单"
                        modern -> "还没有片单。可以从作品详情添加，也可以在作品库保存筛选。"
                        else -> "暂无片单"
                    })
                } else if (page != null) {
                    Text(if (page.total > 0) "已显示 ${page.rows.size} / ${page.total} 部"
                        else if (text.isBlank()) "这份片单暂无作品" else "片单内无匹配作品",
                        style = MaterialTheme.typography.labelLarge)
                }
            }
        }
        if (root) {
            items(visible.orEmpty(), key = { it.id }) { row ->
                Card(onClick = { select(row.id) }) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(row.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text((if (row.dynamic) "动态 · " else "") + "${row.count} 部作品",
                            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        } else if (page != null) {
            itemsIndexed(page.rows, key = { _, work -> work.key.stableId }) { index, work ->
                if (modern) MdcCatalogCard(work, loader, list) { open(work.key.itemId) }
                else Card(onClick = { open(work.key.itemId) }, modifier = Modifier.fillMaxWidth()) {
                    Text("${index + 1}  ·  ${work.title}", Modifier.padding(16.dp))
                }
            }
            if (page.nextOffset != null || error != null && page.rows.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    OutlinedButton(enabled = !loading, onClick = { reload(error == null || append) }) {
                        Text(if (error != null) "重试加载" else if (loading) "正在加载…" else "加载更多作品")
                    }
                }
            }
        }
    }
}

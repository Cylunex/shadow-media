package com.shadow.media

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shadow.media.model.MediaKey
import com.shadow.media.model.UnifiedMediaItem

internal data class MdcWorkWindow(
    val items: List<UnifiedMediaItem>, val index: Int, val total: Int, val more: Boolean,
) {
    val current get() = items[index].key
}

/** Details inherit the exact on-screen order, including a shuffled catalog or a filtered playlist. */
internal fun MdcCatalogState.workWindow(
    current: MediaKey, search: MdcWorkQuery, shelf: MdcPlaylistShelf, list: MdcListQuery?,
): MdcWorkWindow? {
    val page = if (list != null) shelf.page?.takeIf { it.query == list } ?: return null else null
    if (page == null && loadedQuery != search) return null
    val items = page?.rows ?: rows
    val index = items.indexOfFirst { it.key == current }
    if (index < 0) return null
    val more = if (page == null) cursor != null else page.nextOffset != null
    return MdcWorkWindow(items, index, maxOf(page?.total ?: total, items.size), more)
}

internal suspend fun MdcCatalogState.extendWorkWindow(
    provider: MdcMediaProvider, window: MdcWorkWindow, search: MdcWorkQuery,
    shelf: MdcPlaylistShelf, list: MdcListQuery?,
): MdcWorkWindow? {
    if (!window.more || window.index != window.items.lastIndex || window.current.providerId != provider.descriptor.id) return null
    val active = workWindow(window.current, search, shelf, list) ?: return null
    if (active.items !== window.items || !active.more) return null
    // A stale cursor/revision restarts the list. Do not reuse its old position in the new order.
    val appended = if (list == null) loadWorks(provider, search, cursor ?: return null)
        else !shelf.loadPage(provider, list, append = true)
    if (!appended) return null
    return workWindow(window.current, search, shelf, list)?.takeIf { it.index == window.index }
}

@Composable
internal fun MdcWorkNavigation(
    window: MdcWorkWindow, loader: MdcImageLoader?, busy: Boolean, more: () -> Unit, select: (Int) -> Unit,
) {
    var picker by remember(window.current) { mutableStateOf(false) }
    Row(Modifier.widthIn(max = 320.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(enabled = !busy && window.index > 0, onClick = { select(window.index - 1) }) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "上一部作品")
        }
        TextButton(enabled = !busy, modifier = Modifier.weight(1f), onClick = { picker = true },
            contentPadding = PaddingValues(horizontal = 2.dp)) {
            Text("${window.index + 1} / ${window.total}", maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Rounded.ArrowDropDown, "选择作品")
        }
        IconButton(enabled = !busy && (window.index < window.items.lastIndex || window.more), onClick = {
            if (window.index == window.items.lastIndex) more() else select(window.index + 1)
        }) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "下一部作品")
        }
    }
    if (picker) AlertDialog(
        onDismissRequest = { picker = false },
        title = { Text("选择作品") },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp), state = rememberLazyListState((window.index - 1).coerceAtLeast(0))) {
                itemsIndexed(window.items, key = { _, item -> item.key.stableId }) { index, item ->
                    val active = index == window.index
                    Row(Modifier.fillMaxWidth().semantics { selected = active }.clickable {
                        picker = false
                        if (!active) select(index)
                    }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("${index + 1}", style = MaterialTheme.typography.labelLarge)
                        if (loader != null) MdcArtwork(item.posterUrl, item.title, loader, Modifier.width(42.dp).height(56.dp))
                        Column(Modifier.weight(1f)) {
                            Text(item.title, style = MaterialTheme.typography.titleSmall,
                                color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            if (!item.subtitle.isNullOrBlank()) Text(item.subtitle.orEmpty(),
                                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { picker = false }) { Text("关闭") } },
    )
}

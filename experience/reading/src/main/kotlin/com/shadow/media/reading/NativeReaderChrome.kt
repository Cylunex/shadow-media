package com.shadow.media.reading

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shadow.media.database.ContentAnnotationEntity
import com.shadow.media.library.LibraryRepository
import kotlin.math.roundToInt

@Composable
internal fun NativeReaderHeader(title: String, chapter: String, status: String?, enabled: Boolean, onBack: () -> Unit, onClose: () -> Unit, onBookmark: () -> Unit, conflict: (@Composable () -> Unit)? = null, night: Boolean = false, onToggleNight: (() -> Unit)? = null, onPanel: (String) -> Unit = {}, sources: Boolean = false) {
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp) {
        Column(Modifier.fillMaxWidth().statusBarsPadding().padding(bottom = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "退出阅读") }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    Text(chapter, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                IconButton(enabled = enabled, onClick = onBookmark) { Icon(Icons.Rounded.BookmarkAdd, "添加书签") }
                onToggleNight?.let { toggle ->
                    IconButton(onClick = toggle) { Icon(if (night) Icons.Rounded.LightMode else Icons.Rounded.DarkMode, if (night) "恢复日间纸张" else "切换夜间阅读") }
                }
                IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "收起阅读菜单") }
            }
            status?.let { Text(it, Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                if (sources) TextButton(enabled = enabled, onClick = { onPanel("书源") }) { Icon(Icons.Rounded.SwapHoriz, null, Modifier.size(18.dp)); Text("换源") }
                TextButton(enabled = enabled, onClick = { onPanel("搜索") }) { Text("搜正文") }
                TextButton(enabled = enabled, onClick = { onPanel("替换") }) { Text("替换") }
                TextButton(enabled = enabled, onClick = { onPanel("书签") }) { Text("书签") }
            }
            conflict?.invoke()
        }
    }
}

@Composable
internal fun NativeReaderControls(
    chapter: String, pageLabel: String, progress: Float, enabled: Boolean, narrating: Boolean,
    canReturn: Boolean, onReturn: () -> Unit, onSeek: (Float) -> Unit, onPrevious: () -> Unit,
    onNext: () -> Unit, onSpeak: () -> Unit, onPanel: (String) -> Unit, compact: Boolean = false,
    onForward: (() -> Unit)? = null,
) {
    Surface(shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp), color = MaterialTheme.colorScheme.surface, shadowElevation = 2.dp) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(vertical = 4.dp)) {
            if (!compact) Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(chapter, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.width(12.dp))
                Text("本章 ${(progress * 100).roundToInt()}% · $pageLabel", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                if (canReturn) IconButton(enabled = enabled, onClick = onReturn) {
                    Icon(Icons.AutoMirrored.Rounded.Undo, "返回跳转前的位置")
                }
                if (onForward != null) TextButton(enabled = enabled, onClick = onForward) { Text("前进") }
                ReaderProgressControl(progress, enabled, "本章", compact = true, modifier = Modifier.weight(1f), seek = onSeek)
                val speakLabel = if (narrating) "停止朗读" else "朗读"
                val speakIcon = if (narrating) Icons.Rounded.Stop else Icons.Rounded.PlayArrow
                if (compact) IconButton(enabled = enabled, onClick = onSpeak) { Icon(speakIcon, speakLabel) }
                else FilledTonalButton(enabled = enabled, onClick = onSpeak, contentPadding = PaddingValues(horizontal = 10.dp)) {
                    Icon(speakIcon, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(speakLabel)
                }
            }
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
            Row(Modifier.fillMaxWidth()) {
                ReaderTool("上一章", Icons.Rounded.ChevronLeft, enabled, Modifier.weight(1f), compact, onPrevious)
                listOf("目录" to Icons.AutoMirrored.Rounded.MenuBook, "排版" to Icons.Rounded.TextFields,
                    "听读" to Icons.Rounded.Headphones, "更多" to Icons.Rounded.MoreHoriz).forEach { (label, icon) ->
                    ReaderTool(label, icon, enabled, Modifier.weight(1f)) { onPanel(label) }
                }
                ReaderTool("下一章", Icons.Rounded.ChevronRight, enabled, Modifier.weight(1f), compact, onNext)
            }
        }
    }
}

@Composable private fun ReaderTool(label: String, icon: ImageVector, enabled: Boolean, modifier: Modifier,
    iconOnly: Boolean = false, onClick: () -> Unit) {
    Surface(onClick = onClick, enabled = enabled, modifier = modifier, color = MaterialTheme.colorScheme.surface.copy(alpha = 0f)) {
        Column(Modifier.heightIn(min = 60.dp).padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
            Icon(icon, if (iconOnly) label else null, Modifier.size(22.dp))
            if (!iconOnly) Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}

@Composable internal fun NativeReaderMoreTools(hasSources: Boolean, enabled: Boolean, onStart: () -> Unit, onPanel: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        @Composable fun tool(label: String, icon: ImageVector, action: () -> Unit) {
            TextButton(enabled = enabled, onClick = action, modifier = Modifier.fillMaxWidth()) {
                Icon(icon, null, Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Text(label, Modifier.weight(1f))
            }
        }
        tool("回到章首", Icons.Rounded.VerticalAlignTop, onStart)
        if (hasSources) tool("换源与版本", Icons.Rounded.SwapHoriz) { onPanel("书源") }
        tool("搜正文", Icons.Rounded.Search) { onPanel("搜索") }
        tool("正文替换", Icons.Rounded.FindReplace) { onPanel("替换") }
        tool("书签与摘录", Icons.Rounded.Bookmarks) { onPanel("书签") }
        HorizontalDivider()
        Text("轻点中间打开菜单，左右两侧翻页。长按正文选字，拖动两端手柄调整范围。", Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable internal fun ReaderEmptyState(icon: ImageVector, title: String, detail: String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(icon, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable internal fun ColumnScope.NativeReaderBookmarks(marks: List<ContentAnnotationEntity>, enabled: Boolean, onOpen: (ContentAnnotationEntity) -> Unit, onDelete: (ContentAnnotationEntity) -> Unit, onEdit: ((ContentAnnotationEntity) -> Unit)? = null) {
    var filter by remember { mutableStateOf("全部") }
    Row {
        listOf("全部", "书签", "摘录").forEach { label ->
            FilterChip(selected = filter == label, onClick = { filter = label }, label = { Text(label) })
        }
    }
    val visible = marks.filter { mark ->
        val excerpt = runCatching { org.json.JSONObject(mark.locatorJson).let { it.has("selection_end") || !it.optJSONObject("text")?.optString("highlight").isNullOrBlank() } }.getOrDefault(false)
        filter == "全部" || if (filter == "摘录") excerpt else !excerpt
    }
    if (visible.isEmpty()) ReaderEmptyState(Icons.Rounded.Bookmarks, "还没有书签", "阅读菜单右上角可添加书签，长按正文可保存摘录。", Modifier.weight(1f))
    else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(visible, key = { it.id }) { mark ->
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(onClick = { onOpen(mark) }, enabled = enabled, color = MaterialTheme.colorScheme.surfaceContainerLow, modifier = Modifier.weight(1f)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(mark.note.ifBlank { "书签" }, maxLines = 3, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                            Text("点击回到原文", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    IconButton(enabled = enabled, onClick = { onDelete(mark) }) { Icon(Icons.Rounded.DeleteOutline, "删除书签") }
                }
            }
        }
    }
}

internal suspend fun deleteReaderBookmark(library: LibraryRepository, mark: ContentAnnotationEntity, snackbar: SnackbarHostState) {
    library.dao.removeAnnotation(mark.id)
    if (snackbar.showSnackbar("已删除书签", actionLabel = "撤销", duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed)
        library.dao.putAnnotation(mark)
}

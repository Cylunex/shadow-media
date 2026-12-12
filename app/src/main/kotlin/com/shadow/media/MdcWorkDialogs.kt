package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.shadow.media.model.UnifiedMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun MdcSourceDialog(
    choice: MdcWorkPlan, progress: List<MdcVersionProgress>, busy: Boolean, error: String?,
    onClose: () -> Unit, onSearch: () -> Unit,
    onBrowse: (() -> Unit)? = null, onShare: ((String, Long) -> Unit)? = null,
    onPlay: (JSONObject, Long?) -> Unit,
) {
    val records = remember(progress) { progress.associateBy { it.version } }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("在线版本与线路") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    choice.needsVersionSupport -> Text("MDC 返回的线路缺少版本标识，请更新 MDC 服务后重试。")
                    choice.versionMissing -> {
                        Text("上次观看的版本暂不可用，其他版本会使用各自的观看记录。")
                        if (choice.sources.isEmpty() && onBrowse != null) {
                            OutlinedButton(enabled = !busy, onClick = onBrowse) { Text("查找其他版本") }
                        }
                    }
                    choice.sources.isEmpty() -> Text("暂无可直接播放的在线线路")
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                LazyColumn(Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    itemsIndexed(choice.sources) { index, source ->
                        val version = source.getString("version_id")
                        val record = records[version]
                        val label = source.optString("label").takeUnless { it.isBlank() || it == "null" }
                            ?: "线路 ${index + 1}"
                        val format = when (source.optString("mime_type").lowercase()) {
                            "application/vnd.apple.mpegurl", "application/x-mpegurl" -> "HLS"
                            "video/mp4" -> "MP4"
                            "video/webm" -> "WebM"
                            "video/x-matroska" -> "MKV"
                            else -> null
                        }
                        val action = when {
                            record == null -> "播放"
                            record.completed -> "已看完 · 重播"
                            else -> "继续 ${formatDuration(record.positionMs)}"
                        }
                        OutlinedCard(onClick = { onPlay(source, record?.positionMs) }, enabled = !busy,
                            modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(label, style = MaterialTheme.typography.titleSmall)
                                    Text(listOfNotNull(format, action).joinToString(" · "), color = MaterialTheme.colorScheme.primary)
                                    if (record != null && !record.completed) {
                                        TextButton(enabled = !busy, onClick = { onPlay(source, 0L) }) { Text("从头播放") }
                                    }
                                }
                                if (onShare != null) IconButton(enabled = !busy, onClick = {
                                    onShare(version, record?.positionMs ?: 0L)
                                }) {
                                    Icon(Icons.Rounded.Share, "分享 $label 的播放接力链接")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(if (busy) "取消播放" else "关闭") } },
        dismissButton = { TextButton(enabled = !busy, onClick = onSearch) { Text("去影视仓找片") } },
    )
}

@Composable
internal fun MdcBindingDialog(
    provider: MdcMediaProvider, work: UnifiedMediaItem, onClose: () -> Unit, onBound: (String) -> Unit,
) = key(provider, work.key) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf(work.mdcMatchQuery()) }
    var attempt by remember { mutableIntStateOf(0) }
    var saving by remember { mutableStateOf(false) }
    val term = query.trim()
    var candidates by remember(term, attempt) { mutableStateOf<List<Pair<String, String>>?>(null) }
    var error by remember(term, attempt) { mutableStateOf<String?>(null) }
    LaunchedEffect(provider, work.key, term, attempt) {
        if (term.isBlank()) return@LaunchedEffect
        delay(300)
        try { candidates = provider.candidates(work.key, term).distinctBy { it.first } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "无法读取 Emby 候选" }
    }
    AlertDialog(
        onDismissRequest = { if (!saving) onClose() },
        title = { Text("关联 Emby 影片") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it.take(200) }, enabled = !saving, singleLine = true,
                    label = { Text("搜索番号或片名") }, modifier = Modifier.fillMaxWidth())
                if (saving || term.isNotBlank() && candidates == null && error == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error)
                    if (candidates == null) TextButton(onClick = { attempt++ }) { Text("重试搜索") }
                }
                if (candidates?.isEmpty() == true) Text("未找到影片，试试其他片名或番号")
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(candidates.orEmpty(), key = { it.first }) { (id, title) ->
                        TextButton(enabled = !saving, onClick = {
                            saving = true
                            error = null
                            scope.launch {
                                try {
                                    provider.bind(work.key, id)
                                    onBound(title.ifBlank { id })
                                } catch (e: CancellationException) { throw e }
                                catch (e: Exception) { error = e.message ?: "无法保存 Emby 关联" }
                                finally { saving = false }
                            }
                        }) { Text("$title · $id") }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !saving, onClick = onClose) { Text("关闭") } },
    )
}

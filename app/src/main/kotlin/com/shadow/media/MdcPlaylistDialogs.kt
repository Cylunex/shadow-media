package com.shadow.media

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun MdcNewPlaylistDialog(
    provider: MdcMediaProvider, workId: String? = null, rules: MdcWorkQuery? = null,
    dismiss: () -> Unit, saved: (MdcListInfo) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf(rules?.text.orEmpty()) }
    val requestId = rememberSaveable(name.trim(), workId, rules) { UUID.randomUUID().toString() }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(onDismissRequest = { if (!busy) dismiss() },
        title = { Text(if (rules == null) "新建片单" else "保存为动态片单") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (rules != null) Text("保存当前搜索、筛选和排序，符合条件的新作品会自动加入。")
                OutlinedTextField(name, { name = it.take(300); error = null }, enabled = !busy,
                    singleLine = true, label = { Text("片单名称") })
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        }, confirmButton = {
            TextButton(enabled = !busy && name.isNotBlank(), onClick = {
                busy = true
                scope.launch {
                    try { saved(provider.newPlaylist(name, requestId, workId, rules)) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = e.message ?: "新建失败，请重试" }
                    finally { busy = false }
                }
            }) { Text(if (workId == null) "保存" else "新建并加入") }
        }, dismissButton = { TextButton(onClick = dismiss, enabled = !busy) { Text("取消") } })
}

@Composable
internal fun MdcPlaylistAction(provider: MdcMediaProvider, workId: String, shelf: MdcPlaylistShelf) {
    var show by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedButton(onClick = { show = true }) { Text("加入片单") }
        status?.let { Text(it, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis) }
    }
    if (show) MdcPlaylistPicker(provider, workId, { show = false }) { row, present ->
        shelf.invalidate(row.id)
        status = (if (present) "已加入" else "已移出") + "「${row.name}」"
    }
}

@Composable
internal fun MdcPlaylistPicker(
    provider: MdcMediaProvider, workId: String, dismiss: () -> Unit, changed: (MdcListInfo, Boolean) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var lists by remember { mutableStateOf<List<MdcListInfo>?>(null) }
    var text by rememberSaveable { mutableStateOf("") }
    var creating by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var writing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(reload) {
        loading = true
        try { lists = provider.listDirectory(true, workId); error = null }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "未能读取片单" }
        finally { loading = false }
    }
    if (creating) {
        MdcNewPlaylistDialog(provider, workId, dismiss = { creating = false }) {
            changed(it, true)
            dismiss()
        }
        return
    }
    AlertDialog(onDismissRequest = { if (!writing) dismiss() }, title = { Text("手选片单") }, text = {
        val visible = lists.orEmpty().filter { it.name.contains(text.trim(), ignoreCase = true) }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
            if (lists.orEmpty().size > 4) item { MdcSearchField(text, "搜索片单", { text = it }) {} }
            if (loading || writing) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            error?.let { message -> item {
                Text(message, color = MaterialTheme.colorScheme.error)
                TextButton(enabled = !loading, onClick = { reload++ }) { Text("刷新片单") }
            } }
            if (visible.isEmpty() && !loading && error == null) item {
                Text(if (text.isBlank()) "新建一份手选片单，收藏这部作品。" else "没有匹配的片单")
            }
            items(visible, key = { it.id }) { row ->
                Row(Modifier.fillMaxWidth().clickable(
                    enabled = !writing && !loading, role = Role.Checkbox,
                    onClickLabel = if (row.containsWork) "从片单移出" else "加入这份片单",
                ) {
                    if (writing) return@clickable
                    writing = true
                    scope.launch {
                        try {
                            val updated = provider.setMember(row, workId, !row.containsWork)
                            lists = lists.orEmpty().map { if (it.id == updated.id) updated else it }
                            changed(updated, updated.containsWork)
                            error = null
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { error = e.message ?: "片单更新未完成，请刷新" }
                        finally { writing = false }
                    }
                }.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(row.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("${row.count} 部", style = MaterialTheme.typography.labelSmall)
                    }
                    Checkbox(row.containsWork, onCheckedChange = null)
                }
            }
        }
    }, confirmButton = { TextButton(enabled = !writing, onClick = dismiss) { Text("完成") } },
        dismissButton = { TextButton(enabled = !writing, onClick = { creating = true }) { Text("新建片单") } })
}

@Composable
internal fun MdcPlaylistSpace(current: String, apply: (String) -> Unit) {
    var editing by remember { mutableStateOf(false) }
    TextButton(onClick = { editing = true }) {
        Text(if (current.isEmpty()) "统一账号片单 · 使用网页片单" else "网页片单 · 切换空间")
    }
    if (!editing) return
    var draft by rememberSaveable(current) { mutableStateOf(current) }
    val value = draft.trim()
    val valid = value.isEmpty() || value.matches(Regex("[A-Za-z0-9_-]{1,100}"))
    AlertDialog(onDismissRequest = { editing = false }, title = { Text("切换片单空间") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("从 MDC 网页「我的片单」复制片单标识。切换后显示对应片单，原片单保留。")
            OutlinedTextField(draft, { draft = it }, singleLine = true, isError = !valid, label = { Text("网页片单标识") })
            if (!valid) Text("仅支持 1 至 100 位字母、数字、下划线或短横线", color = MaterialTheme.colorScheme.error)
            if (current.isNotBlank()) TextButton(onClick = { editing = false; apply("") }) { Text("恢复统一账号片单") }
        } },
        confirmButton = { TextButton(enabled = valid && value != current,
            onClick = { editing = false; apply(value) }) { Text("切换") } },
        dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } })
}

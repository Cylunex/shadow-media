package com.shadow.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.cachedIn
import androidx.paging.compose.collectAsLazyPagingItems
import com.shadow.media.database.MusicDao
import com.shadow.media.database.MusicPlaylistEditRow
import com.shadow.media.database.MusicPlaylistEntity
import com.shadow.media.database.MusicPlaylistMatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun MusicPlaylistPicker(
    playlists: List<MusicPlaylistEntity>, dao: MusicDao, asset: String, added: (MusicPlaylistEntity) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var query by rememberSaveable(asset) { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val name = query.trim()
    val matches = remember(playlists, name) { playlists.filter { it.title.contains(name, ignoreCase = true) } }
    fun save(existing: MusicPlaylistEntity?) {
        if (saving) return
        saving = true
        error = null
        scope.launch {
            try {
                val destination = existing ?: newMusicPlaylist(name)
                if (existing == null) dao.createWithSong(destination, asset) else dao.append(destination.id, listOf(asset))
                added(destination)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "未能加入歌单，请重试" }
            finally { saving = false }
        }
    }
    OutlinedTextField(query, { query = it.take(120) }, Modifier.fillMaxWidth().padding(vertical = 8.dp),
        label = { Text("搜索或新建歌单") }, singleLine = true, enabled = !saving,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Rounded.Close, "清空搜索") } })
    if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    if (playlists.isEmpty() && name.isEmpty()) Text("输入歌单名称，即可新建并加入这首歌")
    key(name) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
            if (name.isNotBlank() && matches.none { it.title.equals(name, ignoreCase = true) }) item {
                TextButton(enabled = !saving, onClick = { save(null) }) {
                    Icon(Icons.Rounded.Add, null)
                    Text("新建并加入《$name》", maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            items(matches, key = { it.id }) { playlist ->
                TextButton(modifier = Modifier.fillMaxWidth(), enabled = !saving, onClick = { save(playlist) }) {
                    Text(playlist.title, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun MusicPlaylistEditor(
    playlist: MusicPlaylistEntity, dao: MusicDao, onExport: () -> Unit, onDelete: () -> Unit,
) = key(playlist.id) {
    val scope = rememberCoroutineScope()
    // Preserve absolute positions and refresh near the target of a long move without paging through every song.
    val entries = remember(dao, scope) {
        Pager(PagingConfig(pageSize = 50, maxSize = 250, enablePlaceholders = true, jumpThreshold = 150)) {
            dao.playlistEditor(playlist.id)
        }.flow.cachedIn(scope)
    }.collectAsLazyPagingItems()
    val state = entries.loadState
    // A Room invalidation may shrink the list before Compose has rebuilt the previous key range.
    // Use one immutable snapshot for both count and keys. Only hint the pager for its active generation.
    val snapshot = entries.itemSnapshotList
    MusicPlaylistEditorContent(playlist, dao, onExport, onDelete, snapshot.size,
        rowKey = { snapshot[it]?.entryId ?: it },
        rowAt = { if (entries.itemSnapshotList === snapshot) entries[it] else snapshot[it] },
        loading = state.refresh is LoadState.Loading,
        failed = state.refresh is LoadState.Error || state.append is LoadState.Error || state.prepend is LoadState.Error,
        retry = entries::retry)
}

@Composable
private fun MusicPlaylistEditorContent(
    playlist: MusicPlaylistEntity, dao: MusicDao, onExport: () -> Unit, onDelete: () -> Unit,
    count: Int, rowKey: (Int) -> Any, rowAt: (Int) -> MusicPlaylistEditRow?,
    loading: Boolean, failed: Boolean, retry: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var moving by remember { mutableStateOf<MusicPlaylistEditRow?>(null) }
    var reveal by remember { mutableStateOf<Pair<String, Int>?>(null) }
    reveal?.let { (id, index) ->
        // The previous first visible key can shift by one when Room presents the reordered page.
        // Finish the jump only when this occurrence has reached its new position.
        val arrived = index in 0 until count && rowKey(index) == id
        LaunchedEffect(id, index, arrived, failed) {
            if (arrived) list.requestScrollToItem(index)
            if (arrived || failed || index >= count) reveal = null
        }
    }
    var deleting by remember { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf<String?>(null) }
    val term = search.orEmpty().trim()
    var offset by rememberSaveable(term) { mutableIntStateOf(0) }
    var hit by remember(term, offset) { mutableStateOf<MusicPlaylistMatch?>(null) }
    var status by remember(term, offset) { mutableStateOf("") }
    LaunchedEffect(term, offset) {
        if (term.isEmpty()) return@LaunchedEffect
        status = "正在查找…"
        if (offset == 0) delay(180)
        try {
            dao.playlistMatch(playlist.id, term, offset).collect { result ->
                if (result == null && offset > 0) offset = 0
                hit = result
                status = if (result == null) "未找到匹配的歌曲"
                    else "第 ${result.position + 1} 项 · ${offset + 1} / ${result.total}"
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { status = "查找失败，请重新输入" }
    }
    LaunchedEffect(hit, count) {
        hit?.position?.takeIf { it in 0 until count }?.let { list.requestScrollToItem(it) }
    }
    fun edit(block: suspend () -> Unit) {
        if (busy) return
        search = null
        reveal = null
        busy = true
        error = null
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "歌单未能更新，请重试" }
            finally { busy = false }
        }
    }
    fun move(row: MusicPlaylistEditRow, destination: Int) = edit {
        if (!dao.moveToPosition(playlist.id, row.entryId, destination)) {
            error = "歌单已变化，请重新选择位置"
        } else if (destination <= list.firstVisibleItemIndex ||
            list.layoutInfo.visibleItemsInfo.none { it.index == destination }) {
            reveal = row.entryId to destination
            list.requestScrollToItem(destination)
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(playlist.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (count > 0) Text("共 $count 项", style = MaterialTheme.typography.labelLarge)
            if (count > 0 || search != null) IconButton(enabled = !busy, onClick = {
                search = if (search == null) "" else null
                deleting = false
            }) {
                if (search == null) Icon(Icons.Rounded.Search, "在歌单中查找")
                else Icon(Icons.Rounded.Close, "结束查找")
            }
        }
        if (search == null) {
            TextButton(enabled = !busy, onClick = onExport) { Text("导出歌单副本到服务器") }
        } else {
            val focus = LocalFocusManager.current
            val field = remember { FocusRequester() }
            LaunchedEffect(Unit) { field.requestFocus() }
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(search.orEmpty(), { search = it.take(120) }, Modifier.weight(1f).focusRequester(field),
                    label = { Text("歌曲、艺人或专辑") }, singleLine = true, supportingText = { Text(status) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = {
                        focus.clearFocus()
                        hit?.let { list.requestScrollToItem(it.position) }
                    }))
                val total = hit?.total ?: 0
                IconButton(enabled = total > 1, onClick = { focus.clearFocus(); offset = (offset + total - 1) % total }) {
                    Icon(Icons.Rounded.KeyboardArrowUp, "上一个匹配项")
                }
                IconButton(enabled = total > 1, onClick = { focus.clearFocus(); offset = (offset + 1) % total }) {
                    Icon(Icons.Rounded.KeyboardArrowDown, "下一个匹配项")
                }
            }
        }
        if (loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (failed) {
            TextButton(onClick = retry) { Text("读取歌单失败，点击重试") }
        } else if (count == 0 && !loading) {
            Text("歌单里还没有歌曲")
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp).weight(1f, fill = false), state = list) {
            items(count, key = rowKey) { index ->
                val row = rowAt(index)
                if (row == null) {
                    Spacer(Modifier.height(68.dp))
                } else Row(Modifier.fillMaxWidth().heightIn(min = 68.dp).then(
                    if (hit?.entryId == row.entryId) Modifier.background(MaterialTheme.colorScheme.secondaryContainer,
                        MaterialTheme.shapes.medium).semantics { selected = true } else Modifier
                ), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${index + 1} · ${row.title ?: "来源条目已移除"}", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        val subtitle = listOfNotNull(row.artist, row.album).filter(String::isNotBlank).joinToString(" · ")
                        if (subtitle.isNotEmpty()) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(enabled = !busy && index > 0, onClick = { move(row, index - 1) }) {
                        Icon(Icons.Rounded.ArrowUpward, "上移")
                    }
                    IconButton(enabled = !busy && index < count - 1, onClick = { move(row, index + 1) }) {
                        Icon(Icons.Rounded.ArrowDownward, "下移")
                    }
                    var expanded by remember { mutableStateOf(false) }
                    Box {
                        IconButton(enabled = !busy, onClick = { expanded = true }) {
                            Icon(Icons.Rounded.MoreVert, "第 ${index + 1} 项操作")
                        }
                        DropdownMenu(expanded, { expanded = false }) {
                            DropdownMenuItem(text = { Text("移动到指定位置") }, enabled = count > 1,
                                onClick = { expanded = false; moving = row })
                            DropdownMenuItem(text = { Text("从歌单移除") },
                                onClick = { expanded = false; edit { dao.deleteEntry(row.entryId) } })
                        }
                    }
                }
            }
        }
        if (deleting) Row(verticalAlignment = Alignment.CenterVertically) {
            Text("仅删除歌单，保留歌曲", Modifier.weight(1f))
            TextButton(enabled = !busy, onClick = { deleting = false }) { Text("取消") }
            TextButton(enabled = !busy, onClick = { edit { dao.deletePlaylist(playlist.id); onDelete() } }) {
                Text("确认删除", color = MaterialTheme.colorScheme.error)
            }
        } else if (search == null) TextButton(enabled = !busy, onClick = { deleting = true }) {
            Text("删除歌单", color = MaterialTheme.colorScheme.error)
        }
    }
    moving?.let { row ->
        var input by remember(row.entryId) { mutableStateOf("") }
        val position = input.toIntOrNull()?.takeIf { it in 1..count }
        fun submit() {
            if (position != null) { moving = null; move(row, position - 1) }
        }
        AlertDialog(onDismissRequest = { moving = null }, title = { Text("移动到指定位置") }, text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(row.title ?: "来源条目已移除", maxLines = 2, overflow = TextOverflow.Ellipsis)
                OutlinedTextField(input, { input = it.filter(Char::isDigit).take(10) }, singleLine = true,
                    label = { Text("位置（1–$count）") }, isError = input.isNotBlank() && position == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }))
            }
        }, confirmButton = { TextButton(enabled = position != null, onClick = ::submit) { Text("移动") } },
            dismissButton = { TextButton(onClick = { moving = null }) { Text("取消") } })
    }
}

package com.shadow.media.reading

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.shadow.media.library.LibraryRepository
import com.shadow.media.library.NovelRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.distinctUntilChanged

private data class BookHit(val work: String, val version: String, val book: String, val hit: NativeSearchHit)

private data class BookCursor(val version: Int, val chapter: Int = 0, val resume: NativeSearchResume? = null)

/** Search only packages already installed under this account. Never open a progress session. */
@Composable fun OfflineTextSearch(repository: NovelRepository, scope: String, close: () -> Unit) = key(scope) {
    val context = LocalContext.current
    var query by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var confirmed by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(true) }
    var indexed by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var request by remember { mutableIntStateOf(0) }
    val generation = remember { java.util.concurrent.atomic.AtomicInteger() }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<BookHit>>(emptyList()) }
    var selection by remember { mutableStateOf<BookHit?>(null) }
    var next by remember { mutableStateOf<BookCursor?>(null) }
    var snapshot by remember { mutableStateOf<List<NovelRepository.DownloadedVersion>>(emptyList()) }
    var stamp by remember { mutableStateOf("") }
    val pages = remember { mutableStateListOf(BookCursor(0)) }
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    var windows by remember { mutableStateOf<List<com.shadow.media.database.NovelSearchWindow>?>(null) }
    fun clear() {
        request = 0
        busy = false
        hits = emptyList()
        selection = null
        status = ""
        next = null
        stamp = ""
        snapshot = emptyList()
        pages.clear()
        pages.add(BookCursor(0))
    }
    fun runPage() {
        hits = emptyList()
        next = null
        busy = true
        request = generation.incrementAndGet()
    }
    LaunchedEffect(repository, scope) {
        repository.dao.shelfSearchWindows(scope).distinctUntilChanged().collect { current ->
            if (windows != null && request != 0) {
                clear()
                status = "本机书库已更新，请重新搜索"
            }
            windows = current
        }
    }
    BackHandler(enabled = selection == null, onBack = close)
    LaunchedEffect(request) {
        if (request == 0) return@LaunchedEffect
        val token = request
        val term = query.trim()
        val restrict = confirmed
        val start = pages.last()
        val index = if (indexed) OfflinePairIndex(context, scope) else null
        status = "正在读取本机缓存"
        try {
            list.scrollToItem(0)
            val source = NativeTextSource(LibraryRepository(context), repository)
            suspend fun snapshotKey() = withContext(Dispatchers.IO) {
                val packages = repository.dao.packageInfo(scope)
                LibraryRepository.digest(repository.textRules(scope).toString() + packages.joinToString("\n") {
                    listOf(it.workId, it.versionId, it.assetId, it.packageRevision, it.revision).joinToString("\u0000")
                })
            }
            val initial = snapshotKey()
            if (token != request) return@LaunchedEffect
            if (stamp.isEmpty()) {
                snapshot = withContext(Dispatchers.IO) { repository.downloadedVersions(scope) }
                    .sortedWith(compareBy({ it.workId }, { it.versionId }))
                stamp = initial
            }
            check(stamp == initial) { "本机缓存或规则已变化，请重新搜索" }
            val versions = snapshot
            var skipped = 0
            var unknown = 0
            var long = 0
            var scanned = 0
            val found = mutableListOf<BookHit>()
            var cursor: BookCursor? = null
            for (v in start.version until versions.size) {
                ensureActive()
                if (scanned >= 256 || found.size >= 100) { cursor = BookCursor(v); break }
                val version = versions[v]
                val item = version.asset
                val pub = repository.dao.publication(item.id)
                if (pub == null || pub.scope != scope || pub.workId != version.workId || pub.versionId != version.versionId) {
                    skipped++
                    continue
                }
                val entries = try { source.searchEntries(item, pub).filter { it.ref.id in version.chapters } }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { skipped++; continue }
                val marks = if (restrict) ReaderAnnotations(context, readerBookSettingsKey(item.id, pub)) else null
                val from = if (v == start.version) start.chapter else 0
                check(from in 0..entries.size) { "本机缓存已变化，请重新搜索" }
                val batch = entries.subList(from, minOf(entries.size, from + 256 - scanned))
                skipped += version.unavailablePackages
                val result = searchNativeText(batch, term, limit = 100 - found.size, confirmed = marks,
                    pairIndex = index, work = version.workId, resume = start.resume.takeIf { v == start.version }).last()
                ensureActive()
                scanned += result.scanned
                skipped += result.skipped
                unknown += result.uncovered
                long += result.overLimit
                found.addAll(result.hits.map { BookHit(version.workId, version.versionId, item.title, it) })
                status = "已查 $scanned 章 · ${found.size} 处匹配"
                if (result.limited) {
                    val anchor = org.json.JSONObject(result.hits.last().locator).getJSONObject("native_text")
                    cursor = BookCursor(v, from + result.scanned - 1, NativeSearchResume(
                        anchor.getString("chapter_id"), anchor.getString("text_hash"), anchor.getInt("offset")))
                    break
                }
                if (from + batch.size < entries.size) { cursor = BookCursor(v, from + batch.size); break }
            }
            check(initial == snapshotKey()) { "检索期间缓存或规则已变化，请重新搜索" }
            ensureActive()
            if (token != request) return@LaunchedEffect
            hits = found
            next = cursor
            status = if (versions.isEmpty()) "没有可检索的离线正文" else
                "第 ${pages.size} 批 · 检查 $scanned 章 · 显示 ${found.size} 处" +
                    (if (unknown > 0) " · 未确认 $unknown 章" else "") +
                    (if (long > 0) " · 超限 $long 章" else "") +
                    (if (skipped > 0) " · 不可用 $skipped 项" else "") +
                    (if (index != null) " · 索引排除 ${index.filtered} 段" else "") +
                    (if (cursor != null) " · 尚未查完" else "")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (token == request) { clear(); status = e.message ?: "离线搜索未完成" } }
        finally { if (isActive && token == request) busy = false }
    }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        TextButton(onClick = close) { Text("返回离线书库") }
        OutlinedTextField(query, { clear(); query = it.take(128) }, singleLine = true,
            label = { Text("搜索本账号离线正文") }, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Checkbox(confirmed, { clear(); confirmed = it })
            Text("仅已标读或已听", Modifier.weight(1f))
            TextButton(enabled = windows != null && query.isNotBlank(), onClick = {
                if (busy) { clear(); status = "已取消" }
                else { clear(); runPage() }
            }) { Text(if (busy) "取消" else "搜索") }
        }
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Checkbox(indexed, { clear(); indexed = it })
            Text("使用本机索引", style = MaterialTheme.typography.bodySmall)
        }
        if (!confirmed) Text("包含尚未阅读的章节", color = MaterialTheme.colorScheme.primary)
        Text(status, style = MaterialTheme.typography.bodySmall)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f), state = list) {
            for ((_, group) in hits.groupBy { it.work }) {
                item { Text(group.first().book, style = MaterialTheme.typography.titleMedium) }
                items(group) { row ->
                    ListItem(
                        supportingContent = { Text(row.hit.preview) },
                        overlineContent = { Text("版本 " + row.version.take(8)) },
                        trailingContent = { TextButton(onClick = { selection = row }) { Text("回看") } },
                    ) { Text(row.hit.title) }
                }
            }
        }
        Row {
            if (pages.size > 1) TextButton(enabled = !busy, onClick = { pages.removeAt(pages.lastIndex); runPage() }) { Text("上一批") }
            next?.let { cursor -> TextButton(enabled = !busy, onClick = { pages.add(cursor); runPage() }) { Text("下一批") } }
        }
    }
    selection?.let { row ->
        val i = hits.indexOf(row)
        CachedRevisitDialog(repository, row.hit.assetId, row.hit.locator, scope, row.work, row.version,
            onDismiss = { selection = null }, navigation = { enabled ->
                Row {
                    TextButton(enabled = enabled && i > 0, onClick = { selection = hits.getOrNull(i - 1) }) { Text("上一处") }
                    Text("${i + 1} / ${hits.size}")
                    TextButton(enabled = enabled && i in 0 until hits.lastIndex,
                        onClick = { selection = hits.getOrNull(i + 1) }) { Text("下一处") }
                }
            })
    }
}

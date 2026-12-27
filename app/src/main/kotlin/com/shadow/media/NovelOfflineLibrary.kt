package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.shadow.media.library.*
import com.shadow.media.database.LibraryAssetEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class OfflineVersion(val version: NovelRepository.DownloadedVersion, val label: String)
private data class OfflineWork(val id: String, val title: String, val versions: List<OfflineVersion>)

@Composable internal fun NovelOfflineLibrary(repository: NovelRepository, scope: String, onOpen: (LibraryAssetEntity) -> Unit) {
    var works by remember(scope) { mutableStateOf<List<OfflineWork>>(emptyList()) }
    var error by remember(scope) { mutableStateOf<String?>(null) }
    var loading by remember(scope) { mutableStateOf(true) }
    val updates by repository.cache.changes.collectAsState()
    val tasks by remember(scope) { repository.downloads.observeAll(scope) }.collectAsState(emptyList())
    val coroutine = rememberCoroutineScope()
    var working by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(scope, updates) {
        try {
            error = null
            works = withContext(Dispatchers.IO) {
                repository.downloadedVersions(scope).groupBy { it.workId }.map { (work, downloads) ->
                    val versions = downloads.map { version ->
                        val directory = repository.cache.savedDirectory(scope, work, version.versionId)
                        val continuous = novelContinuousOfflineCount(directory, version.currentChapter, version.chapters)
                        val range = continuous?.let { "从${if (version.currentChapter == null) "首章" else "当前"}起连续 $it 章" } ?: "连续范围待完整目录确认"
                        val toc = if (directory == null) "目录未完整缓存" else "目录已缓存 ${directory.optInt("readable_total")} 章"
                        val missing = directory?.novelObjects("items")?.count { it.optBoolean("readable") && it.optString("id") !in version.chapters }
                        val gap = missing?.let { " · 缺 $it 章" }.orEmpty()
                        val broken = if (version.unavailablePackages == 0) "" else " · ${version.unavailablePackages} 个包不可用"
                        OfflineVersion(version, "版本 ${version.versionId.take(8)} · 已下载 ${version.chapters.size} 章 · $toc$gap$broken · $range · ${version.bytes / 1024} KiB")
                    }
                    OfflineWork(work, versions.first().version.asset.title, versions)
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "离线书库加载失败" }
        finally { loading = false }
    }
    var searching by remember(scope) { mutableStateOf(false) }
    if (searching) {
        key(scope) { com.shadow.media.reading.OfflineTextSearch(repository, scope) { searching = false } }
        return
    }
    LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("离线书库", style = MaterialTheme.typography.titleLarge)
            Text("按作品归集，各来源的已下载正文分别保留。", style = MaterialTheme.typography.bodySmall)
            TextButton(enabled = works.isNotEmpty(), onClick = { searching = true }) { Text("跨书搜索离线正文") }
        }
        error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        items(tasks.filter { it.state != "completed" }, key = { "task:" + it.operation }) { task ->
            Card { Column(Modifier.padding(16.dp)) {
                Text(task.title)
                val state = when (task.state) { "queued" -> "等待下载"; "running" -> "正在下载"; "paused" -> "已暂停"; else -> "等待重试" }
                Text("$state · ${task.completed}/${task.total} 章 · ${task.failed} 章失败", style = MaterialTheme.typography.bodySmall)
                task.message.takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                TextButton(enabled = working == null && (task.active || !LibraryResources.offlineOnly), onClick = {
                    working = task.operation
                    coroutine.launch {
                        try { if (task.active) repository.downloads.pause(task) else repository.downloads.resume(task) }
                        catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
                        finally { working = null }
                    }
                }) { Text(if (task.active) "暂停" else "继续未完成章节") }
            } }
        }
        items(works, key = { it.id }) { work -> Card {
            Column(Modifier.padding(16.dp)) {
                Text(work.title, style = MaterialTheme.typography.titleMedium)
                work.versions.forEach { row -> key(scope, work.id, row.version.versionId) {
                    TextButton(enabled = row.version.chapters.isNotEmpty(), onClick = { onOpen(row.version.asset) }) { Text(row.label) }
                    com.shadow.media.reading.OfflineTextActions(repository, scope, row.version)
                } }
            }
        } }
        if (loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
        if (!loading && works.isEmpty() && error == null) item { Text("在阅读目录中下载章节后，这里会显示可离线阅读的作品。") }
    }
}

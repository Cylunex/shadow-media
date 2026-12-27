package com.shadow.media.reading

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.shadow.media.library.*
import kotlinx.coroutines.*
import org.json.JSONObject

private data class OfflineReport(val text: String, val count: Int, val partial: Boolean)

/** No network fallback, progress writer or download request on this path. */
private suspend fun inspectText(context: Context, repository: NovelRepository, scope: String,
    version: NovelRepository.DownloadedVersion, output: java.io.Writer?, original: Boolean): OfflineReport = withContext(Dispatchers.IO) {
    val work = version.workId
    val edition = version.versionId
    val directory = repository.cache.savedDirectory(scope, work, edition)
    val ordered = directory?.novelObjects("items")?.filter { it.optBoolean("readable") }
        ?: repository.cache.chapters(scope, work, edition, verify = true)
    val ids = ordered.map { it.getString("id") }.distinct()
    val valid = ids.chunked(400).flatMap { repository.cache.chapterWindows(scope, work, edition, it, verify = true).entries }
        .associate { it.key to it.value }
    val library = LibraryRepository(context)
    val source = NativeTextSource(library, repository)
    var count = 0
    var broken = 0
    val gaps = mutableListOf<IntRange>()
    val labels = ordered.associate { it.getString("id") to it.optString("title") }
    output?.write(version.asset.title + "\n" + (if (original) "缓存原文" else "本机净化版") +
        " · 仅含本机可读内容\n文件末尾无〔导出结束〕标记表示导出中断。\n\n")
    for ((index, id) in ids.withIndex()) {
        ensureActive()
        val pub = valid[id]
        val text = try {
            if (pub == null) null else {
                val asset = requireNotNull(library.dao.asset(pub.assetId))
                val row = NovelPublicationMap(JSONObject(pub.mappingJson)).chapters.single { it.getString("id") == id }
                val chapter = source.chapter(asset, pub, row.getString("href"))
                require(chapter.ref.id == id && chapter.version == edition)
                if (original) chapter.originalText ?: chapter.text else chapter.text.takeIf { chapter.rulesWarning.isBlank() }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        if (text.isNullOrBlank()) {
            if (id in version.chapters) broken++
            val previous = gaps.lastOrNull()
            if (previous != null && previous.last == index) gaps[gaps.lastIndex] = previous.first..(index + 1)
            else gaps.add((index + 1)..(index + 1))
            output?.write("〔缺少第 ${index + 1} 个可读项〕\n\n")
        } else {
            count++
            output?.write(labels[id].orEmpty() + "\n" + text + "\n\n")
        }
    }
    val partial = directory == null || count < ids.size || !directory.optBoolean("version_complete")
    val status = buildString {
        append("可读 $count 章")
        if (directory == null) append(" · 缺章范围未知") else append(" · 缺 ${ids.size - count} 章")
        if (broken > 0 || version.unavailablePackages > 0) append(" · 校验或解析异常 $broken 章，失效包 ${version.unavailablePackages} 个")
        if (gaps.isNotEmpty()) append(" · 缺失序号 " + gaps.joinToString(limit = 8) { if (it.first == it.last) it.first.toString() else "${it.first}–${it.last}" })
        if (partial) append(" · 部分内容")
    }
    output?.write("\n〔导出结束〕 $status\n")
    OfflineReport(status, count, partial)
}

@Composable fun OfflineTextActions(repository: NovelRepository, scope: String, version: NovelRepository.DownloadedVersion) {
    val context = LocalContext.current
    val coroutine = rememberCoroutineScope()
    var report by remember(version) { mutableStateOf<OfflineReport?>(null) }
    var pending by remember(scope, version) { mutableStateOf<Pair<Boolean, OfflineReport>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var task by remember { mutableStateOf<Job?>(null) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val request = pending
        pending = null
        if (uri != null && task == null && request != null) task = coroutine.launch {
            val resolver = context.contentResolver
            try {
                val written = withContext(Dispatchers.IO) {
                    val stage = java.io.File.createTempFile("novel-export-", ".tmp", context.cacheDir)
                    try {
                        val result = stage.bufferedWriter().use {
                            inspectText(context, repository, scope, version, it, request.first)
                        }
                        require(result.count > 0 && (request.second.partial || !result.partial))
                        ensureActive()
                        requireNotNull(resolver.openOutputStream(uri, "wt")).use { output ->
                            stage.inputStream().use { input ->
                                val buffer = ByteArray(65536)
                                while (true) {
                                    ensureActive()
                                    val n = input.read(buffer)
                                    if (n < 0) break
                                    output.write(buffer, 0, n)
                                }
                            }
                        }
                        result
                    } finally { stage.delete() }
                }
                message = "已导出 · " + written.text
            } catch (e: Exception) {
                message = "导出未完成，请忽略未带结束标记的文件"
                if (e is CancellationException) throw e
            } finally { task = null }
        }
    }
    fun export(raw: Boolean) {
        pending = raw to (report ?: return)
        val suffix = if (report?.partial == true) "-部分" else ""
        create.launch("离线阅读$suffix-" + (if (raw) "原文" else "净化版") + ".txt")
    }
    if (report != null) Text("请仅导出有权保存的内容。", style = MaterialTheme.typography.bodySmall)
    Row {
        if (task != null) TextButton(onClick = { task?.cancel() }) { Text("取消操作") }
        else {
            TextButton(onClick = {
                task = coroutine.launch {
                    try {
                        report = inspectText(context, repository, scope, version, null, true)
                        message = report?.text
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { message = "本机缓存校验失败" }
                    finally { task = null }
                }
            }) { Text("校验离线内容") }
            if ((report?.count ?: 0) > 0) {
                TextButton(onClick = { export(true) }) { Text("导出原文") }
                TextButton(onClick = { export(false) }) { Text("导出净化版") }
            }
        }
    }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}

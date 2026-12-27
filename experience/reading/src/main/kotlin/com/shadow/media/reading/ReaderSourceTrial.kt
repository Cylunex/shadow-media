package com.shadow.media.reading

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.shadow.media.database.NovelPublicationEntity
import com.shadow.media.library.*
import kotlinx.coroutines.*
import org.json.JSONObject

@Composable internal fun ReaderSourceTrial(repository: NovelRepository, connection: CatalogConnection,
    publication: NovelPublicationEntity, row: JSONObject, currentTitle: String, close: () -> Unit,
    onReceipt: (JSONObject) -> Unit, onReady: (String, String?, String?) -> Unit) {
    val jobs = rememberCoroutineScope()
    val search = repository.sourceSearch
    var features by remember { mutableStateOf<NovelSourceFeatures?>(null) }
    var directory by remember { mutableStateOf<JSONObject?>(null) }
    var preview by remember { mutableStateOf<JSONObject?>(null) }
    var receipt by remember { mutableStateOf<JSONObject?>(null) }
    var fixed by remember { mutableStateOf<NovelSourceOpening?>(null) }
    var body by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var generation by remember { mutableLongStateOf(0L) }
    var error by remember { mutableStateOf<String?>(null) }
    var outdated by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    fun request(block: suspend (suspend () -> Unit) -> Unit) {
        val token = ++generation
        job?.cancel()
        error = null
        job = jobs.launch(start = CoroutineStart.LAZY) {
            suspend fun checkCurrent() {
                currentCoroutineContext().ensureActive()
                if (token != generation) throw CancellationException()
                check(repository.connection(publication.scope) == connection && !LibraryResources.offlineOnly) { "连接已变化" }
            }
            try { checkCurrent(); block(::checkCurrent) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (token == generation) {
                    outdated = e is NovelApiException && e.code == "provider_changed"
                    error = e.message ?: "书源请求未完成，仍保留原阅读位置"
                }
            } finally { if (token == generation) job = null }
        }
        job?.start()
    }
    fun load() = request { check ->
        val caps = search.features(connection)
        check()
        features = caps
        val result = search.preview(connection, row, includeToc = true, features = caps)
        check()
        require(result.novelId("toc_error") == null && result.novelId("error") == null && result.has("toc")) {
            "目录没有完整返回，请重新获取"
        }
        directory = result
    }
    fun chooseChapter(url: String) {
        preview = null
        request { check ->
            val value = search.previewChapter(connection, row, requireNotNull(directory), url, features = requireNotNull(features))
            check()
            preview = value
        }
    }
    fun bind(url: String?) = request { check ->
        val caps = requireNotNull(features)
        if (url != null && receipt == null) {
            val fresh = search.previewChapter(connection, row, requireNotNull(directory), url, features = caps)
            check()
            val before = requireNotNull(preview).getJSONObject("sample")
            val after = fresh.getJSONObject("sample")
            preview = fresh
            require(listOf("text", "word_count", "truncated").all { before.opt(it) == after.opt(it) }) {
                "试读样章已变化，请重新确认"
            }
        }
        val collected = receipt ?: search.collect(connection, row, publication.workId, features = caps)
        check()
        receipt = collected
        onReceipt(collected)
        val version = search.collectionVersion(connection, collected)
        check()
        if (url == null || !caps.chapterOpen) {
            onReady(version, null, null)
        } else {
            val opening = search.openChapter(connection, collected, version, url)
            check()
            val text = repository.evidence.selectedText(publication.scope, version, requireNotNull(opening.chapterId))
            check()
            fixed = opening
            body = text
        }
    }
    LaunchedEffect(Unit) { load() }
    val target = fixed
    val verified = body
    val sample = preview?.optJSONObject("sample")
    val url = sample?.novelId("chapter_url")
    val toc = directory?.optJSONObject("toc")
    val busy = job != null
    AlertDialog(onDismissRequest = close, title = { Text(row.optString("provider_name") + " · " + row.optString("name")) },
        text = {
            LazyColumn(Modifier.heightIn(max = 440.dp)) {
                item {
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (receipt != null) Text("来源已关联，原版和阅读位置保留。")
                    if (verified != null) {
                        Text("核对目标版本正文 · ${verified.codePointCount(0, verified.length)} 个字符")
                        if (sample != null && !verified.startsWith(sample.optString("text").trim()))
                            Text("目标正文与试读片段有差异，请核对后决定是否切换。", color = MaterialTheme.colorScheme.error)
                    } else if (sample != null) {
                        Text(sample.optString("title") + " · " + sample.optInt("word_count") + " 字" +
                            if (sample.optBoolean("truncated")) " · 仅显示片段" else "")
                        preview?.optJSONObject("timing")?.let { Text(novelPreviewTiming(it)) }
                        Text(sample.optString("text"))
                        if (receipt == null) TextButton(enabled = !busy, onClick = { preview = null }) { Text("重新选章") }
                    } else if (toc != null) {
                        Text(novelPreviewSummary(toc))
                        (toc.novelStrings("warnings") + listOfNotNull(toc.novelId("warning"))).distinct().forEach { Text(it) }
                        if (features?.bodyPreview != true) Text("当前服务不支持试读，关联后请从固定版本目录选章。")
                        else Text("当前章为「$currentTitle」。请从预览目录选择可读章节，试读不会关联来源。")
                        OutlinedTextField(filter, { filter = it.take(120) }, singleLine = true, label = { Text("筛选章节") })
                    }
                }
                if (verified != null) {
                    val offsets = revisitOffsets(verified)
                    items(offsets.size) { i -> Text(verified.substring(offsets[i], offsets.getOrNull(i + 1) ?: verified.length)) }
                } else if (sample == null) {
                    items(novelPreviewChapters(directory, filter, false)) { chapter ->
                        val link = novelPreviewUrl(chapter)
                        TextButton(enabled = link != null && !outdated && features?.bodyPreview == true && receipt == null,
                            onClick = { if (link != null) chooseChapter(link) }) { Text(chapter.optString("title")) }
                    }
                }
            }
        }, confirmButton = {
            when {
                outdated -> TextButton(onClick = close) { Text("返回重新搜索") }
                target != null && verified != null -> TextButton(enabled = !busy, onClick = {
                    onReady(target.versionId, target.chapterId, LibraryRepository.digest(verified))
                }) { Text("确认切换并阅读") }
                toc == null -> TextButton(enabled = !busy, onClick = ::load) { Text("重新获取目录") }
                else -> TextButton(enabled = !busy && (url != null || features?.bodyPreview == false), onClick = { bind(url) }) {
                    Text(if (receipt != null) "重试核对" else if (url == null || features?.chapterOpen != true) "关联并选章" else "关联并核对正文")
                }
            }
        }, dismissButton = { TextButton(onClick = close) { Text(if (busy) "取消等待" else "返回原书") } })
}

package com.shadow.media.reading

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.shadow.media.library.NovelRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable internal fun CachedChapterComparison(repository: NovelRepository, scope: String, version: String,
    chapter: String, dismiss: () -> Unit, accept: (String) -> Unit) {
    val jobs = rememberCoroutineScope()
    var text by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(true) }
    suspend fun load(checkAgain: Boolean) {
        busy = true
        try {
            val current = repository.evidence.cachedText(scope, version, chapter)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (checkAgain && current != null && current == text) {
                accept(com.shadow.media.library.LibraryRepository.digest(current))
                return
            }
            text = current
            notice = when {
                current == null -> "服务端尚未缓存正文，当前书源未改变"
                checkAgain -> "正文已变化，请重新核对"
                else -> null
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { notice = e.message ?: "暂时无法读取正文" }
        finally { busy = false }
    }
    LaunchedEffect(scope, version, chapter) { load(false) }
    AlertDialog(onDismissRequest = dismiss, title = { Text("试读对应章节") },
        text = {
            Column {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                notice?.let { Text(it) }
                text?.let { body ->
                    Text("净化后 ${body.codePointCount(0, body.length)} 个字符 · 仅供核对")
                    val points = remember(body) { revisitOffsets(body) }
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        items(points.indices.toList()) { i ->
                            Text(body.substring(points[i], points.getOrNull(i + 1) ?: body.length))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy && text != null, onClick = {
            if (!busy) jobs.launch { load(true) }
        }) { Text("切换并读此章") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("保留原书源") } })
}

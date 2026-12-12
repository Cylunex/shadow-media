package com.shadow.media.reading

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.shadow.media.library.LibraryRepository
import com.shadow.media.library.NovelRepository
import com.shadow.media.library.NovelRevisit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Split large unbroken paragraphs too, without bisecting UTF-16 surrogate pairs. */
internal fun revisitOffsets(text: String): List<Int> = buildList {
    var start = 0
    while (start < text.length) {
        add(start)
        val end = safeTextOffset(text, start + 240)
        var next = start
        while (next < end && text[next] != '\n') next++
        start = if (next < end) next + 1 else next
    }
}

@Composable
fun NovelRevisitDialog(
    repository: NovelRepository, target: NovelRevisit, onDismiss: () -> Unit, onOriginal: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var content by remember(target) { mutableStateOf<NativeTextChapter?>(null) }
    var error by remember(target) { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val locator = remember(target) { JSONObject(requireNotNull(target.prepared.locator)) }
    LaunchedEffect(target) {
        try {
            val chapter = NativeTextSource(LibraryRepository(context), repository)
                .chapter(target.prepared.asset, target.publication, locator.getString("href"))
            require(chapter.ref.id == target.chapterId && chapter.text.isNotBlank()) { "原文暂不可用" }
            content = chapter
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "原文读取失败" }
    }
    Dialog(onDismissRequest = { if (!saving) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(locator.optString("title"), Modifier.weight(1f), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    TextButton(enabled = !saving, onClick = onDismiss) { Text("关闭") }
                }
                Text("回看本章不会改变阅读进度，点段落可选择续读位置。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                val chapter = content
                if (chapter == null) {
                    if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    val offsets = remember(chapter) { revisitOffsets(chapter.text) }
                    val saved = remember(chapter) { chapter.restore(locator) }
                    var chosen by remember(chapter) { mutableIntStateOf(saved) }
                    val list = rememberLazyListState(offsets.indexOfLast { it <= saved }.coerceAtLeast(0))
                    LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(vertical = 12.dp)) {
                        items(offsets.size) { index ->
                            val start = offsets[index]
                            val end = offsets.getOrNull(index + 1) ?: chapter.text.length
                            val selected = chosen in start until end || index == offsets.lastIndex && chosen == end
                            Surface(onClick = { chosen = start }, enabled = !saving, shape = MaterialTheme.shapes.small,
                                color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface) {
                                val line = chapter.text.substring(start, end).trimEnd('\n')
                                Text(buildAnnotatedString {
                                    append(line)
                                    if (selected && chosen - start in line.indices) {
                                        addStyle(SpanStyle(background = MaterialTheme.colorScheme.primary,
                                            color = MaterialTheme.colorScheme.onPrimary),
                                            chosen - start, safeTextOffset(line, chosen - start + 6))
                                    }
                                }, Modifier.fillMaxWidth().padding(8.dp), fontSize = 18.sp, lineHeight = 30.sp)
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(enabled = !saving, onClick = onOriginal) { Text("返回原进度") }
                        Button(enabled = !saving, onClick = {
                            saving = true
                            scope.launch {
                                try {
                                    val prepared = repository.continueRevisit(target, chapter.locator(chosen))
                                    NovelRepository.schedule(context)
                                    context.startActivity(Intent(context, ReaderActivity::class.java)
                                        .putExtra("assetId", prepared.asset.id).putExtra("novelLocator", prepared.locator))
                                    onDismiss()
                                } catch (e: CancellationException) { throw e }
                                catch (e: Exception) { error = e.message ?: "暂时无法续读" }
                                finally { saving = false }
                            }
                        }) { Text("从此处续读") }
                    }
                }
            }
        }
    }
}

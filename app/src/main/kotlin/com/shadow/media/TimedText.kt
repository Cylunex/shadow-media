package com.shadow.media

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.shadow.media.database.LibraryAssetEntity
import com.shadow.media.library.LibraryRepository
import com.shadow.media.library.SearchText
import kotlinx.coroutines.*
import java.io.InputStream

internal data class TimedCue(val start: Long, val end: Long, val text: String)

internal fun InputStream.timedBody(): String {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(out.size() + count <= 2 * 1024 * 1024) { "文稿超过 2 MiB" }
        out.write(buffer, 0, count)
    }
    return out.toByteArray().decodeToString(throwOnInvalidSequence = true)
}

private val clockPattern = Regex("""(?:(\d{1,4}):)?([0-5]\d):([0-5]\d)[,.](\d{3})""")
private fun cueTime(token: String): Long? {
    val parts = clockPattern.matchEntire(token)?.groupValues ?: return null
    return ((parts[1].toLongOrNull() ?: 0L) * 3600 + parts[2].toLong() * 60 + parts[3].toLong()) * 1000 + parts[4].toLong()
}

internal fun timedCues(body: String): List<TimedCue> {
    val tags = Regex("<[^>]{1,120}>")
    return body.replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF")
        .splitToSequence(Regex("\n[ \\t]*\n")).mapNotNull { block ->
            val lines = block.trim().lines()
            val i = lines.indexOfFirst { "-->" in it }
            if (i !in 0..1 || lines.first().startsWith("NOTE")) return@mapNotNull null
            val start = cueTime(lines[i].substringBefore("-->").trim()) ?: return@mapNotNull null
            val end = cueTime(lines[i].substringAfter("-->").trim().substringBefore(' ')) ?: return@mapNotNull null
            val text = lines.drop(i + 1).joinToString(" ").replace(tags, "").trim()
            if (end > start && text.isNotBlank()) TimedCue(start, end, text) else null
        }.take(30_000).distinct().sortedBy { it.start }.toList()
}

@Composable internal fun AudioTranscript(asset: LibraryAssetEntity, position: Long, duration: Long, seek: (Long) -> Unit) =
    key(asset.id, asset.revision) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val file = remember { java.io.File(context.filesDir, "transcript-" + LibraryRepository.digest(
            listOf(asset.providerId, asset.id, asset.revision).joinToString("\u0000"))) }
        var cues by remember { mutableStateOf(emptyList<TimedCue>()) }
        var error by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(true) }
        LaunchedEffect(file) {
            try { cues = withContext(Dispatchers.IO) { if (file.exists()) timedCues(file.inputStream().use { it.timedBody() }) else emptyList() } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "本机文稿不可读，请重新选择" }
            finally { busy = false }
        }
        val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) scope.launch {
                busy = true
                try {
                    cues = withContext(Dispatchers.IO) {
                        val body = requireNotNull(context.contentResolver.openInputStream(uri)).use { it.timedBody() }
                        val parsed = timedCues(body)
                        require(parsed.isNotEmpty() && (duration <= 0 || parsed.last().start < duration))
                        ensureActive()
                        val target = android.util.AtomicFile(file)
                        val stream = target.startWrite()
                        try { stream.write(body.toByteArray()); target.finishWrite(stream) }
                        catch (e: Exception) { target.failWrite(stream); throw e }
                        parsed
                    }
                    error = null
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { error = "请使用本轨对应的 UTF-8 SRT 或 WebVTT 文稿" }
                finally { busy = false }
            }
        }
        val list = rememberLazyListState()
        val dragged by list.interactionSource.collectIsDraggedAsState()
        var follow by remember { mutableStateOf(true) }
        LaunchedEffect(dragged) { if (dragged) follow = false }
        val active = cues.binarySearchBy(position) { it.start }.let { if (it < 0) -it - 2 else it }
            .takeIf { it >= 0 && position < cues[it].end } ?: -1
        LaunchedEffect(follow, active) { if (follow && active >= 0) list.scrollToItem((active - 2).coerceAtLeast(0)) }
        Row {
            TextButton(enabled = !busy, onClick = { open.launch(arrayOf("*/*")) }) { Text("选择本轨文稿") }
            if (!follow) TextButton(onClick = { follow = true }) { Text("跟随播放") }
            if (cues.isNotEmpty()) TextButton(enabled = !busy, onClick = {
                android.util.AtomicFile(file).delete(); cues = emptyList()
            }) { Text("移除") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        LazyColumn(Modifier.heightIn(max = 420.dp), state = list) {
            itemsIndexed(cues) { index, row ->
                TextButton(enabled = row.start < duration, onClick = { follow = true; seek(row.start) }) {
                    Text(formatDuration(row.start) + "  " + row.text,
                        color = if (active == index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }

/** Cues arrive in time order. Keep the original lines for preview and seeking. */
internal class TimedCueSearch(private val cues: List<TimedCue>) {
    private val folded = cues.map { SearchText.fold(it.text) }

    suspend fun matches(query: String): List<TimedCue> {
        val term = SearchText.fold(query.trim())
        if (term.isEmpty()) return emptyList()
        val context = currentCoroutineContext()
        return buildList {
            for (i in cues.indices) {
                if (i % 256 == 0) context.ensureActive()
                if (lastOrNull()?.start != cues[i].start && folded[i].contains(term, ignoreCase = true)) {
                    add(cues[i])
                }
            }
        }
    }
}

@Composable internal fun MdcCueDialog(provider: MdcMediaProvider, key: com.shadow.media.model.MediaKey,
    dismiss: () -> Unit, play: (MdcTextTrack, TimedCue) -> Unit) = androidx.compose.runtime.key(provider, key) {
    var term by remember { mutableStateOf("") }
    var tracks by remember { mutableStateOf<List<MdcTextTrack>?>(null) }
    var selected by remember { mutableStateOf<MdcTextTrack?>(null) }
    var search by remember(selected) { mutableStateOf<TimedCueSearch?>(null) }
    var error by remember(selected) { mutableStateOf<String?>(null) }
    var loading by remember(selected) { mutableStateOf(true) }
    LaunchedEffect(provider, key, selected) {
        try {
            val track = selected
            if (track == null) tracks = provider.cueTracks(key, provider.plan(key, online = true, localSubtitles = true))
            else {
                val cues = provider.cues(track)
                search = withContext(Dispatchers.Default) { TimedCueSearch(cues) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "字幕暂不可用" }
        finally { loading = false }
    }
    val source = search
    val query = term.trim()
    var results by remember(source, query) { mutableStateOf<List<TimedCue>?>(null) }
    var index by remember(source, query) { mutableIntStateOf(0) }
    LaunchedEffect(source, query) {
        if (source != null && query.isNotEmpty()) {
            results = withContext(Dispatchers.Default) { source.matches(query) }
        }
    }
    val matches = results.orEmpty()
    AlertDialog(onDismissRequest = dismiss, title = { Text("查找本片字幕") }, text = {
        Column {
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            val track = selected
            if (track == null) {
                if (tracks?.isEmpty() == true) Text("本片暂无可查的字幕")
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    itemsIndexed(tracks.orEmpty()) { _, row ->
                        TextButton(onClick = { selected = row }) { Text(row.label + " · " + (row.version ?: "仅预览")) }
                    }
                }
            } else {
                TextButton(onClick = { selected = null }) { Text("更换字幕 · " + track.label) }
                OutlinedTextField(term, { term = it.take(128) }, singleLine = true, label = { Text("台词") })
                val hit = matches.getOrNull(index)
                if (results?.isEmpty() == true) Text("没有匹配的字幕")
                if (hit != null) {
                    Text("字幕 · ${index + 1}/${matches.size} · " + formatDuration(hit.start))
                    Text(hit.text, maxLines = 6)
                    TextButton(onClick = { index = (index + 1) % matches.size }) { Text("下一处") }
                    if (track.version == null) Text("无法核对版本及文件修订，只提供文字和时间预览")
                    else TextButton(onClick = { play(track, hit) }) { Text("从这里播放") }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = dismiss) { Text("关闭") } })
}

internal val cueRevisionFields = listOf("asset_revision", "content_revision")
private val cueFields = cueRevisionFields + listOf("asset_id", "season", "episode_number", "episodeNumber")
internal val subtitleBindingFields = cueFields + "version_id"

internal fun org.json.JSONObject.cueIdentity() = cueFields.map { if (isNull(it)) null else optString(it) }

internal data class MdcTextTrack(val label: String, val uri: String, val version: String?, val identity: List<String?>)

package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject

private data class EpisodeLine(val id: String, val title: String, val next: String?, val complete: Boolean,
    val available: Int?, val expected: Int?, val consumed: Set<String> = emptySet()) {
    fun summary(count: Int) = listOfNotNull(title, "已加载 $count", available?.let { "可看 $it" },
        expected?.let { "预计 $it" }, "列表未完整".takeUnless { complete }).joinToString(" · ")
}

private fun JSONObject.episodeLine(seen: Set<String> = emptySet()): EpisodeLine {
    val id = getString("id").also { require(it.isNotBlank()) }
    val next = (opt("nextCursor") as? String)?.takeIf { it.isNotBlank() && it !in seen }
    val available = optInt("episodeCount", -1).takeIf { it >= 0 }
    val expected = optInt("totalEpisodes", -1).takeIf { it >= 0 }
    val season = optInt("season", -1).takeIf { it >= 0 }
    val label = (opt("label") as? String)?.takeIf(String::isNotBlank) ?: "分集"
    return EpisodeLine(id, season?.let { "第 $it 季 · $label" } ?: label,
        next, opt("complete") == true && isNull("nextCursor"), available, expected, seen)
}

private fun JSONObject.episodeList(): List<QueueChoice> {
    val rows = getJSONArray("episodes")
    return (0 until rows.length()).map { rows.getJSONObject(it).queueChoice() }
}

/** Explicit selection only. The detail and every cursor belong to this card ticket. */
@Composable internal fun QueueEpisodePicker(provider: MdcMediaProvider, card: QueueCard, current: QueuePlayback,
    close: () -> Unit, select: (QueueChoice?) -> Unit) = key(provider, card.ticket) {
    val scope = rememberCoroutineScope()
    val path = if (card.site == "queue") "swipe/queue" else "swipe"
    var rows by remember { mutableStateOf(current.choices) }
    var lines by remember { mutableStateOf(emptyList<EpisodeLine>()) }
    var filter by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    LaunchedEffect(retry) {
        loading = true
        problem = null
        try {
            if ("swipe_episodes_v1" !in provider.features()) return@LaunchedEffect
            val result = provider.api("$path/detail", body = JSONObject().put("ticket", card.ticket).put("site", card.site))
            ensureActive()
            require(result.optString("id") == card.id && result.optString("site") == card.site &&
                (card.season == null || result.isNull("season") || result.optInt("season", -1) == card.season) &&
                (result.isNull("ticket") || result.optString("ticket") == card.ticket))
            val playlists = result.optJSONArray("playlists")
            val pages = if (playlists == null) emptyList() else
                (0 until playlists.length()).map { playlists.getJSONObject(it).episodeLine() }
            require(pages.distinctBy { it.id }.size == pages.size)
            val options = result.episodeList()
            require(options.distinctBy { it.playlist to it.id }.size == options.size)
            if (options.isNotEmpty()) rows = options
            lines = pages
            loaded = true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { problem = "详情未加载，仍可选择已返回的分集" }
        finally { loading = false }
    }
    fun more(line: EpisodeLine) {
        val cursor = line.next ?: return
        if (loading || line !in lines) return
        loading = true
        problem = null
        scope.launch {
            try {
                val request = JSONObject().put("ticket", card.ticket).put("playlistId", line.id).put("cursor", cursor)
                if (card.site != "queue") request.put("site", card.site)
                val result = provider.api("$path/episodes", body = request)
                ensureActive()
                val next = result.getJSONObject("playlist").episodeLine(line.consumed + cursor)
                require(line.id == next.id && line in lines)
                val additions = result.episodeList()
                require(additions.all { it.playlist == line.id })
                val merged = linkedMapOf<Pair<String?, String>, QueueChoice>()
                for (option in rows + additions) {
                    val previous = merged.putIfAbsent(option.playlist to option.id, option)
                    require(previous == null || previous == option)
                }
                rows = merged.values.toList()
                lines = lines.map { if (it == line) next.copy(available = next.available ?: line.available,
                    expected = next.expected ?: line.expected) else it }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem = "分集续页失败，可重试或关闭后重新加载" }
            finally { loading = false }
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("选择分集与线路") }, text = {
        Column {
            if (loading) LinearProgressIndicator()
            problem?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
                if (!loaded) TextButton(onClick = { retry++ }) { Text("重试") }
            }
            if (lines.isNotEmpty()) LazyRow {
                item { TextButton(onClick = { filter = null }) { Text("全部") } }
                items(lines, key = { it.id }) { line ->
                    TextButton(onClick = { filter = line.id }) {
                        Text((if (filter == line.id) "✓ " else "") + line.title)
                    }
                }
            }
            key(filter) {
                LazyColumn(Modifier.heightIn(max = 380.dp)) {
                    items(rows.filter { filter == null || it.playlist == filter },
                        key = { com.shadow.media.model.scopedContentId("entry", it.playlist.orEmpty(), it.id) }) { option ->
                        TextButton(onClick = { select(option) }) {
                            Text((if (option.matches(current.selected)) "✓ " else "") + option.label)
                        }
                    }
                    items(lines.filter { filter == null || filter == it.id }, key = { "line." + it.id }) { line ->
                        val count = rows.count { it.playlist == line.id }
                        Text(line.summary(count))
                        if (line.next != null) TextButton(enabled = !loading, onClick = { more(line) }) { Text("继续加载分集") }
                    }
                }
            }
        }
    }, confirmButton = { TextButton(onClick = close) { Text("返回播放") } },
        dismissButton = { TextButton(onClick = { select(null) }) { Text("恢复自动") } })
}

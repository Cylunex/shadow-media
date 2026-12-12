package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.shadow.media.model.LyricLine
import com.shadow.media.model.parseLyrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** parseLyrics returns either plain text or sorted timestamps. Keep the last line at a shared time. */
internal fun List<LyricLine>.activeLyricIndex(position: Long): Int {
    if (firstOrNull()?.timeMs == null) return -1
    var low = 0
    var high = size
    while (low < high) {
        val middle = (low + high) ushr 1
        if (requireNotNull(this[middle].timeMs) <= position) low = middle + 1 else high = middle
    }
    return low - 1
}

@Composable internal fun AudioLyricsPanel(lyrics: String, position: Long, seek: (Long) -> Unit) = key(lyrics) {
    val parsed by produceState<List<LyricLine>?>(null) {
        value = withContext(Dispatchers.Default) { parseLyrics(lyrics) }
    }
    parsed?.let { lines -> LyricsList(lines, position, seek) }
}

@Composable
private fun LyricsList(lines: List<LyricLine>, position: Long, seek: (Long) -> Unit) {
    val active = lines.activeLyricIndex(position)
    val scroll = rememberLazyListState()
    LaunchedEffect(active) { if (active >= 0 && !scroll.isScrollInProgress) scroll.animateScrollToItem((active - 2).coerceAtLeast(0)) }
    if (lines.isEmpty()) Text("暂无歌词", Modifier.padding(24.dp))
    LazyColumn(Modifier.heightIn(max = 480.dp), state = scroll) { itemsIndexed(lines) { index, line ->
        TextButton(onClick = { line.timeMs?.let(seek) }, enabled = line.timeMs != null, modifier = Modifier.fillMaxWidth()) {
            Text(line.text, color = if (index == active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
        }
    } }
}

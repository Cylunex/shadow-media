package com.shadow.media

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.LiveProgram
import com.shadow.media.network.CatchupUrlResolver
import com.shadow.media.ui.withoutEmoji
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow

private val guideClock = flow {
    while (true) {
        val now = System.currentTimeMillis()
        emit(now)
        delay(60_000 - now % 60_000)
    }
}

@Composable
internal fun rememberGuideTime() = guideClock.collectAsStateWithLifecycle(initialValue = System.currentTimeMillis())

private val timeFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val dayFormat = DateTimeFormatter.ofPattern("M月d日", Locale.ROOT)
private fun Long.localDay(zone: ZoneId) = Instant.ofEpochMilli(this).atZone(zone).toLocalDate()
internal fun formatLiveTime(time: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    timeFormat.format(Instant.ofEpochMilli(time).atZone(zone))

private fun LocalDate.label(today: LocalDate) = when (this) {
    today -> "今天"
    today.plusDays(1) -> "明天"
    today.minusDays(1) -> "昨天"
    else -> dayFormat.format(this)
}

internal fun LiveProgram.onAir(now: Long) = now in startEpochMs until endEpochMs

// Programs are sorted within a channel. Prefer a current/upcoming showing over a past repeat.
internal suspend fun matchGuide(
    programs: Map<String, List<LiveProgram>>, query: String, now: Long,
): Map<String, LiveProgram> = buildMap {
    if (query.isBlank()) return@buildMap
    for ((channel, rows) in programs) {
        currentCoroutineContext().ensureActive()
        var last: LiveProgram? = null
        for (row in rows) {
            if (!row.title.contains(query, ignoreCase = true)) continue
            last = row
            if (row.endEpochMs > now) break
        }
        if (last != null) put(channel, last)
    }
}

@Composable
internal fun rememberGuideMatches(
    programs: Map<String, List<LiveProgram>>, query: String, now: Long,
): Map<String, LiveProgram>? {
    if (query.isEmpty() || programs.isEmpty()) return emptyMap()
    var hits by remember(query, programs) { mutableStateOf<Map<String, LiveProgram>?>(null) }
    LaunchedEffect(query, programs, now) {
        delay(200)
        hits = withContext(Dispatchers.Default) { matchGuide(programs, query, now) }
    }
    return hits
}

@Composable
internal fun LiveSchedule(
    stream: ExternalMediaEntry, programs: List<LiveProgram>, initialQuery: String, now: Long,
    allowHttp: Boolean, back: () -> Unit, play: (ExternalMediaEntry) -> Unit,
    replay: (ExternalMediaEntry, LiveProgram) -> Unit,
) {
    val zone = ZoneId.systemDefault()
    val today = now.localDay(zone)
    val byDay = remember(programs, zone) {
        programs.groupBy { it.startEpochMs.localDay(zone) }
    }
    val days = byDay.keys.toList()
    val current = programs.firstOrNull { it.onAir(now) }
    val anchor = current ?: programs.firstOrNull { it.startEpochMs > now } ?: programs.lastOrNull()
    val defaultDay = anchor?.startEpochMs?.localDay(zone) ?: today
    var chosen by rememberSaveable(stream.id) { mutableStateOf<Long?>(null) }
    val selected = chosen?.let(LocalDate::ofEpochDay)?.takeIf { it in byDay } ?: defaultDay
    var input by rememberSaveable(stream.id) { mutableStateOf(initialQuery) }
    val query = input.trim()
    val rows = remember(byDay, selected, query) {
        if (query.isEmpty()) byDay[selected].orEmpty() else programs.filter { it.title.contains(query, true) }
    }
    fun focusIndex() = rows.indexOfFirst { it.endEpochMs > now }.let {
        if (it < 0) rows.lastIndex.coerceAtLeast(0) else it
    }
    val scroll = rememberSaveable(selected, query, saver = LazyListState.Saver) {
        LazyListState(if (query.isEmpty() && selected == defaultDay) focusIndex() else 0)
    }
    val chips = rememberLazyListState((days.indexOf(selected) - 1).coerceAtLeast(0))
    val scope = rememberCoroutineScope()
    LaunchedEffect(selected, query) {
        if (query.isNotEmpty() || days.isEmpty()) return@LaunchedEffect
        val index = days.indexOf(selected)
        if (chips.layoutInfo.visibleItemsInfo.none { it.index == index }) chips.scrollToItem((index - 1).coerceAtLeast(0))
    }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回频道") }
            Text(stream.title.withoutEmoji(), Modifier.weight(1f), maxLines = 1,
                overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleLarge)
            if (current != null) TextButton(onClick = {
                chosen = null
                input = ""
                if (query.isEmpty() && selected == defaultDay) scope.launch { scroll.scrollToItem(focusIndex()) }
            }) { Text("回到当前") }
        }
        OutlinedTextField(input, { input = it.take(120) }, Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            singleLine = true, label = { Text("搜索所有日期的节目") },
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            trailingIcon = { if (input.isNotEmpty()) IconButton(onClick = { input = "" }) {
                Icon(Icons.Rounded.Close, "清空节目搜索")
            } })
        if (query.isBlank()) LazyRow(state = chips, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(days, key = { it.toEpochDay() }) { day ->
                FilterChip(selected == day, onClick = { chosen = day.toEpochDay() },
                    label = { Text(day.label(today)) })
            }
        } else Text("全部日期 · ${rows.size} 个节目", Modifier.padding(16.dp), style = MaterialTheme.typography.labelLarge)
        if (rows.isEmpty()) Text(if (input.isBlank()) "频道暂无节目" else "没有匹配的节目",
            Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(state = scroll, modifier = Modifier.weight(1f), contentPadding = PaddingValues(bottom = 20.dp)) {
            items(rows, key = { it.startEpochMs }) { row ->
                val playing = row.onAir(now)
                val ended = row.endEpochMs <= now
                val available = ended && remember(stream, row, now, allowHttp) {
                    CatchupUrlResolver.resolve(stream, row, now, allowHttp) != null
                }
                val day = row.startEpochMs.localDay(zone)
                val start = formatLiveTime(row.startEpochMs, zone)
                val end = formatLiveTime(row.endEpochMs, zone)
                val duration = if (day == row.endEpochMs.localDay(zone)) "$start–$end" else "$start–次日 $end"
                val time = if (query.isEmpty()) duration else "${day.label(today)}  $duration"
                val tag = when {
                    playing -> "还剩 ${(row.endEpochMs - now + 59_999) / 60_000} 分钟"
                    ended -> if (available) "可回看" else "已结束"
                    else -> "待播"
                }
                Surface(color = if (playing) MaterialTheme.colorScheme.secondaryContainer else
                    Color.Transparent) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("$time  ·  $tag", style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(row.title.withoutEmoji(), style = MaterialTheme.typography.titleMedium)
                            val detail = listOfNotNull(row.category, row.description).joinToString(" · ")
                            if (detail.isNotBlank()) {
                                var expanded by remember { mutableStateOf(false) }
                                Text(detail, Modifier.clickable { expanded = !expanded },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (playing) Button(onClick = { play(stream) }) { Text("直播") }
                        else if (available) FilledTonalButton(onClick = { replay(stream, row) }) { Text("回看") }
                    }
                }
                if (playing) LinearProgressIndicator(
                    progress = { (now - row.startEpochMs).toFloat() / (row.endEpochMs - row.startEpochMs) },
                    modifier = Modifier.fillMaxWidth().height(3.dp),
                ) else HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
            }
        }
    }
}

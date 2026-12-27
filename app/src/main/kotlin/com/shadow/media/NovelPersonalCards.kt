package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shadow.media.library.novelId
import com.shadow.media.library.novelObjects
import org.json.JSONObject
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal fun novelActivityTime(seconds: Double): String {
    if (!seconds.isFinite() || seconds <= 0) return ""
    return Instant.ofEpochMilli((seconds * 1000).toLong()).atOffset(ZoneOffset.ofHours(8))
        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
}

@Composable
internal fun NovelCalendar(
    month: String, day: Int, data: JSONObject?, enabled: Boolean,
    onMonth: (String) -> Unit, onDay: (Int) -> Unit,
) {
    val current = YearMonth.parse(month)
    val now = YearMonth.now(ZoneOffset.ofHours(8))
    val start = current.atDay(1).dayOfWeek.value - 1
    val counts = data?.novelObjects("days").orEmpty().associate { it.getInt("day") to it.getInt("chapters") }
    val stats = data?.optJSONObject("summary")
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(enabled = enabled && month > "1970-01", onClick = { onMonth(current.minusMonths(1).toString()) }) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "上个月")
            }
            Text("${current.year} 年 ${current.monthValue} 月", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (current != now || day != 0) TextButton(enabled = enabled, onClick = { onMonth(now.toString()) }) { Text("本月") }
            IconButton(enabled = enabled && current < now, onClick = { onMonth(current.plusMonths(1).toString()) }) {
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "下个月")
            }
        }
        if (stats != null) Text("读过 ${stats.optInt("works")} 本 · ${stats.optInt("chapters")} 章 · ${stats.optInt("active_days")} 天 · 最长连续 ${stats.optInt("longest_streak")} 天",
            style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        Row { "一二三四五六日".forEach { Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Text(it.toString(), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        } } }
        repeat((start + current.lengthOfMonth() + 6) / 7) { week ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(7) { column ->
                    val date = week * 7 + column - start + 1
                    if (date !in 1..current.lengthOfMonth()) Spacer(Modifier.weight(1f)) else {
                        val count = counts[date] ?: 0
                        val selected = day == date
                        val description = "${date}日，${count}章" + if (selected) "，已选中" else ""
                        Surface(modifier = Modifier.weight(1f).semantics { contentDescription = description },
                            onClick = { onDay(date) }, enabled = enabled && (count > 0 || selected),
                            shape = MaterialTheme.shapes.small,
                            color = when {
                                selected -> colors.primary
                                count >= 10 -> colors.primaryContainer
                                count > 0 -> colors.secondaryContainer
                                else -> colors.surfaceContainerLow
                            }) {
                            Box(Modifier.heightIn(min = 36.dp), contentAlignment = Alignment.Center) {
                                Text(date.toString(), style = MaterialTheme.typography.labelLarge,
                                    color = when {
                                        selected -> colors.onPrimary
                                        count >= 10 -> colors.onPrimaryContainer
                                        count > 0 -> colors.onSecondaryContainer
                                        else -> colors.onSurfaceVariant
                                    })
                            }
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(if (day == 0) "按北京时间记录保存位置" else "${day} 日 · ${counts[day] ?: 0} 章",
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (day != 0) TextButton(enabled = enabled, onClick = { onDay(0) }) { Text("查看整月") }
        }
    }
}

@Composable
private fun RecordCard(title: String, caption: String, enabled: Boolean, onClick: () -> Unit, body: @Composable ColumnScope.() -> Unit) {
    Card(onClick = onClick, enabled = enabled, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (caption.isNotBlank()) Text(caption, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            body()
        }
    }
}

@Composable
internal fun NovelVisitCard(row: JSONObject, enabled: Boolean, onWork: (String) -> Unit, onPreview: (JSONObject) -> Unit) {
    val caption = listOfNotNull(row.novelId("author"), novelActivityTime(row.optDouble("last"))).joinToString(" · ")
    RecordCard(row.optString("title"), caption, enabled, { onWork(row.getString("work_id")) }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(row.optString("chapter_title"), Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            FilledTonalButton(enabled = enabled, onClick = { onPreview(row) }) { Text("回看") }
        }
    }
}

@Composable
internal fun NovelJournalCard(row: JSONObject, enabled: Boolean, onWork: (String) -> Unit, onPreview: (JSONObject) -> Unit) {
    val kind = if (row.optString("kind") == "bookmark") "书签" else "笔记"
    val caption = listOfNotNull(kind, row.novelId("chapter_title"), novelActivityTime(row.optDouble("updated_at"))).joinToString(" · ")
    RecordCard(row.optString("title"), caption, enabled, { onWork(row.getString("work_id")) }) {
        row.optJSONObject("anchor")?.novelId("quote")?.let { Text("“$it”", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        row.novelId("text")?.let { Text(it) }
        if (row.novelId("chapter_id") != null && row.novelId("version_id") != null)
            TextButton(enabled = enabled, onClick = { onPreview(row) }) { Text("回看原文") }
    }
}

@Composable
internal fun NovelReactionCard(row: JSONObject, enabled: Boolean, onWork: (String) -> Unit) {
    val work = row.getJSONObject("work")
    val reaction = row.getJSONObject("reaction")
    val label = when (reaction.optString("feeling")) { "like" -> "喜欢"; "dislike" -> "不感兴趣"; else -> "短评" }
    val rating = reaction.optInt("rating").takeIf { it in 1..5 }?.let { "★".repeat(it) }
    val caption = listOfNotNull(label, rating, novelActivityTime(reaction.optDouble("updated_at"))).joinToString(" · ")
    RecordCard(work.optString("title"), caption, enabled, { onWork(work.getString("id")) }) {
        var expanded by remember(row) { mutableStateOf(false) }
        val spoiler = reaction.optBoolean("spoiler")
        if (spoiler) TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起剧透" else "展开含剧透的短评") }
        if (!spoiler || expanded) reaction.novelId("review")?.let { Text(it) }
    }
}

internal fun firstNovelRelease(row: JSONObject): Pair<String, String>? {
    if (row.optInt("update_count") <= 0) return null
    return (row.novelId("version_id") ?: return null) to (row.novelId("first_new_chapter_id") ?: return null)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NovelUpdateCard(
    row: JSONObject, enabled: Boolean, onWork: (String) -> Unit, onRead: (String, String?, String?) -> Unit,
    checking: Boolean, resumeCheck: Boolean, onRefresh: () -> Unit,
) {
    val work = row.getString("work_id")
    val state = row.optString("status")
    val status = when (state) {
        "disabled" -> "书源已停用"
        "failed" -> "检查失败，保留原目录"
        "truncated" -> "疑似目录截断，保留原目录"
        "queued" -> "等待检查"
        "running" -> "正在检查"
        "cancelled" -> "检查已取消"
        "succeeded" -> "检查完成"
        else -> "尚无检查记录"
    }
    val count = row.optInt("update_count")
    val caption = listOfNotNull(row.novelId("author"), row.novelId("source"), row.novelId("group_name")).joinToString(" · ")
    RecordCard(row.optString("title"), caption, enabled, { onWork(work) }) {
        if (count > 0) Text("新增 $count 章", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        row.novelId("last_chapter_title")?.let { Text("读至 $it", maxLines = 1, overflow = TextOverflow.Ellipsis) }
        row.novelId("latest_chapter_title")?.let { Text("最新 $it", maxLines = 1, overflow = TextOverflow.Ellipsis) }
        Text(status, style = MaterialTheme.typography.bodySmall,
            color = if (state in setOf("disabled", "failed", "truncated")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        val schedule = listOf("queued_at" to "进入队列", "attempted_at" to "最近尝试",
            "succeeded_at" to "最近成功", "released_at" to "发现更新", "next_due" to "下次预计")
            .mapNotNull { (name, label) -> novelActivityTime(row.optDouble(name)).takeIf(String::isNotBlank)?.let { "$label $it" } }
        if (schedule.isNotEmpty()) Text(schedule.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            firstNovelRelease(row)?.let { (version, chapter) ->
                FilledTonalButton(enabled = enabled, onClick = { onRead(work, version, chapter) }) { Text("读首个新章") }
            }
            if (row.novelId("version_id") != null) TextButton(enabled = enabled, onClick = { onRead(work, null, null) }) { Text("续读") }
            if (state == "disabled") TextButton(enabled = enabled, onClick = { onWork(work) }) { Text("更换来源") }
            else if (row.novelId("binding_id") != null && (resumeCheck || checking || state !in setOf("running", "queued"))) {
                TextButton(enabled = enabled && !checking, onClick = onRefresh) {
                    Text(when {
                        checking -> "检查中…"
                        resumeCheck -> "查看检查结果"
                        state in setOf("failed", "truncated") -> "重试检查"
                        else -> "检查更新"
                    })
                }
            }
        }
    }
}

package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.shadow.media.library.*
import com.shadow.media.database.ContentAnnotationEntity
import com.shadow.media.reading.CachedRevisitDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate

internal data class RevisitQueue(val orderedIds: List<String>, val current: String) {
    fun retain(available: Set<String>): RevisitQueue? {
        val ids = orderedIds.filter { it in available }
        if (ids.isEmpty()) return null
        val next = if (current in available) current else {
            val index = orderedIds.takeWhile { it != current }.count { it in available }
            ids[index.coerceAtMost(ids.lastIndex)]
        }
        return RevisitQueue(ids, next)
    }
}

@Composable internal fun NovelNotesLibrary(repository: NovelRepository, scope: String, workId: String? = null) {
    val context = LocalContext.current
    val library = remember { LibraryRepository(context) }
    var query by remember(scope, workId) { mutableStateOf("") }
    var notes by remember(scope) { mutableStateOf<List<ContentAnnotationEntity>>(emptyList()) }
    var titles by remember(scope) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var identities by remember(scope) { mutableStateOf<Map<String, Pair<String, String>>>(emptyMap()) }
    var error by remember(scope) { mutableStateOf<String?>(null) }
    var queue by remember(scope, workId) { mutableStateOf<RevisitQueue?>(null) }
    LaunchedEffect(scope) {
        try {
            val publications = repository.dao.publications(scope)
            val names = mutableMapOf<String, String>()
            for (publication in publications) library.dao.asset(publication.assetId)?.let { names[it.id] = it.title }
            titles = names
            identities = publications.associate { it.assetId to (it.workId to it.versionId) }
            library.dao.novelAnnotations(scope).collect { rows ->
                notes = rows
                queue = queue?.retain(rows.mapTo(mutableSetOf()) { it.id })
            }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
    }
    val groups = remember(notes, query, identities, titles, workId) {
        notes.filter { note ->
            (workId == null || identities[note.assetId]?.first == workId) &&
                (query.isBlank() || (titles[note.assetId].orEmpty() + note.note + note.locatorJson).contains(query, true))
        }.groupBy { identities[it.assetId]?.first ?: it.assetId }
    }
    queue?.let { current ->
        val note = notes.firstOrNull { it.id == current.current } ?: return@let
        val identity = identities[note.assetId]
        val index = current.orderedIds.indexOf(note.id)
        CachedRevisitDialog(repository, note.assetId, note.locatorJson, scope, identity?.first, identity?.second,
            onDismiss = { queue = null }, navigation = { enabled ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    TextButton(enabled = enabled && index > 0, onClick = {
                        queue = current.copy(current = current.orderedIds[index - 1])
                    }) { Text("上一条") }
                    Text("${index + 1} / ${current.orderedIds.size}")
                    TextButton(enabled = enabled && index < current.orderedIds.lastIndex, onClick = {
                        queue = current.copy(current = current.orderedIds[index + 1])
                    }) { Text("下一条") }
                }
            })
    }
    LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("书签与摘录", style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(query, { query = it }, label = { Text("搜索作品、笔记或原文") }, singleLine = true)
            NovelNoteExport(repository, scope, workId, groups.values.flatten(), titles, query.isNotBlank())
        }
        if (query.isBlank() && workId == null) item(key = "daily-review") {
            DailyExcerptReview(scope, notes) { queue = RevisitQueue(listOf(it), it) }
        }
        error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        groups.forEach { (work, group) ->
            item(key = "work:$work") { Text(titles[group.first().assetId].orEmpty(), style = MaterialTheme.typography.titleMedium) }
            items(group, key = { it.id }) { note -> Card(onClick = {
                queue = RevisitQueue(groups.values.flatMap { groupNotes -> groupNotes.map { it.id } }, note.id)
            }) { Column(Modifier.padding(16.dp)) { Text(note.note.ifBlank { "书签" }); Text("查看原文，不改变阅读进度", style = MaterialTheme.typography.labelSmall)
                TextButton(onClick = { shareSaved(context, "quote", note.id, titles[note.assetId].orEmpty(), note.note) }) { Text("分享这条摘录") }
                val quote = remember(note) { runCatching { org.json.JSONObject(note.locatorJson) }.getOrNull()?.takeIf { it.has("original_quote") } }
                if (identities[note.assetId]?.first == work && note.note.isNotBlank() && note.locatorJson.contains("selection_end")) {
                    com.shadow.media.reading.SavedQuoteLookup(repository, scope, work, note)
                }
                if (quote != null && identities[note.assetId]?.first == work && !LibraryResources.offlineOnly) key(scope, note.id) {
                    var sending by remember { mutableStateOf(false) }
                    var status by remember { mutableStateOf("") }
                    val jobs = rememberCoroutineScope()
                    TextButton(enabled = !sending, onClick = {
                        if (!sending) {
                            sending = true
                            jobs.launch {
                                try { status = repository.evidence.uploadNote(scope, work, note.id, quote) }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) { status = e.message ?: "提交未确认，已保留本机摘录" }
                                finally { sending = false }
                            }
                        }
                    }) { Text("将选中的原文和位置保存到当前 Novel 账号") }
                    NovelNoteChecks(repository, scope, work, note.id, quote,
                        identities.values.filter { it.first == work }.map { it.second })
                    if (status.isNotEmpty()) Text(status)
                }
            } } }
        }
        if (groups.isEmpty()) item { Text("这里汇集本机保存的书签与摘录，可从阅读页长按正文添加。") }
    }
}

@Composable
private fun DailyExcerptReview(scope: String, notes: List<ContentAnnotationEntity>, open: (String) -> Unit) = key(scope) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("review_" + LibraryRepository.digest(scope), 0) }
    val coroutine = rememberCoroutineScope()
    val today by produceState(LocalDate.now().toEpochDay()) {
        while (true) { value = LocalDate.now().toEpochDay(); kotlinx.coroutines.delay(30_000) }
    }
    var paused by remember { mutableStateOf(prefs.getBoolean("paused", false)) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val state = remember(today, revision) { prefs.all }
    val used = state.count { it.key.startsWith("seen.") && it.value == today }
    val next = remember(notes, state, today, used) {
        if (used >= 5) null else notes.asSequence().filter { note ->
            note.note.isNotBlank() && ((state["seen." + note.id] as? Long) ?: -10L) <= today - 7 &&
                runCatching { org.json.JSONObject(note.locatorJson).getInt("selection_end") > 0 }.getOrDefault(false)
        }.minWithOrNull(compareBy<ContentAnnotationEntity> { state["seen." + it.id] as? Long ?: Long.MIN_VALUE }.thenBy { it.id })
    }
    val last = (state["last"] as? String)?.takeIf { state["seen.$it"] == today }
    fun change(id: String, undo: Boolean) {
        if (busy) return
        val day = today
        busy = true
        coroutine.launch {
            val saved = try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                if (LocalDate.now().toEpochDay() != day) return@withContext false
                val edit = prefs.edit()
                if (undo) {
                    val previous = state["previous"] as? Long
                    if (previous == null) edit.remove("seen.$id") else edit.putLong("seen.$id", previous)
                    edit.remove("last").remove("previous")
                } else {
                    val previous = state["seen.$id"] as? Long
                    if (previous == null) edit.remove("previous") else edit.putLong("previous", previous)
                    edit.putString("last", id).putLong("seen.$id", day)
                }
                edit.commit()
            } } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { false }
            finally { busy = false }
            failed = !saved
            if (saved) revision++
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("今日摘录 · $used / 5", Modifier.weight(1f))
                TextButton(onClick = { paused = !paused; prefs.edit().putBoolean("paused", paused).apply() }) {
                    Text(if (paused) "开启回顾" else "暂停回顾")
                }
            }
            if (!paused && next != null) {
                Text(next.note, maxLines = 6, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Row {
                    TextButton(onClick = { open(next.id) }) { Text("只读查看") }
                    TextButton(enabled = !busy, onClick = { change(next.id, false) }) { Text("已回顾") }
                }
            } else if (!paused) Text("今天没有更多待回顾摘录")
            if (!paused && last != null) TextButton(enabled = !busy, onClick = { change(last, true) }) { Text("撤销上次回顾") }
            if (failed) Text("回顾未保存，请重试", color = MaterialTheme.colorScheme.error)
        }
    }
}

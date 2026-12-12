package com.shadow.media

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.shadow.media.library.*
import com.shadow.media.reading.NovelContentsPanel
import kotlinx.coroutines.launch
import org.json.JSONObject

internal class NovelWorkActions(
    val onShelf: (() -> Unit)?,
    val onCalendar: () -> Unit,
    val onJournal: () -> Unit,
    val onNotes: () -> Unit,
    val onEdit: (() -> Unit)? = null,
    val onDeleteOrRestore: (() -> Unit)? = null,
)

/** The detail page and full directory must agree on which version owns the last chapter. */
@Composable internal fun novelWorkProgress(repository: NovelRepository, connection: CatalogConnection, work: JSONObject): JSONObject? {
    val scope = novelScope(connection)
    val workId = work.getString("id")
    val state by remember(repository, scope, workId) { repository.observe(scope, workId) }.collectAsState(null)
    val record = state
    val remote = work.optJSONObject("progress")
    val local = remember(record?.localPosition) {
        record?.localPosition?.takeIf(String::isNotBlank)?.let { runCatching { JSONObject(it) }.getOrNull() }
    }
    val localFirst = record != null && (record.pending || record.conflictJson.isNotBlank() ||
        record.revision > (remote?.optLong("revision") ?: 0L))
    return if (localFirst) local ?: remote else remote ?: local
}

internal fun JSONObject.chapterInVersion(version: String) =
    novelId("chapter_id")?.takeIf { novelId("version_id") == version }

@Composable internal fun NovelWorkDetails(
    repository: NovelRepository, connection: CatalogConnection, work: JSONObject, enabled: Boolean,
    actions: NovelWorkActions, onRead: () -> Unit, onAuthor: () -> Unit, onSearch: () -> Unit,
    onChapter: (String, String) -> Unit, onFullContents: (String) -> Unit,
) {
    val workId = work.getString("id")
    val versions = remember(work) { work.novelObjects("versions").filter { it.novelId("id") != null }.distinctBy { it.getString("id") } }
    val progress = novelWorkProgress(repository, connection, work)
    val preferred = progress?.novelId("version_id")
    var selected by rememberSaveable(workId, preferred) { mutableStateOf<String?>(null) }
    val version = versions.firstOrNull { it.getString("id") == (selected ?: preferred) }
        ?: versions.firstOrNull { it.optString("state") == "ready" || it.optBoolean("cached") } ?: versions.firstOrNull()
    var expanded by rememberSaveable(workId) { mutableStateOf(true) }
    var choosing by remember { mutableStateOf(false) }
    val directory = remember { BringIntoViewRequester() }
    val scope = rememberCoroutineScope()
    fun showContents() {
        expanded = true
        scope.launch {
            withFrameNanos { }
            directory.bringIntoView()
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        NovelWorkOverview(work, enabled, !LibraryResources.offlineOnly && work.optString("title").isNotBlank(),
            onRead, onAuthor, onSearch, actions, if (version != null) ::showContents else null, progress)
        if (version == null) return@Column
        val versionId = version.getString("id")
        HorizontalDivider()
        Column(Modifier.fillMaxWidth().bringIntoViewRequester(directory)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                    Text("章节目录", style = MaterialTheme.typography.titleMedium)
                    Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, if (expanded) "收起目录" else "展开目录")
                }
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    val label = version.novelId("label") ?: "当前版本"
                    if (versions.size == 1) Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else TextButton(enabled = enabled, onClick = { choosing = true }) {
                        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        Icon(Icons.Rounded.ArrowDropDown, "选择目录版本")
                    }
                    DropdownMenu(choosing, onDismissRequest = { choosing = false }) {
                        versions.forEachIndexed { index, candidate ->
                            val id = candidate.getString("id")
                            DropdownMenuItem(text = { Text(candidate.novelId("label") ?: "版本 ${index + 1}") },
                                trailingIcon = if (id == versionId) ({ Icon(Icons.Rounded.Check, "已选版本") }) else null,
                                onClick = { choosing = false; selected = id; expanded = true })
                        }
                    }
                }
            }
            if (expanded) {
                val chapterId = progress?.chapterInVersion(versionId)
                key(chapterId) {
                    NovelContentsPanel(repository, connection, workId, versionId, enabled,
                        onOpen = { onChapter(versionId, it.getString("id")) }, currentId = chapterId,
                        currentLabel = "上次读到", onFullContents = { onFullContents(versionId) })
                }
            }
        }
    }
}

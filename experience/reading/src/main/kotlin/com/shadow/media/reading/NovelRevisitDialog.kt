package com.shadow.media.reading

import android.content.Intent
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.shadow.media.database.ContentProgressEntity
import com.shadow.media.database.NovelReadingStateEntity
import com.shadow.media.library.LibraryRepository
import com.shadow.media.library.NovelRepository
import com.shadow.media.library.NovelRevisit
import com.shadow.media.library.ProgressWriter
import com.shadow.media.library.compareCached
import com.shadow.media.library.revisitCached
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

internal data class RevisitSelection(val start: Int, val end: Int, val limit: Int, val lower: Int = 0)

/** Local references must never fall back to an approximate chapter percentage or a similar quote. */
internal fun NativeTextChapter.revisitSelection(locator: JSONObject): RevisitSelection {
    val anchor = requireNotNull(locator.optJSONObject("native_text")) { "记录缺少准确的原文位置" }
    require(rulesWarning.isBlank() && anchor.optInt("schema") == 1 &&
        anchor.optString("version_id") == version && anchor.optString("chapter_id") == ref.id &&
        anchor.optString("text_hash") == textHash && anchor.optInt("rules_revision", rulesRevision) == rulesRevision) {
        "原文或替换规则已变化，请重新查找"
    }
    val start = anchor.getInt("offset")
    val limit = if (locator.has("search_before")) locator.getInt("search_before") else text.length
    val end = if (locator.has("selection_end")) locator.getInt("selection_end") else start
    val lower = locator.optInt("search_after", 0)
    require(lower >= 0 && start in lower..end && end <= limit && limit <= text.length &&
        listOf(lower, start, end, limit).all { safeTextOffset(text, it) == it }) { "记录的原文范围无效" }
    if (locator.has("original_quote")) require(text.substring(start, end) == locator.getString("original_quote")) {
        "原句与记录不一致，请先重新核对"
    }
    return RevisitSelection(start, end, limit, lower)
}

private data class RevisitSource(
    val prepared: NovelRepository.Prepared,
    val novel: NovelRevisit?,
    val txtProgress: ContentProgressEntity? = null,
)

@Composable internal fun ColumnScope.NovelProgressComparison(
    repository: NovelRepository, snapshot: NovelReadingStateEntity, onClose: () -> Unit,
) = key(snapshot) {
    var selected by remember { mutableStateOf<NovelRevisit?>(null) }
    val positions = remember {
        listOf(
            "本机" to runCatching { JSONObject(snapshot.localPosition) }.getOrNull(),
            "云端" to runCatching { JSONObject(snapshot.conflictJson).optJSONObject("current") }.getOrNull(),
        )
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        positions.forEach { (label, position) ->
            Text(label, style = MaterialTheme.typography.titleMedium)
            if (position == null) {
                Text("暂无位置信息")
            } else {
                val target by produceState<NovelRevisit?>(null) {
                    try { value = repository.compareCached(snapshot.scope, snapshot.workId, position) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) { value = null }
                }
                val chapter = target?.prepared?.locator?.let { JSONObject(it).optString("title") }
                    ?.takeIf { it.isNotBlank() } ?: position.optString("chapter_id", "未知章节")
                val percent = position.optDouble("ratio", Double.NaN).takeIf { it in 0.0..1.0 }
                    ?.let { " · 章内 ${(it * 100).toInt()}%" }.orEmpty()
                Text("版本 ${position.optString("version_id", "未知")} · $chapter$percent")
                val time = position.optDouble("updated_at", 0.0).takeIf { it > 0 && it.isFinite() }?.let { (it * 1000).toLong() }
                    ?: snapshot.updatedAt.takeIf { label == "本机" && it > 0L }
                time?.let { Text(java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it))) }
                TextButton(enabled = target != null, onClick = { selected = target }) {
                    Text(if (target != null) "查看${label}原文" else "本机暂无可核对的原文")
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 12.dp))
        }
        Text("核对不会改动进度。返回后可选择保留本机或云端位置。")
        TextButton(onClick = onClose) { Text("返回选择") }
    }
    selected?.let { ComparisonDialog(repository, it) { selected = null } }
    Unit
}

@Composable internal fun ComparisonDialog(repository: NovelRepository, target: NovelRevisit, onDismiss: () -> Unit) =
    key(target) {
        require(target.comparison)
        RevisitDialog(repository, onDismiss, comparison = true) { RevisitSource(target.prepared, target) }
    }

@Composable fun NovelRevisitDialog(
    repository: NovelRepository, target: NovelRevisit, onDismiss: () -> Unit, onOriginal: () -> Unit,
) = key(target) {
    RevisitDialog(repository, onDismiss, onOriginal = onOriginal) { RevisitSource(target.prepared, target) }
}

/** Local search, bookmark and excerpt previews never use prepare(), which can create a reading state. */
@Composable fun CachedRevisitDialog(
    repository: NovelRepository, assetId: String, locator: String,
    scope: String?, workId: String?, versionId: String?,
    onDismiss: () -> Unit, onContinued: ((NovelRepository.Prepared) -> Unit)? = null,
    canContinue: Boolean = true,
    navigation: (@Composable (Boolean) -> Unit)? = null,
) = key(assetId, locator, scope, workId, versionId) {
    RevisitDialog(repository, onDismiss, onContinued = onContinued, navigation = navigation, canContinue = canContinue) { library ->
        if (scope == null) {
            val asset = requireNotNull(library.dao.asset(assetId)?.takeIf { it.format == "txt" }) { "本机文本已移除" }
            RevisitSource(NovelRepository.Prepared(asset, locator), null, library.dao.progress(assetId))
        } else {
            val target = repository.revisitCached(scope, requireNotNull(workId), requireNotNull(versionId), assetId, locator)
            RevisitSource(target.prepared, target)
        }
    }
}

@Composable private fun RevisitDialog(
    repository: NovelRepository, onDismiss: () -> Unit, onOriginal: (() -> Unit)? = null,
    onContinued: ((NovelRepository.Prepared) -> Unit)? = null,
    canContinue: Boolean = true,
    comparison: Boolean = false,
    navigation: (@Composable (Boolean) -> Unit)? = null,
    load: suspend (LibraryRepository) -> RevisitSource,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val library = remember { LibraryRepository(context) }
    var source by remember { mutableStateOf<RevisitSource?>(null) }
    var selection by remember { mutableStateOf<RevisitSelection?>(null) }
    var content by remember { mutableStateOf<NativeTextChapter?>(null) }
    var continuation by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var listen by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        try {
            val target = load(library)
            val locator = JSONObject(requireNotNull(target.prepared.locator))
            val textSource = NativeTextSource(library, repository)
            val chapter = textSource.chapter(target.prepared.asset, target.novel?.publication, locator.getString("href"))
            require(chapter.text.isNotBlank() && (target.novel == null || chapter.ref.id == target.novel.chapterId)) { "原文暂不可用" }
            target.novel?.previewHash?.let { require(chapter.textHash == it) { "原文或净化规则已变化，请重新打开" } }
            if (onOriginal != null && locator.has("native_text")) chapter.revisitSelection(locator)
            if (locator.has("search_after")) {
                val range = chapter.revisitSelection(locator)
                val book = readerBookSettingsKey(target.prepared.asset.id, target.novel?.publication)
                require(ReaderAnnotations(context, book).covered(chapter).any {
                    it.first <= range.lower && it.last >= range.limit - 1
                }) { "已读范围发生变化，请重新查找" }
            }
            locator.optJSONObject("continued_match")?.let { right ->
                require(target.novel == null && locator.optInt("selection_end") == chapter.text.length)
                val next = textSource.chapter(target.prepared.asset, null, right.getString("href"))
                val selected = next.revisitSelection(right)
                require(chapter.contiguousWith(next) && selected.start == 0 && selected.end > 0)
                if (locator.has("search_after")) require(ReaderAnnotations(context, target.prepared.asset.id)
                    .covered(next).any { it.first == 0 && it.last >= selected.end - 1 })
                continuation = next.text.substring(0, selected.end)
            }
            selection = if (comparison && !locator.has("native_text")) RevisitSelection(0, 0, chapter.text.length)
            else if (onOriginal == null) chapter.revisitSelection(locator) else {
                val saved = chapter.restore(locator)
                RevisitSelection(saved, saved, chapter.text.length)
            }
            source = target
            content = chapter
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "原文读取失败" }
    }
    Dialog(onDismissRequest = { if (!saving) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (selection?.let { it.lower > 0 || it.limit < (content?.text?.length ?: 0) } == true)
                        "核对允许范围内的原文" else content?.ref?.title ?: "查看原文", Modifier.weight(1f), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    TextButton(enabled = !saving, onClick = onDismiss) { Text("关闭") }
                }
                navigation?.invoke(!saving && (canContinue || content != null && error == null))
                Text(when {
                    comparison -> "仅核对已下载的原文。没有精确位置时从章首展示。"
                    !canContinue -> "仅核对摘录，阅读进度保持不变。"
                    else -> "回看本章不会改变阅读进度，点段落可选择续读位置。"
                },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                val chapter = content
                if (chapter == null) {
                    if (error == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                } else {
                    val target = requireNotNull(source)
                    val range = requireNotNull(selection)
                    val speech by ReaderNarrationService.state.collectAsState()
                    val speechAsset = speech.assetId
                    val sameBook by produceState<Boolean?>(null, speechAsset, target) {
                        value = speechAsset != null && (speechAsset == target.prepared.asset.id ||
                            target.novel?.publication?.let { pub ->
                                repository.dao.publication(speechAsset)?.let { it.scope == pub.scope && it.workId == pub.workId }
                            } == true)
                    }
                    val narrator = ReaderNarrationService.activeSession?.takeIf { sameBook == true && it.first == speechAsset }
                    val offsets = remember(chapter, range) {
                        revisitOffsets(chapter.text.substring(range.lower, range.limit)).map { it + range.lower }
                    }
                    var chosen by remember(chapter) { mutableIntStateOf(range.start) }
                    val list = rememberLazyListState(offsets.indexOfLast { it <= range.start }.coerceAtLeast(0))
                    LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(vertical = 12.dp)) {
                        items(offsets.size) { index ->
                            val start = offsets[index]
                            val end = offsets.getOrNull(index + 1) ?: range.limit
                            val selected = (!comparison || range.start > 0) &&
                                (chosen in start until end || index == offsets.lastIndex && chosen == end)
                            Surface(onClick = { chosen = start }, enabled = !saving && !comparison, shape = MaterialTheme.shapes.small,
                                color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface) {
                                val line = chapter.text.substring(start, end).trimEnd('\n')
                                Text(buildAnnotatedString {
                                    append(line)
                                    val markStart = maxOf(start, range.start)
                                    val markEnd = minOf(start + line.length, range.end)
                                    if (markStart < markEnd) {
                                        addStyle(SpanStyle(background = MaterialTheme.colorScheme.primary,
                                            color = MaterialTheme.colorScheme.onPrimary), markStart - start, markEnd - start)
                                    } else if (range.start == range.end && selected && chosen - start in line.indices) {
                                        addStyle(SpanStyle(background = MaterialTheme.colorScheme.primary,
                                            color = MaterialTheme.colorScheme.onPrimary),
                                            chosen - start, safeTextOffset(line, chosen - start + 6))
                                    }
                                }, Modifier.fillMaxWidth().padding(8.dp), fontSize = 18.sp, lineHeight = 30.sp)
                            }
                        }
                    }
                    continuation?.let { Text("匹配延续至下一片段 · $it", color = MaterialTheme.colorScheme.primary, maxLines = 3) }
                    if (!comparison && canContinue) FilterChip(selected = listen, enabled = !saving,
                        onClick = { listen = !listen }, label = { Text(if (listen) "已选朗读" else "改为朗读") })
                    if (!comparison) Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(enabled = !saving, onClick = onOriginal ?: onDismiss) {
                            Text(if (onOriginal == null) "返回列表" else "返回原进度")
                        }
                        if (canContinue) Button(enabled = !saving && sameBook != null &&
                            (sameBook != true || speech.session == null || narrator != null), onClick = {
                            if (saving) return@Button
                            saving = true
                            val ticket = if (listen) ReaderNarrationService.requests.reserve() else null
                            val expected = speech.session
                            scope.launch {
                                try {
                                    check(ReaderNarrationService.state.value.session == expected &&
                                        (narrator == null || ReaderNarrationService.activeSession?.second === narrator.second)) {
                                        "朗读位置刚刚变化，请重新确认"
                                    }
                                    val locator = chapter.locator(chosen)
                                    val prepared = if (target.novel != null) {
                                        repository.continueRevisit(target.novel, locator, listen = ticket != null)
                                            .also { if (ticket == null) NovelRepository.schedule(context) }
                                    } else {
                                        ProgressWriter.flush()
                                        val asset = target.prepared.asset
                                        check(library.dao.asset(asset.id)?.revision == asset.revision &&
                                            library.dao.progress(asset.id) == target.txtProgress &&
                                            repository.textRules(null).optInt("revision") == chapter.rulesRevision) {
                                            "正文或进度已变化，请重新打开"
                                        }
                                        target.prepared.copy(locator = locator.toString())
                                    }
                                    if (ticket != null) {
                                        check(ReaderNarrationService.state.value.session == expected &&
                                            ReaderNarrationService.command(context, ReaderNarrationService.PLAY,
                                                prepared.asset.id, prepared.locator, ticket) {
                                                putExtra("book_key", narrationBookKey(prepared.asset.id, target.novel?.publication))
                                            }) { "朗读请求已变化，请重新选择" }
                                        onDismiss()
                                        return@launch
                                    }
                                    if (narrator != null && ReaderNarrationService.activeSession?.second === narrator.second) {
                                        ReaderNarrationService.command(context, ReaderNarrationService.STOP)
                                    }
                                    if (onContinued != null) onContinued(prepared)
                                    else context.startActivity(Intent(context, ReaderActivity::class.java)
                                        .putExtra("assetId", prepared.asset.id).putExtra("novelLocator", prepared.locator)
                                        .putExtra("continueRevisit", true))
                                    onDismiss()
                                } catch (e: CancellationException) { throw e }
                                catch (e: Exception) { error = e.message ?: "暂时无法续读" }
                                finally { saving = false }
                            }
                        }) { Text(if (listen) "从此处听" else if (narrator == null) "从此处续读" else "停止朗读并从这里读") }
                    }
                }
            }
        }
    }
}

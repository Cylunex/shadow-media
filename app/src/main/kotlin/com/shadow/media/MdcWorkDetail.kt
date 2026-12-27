@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.shadow.media

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.shadow.media.model.UnifiedMediaItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONObject

@Composable
internal fun MdcWorkDetail(
    viewModel: MainViewModel, provider: MdcMediaProvider, work: UnifiedMediaItem,
    loader: MdcImageLoader?, playlistAction: @Composable () -> Unit = {}, select: (MdcFilters) -> Unit,
) = key(provider, work.key) {
    val records by remember(viewModel, work.key) { viewModel.episodeHistory(work.key.mdcHistoryPrefix()) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val progress = remember(work.key, records) { mdcVersionProgress(work.key, records) }
    var showCover by remember { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 600.dp
        val width = if (wide) 190.dp else (maxWidth * .31f).coerceAtMost(144.dp)
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                if (loader != null && work.posterUrl != null) {
                    MdcArtwork(work.posterUrl, work.title, loader, Modifier.width(width).aspectRatio(2f / 3f)
                        .clip(MaterialTheme.shapes.medium).clickable(onClickLabel = "放大查看封面") { showCover = true })
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MdcWorkSummary(work, select)
                    if (wide) MdcPlaybackControls(viewModel, provider, work, progress)
                }
            }
            if (!wide) MdcPlaybackControls(viewModel, provider, work, progress)
            playlistAction()
            MdcRelatedFilters(provider, work, select)
            work.overview?.takeIf { it.isNotBlank() }?.let { text ->
                Text("剧情简介", style = MaterialTheme.typography.titleMedium)
                SelectionContainer { Text(text, style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
    if (showCover && loader != null) Dialog(onDismissRequest = { showCover = false }) {
        MdcArtwork(work.posterUrl, work.title, loader,
            Modifier.fillMaxWidth().fillMaxHeight(.86f).clickable(onClickLabel = "关闭封面") { showCover = false })
    }
}

@Composable
private fun MdcWorkSummary(work: UnifiedMediaItem, select: (MdcFilters) -> Unit) {
    val context = LocalContext.current
    val code = work.externalIds["code"]
    val actors = work.subtitle.orEmpty().removePrefix(code.orEmpty()).removePrefix(" · ").trim()
    if (!code.isNullOrBlank()) {
        TextButton(onClick = {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("番号", code))
            if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context, "已复制番号", Toast.LENGTH_SHORT).show()
        }, contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text(code, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.width(6.dp))
            Icon(Icons.Rounded.ContentCopy, "复制番号", Modifier.size(17.dp))
        }
    }
    SelectionContainer { Text(work.title, style = MaterialTheme.typography.titleLarge) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        work.year?.let { year ->
            Text("${year}年", color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable(onClickLabel = "查看同年作品") { select(MdcFilters(year = year.toString())) })
        }
        work.durationMs?.takeIf { it > 0 }?.let { Text("${(it / 60_000).coerceAtLeast(1)} 分钟") }
        work.mdcRatingLabel()?.let { Text("评分 $it") }
    }
    if (actors.isNotBlank()) Text(actors, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun MdcPlaybackControls(
    vm: MainViewModel, provider: MdcMediaProvider, work: UnifiedMediaItem, progress: List<MdcVersionProgress>,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val resume = progress.firstOrNull { !it.completed }
    var pending by remember { mutableStateOf<MdcWorkPlan?>(null) }
    var playbackJob by remember { mutableStateOf<Job?>(null) }
    val busy = playbackJob != null
    var message by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var binding by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf(false) }
    var cueSearch by remember { mutableStateOf(false) }
    fun share(item: UnifiedMediaItem) {
        val link = vm.handoffLink(item)
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, link.toString())
            putExtra(Intent.EXTRA_TITLE, work.title)
        }, "发送播放接力链接"))
    }
    fun request(block: suspend () -> Unit) {
        if (playbackJob != null) return
        message = null
        error = null
        playbackJob = scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "无法播放，请稍后重试" }
            finally { playbackJob = null }
        }
    }
    fun resolve(action: MdcPlaybackAction) = request {
        val plan = provider.plan(work.key, online = action != MdcPlaybackAction.DEFAULT,
            versionId = if (action == MdcPlaybackAction.RESUME) resume?.version else null)
        val choice = mdcWorkPlan(plan, action, progress)
        when {
            choice.emby -> vm.playMdc(provider, work.key, plan)
            choice.automatic != null -> vm.playMdc(provider, work.key, plan, choice.automatic,
                resumePosition = if (action == MdcPlaybackAction.RESUME) resume?.positionMs else null)
            else -> pending = choice
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (resume != null) {
            val versionLabel = if (resume.version.startsWith("local-")) "本地版本" else "在线版本"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { resolve(MdcPlaybackAction.RESUME) }, enabled = !busy, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Rounded.PlayArrow, null)
                    Text("继续$versionLabel · ${formatDuration(resume.positionMs)}")
                }
                IconButton(onClick = { share(resume.handoff(work)) }) {
                    Icon(Icons.Rounded.Share, "分享上次观看的${versionLabel}和进度")
                }
            }
            resume.durationMs?.let { duration ->
                LinearProgressIndicator(progress = { resume.positionMs.toFloat() / duration }, modifier = Modifier.fillMaxWidth())
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (resume == null) Button(enabled = !busy, onClick = { resolve(MdcPlaybackAction.DEFAULT) }) {
                Icon(Icons.Rounded.PlayArrow, null)
                Text("播放")
            } else OutlinedButton(enabled = !busy, onClick = { resolve(MdcPlaybackAction.DEFAULT) }) {
                Text("播放 · 优先 Emby")
            }
            OutlinedButton(enabled = !busy, onClick = { resolve(MdcPlaybackAction.BROWSE) }) { Text("在线版本与线路") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(enabled = !busy, onClick = { binding = true }) { Text("选择或更换 Emby 影片") }
            TextButton(enabled = !busy, onClick = { search = true }) { Text("在影视仓跨站找片") }
            TextButton(enabled = !busy, onClick = { cueSearch = true }) { Text("查找本片字幕") }
        }
        if (busy && pending == null) Row(verticalAlignment = Alignment.CenterVertically) {
            LinearProgressIndicator(Modifier.weight(1f))
            TextButton(onClick = { playbackJob?.cancel() }) { Text("取消查找") }
        }
        if (pending == null) error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
    }
    if (search) MdcCrossSiteSearch(work, vm) { search = false }
    if (cueSearch) MdcCueDialog(provider, work.key, dismiss = { cueSearch = false }) { selected, hit ->
        cueSearch = false
        request {
            val version = requireNotNull(selected.version)
            val plan = provider.plan(work.key, online = true, versionId = version)
            val track = provider.cueTracks(work.key, plan).singleOrNull { it == selected }
                ?: error("字幕版本已变化，请重新查找")
            check(provider.cues(track).contains(hit)) { "字幕内容或时间已变化，请重新查找" }
            check(plan.optJSONObject("emby") == null) { "当前播放计划未绑定所查文件，请重新选择版本" }
            val source = plan.mdcPlayableSources().firstOrNull {
                it.getString("version_id") == version && it.cueIdentity() == selected.identity
            } ?: error("文件修订已变化，请重新查找")
            vm.playMdc(provider, work.key, plan, source, resumePosition = hit.start)
        }
    }
    if (binding) MdcBindingDialog(provider, work, onClose = { binding = false }, onBound = {
        binding = false
        error = null
        message = "已关联 Emby 影片《$it》"
    })
    pending?.let { choice ->
        MdcSourceDialog(choice, progress, busy, error,
            onClose = { playbackJob?.cancel(); pending = null; error = null },
            onSearch = { pending = null; error = null; search = true },
            onBrowse = { resolve(MdcPlaybackAction.BROWSE) },
            onShare = { version, position -> share(work.mdcVersionHandoff(version, position)) },
            onPlay = { source, position -> request {
                vm.playMdc(provider, work.key, choice.plan, source, position)
                pending = null
            } })
    }
}

internal fun mdcTaxonomyFilters(response: JSONObject): List<MdcWorkFilter> = buildList {
    val year = response.optInt("release_year")
    if (year in 1800..2200) add(MdcWorkFilter("${year}年", MdcFilters(year = year.toString())))
    val refs = response.optJSONObject("classification_refs") ?: return@buildList
    for ((dimension, label) in mdcDimensions) {
        val terms = refs.optJSONArray(dimension) ?: continue
        for (i in 0 until terms.length()) {
            val term = terms.optJSONObject(i) ?: continue
            val id = term.optString("id").takeUnless { term.isNull("id") || it.isBlank() } ?: continue
            val name = term.optString("name").takeUnless { term.isNull("name") || it.isBlank() } ?: continue
            add(MdcWorkFilter("$label · $name", MdcFilters().toggleTerm(dimension, id, name)))
        }
    }
}.distinctBy { it.filters }

@Composable
private fun MdcRelatedFilters(provider: MdcMediaProvider, work: UnifiedMediaItem, select: (MdcFilters) -> Unit) {
    var attempt by remember { mutableIntStateOf(0) }
    var links by remember { mutableStateOf(emptyList<MdcWorkFilter>()) }
    var terms by remember { mutableStateOf(emptyList<MdcWorkFilter>()) }
    var failed by remember { mutableStateOf(false) }
    LaunchedEffect(attempt) {
        failed = false
        try { links = provider.workFilters(work.key) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    LaunchedEffect(work.key) {
        try {
            terms = mdcTaxonomyFilters(provider.api("catalog/works/${work.key.itemId}/taxonomy"))
                .filterNot { it.filters.year == work.year?.toString() }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Older catalogs may expose only the association links. */ }
    }
    if (links.isNotEmpty() || terms.isNotEmpty()) {
        Text("相关作品", style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (link in links + terms) AssistChip(onClick = { select(link.filters) }, label = { Text(link.caption) })
        }
    }
    if (failed) TextButton(onClick = { attempt++ }) { Text("关联筛选暂不可用 · 重试") }
}

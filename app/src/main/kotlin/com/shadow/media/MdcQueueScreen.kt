package com.shadow.media

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.playback.ExternalPlaybackRuntime
import com.shadow.media.playback.PlaybackAttemptClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import kotlin.random.Random

private typealias LineResult = (ExternalMediaEntry, Boolean, Long?) -> Unit

@Composable
internal fun MdcQueueScreen(provider: MdcMediaProvider, workId: String?, onBack: () -> Unit, record: LineResult) {
    BackHandler(onBack = onBack)
    var libraryOnly by remember { mutableStateOf(false) }
    var query by remember(provider, workId, libraryOnly) { mutableStateOf("") }
    var searching by remember(provider, workId, libraryOnly) { mutableStateOf(false) }
    var seed by remember { mutableIntStateOf(Random.nextInt(1_000_000)) }
    val reload = { seed = (seed + 1) % 1_000_000 }
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            TextButton(onClick = onBack) { Text("返回") }
            if (workId == null) {
                FilterChip(!libraryOnly, { libraryOnly = false }, { Text("混刷") })
                Spacer(Modifier.width(8.dp))
                FilterChip(libraryOnly, { libraryOnly = true }, { Text("片库") })
            } else Text("作品来源")
            Spacer(Modifier.weight(1f))
            if (workId == null) TextButton(onClick = { searching = true }) { Text("搜索") }
            TextButton(onClick = reload) { Text(if (workId == null) "换一批" else "刷新") }
        }
        if (searching) {
            var draft by remember { mutableStateOf(query) }
            AlertDialog(
                onDismissRequest = { searching = false },
                title = { Text(if (libraryOnly) "搜索片库" else "搜索片库和在线站点") },
                text = { OutlinedTextField(draft, { draft = it.take(160) }, singleLine = true,
                    label = { Text("片名或编号") }) },
                confirmButton = {
                    TextButton(onClick = { query = draft.trim(); searching = false; reload() },
                        enabled = draft.isNotBlank()) { Text("搜索") }
                },
                dismissButton = { TextButton(onClick = { searching = false }) { Text("取消") } },
            )
        }
        if (query.isNotEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(query, Modifier.weight(1f).padding(start = 16.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            TextButton(onClick = { query = "" }) { Text("清除") }
        }
        key(provider, workId, seed, libraryOnly, query) {
            QueuePager(provider, workId, seed, libraryOnly, query, reload, record)
        }
    }
}

@Composable
private fun QueuePager(
    provider: MdcMediaProvider, workId: String?, seed: Int, libraryOnly: Boolean, query: String, reload: () -> Unit, record: LineResult,
) {
    val cards = remember { mutableStateListOf<QueueCard>() }
    val known = remember { mutableSetOf<String>() }
    val consumed = remember { mutableSetOf<String>() }
    var next by remember { mutableStateOf<String?>(null) }
    var finished by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var failure by remember { mutableStateOf<String?>(null) }
    var expired by remember { mutableStateOf(false) }
    var ended by remember { mutableStateOf<QueueEnd?>(null) }
    var unavailable by remember { mutableIntStateOf(0) }
    var stopped by remember { mutableIntStateOf(0) }
    val retries = remember { mutableStateMapOf<String, QueueRetry>() }
    var retrySite by remember { mutableStateOf<QueueRetry?>(null) }
    var retryMessage by remember { mutableStateOf<String?>(null) }
    fun append(page: QueuePage) {
        cards.addAll(page.items.filter { known.add(it.key) })
        stopped += page.stopped
        page.retries.filterNot { it.cursor in consumed }.forEach { retries[it.site] = it }
    }
    val pager = rememberPagerState { cards.size }
    val visible = cards.getOrNull(pager.settledPage)
    val context = LocalContext.current
    val memory = remember(provider, visible) { visible?.let { QueueResume(context, provider, it) } }
    val switching = remember(memory) { mutableStateOf(QueueSwitch(intent = memory?.last())) }
    val playing = switching.value.takeUnless { it.resolving || it.candidate != null || it.officialPage != null }?.current
    val active = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val nearEnd = pager.settledPage >= cards.size - 4
    val advanceScope = rememberCoroutineScope()
    // If playback ends while the next page is still loading, advance once it arrives.
    LaunchedEffect(active, ended, cards.size, visible, playing, pager.isScrollInProgress) {
        val event = ended ?: return@LaunchedEffect
        val page = pager.settledPage
        if (!active || pager.isScrollInProgress || !event.canAdvance(visible, playing)) ended = null
        else if (page < cards.lastIndex) {
            ended = null
            advanceScope.launch {
                if (!pager.isScrollInProgress && pager.settledPage == page &&
                    event.canAdvance(cards.getOrNull(page), switching.value.display) &&
                    !switching.value.resolving && switching.value.officialPage == null)
                    pager.animateScrollToPage(page + 1)
            }
        }
    }
    LaunchedEffect(active, nearEnd, retry) {
        if (!active || !nearEnd || finished || failure != null) return@LaunchedEffect
        try {
            var emptyPages = 0
            do {
                val page = provider.queuePage(seed, next, workId, libraryOnly, query)
                ensureActive()
                val size = cards.size
                append(page)
                unavailable = (page.failures - page.retries.size).coerceAtLeast(0)
                next?.let(consumed::add)
                next = page.next?.takeUnless(consumed::contains)
                finished = next == null
                emptyPages = if (size == cards.size) emptyPages + 1 else 0
                if (emptyPages >= 3 && !finished) {
                    failure = "这一批没有新内容"
                    break
                }
            } while (!finished && cards.size - pager.settledPage <= 4)
        } catch (e: CancellationException) { throw e }
        catch (_: MdcStaleCursorException) {
            expired = true
            failure = "列表已过期"
        }
        catch (_: Exception) { failure = "加载失败" }
    }
    if (failure != null) TextButton(onClick = {
        if (expired) reload() else { failure = null; retry++ }
    }) { Text(if (expired) "列表已过期 · 重新加载" else "$failure · 继续加载") }
    LaunchedEffect(active, retrySite) {
        val lane = retrySite ?: return@LaunchedEffect
        if (!active) return@LaunchedEffect
        try {
            val page = provider.queuePage(seed, lane.cursor, workId, libraryOnly, query)
            ensureActive()
            consumed.add(lane.cursor)
            if (retries[lane.site] == lane) retries.remove(lane.site)
            append(page)
            page.next?.takeUnless(consumed::contains)?.let { retries.putIfAbsent(lane.site, lane.copy(cursor = it)) }
            if (page.failures > 0 && page.retries.isEmpty()) retryMessage = "${lane.name} 暂不可用"
        } catch (e: CancellationException) { throw e }
        catch (_: MdcStaleCursorException) {
            if (retries[lane.site] == lane) retries.remove(lane.site)
            retryMessage = "${lane.name} 的重试已过期"
        } catch (_: Exception) { retryMessage = "${lane.name} 重试失败" }
        retrySite = null
    }
    if (unavailable > 0) Text("$unavailable 个来源暂不可用", style = MaterialTheme.typography.labelMedium)
    if (stopped > 0) Text("$stopped 个来源已停止翻页", style = MaterialTheme.typography.labelMedium)
    if (retries.isNotEmpty()) {
        val lanes = retries.values.sortedBy { it.site }
        QueueMenu(if (retrySite == null) "单站重试或继续加载" else "正在加载…", lanes.map { it.name }, Modifier, allowSingle = true) {
            if (retrySite == null) { retryMessage = null; retrySite = lanes.getOrNull(it) }
        }
    }
    retryMessage?.let { Text(it) }
    if (cards.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when {
                finished && (unavailable > 0 || retries.isNotEmpty() || retryMessage != null) ->
                    TextButton(onClick = reload) { Text("来源加载失败 · 重新加载") }
                finished -> Text("暂无可播放来源")
                failure == null -> CircularProgressIndicator()
            }
        }
        return
    }
    VerticalPager(state = pager, key = { cards[it].key }, modifier = Modifier.fillMaxSize()) { page ->
        val card = cards[page]
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
                if (pager.settledPage == page && visible === card && memory != null) {
                    QueueVideo(provider, card, active, switching, memory, reload, record, replay = { slot ->
                        if (ended?.slot === slot) { ended?.cancel(); ended = null }
                    }) { slot ->
                        if (switching.value.current === slot && !switching.value.resolving &&
                            switching.value.candidate == null && !pager.isScrollInProgress)
                            ended = QueueEnd(card, slot)
                    }
                }
            }
            Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(card.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${card.source}  ·  ${page + 1} / ${cards.size}", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun QueueVideo(
    provider: MdcMediaProvider, card: QueueCard, active: Boolean, switching: MutableState<QueueSwitch>,
    memory: QueueResume, reload: () -> Unit, record: LineResult, replay: (QueueSlot) -> Unit, advance: (QueueSlot) -> Unit,
) {
    var state by switching
    val container = (LocalContext.current.applicationContext as? ShadowMediaApplication)?.container
    var player by remember(card) { mutableStateOf<Pair<QueueSlot, Player>?>(null) }
    fun position() = player?.takeIf { it.first === state.current }?.second?.queuePosition()
        ?: state.current?.start ?: QueuePosition()
    val token = state.generation
    LaunchedEffect(card, token, active) {
        if (!active || !state.resolving) return@LaunchedEffect
        try {
            val result = provider.queueResolve(card, state.intent, token > 0)
            ensureActive()
            val saved = result.streams.firstOrNull()?.second?.let { target ->
                if (target.lineConfirmed && target.sourceId.startsWith("mdc-tvbox:"))
                    container?.localMediaState?.resumePosition(target.historyKey) ?: 0L else memory.position(result)
            } ?: 0L
            ensureActive()
            state = state.resolved(token, result, position(), saved)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { ensureActive(); state = state.rejected(token, e is MdcStaleCursorException) }
    }
    val result = state.controls
    val slot = state.display
    var picking by remember(card) { mutableStateOf(false) }
    if (picking && result != null) QueueEpisodePicker(provider, card, result, { picking = false }) { choice ->
        picking = false
        if (state.controls === result) state = state.request(choice)
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (slot != null) key(slot) {
                QueuePlayer(slot, active, memory, bind = {
                    if (it != null && slot === state.current) player = slot to it
                    else if (it == null && player?.first === slot) player = null
                }, advance = { advance(slot) }, replay = { slot.replayed(); replay(slot) },
                    presented = { duration, elapsed ->
                        val pending = state.candidate === slot
                        state = state.presented(slot, duration)
                        if (pending && state.current === slot) {
                            memory.presented(slot.result)
                            record(slot.entry, true, elapsed)
                        }
                        state.current === slot
                    },
                    failure = {
                        if (state.display === slot && !state.resolving) {
                            record(slot.entry, false, null)
                            state = state.failed(slot, it)
                        }
                    })
            }
            if (state.resolving || state.candidate != null) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                state.intent?.let { Text("正在切换至 ${it.label}", color = Color.White) }
            }
        }
        state.officialPage?.let { page ->
            QueueOfficialPage(page, state.current != null, { active && state.officialPage === page }) {
                state = state.request(null)
            }
        }
        state.failure?.let { failure ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(failure, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                if (state.expired) TextButton(onClick = reload) { Text("重新加载") }
                else TextButton(onClick = { state = state.request(state.intent) }) { Text("重试") }
                TextButton(onClick = { state = state.request(null) }) { Text("恢复自动") }
            }
        }
        if (result != null && (card.site == "queue" || result.streams.isNotEmpty())) Surface {
            Row(Modifier.fillMaxWidth()) {
                val label = if (state.current == null) "选择线路" else result.label
                if (card.site == "queue" || card.site.startsWith("hpp:")) {
                    TextButton(modifier = Modifier.weight(1f), onClick = {
                        slot?.let { it.replayed(); replay(it) }
                        picking = true
                    }) { Text("$label · 选集", maxLines = 2, overflow = TextOverflow.Ellipsis) }
                } else QueueMenu(label, result.choices.map { it.label }, Modifier.weight(1f)) {
                    if (state.controls === result)
                        state = state.request(result.choices[it])
                }
                if (!state.resolving && state.candidate == null && state.current != null && result.streams.size > 1) {
                    QueueMenu(result.streams[requireNotNull(state.current).quality].first,
                        result.streams.map { it.first }, Modifier.widthIn(max = 140.dp)) {
                        if (state.current === slot) state = state.quality(it, position())
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueOfficialPage(page: HttpUrl, playing: Boolean, current: () -> Boolean, retry: () -> Unit) {
    val context = LocalContext.current
    var failed by remember(page) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(
            if (playing) "所选来源仅支持在原站观看，已保留原线路" else "该来源仅支持在原站观看",
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(page.host, style = MaterialTheme.typography.labelLarge)
        if (failed) Text("无法打开原站，请检查浏览器", color = MaterialTheme.colorScheme.error)
        Row {
            TextButton(onClick = {
                if (current()) {
                    failed = try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, page.toString().toUri())
                            .addCategory(Intent.CATEGORY_BROWSABLE))
                        false
                    } catch (_: ActivityNotFoundException) {
                        true
                    } catch (_: SecurityException) {
                        true
                    }
                }
            }) { Text("打开原站") }
            TextButton(onClick = retry) { Text("恢复自动") }
        }
    }
}

@Composable
private fun QueueMenu(label: String, options: List<String>, modifier: Modifier, allowSingle: Boolean = false, select: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val enabled = options.size > 1 || allowSingle && options.isNotEmpty()
    Box(modifier) {
        TextButton(enabled = enabled, onClick = { open = true }) {
            Text(if (enabled) "$label ▾" else label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { i, value ->
                DropdownMenuItem(text = { Text(value) }, onClick = { open = false; select(i) })
            }
        }
    }
}

private fun Player.queuePosition() = QueuePosition(currentPosition.coerceAtLeast(0), playWhenReady,
    duration.takeIf { it > 0 }, playbackParameters.speed)

@Composable
private fun QueuePlayer(
    slot: QueueSlot, active: Boolean, memory: QueueResume, bind: (Player?) -> Unit, advance: () -> Unit,
    replay: () -> Unit, presented: (Long, Long?) -> Boolean, failure: (QueuePosition) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val container = (context as? ShadowMediaApplication)?.container?.takeIf { slot.entry.lineConfirmed }
    var history by remember(slot) { mutableStateOf<VideoHistorySession?>(null) }
    val runtime = remember(slot) {
        ExternalPlaybackRuntime(context, slot.entry, startPlayWhenReady = false, queueQuality = slot.quality,
            telemetrySink = (context as? ShadowMediaApplication)?.container?.playbackTelemetry
                ?: com.shadow.media.playback.PlaybackTelemetrySink.NONE)
            .also { it.player.setPlaybackSpeed(slot.start.speed) }
    }
    var resume by remember(runtime) { mutableStateOf(slot.start.playing) }
    var admitted by remember(runtime) { mutableStateOf(false) }
    var rendered by remember(runtime) { mutableStateOf(false) }
    var ready by remember(runtime) { mutableStateOf(false) }
    fun checkpoint(terminal: Boolean = false) {
        val owner = history ?: return
        if (!admitted || owner.ended || container == null || !container.videoHistory.owns(owner)) return
        val point = runtime.player.queuePosition()
        if (slot.entry.sourceId.startsWith("mdc-tvbox:")) {
            container.recordExternalHistory(owner, slot.entry, point.positionMs, point.durationMs, ended = terminal)
        } else if (owner.accept(owner.capture(), terminal)) memory.save(slot.result, point, terminal)
    }
    val clock = remember(runtime) { PlaybackAttemptClock(android.os.SystemClock::elapsedRealtime, active) }
    LaunchedEffect(runtime, active, rendered, ready) {
        if (active && !admitted && ready && rendered && clock.frame()) {
            admitted = presented(runtime.player.duration, clock.firstFrameMs)
            if (!admitted) runtime.rejectCandidate()
            if (admitted) {
                history = container?.videoHistory?.begin(slot.entry.historyKey)
                bind(runtime.player)
            }
        }
    }
    var startupLeft by remember(runtime) { mutableLongStateOf(30_000L) }
    LaunchedEffect(runtime, active, admitted) {
        runtime.setForeground(active)
        clock.active(active)
        if (!active) {
            checkpoint()
            if (admitted) resume = runtime.player.playWhenReady
            runtime.player.pause()
        } else if (admitted) {
            if (resume) runtime.player.play()
            if (container != null) while (true) { delay(5000); if (runtime.player.isPlaying) checkpoint() }
        } else {
            val start = android.os.SystemClock.elapsedRealtime()
            try {
                delay(startupLeft)
                if (!admitted) { runtime.rejectCandidate(); failure(slot.start) }
            } finally {
                startupLeft = (startupLeft - (android.os.SystemClock.elapsedRealtime() - start)).coerceAtLeast(0)
            }
        }
    }
    LaunchedEffect(runtime, active) {
        if (active) runtime.error.collect { if (it != null) failure(if (admitted) runtime.player.queuePosition() else slot.start) }
    }
    DisposableEffect(runtime) {
        val listener = object : Player.Listener {
            var ended = false
            override fun onRenderedFirstFrame() { rendered = true }
            override fun onPlaybackStateChanged(playbackState: Int) {
                ready = playbackState == Player.STATE_READY
                if (ended && playbackState != Player.STATE_ENDED) {
                    ended = false
                    replay()
                    val old = history
                    if (old != null && container != null && container.videoHistory.owns(old))
                        history = container.videoHistory.begin(old.key)
                }
                if (playbackState == Player.STATE_ENDED && !ended) {
                    ended = true
                    if (admitted) { checkpoint(terminal = true); advance() } else failure(slot.start)
                }
            }
        }
        runtime.player.addListener(listener)
        onDispose {
            clock.finish()
            checkpoint()
            bind(null)
            runtime.player.removeListener(listener)
            runtime.close()
        }
    }
    AndroidView(factory = { PlayerView(it) }, modifier = Modifier.fillMaxSize(),
        update = { it.player = runtime.player; it.useController = admitted }, onRelease = { it.player = null })
}

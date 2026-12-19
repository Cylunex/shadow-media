package com.shadow.media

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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.playback.ExternalPlaybackRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.random.Random

@Composable
internal fun MdcQueueScreen(provider: MdcMediaProvider, workId: String?, onBack: () -> Unit) {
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
            QueuePager(provider, workId, seed, libraryOnly, query, reload)
        }
    }
}

@Composable
private fun QueuePager(
    provider: MdcMediaProvider, workId: String?, seed: Int, libraryOnly: Boolean, query: String, reload: () -> Unit,
) {
    val cards = remember { mutableStateListOf<QueueCard>() }
    var next by remember { mutableStateOf<String?>(null) }
    var finished by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var failure by remember { mutableStateOf<String?>(null) }
    var expired by remember { mutableStateOf(false) }
    var endedKey by remember { mutableStateOf<String?>(null) }
    var unavailable by remember { mutableIntStateOf(0) }
    val pager = rememberPagerState { cards.size }
    val active = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    val nearEnd = pager.settledPage >= cards.size - 4
    val advanceScope = rememberCoroutineScope()
    // If playback ends while the next page is still loading, advance once it arrives.
    LaunchedEffect(active, endedKey, cards.size, pager.settledPage, pager.isScrollInProgress) {
        val ended = endedKey ?: return@LaunchedEffect
        if (!active || pager.isScrollInProgress) return@LaunchedEffect
        val page = pager.settledPage
        if (cards.getOrNull(page)?.key != ended) endedKey = null
        else if (page < cards.lastIndex) {
            endedKey = null
            advanceScope.launch { pager.animateScrollToPage(page + 1) }
        }
    }
    LaunchedEffect(active, nearEnd, retry) {
        if (!active || !nearEnd || finished || failure != null) return@LaunchedEffect
        try {
            var emptyPages = 0
            do {
                val page = provider.queuePage(seed, next, workId, libraryOnly, query)
                val known = cards.mapTo(mutableSetOf()) { it.key }
                val additions = page.items.filter { known.add(it.key) }
                cards.addAll(additions)
                unavailable = page.failures
                next = page.next
                finished = next == null
                emptyPages = if (additions.isEmpty()) emptyPages + 1 else 0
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
    if (unavailable > 0) Text("$unavailable 个来源暂不可用", style = MaterialTheme.typography.labelMedium)
    if (cards.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when {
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
                if (active && pager.settledPage == page) {
                    QueueVideo(provider, card, reload) { endedKey = card.key }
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
private fun QueueVideo(provider: MdcMediaProvider, card: QueueCard, reload: () -> Unit, advance: () -> Unit) {
    var choice by remember { mutableStateOf<QueueChoice?>(null) }
    var attempt by remember(choice) { mutableIntStateOf(0) }
    var quality by remember { mutableIntStateOf(0) }
    var playback by remember { mutableStateOf<QueuePlayback?>(null) }
    var loading by remember(card, choice, attempt) { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var expired by remember { mutableStateOf(false) }
    LaunchedEffect(card, choice, attempt) {
        failed = false
        expired = false
        quality = 0
        // Keep the source picker available while switching, including failed selections.
        try { playback = provider.queueResolve(card, choice, attempt > 0) }
        catch (e: CancellationException) { throw e }
        catch (_: MdcStaleCursorException) { expired = true }
        catch (_: Exception) { failed = true }
        loading = false
    }
    val result = playback
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            when {
                expired -> Button(onClick = reload) { Text("来源已过期 · 重新加载") }
                failed -> Button(onClick = { attempt++ }) { Text("重新解析") }
                loading || result == null -> CircularProgressIndicator()
                else -> key(result, quality) {
                    QueuePlayer(result.streams[quality].second, advance) {
                        if (quality < result.streams.lastIndex) quality++ else failed = true
                    }
                }
            }
        }
        if (result != null) Surface {
            Row(Modifier.fillMaxWidth()) {
                val active = choice ?: result.selected
                val resolved = active.id == result.selected.id && active.playlist == result.selected.playlist
                val label = if (resolved) result.selected.label else active.label
                QueueMenu(label, result.choices.map { it.label }, Modifier.weight(1f)) {
                    if (choice == result.choices[it]) attempt++ else choice = result.choices[it]
                }
                if (!loading && !expired && resolved && result.streams.size > 1) {
                    QueueMenu(result.streams[quality].first,
                        result.streams.map { it.first }, Modifier.widthIn(max = 140.dp)) {
                        failed = false
                        quality = it
                    }
                }
            }
        }
    }
}

@Composable
private fun QueueMenu(label: String, options: List<String>, modifier: Modifier, select: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        TextButton(enabled = options.size > 1, onClick = { open = true }) {
            Text(if (options.size > 1) "$label ▾" else label, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { i, value ->
                DropdownMenuItem(text = { Text(value) }, onClick = { open = false; select(i) })
            }
        }
    }
}

@Composable
private fun QueuePlayer(entry: ExternalMediaEntry, advance: () -> Unit, failure: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val onEnd by rememberUpdatedState(advance)
    val onError by rememberUpdatedState(failure)
    val runtime = remember(entry) {
        ExternalPlaybackRuntime(context, entry, onTerminalError = { _, _ -> onError() })
    }
    DisposableEffect(runtime) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) onEnd()
            }
        }
        runtime.player.addListener(listener)
        onDispose {
            runtime.player.removeListener(listener)
            runtime.close()
        }
    }
    AndroidView(factory = { PlayerView(it) }, modifier = Modifier.fillMaxSize(),
        update = { it.player = runtime.player }, onRelease = { it.player = null })
}

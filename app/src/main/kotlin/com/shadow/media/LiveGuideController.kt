package com.shadow.media

import com.shadow.media.database.LocalMediaStateRepository
import com.shadow.media.database.MediaFavoriteEntity
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.ExternalSourceSummary
import com.shadow.media.model.LiveChannel
import com.shadow.media.model.LiveProgram
import com.shadow.media.network.LiveGuideRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class LiveGuideUiState(
    val livePrograms: Map<String, List<LiveProgram>> = emptyMap(),
    val liveFavoriteKeys: Set<String> = emptySet(),
    val isLoadingGuide: Boolean = false,
    val liveGuideMessage: String? = null,
)

internal class LiveGuideController(
    private val scope: CoroutineScope,
    private val localMediaState: LocalMediaStateRepository,
    private val liveGuideRepository: LiveGuideRepository,
) {
    private val mutableState = MutableStateFlow(LiveGuideUiState())
    val state = mutableState.asStateFlow()
    private var liveGuideRequest: Job? = null
    private var sourceId: String? = null
    private val favoritesMutex = Mutex()
    private fun update(change: LiveGuideUiState.() -> LiveGuideUiState) = mutableState.update(change)

    fun cancel() {
        liveGuideRequest?.cancel()
        update { copy(isLoadingGuide = false) }
    }

    fun clear() {
        liveGuideRequest?.cancel()
        sourceId = null
        mutableState.value = LiveGuideUiState()
    }

    fun toggleFavorite(source: ExternalSourceSummary, channel: LiveChannel) {
        val providerId = "external:${source.id}"
        val stableKey = "$providerId:${channel.id}"
        scope.launch {
            try {
                favoritesMutex.withLock {
                    val added = localMediaState.toggleFavorite(MediaFavoriteEntity(
                        stableKey = stableKey,
                        providerId = providerId,
                        itemId = channel.id,
                        title = channel.title,
                        subtitle = channel.group,
                        posterUrl = channel.logoUrl,
                        addedAtEpochMs = System.currentTimeMillis(),
                    ))
                    if (sourceId == source.id) update {
                        copy(liveFavoriteKeys = if (added) liveFavoriteKeys + stableKey else liveFavoriteKeys - stableKey)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (sourceId == source.id) update { copy(liveGuideMessage = "频道收藏未更新，请重试") }
            }
        }
    }

    fun load(source: ExternalSourceSummary, entries: List<ExternalMediaEntry>) {
        if (source.id != sourceId) clear() else liveGuideRequest?.cancel()
        sourceId = source.id
        update { copy(isLoadingGuide = true, liveGuideMessage = null) }
        liveGuideRequest = scope.launch {
            try {
                favoritesMutex.withLock {
                    val favorites = localMediaState.favoriteKeys("external:${source.id}")
                    ensureActive()
                    update { copy(liveFavoriteKeys = favorites) }
                }
                val ids = entries.mapNotNullTo(mutableSetOf(), ExternalMediaEntry::epgId)
                val now = System.currentTimeMillis()
                val (cached, removed) = withContext(Dispatchers.IO) {
                    val stored = if (ids.isEmpty()) emptyMap() else localMediaState.epg(
                        source.id, now - 7L * 86_400_000, now + 14L * 86_400_000,
                    ).groupBy(LiveProgram::channelId)
                    stored.filterKeys { it in ids } to (stored.keys - ids)
                }
                update { copy(livePrograms = cached) }
                val urls = entries.asSequence().mapNotNull { it.epgUrl?.trim() }
                    .filter { it.isNotEmpty() && '{' !in it }.distinct().toList()
                if (urls.isEmpty() || ids.isEmpty()) {
                    update { copy(isLoadingGuide = false, liveGuideMessage =
                        if (urls.isEmpty()) "订阅未提供 XMLTV 节目单" else "订阅未提供频道对应的节目单标识") }
                    return@launch
                }
                val (fresh, partialLoad) = loadPrograms(source, urls, ids)
                if (fresh.isEmpty()) {
                    val message = if (cached.isEmpty()) "未获取到匹配的节目，请检查订阅"
                        else "节目单未更新，正在使用本机缓存"
                    update { copy(isLoadingGuide = false, liveGuideMessage = message) }
                } else {
                    val merged = withContext(Dispatchers.IO) {
                        val changed = fresh.mapValues { (id, incoming) ->
                            mergeSchedule(cached[id].orEmpty(), incoming)
                        }.filter { (id, rows) -> rows != cached[id] }
                        val removals = removed.associateWith { emptyList<LiveProgram>() }
                        localMediaState.updateEpg(source.id, changed + removals)
                        if (changed.isEmpty()) cached else cached + changed
                    }
                    val fallback = merged.size - fresh.size
                    val partial = when {
                        fallback > 0 -> " · ${fallback} 个频道沿用缓存"
                        partialLoad -> " · 部分来源无数据"
                        else -> ""
                    }
                    update { copy(livePrograms = merged, isLoadingGuide = false,
                        liveGuideMessage = "已更新 ${fresh.size} 个频道的节目单$partial") }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                update { copy(isLoadingGuide = false, liveGuideMessage = "节目单同步失败，请重试") }
            }
        }
    }

    private suspend fun loadPrograms(
        source: ExternalSourceSummary, urls: List<String>, ids: Set<String>,
    ): Pair<Map<String, List<LiveProgram>>, Boolean> = withContext(Dispatchers.Default) {
        val channels = mutableMapOf<String, MutableMap<Long, LiveProgram>>()
        var partial = false
        // Limit simultaneous XML decoders and release duplicate rows after each pair of feeds.
        for (batch in urls.chunked(2)) {
            ensureActive()
            val results = batch.map { url ->
                async {
                    try { liveGuideRepository.load(source.id, url, source.allowInsecureHttp, ids) }
                    catch (_: Exception) {
                        // A feed may time out internally. Propagate cancellation of the whole refresh only.
                        currentCoroutineContext().ensureActive()
                        emptyList()
                    }
                }
            }.awaitAll()
            for (rows in results) {
                if (rows.isEmpty()) partial = true
                for (row in rows) {
                    if (row.sourceId != source.id || row.channelId !in ids) continue
                    // Preserve subscription priority regardless of the completion order.
                    channels.getOrPut(row.channelId) { hashMapOf() }.putIfAbsent(row.startEpochMs, row)
                }
            }
        }
        channels.mapValues { (_, slots) -> slots.values.sortedBy(LiveProgram::startEpochMs) } to partial
    }
}

/** A short guide supersedes the slots it covers. Keep older replays and later previews outside it. */
private fun mergeSchedule(cached: List<LiveProgram>, incoming: List<LiveProgram>): List<LiveProgram> {
    if (cached.isEmpty()) return incoming
    if (cached == incoming) return cached
    val start = incoming.first().startEpochMs
    val end = incoming.maxOf(LiveProgram::endEpochMs)
    return buildList {
        cached.filterTo(this) { it.endEpochMs <= start }
        addAll(incoming)
        cached.filterTo(this) { it.startEpochMs >= end }
    }
}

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
            if (stableKey in state.value.liveFavoriteKeys) {
                localMediaState.removeFavorite(stableKey)
                if (sourceId == source.id) update { copy(liveFavoriteKeys = liveFavoriteKeys - stableKey) }
            } else {
                localMediaState.addFavorite(
                    MediaFavoriteEntity(
                        stableKey = stableKey,
                        providerId = providerId,
                        itemId = channel.id,
                        title = channel.title,
                        subtitle = channel.group,
                        posterUrl = channel.logoUrl,
                        addedAtEpochMs = System.currentTimeMillis(),
                    )
                )
                if (sourceId == source.id) update { copy(liveFavoriteKeys = liveFavoriteKeys + stableKey) }
            }
        }
    }

    fun load(source: ExternalSourceSummary, entries: List<ExternalMediaEntry>) {
        val initial = source.id != sourceId
        if (initial) clear() else liveGuideRequest?.cancel()
        sourceId = source.id
        update { copy(isLoadingGuide = true, liveGuideMessage = null) }
        liveGuideRequest = scope.launch {
            try {
                val ids = entries.mapNotNullTo(mutableSetOf(), ExternalMediaEntry::epgId)
                val now = System.currentTimeMillis()
                val cached = withContext(Dispatchers.IO) {
                    if (ids.isEmpty()) emptyMap() else localMediaState.epg(
                        source.id, now - 7L * 86_400_000, now + 14L * 86_400_000,
                    ).first().filter { it.channelId in ids }.groupBy(LiveProgram::channelId)
                }
                val favorites = if (initial) localMediaState.favoriteKeys("external:${source.id}") else null
                ensureActive()
                update { copy(livePrograms = cached, liveFavoriteKeys = favorites ?: liveFavoriteKeys) }
                val urls = entries.mapNotNull { it.epgUrl?.trim() }.filter { it.isNotEmpty() && '{' !in it }.distinct()
                if (urls.isEmpty() || ids.isEmpty()) {
                    update { copy(isLoadingGuide = false, liveGuideMessage =
                        if (urls.isEmpty()) "订阅未提供 XMLTV 节目单" else "订阅未提供频道对应的节目单标识") }
                    return@launch
                }
                val results = urls.map { url ->
                    async {
                        try { liveGuideRepository.load(source.id, url, source.allowInsecureHttp) }
                        catch (e: CancellationException) { throw e }
                        catch (_: Exception) { emptyList() }
                    }
                }.awaitAll()
                val fresh = withContext(Dispatchers.Default) {
                    results.asSequence().flatten()
                        .filter { it.sourceId == source.id && it.channelId in ids }
                        .groupBy(LiveProgram::channelId)
                        .mapValues { (_, rows) -> rows.distinctBy { it.startEpochMs }.sortedBy { it.startEpochMs } }
                }
                if (fresh.isEmpty()) {
                    val message = if (cached.isEmpty()) "未获取到匹配的节目，请检查订阅"
                        else "节目单未更新，正在使用本机缓存"
                    update { copy(isLoadingGuide = false, liveGuideMessage = message) }
                } else {
                    val merged = withContext(Dispatchers.IO) {
                        // One guide may fail, or publish only today's schedule. Never erase another channel's guide.
                        val rows = cached + fresh.mapValues { (id, incoming) ->
                            val cutoff = incoming.first().startEpochMs
                            cached[id].orEmpty().filter { it.startEpochMs <= now && it.endEpochMs <= cutoff } + incoming
                        }
                        localMediaState.replaceEpg(source.id, rows.values.flatten())
                        rows
                    }
                    val fallback = merged.size - fresh.size
                    val partial = when {
                        fallback > 0 -> " · ${fallback} 个频道沿用缓存"
                        results.any { it.isEmpty() } -> " · 部分来源无数据"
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
}

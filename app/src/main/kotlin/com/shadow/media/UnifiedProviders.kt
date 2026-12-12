package com.shadow.media

import com.shadow.media.model.BrowseRequest
import com.shadow.media.model.EmbySession
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.ExternalSourceSummary
import com.shadow.media.model.LiveChannel
import com.shadow.media.model.MediaDetail
import com.shadow.media.model.MediaFilter
import com.shadow.media.model.MediaItem
import com.shadow.media.model.MediaKey
import com.shadow.media.model.MediaSort
import com.shadow.media.model.PlayMethod
import com.shadow.media.model.PlaybackCandidate
import com.shadow.media.model.ProviderCapability
import com.shadow.media.model.ProviderDescriptor
import com.shadow.media.model.ProviderKind
import com.shadow.media.model.UnifiedMediaItem
import com.shadow.media.model.UnifiedMediaPage
import com.shadow.media.model.UnifiedPlaybackRequest
import com.shadow.media.model.toLiveChannels
import com.shadow.media.network.EmbyRepository
import com.shadow.media.provider.MediaProvider
import com.shadow.media.provider.ProviderBrowseRequest
import com.shadow.media.provider.ProviderSearchRequest
import com.shadow.media.provider.ProviderSection

internal class EmbyMediaProvider(
    val session: EmbySession,
    private val repository: EmbyRepository,
) : MediaProvider {
    override val descriptor = ProviderDescriptor(
        id = session.providerId,
        name = "Emby · ${session.userName}",
        kind = ProviderKind.EMBY,
        capabilities = setOf(
            ProviderCapability.HOME,
            ProviderCapability.BROWSE,
            ProviderCapability.SEARCH,
            ProviderCapability.DETAIL,
            ProviderCapability.PLAYBACK,
            ProviderCapability.FAVORITE_SYNC,
            ProviderCapability.PROGRESS_SYNC,
            ProviderCapability.SUBTITLES,
        ),
    )
    private val cache: MutableMap<String, MediaItem> = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, MediaItem>(256, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MediaItem>?) = size > 512
    })

    override suspend fun home(): List<ProviderSection> {
        val libraries = repository.libraries(session)
        return repository.home(session, libraries.map { it.id }).map { section ->
            section.items.forEach { cache[it.id] = it }
            ProviderSection(section.id, section.title, section.items.map(::toUnified))
        }
    }

    override suspend fun browse(request: ProviderBrowseRequest): UnifiedMediaPage {
        val offset = request.pageToken?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val page = repository.browse(
            session,
            BrowseRequest(
                parentId = request.parentKey?.itemId.orEmpty(),
                includeItemTypes = request.type?.let(::setOf)
                    ?: setOf("Movie", "Series", "Episode", "Video", "Audio", "MusicAlbum"),
                sort = runCatching { MediaSort.valueOf(request.sort.orEmpty()) }.getOrDefault(MediaSort.DATE_ADDED),
                startIndex = offset,
                limit = request.pageSize.coerceIn(1, 200),
            ),
        )
        page.items.forEach { cache[it.id] = it }
        return UnifiedMediaPage(
            items = page.items.map(::toUnified),
            nextPageToken = if (page.hasMore) page.nextIndex.toString() else null,
            totalCount = page.totalRecordCount,
            cached = page.cached,
        )
    }

    override suspend fun search(request: ProviderSearchRequest): UnifiedMediaPage {
        val offset = request.pageToken?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val page = repository.browse(
            session,
            BrowseRequest(
                parentId = "",
                includeItemTypes = request.type?.let(::setOf)
                    ?: setOf("Movie", "Series", "Episode", "Video", "Audio", "MusicAlbum"),
                searchTerm = request.query,
                sort = MediaSort.NAME,
                filter = MediaFilter.ALL,
                startIndex = offset,
                limit = request.pageSize.coerceIn(1, 200),
            ),
        )
        page.items.forEach { cache[it.id] = it }
        return UnifiedMediaPage(
            page.items.map(::toUnified),
            nextPageToken = if (page.hasMore) page.nextIndex.toString() else null,
            totalCount = page.totalRecordCount,
            cached = page.cached,
        )
    }

    override suspend fun detail(key: MediaKey): MediaDetail {
        require(key.providerId == descriptor.id) { "媒体不属于这个 Emby Provider" }
        val item = cache[key.itemId] ?: repository.item(session, key.itemId).also { cache[it.id] = it }
        val children = if (item.type.equals("MusicAlbum", true)) {
            val values = mutableListOf<MediaItem>()
            val known = hashSetOf<String>()
            var offset = 0
            do {
                val page = repository.browse(session, BrowseRequest(parentId = item.id, includeItemTypes = setOf("Audio"), startIndex = offset, limit = 200))
                require(page.items.isNotEmpty() || offset >= page.totalRecordCount) { "专辑分页异常，请重试" }
                val oldSize = values.size
                values += page.items.filter { known.add(it.id) }
                offset = page.nextIndex
                require(!page.hasMore || values.size > oldSize) { "专辑分页未前进" }
                require(offset <= 10_000) { "专辑曲目过多" }
            } while (page.hasMore)
            values.onEach { cache[it.id] = it }.sortedWith(compareBy({ it.music?.disc ?: 0 }, { it.music?.track ?: 0 }, { it.name }))
        } else if (item.type.equals("Series", true) || item.type.equals("BoxSet", true)) {
            repository.children(session, item.id).also { values -> values.forEach { cache[it.id] = it } }
        } else emptyList()
        return MediaDetail(item = toUnified(item), children = children.map(::toUnified))
    }

    override suspend fun resolve(request: UnifiedPlaybackRequest): List<PlaybackCandidate> {
        require(request.key.providerId == descriptor.id)
        val item = cache[request.key.itemId] ?: repository.item(session, request.key.itemId)
        return if (item.type.equals("Audio", true)) repository.audioPlan(session, item.id).candidates
        else repository.playbackPlan(session, item.id).candidates
    }

    fun mediaItem(key: MediaKey): MediaItem? = cache[key.itemId]

    private fun toUnified(item: MediaItem) = UnifiedMediaItem(
        key = MediaKey(descriptor.id, item.id),
        title = item.name,
        type = if (item.type.equals("Audio", true) && (item.music?.albumId?.isNotBlank() == true || item.music?.album?.isNotBlank() == true)) "MUSIC" else item.type,
        subtitle = item.music?.artist?.takeIf(String::isNotBlank) ?: item.seriesName,
        overview = item.overview,
        year = item.productionYear,
        rating = item.communityRating,
        durationMs = item.runTimeTicks?.div(10_000),
        progressMs = item.playbackPositionTicks / 10_000,
        played = item.played,
        favorite = item.favorite,
        externalIds = item.externalIds,
        music = item.music,
    )
}

internal class LiveMediaProvider(
    val source: ExternalSourceSummary,
    val entries: List<ExternalMediaEntry>,
) : MediaProvider {
    override val descriptor = ProviderDescriptor(
        id = "live:${source.id}",
        name = source.name,
        kind = ProviderKind.LIVE_PLAYLIST,
        capabilities = setOf(
            ProviderCapability.BROWSE,
            ProviderCapability.SEARCH,
            ProviderCapability.DETAIL,
            ProviderCapability.PLAYBACK,
            ProviderCapability.LIVE,
            ProviderCapability.EPG,
            ProviderCapability.CATCH_UP,
        ),
    )
    val channels = entries.toLiveChannels()
    private val channelsById = channels.associateBy(LiveChannel::id)

    override suspend fun home(): List<ProviderSection> = listOf(
        ProviderSection("${descriptor.id}:all", descriptor.name, channels.map(::toItem))
    )

    override suspend fun browse(request: ProviderBrowseRequest) = page(request.pageToken, request.pageSize) { true }

    override suspend fun search(request: ProviderSearchRequest): UnifiedMediaPage {
        val query = request.query.trim()
        return page(request.pageToken, request.pageSize) {
            it.title.contains(query, true) || it.group.orEmpty().contains(query, true)
        }
    }

    // The token points at the first unconsumed match in the original channel order.
    private inline fun page(token: String?, size: Int, matches: (LiveChannel) -> Boolean): UnifiedMediaPage {
        require(size > 0)
        val start = token?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val items = mutableListOf<UnifiedMediaItem>()
        for (index in start until channels.size) {
            val channel = channels[index]
            if (!matches(channel)) continue
            if (items.size == size) return UnifiedMediaPage(items, nextPageToken = index.toString())
            items += toItem(channel)
        }
        return UnifiedMediaPage(items)
    }

    // A playlist may itself use a channel ID such as "news::1". Escape just the conflicting
    // stream keys. Normal keys still end in a decimal index and remain valid across upgrades.
    private fun streamId(channel: String, index: Int): String {
        var id = "$channel::$index"
        while (id in channelsById) id += ":"
        return id
    }

    private fun stream(id: String): IndexedValue<ExternalMediaEntry> {
        val raw = id.trimEnd(':')
        val index = raw.substringAfterLast("::", "").toIntOrNull()
            ?: throw IllegalArgumentException("频道不存在")
        val channel = raw.substringBeforeLast("::")
        val entry = channelsById[channel]?.streams?.getOrNull(index)
            ?: throw IllegalArgumentException("频道不存在")
        require(streamId(channel, index) == id) { "线路不存在" }
        return IndexedValue(index, entry)
    }

    override suspend fun detail(key: MediaKey): MediaDetail {
        require(key.providerId == descriptor.id)
        val channel = channelsById[key.itemId]
        if (channel == null) {
            val (index, entry) = stream(key.itemId)
            return MediaDetail(streamItem(key.itemId, entry, index))
        }
        return MediaDetail(
            item = toItem(channel),
            children = channel.streams.mapIndexed { index, entry ->
                streamItem(streamId(channel.id, index), entry, index)
            },
        )
    }

    override suspend fun resolve(request: UnifiedPlaybackRequest): List<PlaybackCandidate> {
        require(request.key.providerId == descriptor.id)
        val id = request.key.itemId
        val entry = channelsById[id]?.streams?.firstOrNull() ?: stream(id).value
        return listOf(PlaybackCandidate(entry.url, PlayMethod.DIRECT_PLAY, entry.requestHeaders))
    }

    private fun toItem(channel: LiveChannel) = UnifiedMediaItem(
        key = MediaKey(descriptor.id, channel.id),
        title = channel.title,
        type = "LiveChannel",
        subtitle = channel.group,
        posterUrl = channel.logoUrl,
    )

    private fun streamItem(id: String, entry: ExternalMediaEntry, index: Int) = UnifiedMediaItem(
        key = MediaKey(descriptor.id, id),
        title = "${entry.title} · 线路 ${index + 1}",
        type = "LiveStream",
        subtitle = entry.group,
        posterUrl = entry.logoUrl,
    )
}

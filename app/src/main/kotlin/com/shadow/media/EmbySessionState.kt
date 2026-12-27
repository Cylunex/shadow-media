package com.shadow.media

import com.shadow.media.model.EmbySession
import com.shadow.media.model.MediaFilter
import com.shadow.media.model.MediaItem
import com.shadow.media.model.MediaSection
import com.shadow.media.model.MediaSectionKind
import com.shadow.media.model.MediaSort

/** Keep the discovery/detail navigation stack, but never carry a library across accounts. */
internal fun MainUiState.forEmbyPlayback(account: EmbySession, item: MediaItem, returnScreen: Screen): MainUiState {
    val base = if (session == account) this else copy(
        session = account,
        serverUrl = account.serverUrl,
        userName = account.userName,
        allowInsecureHttp = account.allowInsecureHttp,
        libraries = emptyList(),
        homeSections = emptyList(),
        selectedLibrary = null,
        lastFeedLibraryId = null,
        wallFolders = emptyList(),
        wallItems = emptyList(),
        wallSearch = "",
        wallSort = MediaSort.DATE_ADDED,
        wallFilter = MediaFilter.ALL,
        wallTotalCount = 0,
        wallHasMore = false,
        selectedSeries = null,
        detailEpisodes = emptyList(),
        feedFilter = FeedFilter(),
    )
    return base.copy(
        items = listOf(item),
        currentIndex = 0,
        playerReturnScreen = returnScreen,
        feedMode = false,
        feedAppendFailed = false,
        isLoadingMore = false,
        pendingDeleteItem = null,
        isDeleting = false,
        selectedItem = null,
        playbackPlan = null,
        cachedPlaybackEntry = null,
        isLoading = false,
    )
}

internal fun MainUiState.withFavorites(favorites: Map<String, Boolean>, added: MediaItem? = null): MainUiState {
    if (favorites.isEmpty()) return this
    fun MediaItem.updated(): MediaItem {
        val value = favorites[id] ?: return this
        return if (value == favorite) this else copy(favorite = value)
    }

    val sections = homeSections.mapNotNull { section ->
        val updated = section.items.map { it.updated() }
        if (section.kind != MediaSectionKind.FAVORITES) return@mapNotNull section.copy(items = updated)
        val retained = updated.filter { it.favorite && it.id != added?.id }
        val rows = if (added == null) retained else listOf(added.updated()) + retained
        if (rows.isEmpty()) null else section.copy(items = rows)
    }.toMutableList()
    if (added != null && sections.none { it.kind == MediaSectionKind.FAVORITES }) {
        sections += MediaSection("favorites", "我的收藏", MediaSectionKind.FAVORITES, listOf(added.updated()))
    }
    return copy(
        items = items.map { it.updated() },
        selectedItem = selectedItem?.updated(),
        wallItems = wallItems.map { it.updated() },
        detailEpisodes = detailEpisodes.map { it.updated() },
        selectedSeries = selectedSeries?.updated(),
        homeSections = sections,
    )
}

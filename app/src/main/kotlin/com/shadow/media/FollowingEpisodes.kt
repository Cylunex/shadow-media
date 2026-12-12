package com.shadow.media

import com.shadow.media.database.LocalMediaStateRepository
import com.shadow.media.model.BrowseRequest
import com.shadow.media.model.EmbySession
import com.shadow.media.model.MediaFilter
import com.shadow.media.model.MediaItem
import com.shadow.media.model.mergeContinueAndNextUp
import com.shadow.media.network.EmbyRepository

/** Module history is account-scoped. Only the shared history page spans saved accounts. */
internal fun followingAccounts(module: MediaModule?, state: MainUiState): List<EmbySession> = when (module) {
    MediaModule.VIDEO -> listOfNotNull(state.session)
    null -> (listOfNotNull(state.session) + state.savedSessions).distinctBy { it.providerId }
    else -> emptyList()
}

internal suspend fun loadFollowingEpisodes(
    account: EmbySession,
    repository: EmbyRepository,
    local: LocalMediaStateRepository,
): List<MediaItem> {
    val next = repository.nextUp(account)
    if (next.none { it.nextUp }) return emptyList()
    val resume = repository.browse(account, BrowseRequest(
        "", setOf("Episode"), filter = MediaFilter.RESUMABLE, limit = 200,
    )).items
    val candidates = mergeContinueAndNextUp(resume + next.filter { !it.nextUp && it.playbackPositionTicks > 0 }, next)
        .filter { it.nextUp }
    val started = local.startedVideoIds(account.providerId, candidates.map { it.id })
    return candidates.filterNot { it.id in started }
}

package com.shadow.media.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.shadow.media.database.LibraryStateDao
import com.shadow.media.database.RemoteUserStateEntity
import com.shadow.media.model.*
import java.util.UUID

/** Local actions survive stale catalog refreshes; acknowledgements match the exact operation. */
class EmbyUserState(private val dao: LibraryStateDao, private val remote: EmbyRepository) {
    private val locks = Array(64) { Mutex() }

    fun observe(session: EmbySession) = dao.userStates(session.providerId)
        .distinctUntilChanged()
        .map { values -> values.associate { it.itemId to it.favorite } }

    suspend fun overlay(session: EmbySession, items: List<MediaItem>): List<MediaItem> {
        if (items.isEmpty()) return items
        val provider = session.providerId
        val favorites = mutableMapOf<String, Boolean>()
        // Long series can exceed SQLite's bind parameter limit. Leave space for the account.
        for (batch in items.chunked(900)) {
            dao.favoritesForItems(provider, batch.map(MediaItem::id)).associateTo(favorites) { it.itemId to it.favorite }
        }
        if (favorites.isEmpty()) return items
        return items.map { item ->
            val favorite = favorites[item.id]
            if (favorite == null || favorite == item.favorite) item else item.copy(favorite = favorite)
        }
    }

    suspend fun setFavorite(session: EmbySession, item: String, value: Boolean) {
        dao.favorite(RemoteUserStateEntity(session.providerId, item, value, UUID.randomUUID().toString(), true, System.currentTimeMillis()))
    }
    suspend fun flush(session: EmbySession) = locks[(session.providerId.hashCode() and Int.MAX_VALUE) % locks.size].withLock {
        if (NetworkPolicy.offlineOnly) return@withLock
        for (state in dao.pendingUserStates(session.providerId)) {
            if (dao.userState(state.providerId, state.itemId)?.operationId != state.operationId) continue
            try {
                remote.setFavorite(session, state.itemId, state.favorite)
                dao.acknowledgeUserState(state.providerId, state.itemId, state.operationId)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { break }
        }
    }
}

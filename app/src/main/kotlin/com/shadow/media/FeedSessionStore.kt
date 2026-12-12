package com.shadow.media

import androidx.core.content.edit
import android.content.Context
import android.database.sqlite.SQLiteException
import com.shadow.media.database.FeedSeenDao
import com.shadow.media.database.FeedSeenEntity
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import com.shadow.media.model.MediaPage
import com.shadow.media.model.MediaSort
import kotlinx.coroutines.CancellationException
import com.shadow.media.network.EmbyRepository
import com.shadow.media.model.EmbySession
import com.shadow.media.model.MediaItem

data class FeedSessionSnapshot(
    val libraryId: String,
    val orderedItemIds: List<String>,
    val currentItemId: String?,
    val currentIndex: Int,
    val updatedAtEpochMs: Long,
    val pageStart: Int = 0,
    val randomSample: Boolean = false,
)

internal fun FeedSessionSnapshot.removing(itemId: String, nowMs: Long): FeedSessionSnapshot {
    val ordered = orderedItemIds.filterNot { it == itemId }
    val retained = ordered.indexOf(currentItemId)
    val previous = orderedItemIds.indexOf(currentItemId).takeIf { it >= 0 } ?: currentIndex
    val index = if (retained >= 0) retained else previous.coerceIn(0, ordered.lastIndex.coerceAtLeast(0))
    return copy(orderedItemIds = ordered, currentItemId = ordered.getOrNull(index), currentIndex = index, updatedAtEpochMs = nowMs)
}

enum class FeedOrder(val label: String) { RECENT("最近添加"), RANDOM("随机"), UNWATCHED("未看"), FAVORITES("收藏") }
data class FeedFilter(val order: FeedOrder = FeedOrder.RECENT, val hideSeen: Boolean = false)

class FeedSessionStore(context: Context, private val history: FeedSeenDao, private val scope: CoroutineScope) {
    private val importing = Mutex()
    private val pending = ConcurrentHashMap.newKeySet<FeedSeenEntity>()
    private val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    // Keep frequent cursor writes out of the file holding the ordered ID arrays.
    private val positions = context.getSharedPreferences("feed_positions", Context.MODE_PRIVATE)

    fun filter(session: EmbySession, library: String): FeedFilter {
        val key = feedKey(session, library)
        return FeedFilter(runCatching { FeedOrder.valueOf(preferences.getString("order:" + key, "RECENT")!!) }.getOrDefault(FeedOrder.RECENT),
            preferences.getBoolean("hide:" + key, false))
    }
    fun setFilter(session: EmbySession, library: String, filter: FeedFilter) {
        val key = feedKey(session, library)
        preferences.edit {
            putString("order:" + key, filter.order.name)
            putBoolean("hide:" + key, filter.hideSeen)
        }
    }
    /** Idempotent import. Both old locations are retained until Room commits every entry. */
    private suspend fun importSeen(session: EmbySession, library: String): Set<String> {
        val key = "seen:" + feedKey(session, library)
        if (!positions.contains(key) && !preferences.contains(key)) return emptySet()
        return importing.withLock {
            val ids = positions.getStringSet(key, null).orEmpty() + preferences.getStringSet(key, null).orEmpty()
            val provider = session.providerId
            try {
                if (ids.isNotEmpty()) history.remember(ids.map { FeedSeenEntity(provider, library, it) })
            } catch (_: SQLiteException) {
                // Keep using the old set while the database is read-only or out of space.
                return@withLock ids
            }
            positions.edit { remove(key) }
            preferences.edit { remove(key) }
            emptySet()
        }
    }

    /** Mark the first actual playback, never a selection that failed to resolve. */
    internal fun recordSeen(session: EmbySession, library: String, item: String) {
        val row = FeedSeenEntity(session.providerId, library, item)
        if (!pending.add(row)) return
        scope.launch {
            try {
                history.remember(listOf(row))
                importSeen(session, library)
            } catch (e: CancellationException) {
                throw e
            } catch (_: SQLiteException) {
                // Leave a retryable record where the legacy importer will pick it up.
                importing.withLock {
                    val key = "seen:" + feedKey(session, library)
                    val retry = positions.getStringSet(key, null).orEmpty() + item
                    positions.edit { putStringSet(key, retry) }
                }
            } finally {
                pending.remove(row)
            }
        }
    }

    internal suspend fun seenInPage(session: EmbySession, library: String, ids: List<String>): Set<String> =
        withContext(Dispatchers.IO) {
            val provider = session.providerId
            // Snapshot outstanding writes before the query so a concurrent commit cannot fall between the two.
            val seen = ids.filterTo(mutableSetOf()) { FeedSeenEntity(provider, library, it) in pending }
            val remaining = importSeen(session, library)
            if (remaining.isNotEmpty()) ids.filterTo(seen) { it in remaining }
            if (ids.isNotEmpty()) seen.addAll(history.seen(provider, library, ids))
            seen
        }

    private fun queueKey(session: EmbySession, library: String): String {
        val filter = filter(session, library)
        val base = feedKey(session, library)
        return if (filter == FeedFilter()) base else "$base:${filter.order}:${filter.hideSeen}"
    }
    internal fun pager(repository: EmbyRepository, session: EmbySession, library: String, filter: FeedFilter): FeedPagination {
        val key = queueKey(session, library)
        val legacy = if (positions.contains("page:$key")) null else read(session, library)
        val pageStart = positions.getInt("page:$key", legacy?.pageStart ?: 0)
        val currentId = positions.getString("item:$key", legacy?.currentItemId)
        val sample = positions.getBoolean("sample:$key", true)
        return FeedPagination(library, filter, { ids -> seenInPage(session, library, ids) }, pageStart, sample) { request ->
            // A fresh random draw need not include the previous item. Resume the cached
            // sample when possible; the stable scan in next() still covers the entire library.
            if (request.sort == MediaSort.RANDOM && currentId != null) {
                repository.cachedBrowse(session, request)?.takeIf { page ->
                    page.items.any { it.id == currentId }
                }?.let { return@FeedPagination it }
            }
            try {
                repository.browse(session, request)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Earlier releases cached the default feed as one snapshot instead of browse pages.
                val cached = if (filter == FeedFilter()) repository.cachedRecentVideos(session, library) else null
                if (cached == null || request.startIndex >= cached.size) throw e
                MediaPage(cached.drop(request.startIndex).take(request.limit), request.startIndex, cached.size, cached = true)
            }
        }
    }

    @Synchronized
    fun reconcile(
        session: EmbySession,
        libraryId: String,
        items: List<MediaItem>,
        pageStart: Int = 0,
        randomSample: Boolean = false,
    ): FeedSessionSnapshot {
        val previous = read(session, libraryId)
        // FeedPagination already applied the filters and page-local history query.
        val available = items.mapTo(linkedSetOf(), MediaItem::id)
        val ordered = (previous?.orderedItemIds.orEmpty().filterTo(linkedSetOf()) { it in available } + available).toList()
        val currentId = previous?.currentItemId?.takeIf { it in available }
        val currentIndex = currentId?.let(ordered::indexOf)?.coerceAtLeast(0) ?: 0
        return FeedSessionSnapshot(
            libraryId = libraryId,
            orderedItemIds = ordered,
            currentItemId = currentId ?: ordered.firstOrNull(),
            currentIndex = currentIndex,
            updatedAtEpochMs = System.currentTimeMillis(),
            pageStart = pageStart,
            randomSample = randomSample,
        ).also { write(session, it) }
    }

    @Synchronized
    internal fun markCurrent(
        session: EmbySession, libraryId: String, itemId: String, index: Int,
        page: FeedPageKey = FeedPageKey(0), pageOrder: () -> List<String> = { listOf(itemId) },
    ) {
        val key = queueKey(session, libraryId)
        // Only the current page is needed on resume. Crossing a page boundary writes at most
        // PAGE_SIZE ids, even when the current session has visited thousands of videos.
        if (positions.getInt("page:$key", 0) != page.start ||
            positions.getBoolean("sample:$key", false) != page.randomSample) {
            val ids = pageOrder()
            writeOrder(session, FeedSessionSnapshot(libraryId, ids, itemId, ids.indexOf(itemId),
                System.currentTimeMillis(), page.start, page.randomSample))
        }
        positions.edit {
            putString("item:$key", itemId)
            putInt("index:$key", index)
            putInt("page:$key", page.start)
            putBoolean("sample:$key", page.randomSample)
            putLong("time:$key", System.currentTimeMillis())
        }
    }

    @Synchronized
    fun removeItem(session: EmbySession, libraryId: String, itemId: String) {
        val previous = read(session, libraryId) ?: return
        write(session, previous.removing(itemId, System.currentTimeMillis()))
    }

    @Synchronized
    fun lastFor(session: EmbySession): FeedSessionSnapshot? {
        val libraryId = preferences.getString(lastKey(session), null) ?: return null
        return read(session, libraryId)
    }

    private fun read(session: EmbySession, libraryId: String): FeedSessionSnapshot? = runCatching {
        val key = queueKey(session, libraryId)
        val raw = preferences.getString(key, null) ?: return null
        val objectValue = JSONObject(raw)
        val ids = objectValue.getJSONArray("orderedItemIds")
        FeedSessionSnapshot(
            libraryId = libraryId,
            orderedItemIds = List(ids.length()) { ids.getString(it) },
            currentItemId = positions.getString("item:$key", null) ?: objectValue.optString("currentItemId").ifBlank { null },
            currentIndex = positions.getInt("index:$key", objectValue.optInt("currentIndex", 0)),
            updatedAtEpochMs = positions.getLong("time:$key", objectValue.optLong("updatedAtEpochMs", 0L)),
            pageStart = positions.getInt("page:$key", objectValue.optInt("currentIndex", 0) / FeedPagination.PAGE_SIZE * FeedPagination.PAGE_SIZE),
            randomSample = positions.getBoolean("sample:$key", false),
        )
    }.getOrNull()

    private fun writeOrder(session: EmbySession, snapshot: FeedSessionSnapshot) {
        val objectValue = JSONObject()
            .put("orderedItemIds", JSONArray(snapshot.orderedItemIds))
            .put("currentItemId", snapshot.currentItemId ?: "")
            .put("currentIndex", snapshot.currentIndex)
            .put("updatedAtEpochMs", snapshot.updatedAtEpochMs)
        val key = queueKey(session, snapshot.libraryId)
        preferences.edit {
            putString(key, objectValue.toString())
            putString(lastKey(session), snapshot.libraryId)
        }
    }

    private fun write(session: EmbySession, snapshot: FeedSessionSnapshot) {
        writeOrder(session, snapshot)
        val key = queueKey(session, snapshot.libraryId)
        positions.edit {
            putString("item:$key", snapshot.currentItemId)
            putInt("index:$key", snapshot.currentIndex)
            putInt("page:$key", snapshot.pageStart)
            putBoolean("sample:$key", snapshot.randomSample)
            putLong("time:$key", snapshot.updatedAtEpochMs)
        }
    }

    private fun feedKey(session: EmbySession, libraryId: String) =
        "feed:${session.serverUrl}:${session.serverId}:${session.userId}:$libraryId"

    private fun lastKey(session: EmbySession) =
        "last:${session.serverUrl}:${session.serverId}:${session.userId}"

    companion object {
        private const val PREFERENCES_NAME = "feed_sessions"
    }
}

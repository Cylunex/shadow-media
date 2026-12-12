package com.shadow.media.database

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.Transaction
import com.shadow.media.model.LiveProgram
import kotlinx.coroutines.flow.Flow

@Dao
interface ShadowMediaDao {
    @Upsert
    suspend fun upsertHistory(item: MediaHistoryEntity)

    @Query("SELECT * FROM media_history ORDER BY lastPlayedAtEpochMs DESC")
    fun historyPagingSource(): PagingSource<Int, MediaHistoryEntity>

    @Query("SELECT * FROM media_history ORDER BY lastPlayedAtEpochMs DESC LIMIT :limit")
    fun observeRecentHistory(limit: Int): Flow<List<MediaHistoryEntity>>

    @Query("SELECT * FROM media_history WHERE stableKey = :stableKey LIMIT 1")
    suspend fun history(stableKey: String): MediaHistoryEntity?

    @Query("""SELECT * FROM media_history WHERE stableKey IN (:keys)
        ORDER BY lastPlayedAtEpochMs DESC, stableKey DESC LIMIT 1""")
    suspend fun latestHistory(keys: List<String>): MediaHistoryEntity?

    @Query("""SELECT itemId FROM media_history WHERE stableKey IN (:keys)
        AND (completed = 1 OR positionMs > 0)""")
    suspend fun startedVideoIds(keys: List<String>): List<String>

    @Query("""SELECT * FROM media_history WHERE providerId = :providerId
        AND substr(itemId, 1, length(:prefix)) = :prefix
        ORDER BY lastPlayedAtEpochMs DESC, itemId""")
    fun episodeHistory(providerId: String, prefix: String): Flow<List<MediaHistoryEntity>>

    @Query("DELETE FROM media_history WHERE stableKey = :stableKey")
    suspend fun removeHistory(stableKey: String)

    @Upsert
    suspend fun upsertFavorite(item: MediaFavoriteEntity)

    @Query("DELETE FROM media_favorites WHERE stableKey = :stableKey")
    suspend fun removeFavorite(stableKey: String): Int

    @Transaction
    suspend fun toggleFavorite(item: MediaFavoriteEntity): Boolean {
        if (removeFavorite(item.stableKey) > 0) return false
        upsertFavorite(item)
        return true
    }

    @Query("SELECT * FROM media_favorites ORDER BY addedAtEpochMs DESC")
    fun favoritesPagingSource(): PagingSource<Int, MediaFavoriteEntity>

    @Query("SELECT stableKey FROM media_favorites WHERE providerId = :providerId")
    suspend fun favoriteKeys(providerId: String): List<String>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addRecentSearch(search: RecentSearchEntity)

    @Query("SELECT * FROM recent_searches ORDER BY searchedAtEpochMs DESC LIMIT :limit")
    fun observeRecentSearches(limit: Int): Flow<List<RecentSearchEntity>>

    @Query("DELETE FROM recent_searches")
    suspend fun clearRecentSearches()

    @Upsert
    suspend fun upsertPlaybackMetric(metric: PlaybackMetricEntity)

    @Query("SELECT * FROM playback_metrics ORDER BY startedAtEpochMs DESC LIMIT :limit")
    fun observePlaybackMetrics(limit: Int): Flow<List<PlaybackMetricEntity>>

    @Query("SELECT * FROM playback_metrics WHERE id = :id")
    suspend fun playbackMetric(id: String): PlaybackMetricEntity?

    @Query(
        """
        UPDATE playback_metrics SET
            firstFrameMs = :firstFrameMs,
            bufferingCount = :bufferingCount,
            bufferingDurationMs = :bufferingDurationMs,
            errorCode = :errorCode,
            errorMessage = :errorMessage,
            completed = :completed
        WHERE id = :id
        """
    )
    suspend fun finishPlaybackMetric(
        id: String,
        firstFrameMs: Long?,
        bufferingCount: Int,
        bufferingDurationMs: Long,
        errorCode: String?,
        errorMessage: String?,
        completed: Boolean,
    )

    @androidx.room.Transaction
    suspend fun recordSiteResult(provider: String, site: String, ok: Boolean, elapsed: Long?) {
        val key = "$provider:site:$site"
        val previous = sourceHealth(key) ?: SourceHealthEntity(key, provider, updatedAtEpochMs = 0)
        upsertSourceHealth(previous.copy(
            successes = previous.successes + if (ok) 1 else 0,
            failures = previous.failures + if (ok) 0 else 1,
            consecutiveFailures = if (ok) 0 else previous.consecutiveFailures + 1,
            averageFirstFrameMs = elapsed?.let { (3 * (previous.averageFirstFrameMs ?: it) + it) / 4 } ?: previous.averageFirstFrameMs,
            updatedAtEpochMs = System.currentTimeMillis()))
    }

    @Upsert
    suspend fun upsertSourceHealth(health: SourceHealthEntity)

    @Query("SELECT * FROM source_health WHERE sourceKey = :sourceKey")
    suspend fun sourceHealth(sourceKey: String): SourceHealthEntity?

    @Query("SELECT * FROM source_health ORDER BY consecutiveFailures DESC, updatedAtEpochMs DESC")
    fun observeSourceHealth(): Flow<List<SourceHealthEntity>>

    @Upsert
    suspend fun upsertMoment(moment: MediaMomentEntity)
    @Query("SELECT * FROM media_moments WHERE id = :id AND providerId = :provider")
    fun savedMoment(id: String, provider: String): Flow<MediaMomentEntity?>

    @Query("DELETE FROM media_moments WHERE id = :id")
    suspend fun removeMoment(id: String)

    @Query("SELECT * FROM media_moments ORDER BY createdAtEpochMs DESC")
    fun momentsPagingSource(): PagingSource<Int, MediaMomentEntity>

    @Query("SELECT * FROM media_moments ORDER BY createdAtEpochMs DESC LIMIT :limit")
    fun observeRecentMoments(limit: Int): Flow<List<MediaMomentEntity>>

    @Upsert
    suspend fun upsertSegment(segment: MediaSegmentEntity)

    @Query("DELETE FROM media_segments WHERE id = :id")
    suspend fun removeSegment(id: String)

    @Query(
        "SELECT * FROM media_segments WHERE providerId = :providerId AND itemId = :itemId ORDER BY startMs"
    )
    fun observeSegments(providerId: String, itemId: String): Flow<List<MediaSegmentEntity>>

    @Upsert
    suspend fun upsertFeatureFlag(flag: FeatureFlagEntity)

    @Query("SELECT * FROM feature_flags")
    fun observeFeatureFlags(): Flow<List<FeatureFlagEntity>>

    @Upsert
    suspend fun upsertProfile(profile: LocalProfileEntity)

    @Query("SELECT * FROM local_profiles ORDER BY lastUsedAtEpochMs DESC")
    fun observeProfiles(): Flow<List<LocalProfileEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEpgPrograms(programs: List<EpgProgramEntity>)

    @Query("DELETE FROM epg_programs WHERE sourceId = :sourceId AND channelId IN (:channels)")
    suspend fun deleteEpgChannels(sourceId: String, channels: List<String>)

    @Query("DELETE FROM epg_programs WHERE endEpochMs < :cutoffEpochMs")
    suspend fun pruneEpg(cutoffEpochMs: Long)

    @Query(
        """
        SELECT sourceId, channelId, title, description, category, startEpochMs, endEpochMs, iconUrl
        FROM epg_programs
        WHERE sourceId = :sourceId AND endEpochMs >= :fromEpochMs AND startEpochMs <= :toEpochMs
        ORDER BY channelId, startEpochMs
        """
    )
    suspend fun epg(
        sourceId: String,
        fromEpochMs: Long,
        toEpochMs: Long,
    ): List<LiveProgram>

    /** Only replace the supplied channels. An empty list removes a channel no longer in the subscription. */
    @Transaction
    suspend fun replaceEpgChannels(sourceId: String, changes: Map<String, List<LiveProgram>>) {
        changes.keys.chunked(500).forEach { deleteEpgChannels(sourceId, it) }
        val batch = ArrayList<EpgProgramEntity>(1_000)
        for ((channel, programs) in changes) {
            for (row in programs) {
                require(row.sourceId == sourceId && row.channelId == channel)
                batch.add(EpgProgramEntity(
                    id = "$sourceId:$channel:${row.startEpochMs}",
                    sourceId = sourceId,
                    channelId = channel,
                    title = row.title,
                    description = row.description,
                    category = row.category,
                    startEpochMs = row.startEpochMs,
                    endEpochMs = row.endEpochMs,
                    iconUrl = row.iconUrl,
                ))
                if (batch.size == 1_000) {
                    insertEpgPrograms(batch)
                    batch.clear()
                }
            }
        }
        if (batch.isNotEmpty()) insertEpgPrograms(batch)
    }
}

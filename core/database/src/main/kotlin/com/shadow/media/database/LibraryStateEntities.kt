package com.shadow.media.database

import androidx.paging.PagingSource
import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** User-owned collection state is independent from replaceable catalog metadata. */
@Entity(tableName = "user_collection", primaryKeys = ["profileId", "assetId"], indices = [Index("assetId")], foreignKeys = [ForeignKey(entity = LibraryAssetEntity::class, parentColumns = ["id"], childColumns = ["assetId"], onDelete = ForeignKey.CASCADE)])
data class UserCollectionEntity(val profileId: String = "default", val assetId: String, val collected: Boolean, val favorite: Boolean, val addedAt: Long)
@Entity(tableName = "works")
data class WorkEntity(@PrimaryKey val id: String, val title: String)
@Entity(tableName = "renditions", indices = [Index("workId")], foreignKeys = [ForeignKey(entity = LibraryAssetEntity::class, parentColumns = ["id"], childColumns = ["assetId"], onDelete = ForeignKey.CASCADE), ForeignKey(entity = WorkEntity::class, parentColumns = ["id"], childColumns = ["workId"], onDelete = ForeignKey.CASCADE)])
data class RenditionEntity(@PrimaryKey val assetId: String, val workId: String)
@Entity(tableName = "playlist_exports", primaryKeys = ["providerId", "playlistId"], indices = [Index("playlistId")], foreignKeys = [ForeignKey(entity = MusicPlaylistEntity::class, parentColumns = ["id"], childColumns = ["playlistId"], onDelete = ForeignKey.CASCADE)])
data class PlaylistExportEntity(val providerId: String, val playlistId: String, val operationId: String, val title: String, val itemIdsJson: String,
    val remoteId: String = "", val phase: String = "READY", val message: String = "", val updatedAt: Long)
@Entity(tableName = "catalog_pages")
data class CatalogPageEntity(@PrimaryKey val id: String, val payload: String, val updatedAt: Long)
@Entity(tableName = "remote_user_states", primaryKeys = ["providerId", "itemId"], indices = [Index("pending")])
data class RemoteUserStateEntity(val providerId: String, val itemId: String, val favorite: Boolean, val operationId: String, val pending: Boolean, val updatedAt: Long)

data class ItemFavorite(val itemId: String, val favorite: Boolean)

data class ContinueRow(val rowId: String, val assetId: String?, val providerId: String, val itemId: String, val title: String,
    val kind: String, val positionMs: Long?, val durationMs: Long?, val progression: Double?, val updatedAt: Long)

private const val CONTINUE_ROWS = LOGICAL_LIBRARY_PROGRESS + """
, video_history AS (
 SELECT h.*, CASE WHEN h.providerId LIKE 'external:tvbox:%' THEN substr(h.providerId, 10)
                  ELSE h.providerId END AS sourceProviderId FROM media_history h
 WHERE (h.providerId NOT LIKE 'external:tvbox:%' AND h.providerId NOT LIKE 'tvbox:%')
    OR NOT EXISTS (
        SELECT 1 FROM media_history other
        WHERE other.stableKey = CASE WHEN h.providerId LIKE 'external:tvbox:%' THEN substr(h.stableKey, 10)
                                     ELSE 'external:' || h.stableKey END
          AND (other.lastPlayedAtEpochMs > h.lastPlayedAtEpochMs
               OR (other.lastPlayedAtEpochMs = h.lastPlayedAtEpochMs AND other.stableKey > h.stableKey))
    )
), continue_rows AS (
 SELECT 'library:' || a.id AS rowId, a.id AS assetId, a.providerId, a.itemId, a.title, a.kind,
        NULL AS positionMs, NULL AS durationMs, a.progression, a.updatedAt
 FROM shelf_rows a WHERE a.completed = 0 AND a.kind != 'MUSIC'
 UNION ALL
 SELECT 'history:' || h.stableKey, NULL, h.sourceProviderId, h.itemId, h.title, 'MOVIE', h.positionMs, h.durationMs,
        CASE WHEN h.durationMs > 0 THEN 1.0 * h.positionMs / h.durationMs ELSE NULL END, h.lastPlayedAtEpochMs
 FROM video_history h WHERE h.completed = 0 AND h.positionMs > 0
   AND h.providerId NOT LIKE 'external:mdc:%' AND h.providerId NOT LIKE 'mdc:%'
   AND NOT EXISTS (
   SELECT 1 FROM library_assets a JOIN progress_records p ON p.assetId = a.id
   WHERE a.providerId = h.sourceProviderId AND a.itemId = h.itemId)
 UNION ALL
 SELECT 'music:' || a.id, a.id, a.providerId, a.itemId, a.title, a.kind, NULL, t.durationMs, NULL, s.lastPlayedAt
 FROM music_listening s JOIN library_assets a ON a.id = s.assetId JOIN music_tracks t ON t.assetId = a.id
 WHERE a.kind = 'MUSIC' AND s.lastPlayedAt > 0
)
"""

@Dao interface LibraryStateDao {
    @Query("SELECT a.* FROM library_assets a JOIN remote_user_states s ON s.providerId = a.providerId AND s.itemId = a.itemId WHERE a.providerId = :provider AND s.favorite = 1 ORDER BY s.updatedAt DESC LIMIT 200") suspend fun favoriteAssets(provider: String): List<LibraryAssetEntity>
    @Query("SELECT itemId, favorite FROM remote_user_states WHERE providerId = :provider ORDER BY itemId")
    fun userStates(provider: String): Flow<List<ItemFavorite>>

    @Query("SELECT itemId, favorite FROM remote_user_states WHERE providerId = :provider AND itemId IN (:ids)")
    suspend fun favoritesForItems(provider: String, ids: List<String>): List<ItemFavorite>

    @Query("""SELECT * FROM remote_user_states WHERE providerId = :provider AND pending = 1
        ORDER BY updatedAt, itemId LIMIT 100""")
    suspend fun pendingUserStates(provider: String): List<RemoteUserStateEntity>

    @Query("SELECT * FROM remote_user_states WHERE providerId = :provider AND itemId = :item") suspend fun userState(provider: String, item: String): RemoteUserStateEntity?
    @Query("UPDATE remote_user_states SET pending = 0 WHERE providerId = :provider AND itemId = :item AND operationId = :operation") suspend fun acknowledgeUserState(provider: String, item: String, operation: String)
    @Upsert suspend fun putUserState(value: RemoteUserStateEntity)
    @Query("UPDATE library_assets SET favorite = :favorite WHERE providerId = :provider AND itemId = :item") suspend fun mirrorFavorite(provider: String, item: String, favorite: Boolean)
    @Query("UPDATE user_collection SET favorite = :favorite WHERE profileId = 'default' AND assetId IN (SELECT id FROM library_assets WHERE providerId = :provider AND itemId = :item)") suspend fun mirrorCollectionFavorite(provider: String, item: String, favorite: Boolean)
    @Transaction suspend fun favorite(value: RemoteUserStateEntity) {
        putUserState(value); mirrorFavorite(value.providerId, value.itemId, value.favorite); mirrorCollectionFavorite(value.providerId, value.itemId, value.favorite)
    }
    @Query("SELECT * FROM user_collection WHERE assetId = :id AND profileId = :profile") suspend fun collection(id: String, profile: String = "default"): UserCollectionEntity?
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun seedCollection(state: UserCollectionEntity)
    @Query("UPDATE user_collection SET collected = 1 WHERE assetId = :id AND profileId = :profile") suspend fun collect(id: String, profile: String = "default")
    @Query("SELECT * FROM works WHERE id = :id") suspend fun work(id: String): WorkEntity?
    @Query("SELECT * FROM renditions WHERE assetId = :id") suspend fun rendition(id: String): RenditionEntity?
    @Query("SELECT a.* FROM library_assets a JOIN renditions r ON r.assetId = a.id WHERE r.workId = :workId ORDER BY a.kind, a.title") fun editions(workId: String): Flow<List<LibraryAssetEntity>>
    @Upsert suspend fun putWork(work: WorkEntity)
    @Upsert suspend fun putRendition(rendition: RenditionEntity)
    @Query("DELETE FROM renditions WHERE assetId = :id") suspend fun unlink(id: String)
    @Query("DELETE FROM works WHERE id NOT IN (SELECT workId FROM renditions)") suspend fun cleanEmptyWorks()
    @Transaction suspend fun associate(source: String, target: String, title: String) {
        require(source != target)
        val workId = rendition(target)?.workId ?: java.util.UUID.randomUUID().toString().also { putWork(WorkEntity(it, title)) }
        putRendition(RenditionEntity(target, workId)); putRendition(RenditionEntity(source, workId)); cleanEmptyWorks()
    }
    @Query(CONTINUE_ROWS + "SELECT * FROM continue_rows ORDER BY updatedAt DESC, rowId")
    fun continuing(): PagingSource<Int, ContinueRow>

    @Query(CONTINUE_ROWS + "SELECT * FROM continue_rows WHERE providerId IN (:providers) ORDER BY updatedAt DESC, rowId LIMIT 1")
    fun latestContinuing(providers: List<String>): Flow<ContinueRow?>
    @Query(CONTINUE_ROWS + "SELECT * FROM continue_rows WHERE providerId IN (:providers) AND kind IN (:kinds) ORDER BY updatedAt DESC, rowId LIMIT 1")
    fun latestContinuing(providers: List<String>, kinds: List<String>): Flow<ContinueRow?>

    @Query(CONTINUE_ROWS + "SELECT * FROM continue_rows WHERE providerId IN (:providers) AND kind IN (:kinds) ORDER BY updatedAt DESC, rowId")
    fun continuing(providers: List<String>, kinds: List<String>): PagingSource<Int, ContinueRow>

    @Query("SELECT * FROM playlist_exports WHERE providerId = :provider AND playlistId = :playlist") suspend fun export(provider: String, playlist: String): PlaylistExportEntity?
    @Query("SELECT * FROM playlist_exports WHERE playlistId = :playlist ORDER BY updatedAt DESC") fun exports(playlist: String): Flow<List<PlaylistExportEntity>>
    @Upsert suspend fun putExport(value: PlaylistExportEntity)
    @Transaction suspend fun updateExport(value: PlaylistExportEntity): Boolean {
        if (export(value.providerId, value.playlistId)?.operationId != value.operationId) return false
        putExport(value)
        return true
    }
    @Query("DELETE FROM playlist_exports WHERE providerId = :provider AND playlistId = :playlist") suspend fun removeExport(provider: String, playlist: String)
    @Query("SELECT * FROM catalog_pages WHERE id = :id") suspend fun catalogPage(id: String): CatalogPageEntity?
    @Query("DELETE FROM catalog_pages WHERE id IN (SELECT id FROM catalog_pages ORDER BY updatedAt DESC LIMIT -1 OFFSET 256)") suspend fun trimCatalogPages()
    @Query("SELECT * FROM catalog_pages") suspend fun allCatalogPages(): List<CatalogPageEntity>
    @Query("SELECT * FROM catalog_pages WHERE id LIKE :prefix ORDER BY updatedAt DESC") suspend fun catalogPages(prefix: String): List<CatalogPageEntity>
    @Query("DELETE FROM catalog_pages WHERE id = :id") suspend fun removeCatalogPage(id: String)
    @Upsert suspend fun putCatalogPage(page: CatalogPageEntity)
    @Query("SELECT COALESCE(SUM(length(CAST(payload AS BLOB))), 0) FROM catalog_pages") suspend fun catalogBytes(): Long
    @Query("DELETE FROM catalog_pages WHERE id = (SELECT id FROM catalog_pages ORDER BY updatedAt, id LIMIT 1)") suspend fun removeOldestCatalogPage()
    @Transaction suspend fun cacheCatalogPage(page: CatalogPageEntity) {
        putCatalogPage(page); trimCatalogPages()
        while (catalogBytes() > 32L * 1024 * 1024) removeOldestCatalogPage()
    }
}

@Entity(tableName = "local_shelf_metadata", indices = [Index("groupName")])
data class LocalShelfMetadataEntity(
    @PrimaryKey val assetId: String,
    val groupName: String = "",
    val tagsJson: String = "[]",
    val pinned: Boolean = false,
    val readingStatus: String = "",
)

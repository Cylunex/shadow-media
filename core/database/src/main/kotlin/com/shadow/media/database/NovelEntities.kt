package com.shadow.media.database

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "novel_publications", indices = [Index("scope"), Index(value = ["scope", "workId", "versionId"])])
data class NovelPublicationEntity(
    @PrimaryKey val assetId: String, val scope: String, val workId: String, val versionId: String,
    val mappingJson: String, val packageRevision: String,
)

@Entity(
    tableName = "novel_chapter_memberships",
    primaryKeys = ["assetId", "chapterId"],
    foreignKeys = [ForeignKey(
        entity = NovelPublicationEntity::class, parentColumns = ["assetId"], childColumns = ["assetId"],
        onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index(value = ["scope", "workId", "versionId", "chapterId"]),
        Index(value = ["scope", "workId", "versionId", "rowOffset"])],
)
data class NovelChapterMembership(
    val assetId: String, val chapterId: String, val scope: String, val workId: String, val versionId: String, val rowOffset: Int,
)

data class NovelChapterAsset(val chapterId: String, val assetId: String)

data class NovelOfflineWindow(
    @Embedded val asset: LibraryAssetEntity,
    val workId: String, val versionId: String, val mappingJson: String, val lastRead: Long?,
)

data class NovelSavedLocation(val workId: String, val localPosition: String)

data class NovelResumeWindow(@Embedded val publication: NovelPublicationEntity, val locatorJson: String?, val lastRead: Long?)

/** A frozen request and the newest locator are independent durable slots. */
@Entity(tableName = "novel_reading_states", indices = [Index("scope")])
data class NovelReadingStateEntity(
    @PrimaryKey val id: String, val scope: String, val workId: String, val clientId: String,
    val revision: Long = 0, val localSequence: Long = 0, val acknowledgedSequence: Long = 0,
    val localPosition: String = "", val nextClientSeq: Long = 0,
    val requestJson: String = "", val requestSequence: Long = 0,
    val conflictJson: String = "", val message: String = "", val updatedAt: Long = 0,
) {
    val pending: Boolean get() = localSequence > acknowledgedSequence || requestJson.isNotEmpty()
    fun acknowledged(revision: Long) = copy(revision = revision, acknowledgedSequence = requestSequence,
        requestJson = "", requestSequence = 0, conflictJson = "", message = "")
}

data class NovelSearchWindow(val assetId: String, val packageRevision: String, val revision: String)

data class NovelSearchPackage(@Embedded val asset: LibraryAssetEntity, val mappingJson: String)

data class NovelPackageInfo(
    val assetId: String,
    val title: String,
    val workId: String,
    val versionId: String,
    val packageRevision: String,
    val revision: String,
)

@Dao interface NovelDao {
    @Query("""SELECT p.assetId, a.title, p.workId, p.versionId, p.packageRevision, a.revision
        FROM novel_publications p JOIN library_assets a ON a.id = p.assetId AND a.providerId = p.scope
        WHERE p.scope = :scope ORDER BY p.assetId""")
    suspend fun packageInfo(scope: String): List<NovelPackageInfo>

    @Query("""SELECT DISTINCT p.versionId FROM novel_publications p
        JOIN library_assets a ON a.id = p.assetId AND a.providerId = p.scope
        WHERE p.scope = :scope AND p.workId = :work ORDER BY p.versionId""")
    suspend fun cachedVersionIds(scope: String, work: String): List<String>

    @Query("""SELECT a.*, p.mappingJson FROM novel_publications p
        JOIN library_assets a ON a.id = p.assetId AND a.providerId = p.scope
        WHERE p.scope = :scope AND p.workId = :work AND p.versionId = :version
        ORDER BY p.assetId""")
    suspend fun searchPackages(scope: String, work: String, version: String): List<NovelSearchPackage>

    @Query("""SELECT p.assetId, p.packageRevision, a.revision FROM novel_publications p
        JOIN library_assets a ON a.id = p.assetId AND a.providerId = p.scope
        WHERE p.scope = :scope AND p.workId = :work AND p.versionId = :version ORDER BY p.assetId""")
    fun searchWindows(scope: String, work: String, version: String): Flow<List<NovelSearchWindow>>
    @Query("""SELECT p.assetId, p.packageRevision, a.revision FROM novel_publications p
        JOIN library_assets a ON a.id = p.assetId AND a.providerId = p.scope
        WHERE p.scope = :scope ORDER BY p.assetId""")
    fun shelfSearchWindows(scope: String): Flow<List<NovelSearchWindow>>
    @Query("SELECT * FROM novel_publications WHERE assetId = :id") suspend fun publication(id: String): NovelPublicationEntity?
    @Query("SELECT * FROM novel_publications WHERE scope = :scope AND workId = :work AND versionId = :version LIMIT 1")
    suspend fun publication(scope: String, work: String, version: String): NovelPublicationEntity?
    @Query("SELECT * FROM novel_publications WHERE scope = :scope") suspend fun publications(scope: String): List<NovelPublicationEntity>
    @Query("""SELECT a.*, p.workId, p.versionId, p.mappingJson, r.updatedAt AS lastRead
        FROM novel_publications p
        JOIN library_assets a ON a.id = p.assetId AND a.providerId = p.scope
        LEFT JOIN progress_records r ON r.assetId = p.assetId
        WHERE p.scope = :scope""")
    suspend fun offlineWindows(scope: String): List<NovelOfflineWindow>
    @Query("SELECT workId, localPosition FROM novel_reading_states WHERE scope = :scope AND localPosition != ''")
    suspend fun savedLocations(scope: String): List<NovelSavedLocation>
    @Query("""SELECT p.*, r.locatorJson, r.updatedAt AS lastRead FROM novel_publications p
        LEFT JOIN progress_records r ON r.assetId = p.assetId
        WHERE p.scope = :scope AND p.workId = :work AND (:version IS NULL OR p.versionId = :version)""")
    suspend fun resumeWindows(scope: String, work: String, version: String?): List<NovelResumeWindow>
    @Query("SELECT * FROM novel_publications WHERE scope = :scope AND workId = :work AND versionId = :version")
    suspend fun windows(scope: String, work: String, version: String): List<NovelPublicationEntity>
    @Upsert suspend fun putPublication(value: NovelPublicationEntity)
    @Query("""SELECT * FROM novel_publications AS p WHERE scope = :scope AND workId = :work AND versionId = :version
        AND NOT EXISTS (SELECT 1 FROM novel_chapter_memberships AS m WHERE m.assetId = p.assetId) LIMIT 32""")
    suspend fun unindexedWindows(scope: String, work: String, version: String): List<NovelPublicationEntity>
    @Query("""SELECT chapterId, assetId FROM novel_chapter_memberships WHERE scope = :scope AND workId = :work
        AND versionId = :version AND chapterId IN (:ids)""")
    suspend fun chapterAssets(scope: String, work: String, version: String, ids: List<String>): List<NovelChapterAsset>
    @Query("""SELECT chapterId, assetId FROM novel_chapter_memberships WHERE scope = :scope AND workId = :work
        AND versionId = :version AND rowOffset = :offset""")
    suspend fun chapterAssetsAt(scope: String, work: String, version: String, offset: Int): List<NovelChapterAsset>
    @Upsert suspend fun putChapterMemberships(memberships: List<NovelChapterMembership>)
    @Transaction suspend fun putIndexedPublication(value: NovelPublicationEntity, memberships: List<NovelChapterMembership>) {
        putPublication(value)
        putChapterMemberships(memberships)
    }
    @Query("SELECT * FROM novel_reading_states WHERE id = :id") suspend fun state(id: String): NovelReadingStateEntity?
    @Query("SELECT * FROM novel_reading_states WHERE id = :id") fun observe(id: String): Flow<NovelReadingStateEntity?>
    @Query("SELECT * FROM novel_reading_states WHERE scope = :scope AND (localSequence > acknowledgedSequence OR requestJson != '')")
    suspend fun pending(scope: String): List<NovelReadingStateEntity>
    @Query("""SELECT * FROM novel_reading_states WHERE scope = :scope AND localSequence > 0 AND updatedAt > 0
        AND (:includeSynced OR localSequence > acknowledgedSequence OR requestJson != '')
        ORDER BY updatedAt DESC, workId LIMIT :limit""")
    suspend fun recentReads(scope: String, includeSynced: Boolean, limit: Int): List<NovelReadingStateEntity>
    @Upsert suspend fun putState(value: NovelReadingStateEntity)
}

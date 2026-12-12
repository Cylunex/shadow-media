package com.shadow.media.database

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        MediaHistoryEntity::class,
        FeedSeenEntity::class,
        MediaFavoriteEntity::class,
        RecentSearchEntity::class,
        PlaybackMetricEntity::class,
        SourceHealthEntity::class,
        MediaMomentEntity::class,
        FeatureFlagEntity::class,
        LocalProfileEntity::class,
        EpgProgramEntity::class,
        MediaSegmentEntity::class,
        LibraryAssetEntity::class,
        ContentProgressEntity::class,
        ContentAnnotationEntity::class,
        SyncOperationEntity::class,
        MigrationImportEntity::class,
        ProgressSessionEntity::class,
        AudioQueueEntity::class,
        AudioQueueEntryEntity::class,
        UserCollectionEntity::class, WorkEntity::class, RenditionEntity::class, PlaylistExportEntity::class, CatalogPageEntity::class, RemoteUserStateEntity::class,
        ResourceTaskEntity::class, CatalogScopeEntity::class, CatalogEntryEntity::class,
        AudioChapterEntity::class, MusicTrackEntity::class, MusicListeningEntity::class, MusicPlaylistEntity::class, MusicPlaylistEntryEntity::class,
        NovelPublicationEntity::class, NovelChapterMembership::class, NovelReadingStateEntity::class, LocalShelfMetadataEntity::class,
    ],
    version = 13,
    exportSchema = true,
)
abstract class ShadowMediaDatabase : RoomDatabase() {
    abstract fun dao(): ShadowMediaDao
    abstract fun feedSeenDao(): FeedSeenDao
    abstract fun libraryDao(): LibraryDao
    abstract fun libraryStateDao(): LibraryStateDao
    abstract fun resourceTaskDao(): ResourceTaskDao
    abstract fun catalogSnapshotDao(): CatalogSnapshotDao
    abstract fun chapterDao(): ChapterDao
    abstract fun musicDao(): MusicDao
    abstract fun audioQueueDao(): AudioQueueDao
    abstract fun novelDao(): NovelDao

    companion object {
        @Volatile private var instance: ShadowMediaDatabase? = null

        fun create(context: Context): ShadowMediaDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                ShadowMediaDatabase::class.java,
                "shadow-media.db",
            ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13).build().also { instance = it }
        }

        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS feed_seen (
                    providerId TEXT NOT NULL, libraryId TEXT NOT NULL, itemId TEXT NOT NULL,
                    PRIMARY KEY(providerId, libraryId, itemId))""")
            }
        }

        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("""CREATE TABLE IF NOT EXISTS novel_chapter_memberships (
                    assetId TEXT NOT NULL, chapterId TEXT NOT NULL, scope TEXT NOT NULL, workId TEXT NOT NULL, versionId TEXT NOT NULL, rowOffset INTEGER NOT NULL,
                    PRIMARY KEY(assetId, chapterId), FOREIGN KEY(assetId) REFERENCES novel_publications(assetId) ON UPDATE NO ACTION ON DELETE CASCADE)""")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_novel_chapter_memberships_scope_workId_versionId_chapterId ON novel_chapter_memberships(scope, workId, versionId, chapterId)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_novel_chapter_memberships_scope_workId_versionId_rowOffset ON novel_chapter_memberships(scope, workId, versionId, rowOffset)")
            }
        }

        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS local_shelf_metadata (assetId TEXT NOT NULL PRIMARY KEY, groupName TEXT NOT NULL, tagsJson TEXT NOT NULL, pinned INTEGER NOT NULL, readingStatus TEXT NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_local_shelf_metadata_groupName ON local_shelf_metadata(groupName)")
            }
        }
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS novel_publications (assetId TEXT NOT NULL PRIMARY KEY, scope TEXT NOT NULL, workId TEXT NOT NULL, versionId TEXT NOT NULL, mappingJson TEXT NOT NULL, packageRevision TEXT NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_novel_publications_scope ON novel_publications(scope)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_novel_publications_scope_workId_versionId ON novel_publications(scope, workId, versionId)")
                db.execSQL("CREATE TABLE IF NOT EXISTS novel_reading_states (id TEXT NOT NULL PRIMARY KEY, scope TEXT NOT NULL, workId TEXT NOT NULL, clientId TEXT NOT NULL, revision INTEGER NOT NULL, localSequence INTEGER NOT NULL, acknowledgedSequence INTEGER NOT NULL, localPosition TEXT NOT NULL, nextClientSeq INTEGER NOT NULL, requestJson TEXT NOT NULL, requestSequence INTEGER NOT NULL, conflictJson TEXT NOT NULL, message TEXT NOT NULL, updatedAt INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_novel_reading_states_scope ON novel_reading_states(scope)")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS remote_user_states (providerId TEXT NOT NULL, itemId TEXT NOT NULL, favorite INTEGER NOT NULL, operationId TEXT NOT NULL, pending INTEGER NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(providerId, itemId))")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_remote_user_states_pending ON remote_user_states(pending)")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS user_collection (profileId TEXT NOT NULL, assetId TEXT NOT NULL, collected INTEGER NOT NULL, favorite INTEGER NOT NULL, addedAt INTEGER NOT NULL, PRIMARY KEY(profileId, assetId), FOREIGN KEY(assetId) REFERENCES library_assets(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_user_collection_assetId ON user_collection(assetId)")
                db.execSQL("INSERT OR IGNORE INTO user_collection SELECT 'default', a.id, NOT EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id) OR a.favorite = 1 OR EXISTS(SELECT 1 FROM music_playlist_entries e WHERE e.assetId = a.id), a.favorite, a.addedAt FROM library_assets a")
                db.execSQL("CREATE TABLE IF NOT EXISTS works (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS renditions (assetId TEXT NOT NULL PRIMARY KEY, workId TEXT NOT NULL, FOREIGN KEY(workId) REFERENCES works(id) ON UPDATE NO ACTION ON DELETE CASCADE, FOREIGN KEY(assetId) REFERENCES library_assets(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_renditions_workId ON renditions(workId)")
                db.execSQL("CREATE TABLE IF NOT EXISTS playlist_exports (providerId TEXT NOT NULL, playlistId TEXT NOT NULL, operationId TEXT NOT NULL, title TEXT NOT NULL, itemIdsJson TEXT NOT NULL, remoteId TEXT NOT NULL, phase TEXT NOT NULL, message TEXT NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(providerId, playlistId), FOREIGN KEY(playlistId) REFERENCES music_playlists(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_playlist_exports_playlistId ON playlist_exports(playlistId)")
                db.execSQL("CREATE TABLE IF NOT EXISTS catalog_pages (id TEXT NOT NULL PRIMARY KEY, payload TEXT NOT NULL, updatedAt INTEGER NOT NULL)")
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS resource_tasks (assetId TEXT NOT NULL PRIMARY KEY, operationId TEXT NOT NULL, revision TEXT NOT NULL, state TEXT NOT NULL, transport TEXT NOT NULL, bytes INTEGER NOT NULL, totalBytes INTEGER NOT NULL, validator TEXT NOT NULL, unmetered INTEGER NOT NULL, charging INTEGER NOT NULL, message TEXT NOT NULL, updatedAt INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_resource_tasks_state ON resource_tasks(state)")
                db.execSQL("CREATE TABLE IF NOT EXISTS catalog_scopes (id TEXT NOT NULL PRIMARY KEY, generation TEXT NOT NULL, completed INTEGER NOT NULL, refreshedAt INTEGER NOT NULL, message TEXT NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS catalog_entries (scopeId TEXT NOT NULL, assetId TEXT NOT NULL, generation TEXT NOT NULL, present INTEGER NOT NULL, PRIMARY KEY(scopeId, assetId))")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_catalog_entries_assetId ON catalog_entries(assetId)")
            }
        }

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS audio_chapters (assetId TEXT NOT NULL, chapterId TEXT NOT NULL, resourceRevision TEXT NOT NULL, trackId TEXT NOT NULL, title TEXT NOT NULL, startMs INTEGER NOT NULL, endMs INTEGER, PRIMARY KEY(assetId, chapterId))")
                db.execSQL("CREATE TABLE IF NOT EXISTS music_tracks (assetId TEXT NOT NULL PRIMARY KEY, album TEXT NOT NULL, albumKey TEXT NOT NULL, artist TEXT NOT NULL, artistKey TEXT NOT NULL, albumArtist TEXT NOT NULL, disc INTEGER NOT NULL, track INTEGER NOT NULL, durationMs INTEGER NOT NULL, folder TEXT NOT NULL, lyrics TEXT NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_music_tracks_albumKey ON music_tracks(albumKey)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_music_tracks_artistKey ON music_tracks(artistKey)")
                db.execSQL("CREATE TABLE IF NOT EXISTS music_listening (assetId TEXT NOT NULL PRIMARY KEY, heardMs INTEGER NOT NULL, playCount INTEGER NOT NULL, lastPlayedAt INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS music_playlists (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL, createdAt INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS music_playlist_entries (entryId TEXT NOT NULL PRIMARY KEY, playlistId TEXT NOT NULL, assetId TEXT NOT NULL, ordinal INTEGER NOT NULL, FOREIGN KEY(playlistId) REFERENCES music_playlists(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_music_playlist_entries_playlistId ON music_playlist_entries(playlistId)")
            }
        }

        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS progress_sessions (assetId TEXT NOT NULL PRIMARY KEY, resourceRevision TEXT NOT NULL, sessionId TEXT NOT NULL, sequence INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS audio_queues (id TEXT NOT NULL PRIMARY KEY, currentEntryId TEXT, positionMs INTEGER NOT NULL, speed REAL NOT NULL, repeatMode INTEGER NOT NULL, shuffleEnabled INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE IF NOT EXISTS audio_queue_entries (entryId TEXT NOT NULL PRIMARY KEY, queueId TEXT NOT NULL, assetId TEXT NOT NULL, resourceRevision TEXT NOT NULL, ordinal INTEGER NOT NULL, shuffleOrdinal INTEGER NOT NULL, FOREIGN KEY(queueId) REFERENCES audio_queues(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_audio_queue_entries_queueId ON audio_queue_entries(queueId)")
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS library_assets (id TEXT NOT NULL PRIMARY KEY, providerId TEXT NOT NULL, itemId TEXT NOT NULL, title TEXT NOT NULL, author TEXT NOT NULL, kind TEXT NOT NULL, format TEXT NOT NULL, localUri TEXT NOT NULL, coverPath TEXT NOT NULL, revision TEXT NOT NULL, addedAt INTEGER NOT NULL, favorite INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_library_assets_kind ON library_assets(kind)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_library_assets_providerId ON library_assets(providerId)")
                db.execSQL("CREATE TABLE IF NOT EXISTS progress_records (assetId TEXT NOT NULL PRIMARY KEY, schemaVersion INTEGER NOT NULL, locatorType TEXT NOT NULL, locatorJson TEXT NOT NULL, progression REAL, completed INTEGER NOT NULL, updatedAt INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_progress_records_updatedAt ON progress_records(updatedAt)")
                db.execSQL("CREATE TABLE IF NOT EXISTS content_annotations (id TEXT NOT NULL PRIMARY KEY, assetId TEXT NOT NULL, locatorJson TEXT NOT NULL, note TEXT NOT NULL, createdAt INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_content_annotations_assetId ON content_annotations(assetId)")
                db.execSQL("CREATE TABLE IF NOT EXISTS sync_operations (id TEXT NOT NULL PRIMARY KEY, scope TEXT NOT NULL, target TEXT NOT NULL, kind TEXT NOT NULL, payload TEXT NOT NULL, createdAt INTEGER NOT NULL, attempts INTEGER NOT NULL, nextAttemptAt INTEGER NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_sync_operations_scope ON sync_operations(scope)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_sync_operations_createdAt ON sync_operations(createdAt)")
                db.execSQL("CREATE TABLE IF NOT EXISTS migration_imports (id TEXT NOT NULL PRIMARY KEY)")
            }
        }

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `epg_programs` (
                        `id` TEXT NOT NULL,
                        `sourceId` TEXT NOT NULL,
                        `channelId` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `description` TEXT,
                        `category` TEXT,
                        `startEpochMs` INTEGER NOT NULL,
                        `endEpochMs` INTEGER NOT NULL,
                        `iconUrl` TEXT,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_epg_programs_sourceId` ON `epg_programs` (`sourceId`)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_epg_programs_channelId_startEpochMs` " +
                        "ON `epg_programs` (`channelId`, `startEpochMs`)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_epg_programs_endEpochMs` ON `epg_programs` (`endEpochMs`)")
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `media_segments` (
                        `id` TEXT NOT NULL,
                        `providerId` TEXT NOT NULL,
                        `itemId` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `startMs` INTEGER NOT NULL,
                        `endMs` INTEGER NOT NULL,
                        `confidence` REAL NOT NULL,
                        `source` TEXT NOT NULL,
                        `createdAtEpochMs` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_media_segments_providerId_itemId` " +
                        "ON `media_segments` (`providerId`, `itemId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_media_segments_createdAtEpochMs` " +
                        "ON `media_segments` (`createdAtEpochMs`)"
                )
            }
        }
    }
}

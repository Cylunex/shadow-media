package com.shadow.media.database

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** The primary key also covers page-sized membership queries without reading the full history. */
@Entity(tableName = "feed_seen", primaryKeys = ["providerId", "libraryId", "itemId"])
data class FeedSeenEntity(val providerId: String, val libraryId: String, val itemId: String)

@Dao
interface FeedSeenDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun remember(items: List<FeedSeenEntity>)

    @Query("SELECT itemId FROM feed_seen WHERE providerId = :provider AND libraryId = :library AND itemId IN (:ids)")
    suspend fun seen(provider: String, library: String, ids: List<String>): List<String>
}

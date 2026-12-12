package com.shadow.media.database

import androidx.paging.PagingSource
import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** Tags are replaceable catalog data; playlists and listening statistics are user data. */
@Entity(tableName = "music_tracks", indices = [Index("albumKey"), Index("artistKey")])
data class MusicTrackEntity(
    @PrimaryKey val assetId: String,
    val album: String = "", val albumKey: String = "", val artist: String = "", val artistKey: String = "",
    val albumArtist: String = "", val disc: Int = 0, val track: Int = 0,
    val durationMs: Long = 0, val folder: String = "", val lyrics: String = "",
)
@Entity(tableName = "music_listening")
data class MusicListeningEntity(@PrimaryKey val assetId: String, val heardMs: Long = 0, val playCount: Long = 0, val lastPlayedAt: Long = 0)
@Entity(tableName = "music_playlists")
data class MusicPlaylistEntity(@PrimaryKey val id: String, val title: String, val createdAt: Long)
@Entity(tableName = "music_playlist_entries", indices = [Index("playlistId")], foreignKeys = [ForeignKey(
    entity = MusicPlaylistEntity::class, parentColumns = ["id"], childColumns = ["playlistId"], onDelete = ForeignKey.CASCADE)])
data class MusicPlaylistEntryEntity(@PrimaryKey val entryId: String, val playlistId: String, val assetId: String, val ordinal: Int)

data class MusicRow(@Embedded val asset: LibraryAssetEntity,
    val album: String, val albumKey: String, val artist: String, val artistKey: String,
    val albumArtist: String, val disc: Int, val track: Int, val durationMs: Long, val folder: String, val lyrics: String,
    val playlistEntryId: String? = null)
data class MusicGroup(val key: String, val title: String, val count: Int)
data class MusicPlaylistEditRow(val entryId: String, val title: String?, val artist: String?, val album: String?)
data class MusicPlaylistMatch(val entryId: String, val position: Int, val total: Int)

// Player metadata deliberately excludes lyrics, playback URIs and account-specific catalog fields.
data class AudioQueueSource(
    val id: String, val format: String, val kind: String, val revision: String,
    val title: String, val coverPath: String, val artist: String,
    val album: String?, val albumArtist: String?, val track: Int?, val disc: Int?,
)

private const val CATALOG_ROWS = """
    FROM library_assets a JOIN music_tracks t ON t.assetId = a.id
    LEFT JOIN music_listening s ON s.assetId = a.id
    WHERE a.kind = 'MUSIC'
      AND (NOT EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id)
        OR EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id AND c.present = 1)
        OR a.favorite = 1 OR EXISTS(SELECT 1 FROM music_playlist_entries e WHERE e.assetId = a.id))
      AND (a.title LIKE :query ESCAPE '\' OR t.artist LIKE :query ESCAPE '\' OR t.album LIKE :query ESCAPE '\')
      AND (:album = '' OR t.albumKey = :album)
      AND (:artist = '' OR t.artistKey = :artist)
      AND (:folder = '' OR t.folder = :folder)
      AND (:favorite = 0 OR a.favorite = 1)
      AND (:recent = 0 OR s.lastPlayedAt > 0)
    ORDER BY CASE WHEN :recent THEN s.lastPlayedAt END DESC,
      CASE WHEN :album != '' THEN t.disc END, CASE WHEN :album != '' THEN t.track END,
      a.title COLLATE NOCASE, a.id
"""

// The same membership, search and order drive the visible rows and the playback queue.
// A song can occur more than once. Each occurrence has its own stable entryId.
private const val PLAYLIST_ROWS = """
    FROM music_playlist_entries e
    JOIN library_assets a ON a.id = e.assetId
    JOIN music_tracks t ON t.assetId = e.assetId
    WHERE e.playlistId = :playlist AND a.kind = 'MUSIC'
      AND (a.title LIKE :query ESCAPE '\' OR t.artist LIKE :query ESCAPE '\' OR t.album LIKE :query ESCAPE '\')
    ORDER BY e.ordinal, e.entryId
"""

@Dao
interface MusicDao {
    @Query("SELECT COUNT(*) FROM library_assets a JOIN music_tracks t ON t.assetId = a.id WHERE a.kind = 'MUSIC' AND (NOT EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id) OR EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id AND c.present = 1) OR a.favorite = 1 OR EXISTS(SELECT 1 FROM music_playlist_entries e WHERE e.assetId = a.id)) AND (a.title LIKE :query ESCAPE '\\' OR t.artist LIKE :query ESCAPE '\\' OR t.album LIKE :query ESCAPE '\\')")
    suspend fun searchCount(query: String): Int
    @Query("SELECT * FROM music_playlists WHERE id = :id") suspend fun playlist(id: String): MusicPlaylistEntity?
    @Upsert suspend fun putTrack(track: MusicTrackEntity)
    @Query("SELECT * FROM music_tracks WHERE assetId = :id") suspend fun track(id: String): MusicTrackEntity?
    @Query("UPDATE music_tracks SET lyrics = :text WHERE assetId = :id AND lyrics = ''") suspend fun fillLyrics(id: String, text: String)
    @Query("""SELECT a.*, t.album, t.albumKey, t.artist, t.artistKey, t.albumArtist, t.disc, t.track, t.durationMs,
        t.folder, t.lyrics, NULL AS playlistEntryId """ + CATALOG_ROWS)
    fun page(query: String, album: String, artist: String, folder: String, favorite: Boolean, recent: Boolean): PagingSource<Int, MusicRow>
    @Query("SELECT a.id " + CATALOG_ROWS + " LIMIT :limit OFFSET :offset")
    suspend fun catalogQueue(query: String, album: String, artist: String, folder: String, favorite: Boolean,
        recent: Boolean, limit: Int, offset: Int): List<String>

    @Query("""SELECT a.id, a.format, a.kind, a.revision, a.title, a.coverPath, COALESCE(t.artist, a.author) AS artist,
        t.album, t.albumArtist, t.track, t.disc
        FROM library_assets a LEFT JOIN music_tracks t ON a.kind = 'MUSIC' AND a.id = t.assetId
        WHERE a.kind IN ('MUSIC','AUDIOBOOK','PODCAST') AND a.id IN (:ids)""")
    suspend fun queueSources(ids: List<String>): List<AudioQueueSource>
    @Query("SELECT * FROM audio_chapters WHERE assetId IN (:ids) ORDER BY assetId, startMs")
    suspend fun queueChapters(ids: List<String>): List<AudioChapterEntity>

    @Query("""SELECT a.*, t.album, t.albumKey, t.artist, t.artistKey, t.albumArtist, t.disc, t.track, t.durationMs,
        t.folder, t.lyrics, e.entryId AS playlistEntryId """ + PLAYLIST_ROWS)
    fun playlistPage(playlist: String, query: String): PagingSource<Int, MusicRow>
    @Query("SELECT e.* " + PLAYLIST_ROWS + " LIMIT :limit OFFSET :offset")
    suspend fun playlistQueue(playlist: String, query: String, limit: Int, offset: Int): List<MusicPlaylistEntryEntity>
    @Query("SELECT albumKey AS `key`, album AS title, COUNT(*) AS count FROM music_tracks t JOIN library_assets a ON a.id = t.assetId WHERE a.kind = 'MUSIC' AND (NOT EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id) OR EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id AND c.present = 1) OR a.favorite = 1 OR EXISTS(SELECT 1 FROM music_playlist_entries e WHERE e.assetId = a.id)) GROUP BY albumKey ORDER BY album COLLATE NOCASE")
    fun albums(): PagingSource<Int, MusicGroup>
    @Query("SELECT albumKey AS `key`, album AS title, COUNT(*) AS count FROM music_tracks t JOIN library_assets a ON a.id = t.assetId WHERE a.kind = 'MUSIC' AND (NOT EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id) OR EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id AND c.present = 1) OR a.favorite = 1 OR EXISTS(SELECT 1 FROM music_playlist_entries e WHERE e.assetId = a.id)) AND albumKey = :key GROUP BY albumKey ORDER BY album COLLATE NOCASE")
    suspend fun album(key: String): MusicGroup?
    @Query("SELECT artistKey AS `key`, artist AS title, COUNT(*) AS count FROM music_tracks t JOIN library_assets a ON a.id = t.assetId WHERE a.kind = 'MUSIC' AND (NOT EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id) OR EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id AND c.present = 1) OR a.favorite = 1 OR EXISTS(SELECT 1 FROM music_playlist_entries e WHERE e.assetId = a.id)) GROUP BY artistKey ORDER BY artist COLLATE NOCASE")
    fun artists(): PagingSource<Int, MusicGroup>
    @Query("SELECT artistKey AS `key`, artist AS title, COUNT(*) AS count FROM music_tracks t JOIN library_assets a ON a.id = t.assetId WHERE a.kind = 'MUSIC' AND (NOT EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id) OR EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id AND c.present = 1) OR a.favorite = 1 OR EXISTS(SELECT 1 FROM music_playlist_entries e WHERE e.assetId = a.id)) AND artistKey = :key GROUP BY artistKey ORDER BY artist COLLATE NOCASE")
    suspend fun artist(key: String): MusicGroup?
    @Query("SELECT folder AS `key`, folder AS title, COUNT(*) AS count FROM music_tracks t JOIN library_assets a ON a.id = t.assetId WHERE a.kind = 'MUSIC' AND (NOT EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id) OR EXISTS(SELECT 1 FROM catalog_entries c WHERE c.assetId = a.id AND c.present = 1) OR a.favorite = 1 OR EXISTS(SELECT 1 FROM music_playlist_entries e WHERE e.assetId = a.id)) AND folder != '' GROUP BY folder ORDER BY folder")
    fun folders(): PagingSource<Int, MusicGroup>
    @Query("SELECT * FROM music_playlists ORDER BY createdAt DESC") fun playlists(): Flow<List<MusicPlaylistEntity>>
    @Upsert suspend fun putPlaylist(playlist: MusicPlaylistEntity)
    @Query("DELETE FROM music_playlists WHERE id = :id") suspend fun deletePlaylist(id: String)
    @Query("SELECT * FROM music_playlist_entries WHERE playlistId = :id ORDER BY ordinal, entryId") suspend fun entries(id: String): List<MusicPlaylistEntryEntity>
    // Unlike the playback queue, editing must retain missing entries so they can be removed.
    @Query("""SELECT e.entryId, a.title, t.artist, t.album
        FROM music_playlist_entries e
        LEFT JOIN library_assets a ON a.id = e.assetId AND a.kind = 'MUSIC'
        LEFT JOIN music_tracks t ON t.assetId = a.id
        WHERE e.playlistId = :playlist ORDER BY e.ordinal, e.entryId""")
    fun playlistEditor(playlist: String): PagingSource<Int, MusicPlaylistEditRow>

    // Resolve only the requested hit. Absolute positions include missing entries and skip deleted ordinals.
    @Query("""WITH hits AS (
        SELECT e.entryId, e.ordinal FROM music_playlist_entries e
        JOIN library_assets a ON a.id = e.assetId AND a.kind = 'MUSIC'
        LEFT JOIN music_tracks t ON t.assetId = a.id
        WHERE e.playlistId = :playlist AND (instr(lower(a.title), lower(:term)) > 0
            OR instr(lower(t.artist), lower(:term)) > 0 OR instr(lower(t.album), lower(:term)) > 0)
    )
    SELECT h.entryId, (SELECT COUNT(*) FROM hits) AS total,
        (SELECT COUNT(*) FROM music_playlist_entries p WHERE p.playlistId = :playlist AND
            (p.ordinal < h.ordinal OR (p.ordinal = h.ordinal AND p.entryId < h.entryId))) AS position
    FROM (SELECT entryId, ordinal FROM hits ORDER BY ordinal, entryId LIMIT 1 OFFSET :offset) h""")
    fun playlistMatch(playlist: String, term: String, offset: Int): Flow<MusicPlaylistMatch?>

    @Insert suspend fun insertEntries(entries: List<MusicPlaylistEntryEntity>)
    @Query("SELECT MAX(ordinal) FROM music_playlist_entries WHERE playlistId = :playlist")
    suspend fun lastOrdinal(playlist: String): Int?
    @Query("DELETE FROM music_playlist_entries WHERE entryId = :id") suspend fun deleteEntry(id: String)
    @Query("UPDATE music_playlist_entries SET ordinal = :ordinal WHERE entryId = :id") suspend fun moveEntry(id: String, ordinal: Int)
    @Transaction suspend fun append(playlist: String, assets: List<String>) {
        if (assets.isEmpty()) return
        val offset = (lastOrdinal(playlist) ?: -1) + 1
        insertEntries(assets.mapIndexed { index, id ->
            MusicPlaylistEntryEntity(java.util.UUID.randomUUID().toString(), playlist, id, offset + index)
        })
    }
    @Transaction suspend fun createWithSong(playlist: MusicPlaylistEntity, assetId: String) {
        putPlaylist(playlist)
        append(playlist.id, listOf(assetId))
    }

    @Query("SELECT ordinal FROM music_playlist_entries WHERE playlistId = :playlist AND entryId = :entry")
    suspend fun entryOrdinal(playlist: String, entry: String): Int?
    @Query("""SELECT ordinal FROM music_playlist_entries WHERE playlistId = :playlist
        ORDER BY ordinal, entryId LIMIT 1 OFFSET :position""")
    suspend fun ordinalAt(playlist: String, position: Int): Int?
    @Query("""UPDATE music_playlist_entries SET ordinal = CASE
        WHEN entryId = :entry THEN :destination
        WHEN :origin < :destination THEN ordinal - 1 ELSE ordinal + 1 END
        WHERE playlistId = :playlist AND ordinal BETWEEN MIN(:origin, :destination) AND MAX(:origin, :destination)""")
    suspend fun shiftRange(playlist: String, entry: String, origin: Int, destination: Int)

    /** Positions are zero-based. Deletions can leave holes in ordinals, so resolve both inside Room. */
    @Transaction suspend fun moveToPosition(playlist: String, entry: String, position: Int): Boolean {
        if (position < 0) return false
        val origin = entryOrdinal(playlist, entry) ?: return false
        val destination = ordinalAt(playlist, position) ?: return false
        if (origin != destination) shiftRange(playlist, entry, origin, destination)
        return true
    }
    @Transaction suspend fun reorder(playlist: String, ids: List<String>) {
        require(ids.toSet() == entries(playlist).map { it.entryId }.toSet() && ids.size == ids.toSet().size)
        ids.forEachIndexed { index, id -> moveEntry(id, index) }
    }
    @Query("SELECT * FROM music_listening WHERE assetId = :id") suspend fun listening(id: String): MusicListeningEntity?
    @Upsert suspend fun putListening(value: MusicListeningEntity)
    @Transaction suspend fun recordListening(id: String, elapsedMs: Long, counted: Boolean, now: Long) {
        val old = listening(id) ?: MusicListeningEntity(id)
        putListening(old.copy(heardMs = old.heardMs + elapsedMs.coerceIn(0, 60000), playCount = old.playCount + if (counted) 1 else 0, lastPlayedAt = now))
    }
}

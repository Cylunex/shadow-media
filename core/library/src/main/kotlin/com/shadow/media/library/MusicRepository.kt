package com.shadow.media.library

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import com.shadow.media.database.*
import com.shadow.media.model.*

class MusicRepository(private val context: Context, private val library: LibraryRepository) {
    private val database = ShadowMediaDatabase.create(context)
    val dao = database.musicDao()
    val snapshots = database.catalogSnapshotDao()

    suspend fun importDocument(uri: Uri, folder: String = "", lyrics: String = ""): LibraryAssetEntity =
        importTrack(library.importDocument(uri, AudioMode.MUSIC), uri, folder, lyrics)

    private suspend fun importTrack(asset: LibraryAssetEntity, uri: Uri, folder: String, lyrics: String): LibraryAssetEntity = withContext(Dispatchers.IO) {
        require(asset.kind == "MUSIC") { "请选择音频文件" }
        val retriever = MediaMetadataRetriever()
        try {
            val tags = runCatching {
                retriever.setDataSource(context, uri)
                fun tag(key: Int) = retriever.extractMetadata(key).orEmpty()
                MusicTrackEntity(asset.id, album = tag(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                    artist = tag(MediaMetadataRetriever.METADATA_KEY_ARTIST), albumArtist = tag(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                    disc = tag(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER).substringBefore('/').toIntOrNull() ?: 0,
                    track = tag(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER).substringBefore('/').toIntOrNull() ?: 0,
                    durationMs = tag(MediaMetadataRetriever.METADATA_KEY_DURATION).toLongOrNull() ?: 0, folder = folder, lyrics = lyrics)
            }.getOrElse { MusicTrackEntity(asset.id, folder = folder, lyrics = lyrics) }
            dao.putTrack(tags.scoped(asset.providerId))
            asset
        } finally { retriever.release() }
    }

    /** Only traverse the user-granted tree, preserving SAF permissions and original media. */
    suspend fun importDirectory(uri: Uri, onProgress: (Int) -> Unit): Int = withContext(Dispatchers.IO) {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val root = requireNotNull(DocumentFile.fromTreeUri(context, uri))
        var count = 0
        context.contentResolver.walkFiles(root) { directory, files ->
            val sidecars = files.filter { it.name.endsWith(".lrc", true) }
                .associateBy { it.name.substringBeforeLast('.').lowercase() }
            for (song in files) {
                ensureActive()
                if (contentKindForFile(song.name) != ContentKind.AUDIOBOOK) continue
                val lyrics = sidecars[song.name.substringBeforeLast('.').lowercase()]?.let { sidecar ->
                    runCatching { context.contentResolver.openInputStream(sidecar.uri)?.use { it.readBytesBounded(512 * 1024).toString(Charsets.UTF_8) } }.getOrNull()
                }.orEmpty()
                importTrack(library.importMusicFile(song), song.uri, directory.name, lyrics)
                onProgress(++count)
            }
        }
        count
    }

    suspend fun importRemote(item: UnifiedMediaItem, collected: Boolean = true): LibraryAssetEntity {
        val tags = item.music ?: MusicMetadata()
        val asset = library.addRemote(item.copy(type = "MUSIC"), "audio", collected)
        database.withTransaction {
            library.dao.asset(asset.id)?.let { library.dao.putAsset(it.copy(kind = "MUSIC", title = item.title, author = tags.artist)) }
            dao.putTrack(MusicTrackEntity(asset.id, album = tags.album, artist = tags.artist,
                albumArtist = tags.albumArtist, disc = tags.disc, track = tags.track,
                durationMs = item.durationMs ?: 0, lyrics = dao.track(asset.id)?.lyrics.orEmpty()).scoped(asset.providerId, tags.albumId))
        }
        return asset.copy(kind = "MUSIC")
    }
}

private fun MusicTrackEntity.scoped(provider: String, albumId: String = "") = copy(
    albumKey = scopedContentId(provider, albumId.ifBlank { scopedContentId(albumArtist.ifBlank { artist }, album) }),
    artistKey = scopedContentId(provider, artist))
private fun java.io.InputStream.readBytesBounded(limit: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) { val n = read(buffer); if (n < 0) break; require(output.size() + n <= limit); output.write(buffer, 0, n) }
    return output.toByteArray()
}

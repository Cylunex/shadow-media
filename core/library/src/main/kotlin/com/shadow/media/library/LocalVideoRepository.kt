package com.shadow.media.library

import androidx.core.content.edit
import androidx.core.net.toUri
import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import com.shadow.media.model.*
import com.shadow.media.provider.*

/** Stores only user-selected URI grants and metadata; videos stay in their original location. */
class LocalVideoRepository(private val context: Context) : MediaProvider {
    private companion object { val mutations = Mutex() }
    private val preferences = context.getSharedPreferences("local_videos", Context.MODE_PRIVATE)
    override val descriptor = ProviderDescriptor("local-video", "本机视频与链接", ProviderKind.LOCAL_LIBRARY,
        setOf(ProviderCapability.BROWSE, ProviderCapability.SEARCH, ProviderCapability.DETAIL, ProviderCapability.PLAYBACK, ProviderCapability.SUBTITLES))
    private val videoExtensions = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "ts", "m2ts", "3gp", "flv", "mpeg", "mpg")

    /** One snapshot per stored payload. Only list operations need the sorted projection. */
    private inner class Catalog(val payload: String, val records: List<JSONObject>) {
        private val byUri by lazy { records.associateBy { it.getString("uri") } }
        val videos by lazy { records.map { it.item() }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.title }) }

        fun record(key: MediaKey): JSONObject {
            require(key.providerId == descriptor.id) { "视频不属于本机视频库" }
            return requireNotNull(byUri[key.itemId]) { "视频已移除，请刷新本机视频库" }
        }
    }

    private var cached: Catalog? = null

    @Synchronized private fun catalog(): Catalog {
        val payload = preferences.getString("items", null) ?: "[]"
        cached?.takeIf { it.payload == payload }?.let { return it }
        val array = JSONArray(payload)
        return Catalog(payload, List(array.length()) { array.getJSONObject(it) }).also { cached = it }
    }

    @Synchronized private fun save(records: List<JSONObject>) {
        val payload = JSONArray(records).toString()
        if (cached?.payload == payload && preferences.getString("items", null) == payload) return
        preferences.edit { putString("items", payload) }
        cached = Catalog(payload, records)
    }
    private fun record(uri: Uri, name: String, group: String, subtitles: List<ExternalSubtitle> = emptyList()) =
        JSONObject().put("uri", uri.toString()).put("name", name).put("group", group).put("subtitles", JSONArray(
            subtitles.map { JSONObject().put("uri", it.uri).put("name", it.label) }))

    suspend fun addDocuments(uris: List<Uri>) = withContext(Dispatchers.IO) { mutations.withLock {
        val selected = uris.distinct()
        val imported = selected.mapNotNull { uri ->
            ensureActive()
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                } ?: "视频"
                record(uri, name, "所选文件")
            } catch (_: SecurityException) { null }
        }
        if (imported.isNotEmpty()) save((catalog().records + imported).distinctBy { it.getString("uri") })
        check(imported.size == selected.size) { "已添加 ${imported.size} 个视频，${selected.size - imported.size} 个文件未获得读取权限" }
    } }
    suspend fun addLink(url: String) = withContext(Dispatchers.IO) { mutations.withLock {
        val uri = url.trim().toUri()
        require(uri.scheme in setOf("https", "http") && !uri.host.isNullOrBlank() && uri.userInfo == null) { "请输入有效的 HTTP(S) 视频或 m3u8 地址" }
        val entry = record(uri, uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: "视频链接", "视频链接")
        save((catalog().records + entry).distinctBy { it.getString("uri") })
        entry.item()
    } }
    suspend fun addFolder(uri: Uri) = withContext(Dispatchers.IO) {
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        mutations.withLock {
            val folders = preferences.getStringSet("folders", emptySet()).orEmpty() + uri.toString()
            preferences.edit { putStringSet("folders", folders) }
        }
        refresh()
    }
    suspend fun refresh() = withContext(Dispatchers.IO) { mutations.withLock {
        val previous = catalog().records
        val result = previous.filter { it.getString("group") in setOf("所选文件", "视频链接") }.toMutableList()
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
        if (context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED ||
            (Build.VERSION.SDK_INT >= 34 && context.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)) {
            context.contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME), null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    ensureActive()
                    result += record(ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cursor.getLong(0)), cursor.getString(1) ?: "视频", "手机视频")
                }
            } ?: error("无法读取系统视频列表，请稍后刷新")
        }
        val failed = mutableListOf<String>()
        for (folder in preferences.getStringSet("folders", emptySet()).orEmpty()) {
            try {
                val root = requireNotNull(DocumentFile.fromTreeUri(context, folder.toUri()))
                check(root.canRead()) { "文件夹授权失效" }
                val scanned = mutableListOf<JSONObject>()
                context.contentResolver.walkFiles(root) { directory, files ->
                    val videos = files.filter { it.mimeType?.startsWith("video/") == true ||
                        it.name.substringAfterLast('.').lowercase() in videoExtensions }
                    val subtitles = companionSubtitles(files, videos)
                    for (file in videos) {
                        ensureActive()
                        scanned += record(file.uri, file.name, folder, subtitles[file.stem].orEmpty()).put("parent", directory.uri.toString())
                    }
                }
                // Only publish a completed scan. Do not merge partial new rows into a previous snapshot.
                result += scanned
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { failed += folder; result += previous.filter { it.getString("group") == folder } }
        }
        save(result.distinctBy { it.getString("uri") })
        check(failed.isEmpty()) { "${failed.size} 个文件夹无法完整读取，请重新授权或选择较小的目录" }
    } }
    fun folders(): List<String> = preferences.getStringSet("folders", emptySet()).orEmpty().sorted()
    suspend fun removeFolder(uri: String) = withContext(Dispatchers.IO) { mutations.withLock {
        preferences.edit { putStringSet("folders", preferences.getStringSet("folders", emptySet()).orEmpty() - uri) }
        save(catalog().records.filterNot { it.getString("group") == uri })
    } }
    private fun JSONObject.item() = UnifiedMediaItem(MediaKey(descriptor.id, getString("uri")), getString("name"), "Video",
        subtitle = if (getString("group").startsWith("content:")) "已添加文件夹" else getString("group"))
    suspend fun videos(): List<UnifiedMediaItem> = withContext(Dispatchers.IO) { catalog().videos }

    suspend fun siblings(key: MediaKey): List<UnifiedMediaItem> = withContext(Dispatchers.IO) {
        val catalog = catalog()
        val current = catalog.record(key)
        val group = current.getString("group")
        val parent = current.optString("parent")
        catalog.records.filter { it.getString("group") == group && it.optString("parent") == parent }
            .map { it.item() }.sortedWith(compareBy<UnifiedMediaItem, String>(String.CASE_INSENSITIVE_ORDER) { it.title }
                .thenBy { it.key.itemId })
    }

    override suspend fun home() = listOf(ProviderSection("videos", "本机视频", videos().take(60)))

    override suspend fun browse(request: ProviderBrowseRequest): UnifiedMediaPage {
        require(request.parentKey?.let { it.providerId == descriptor.id } != false) { "目录不属于本机视频库" }
        return page(videos(), request.pageToken, request.pageSize)
    }

    override suspend fun search(request: ProviderSearchRequest) = withContext(Dispatchers.IO) {
        val query = request.query.trim()
        val all = catalog().videos
        page(if (query.isEmpty()) all else all.filter { it.title.contains(query, true) }, request.pageToken, request.pageSize)
    }

    private fun page(items: List<UnifiedMediaItem>, token: String?, size: Int): UnifiedMediaPage {
        val start = token?.toLongOrNull()?.coerceIn(0L, items.size.toLong())?.toInt() ?: 0
        val end = start + minOf(items.size - start, size.coerceIn(1, 200))
        return UnifiedMediaPage(items.subList(start, end).toList(), end.takeIf { it < items.size }?.toString(), items.size)
    }

    override suspend fun detail(key: MediaKey) = withContext(Dispatchers.IO) { MediaDetail(catalog().record(key).item()) }

    override suspend fun resolve(request: UnifiedPlaybackRequest): List<PlaybackCandidate> = withContext(Dispatchers.IO) {
        val record = catalog().record(request.key)
        val array = record.optJSONArray("subtitles") ?: JSONArray()
        val subtitles = (0 until array.length()).mapNotNull { index ->
            val row = array.optJSONObject(index) ?: return@mapNotNull null
            val name = row.optString("name")
            val uri = row.optString("uri").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            companionSubtitle(record.getString("name"), name, uri)
        }
        listOf(PlaybackCandidate(record.getString("uri"), PlayMethod.DIRECT_PLAY, emptyMap(), subtitles = subtitles))
    }
}

private val TreeDocument.stem get() = name.substringBeforeLast('.').lowercase()

/** Index once per directory. A more specific cut or episode owns its sidecars. */
private fun companionSubtitles(files: List<TreeDocument>, videos: List<TreeDocument>): Map<String, List<ExternalSubtitle>> {
    if (videos.isEmpty()) return emptyMap()
    val videosByStem = videos.associateBy { it.stem }
    val byStem = mutableMapOf<String, MutableList<ExternalSubtitle>>()
    for (file in files) {
        if (subtitleMimeType(file.name) == null) continue
        val stem = file.stem
        var end = stem.length
        while (end >= 0) {
            val owner = stem.substring(0, end)
            val video = videosByStem[owner]
            if (video != null) {
                val tracks = byStem.getOrPut(owner) { mutableListOf() }
                if (tracks.size < 16) companionSubtitle(video.name, file.name, file.uri.toString())?.let(tracks::add)
                break
            }
            end = stem.lastIndexOf('.', end - 1)
        }
    }
    return byStem
}

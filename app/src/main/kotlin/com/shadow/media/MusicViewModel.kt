package com.shadow.media
import com.shadow.media.network.ResourceScheduler
import com.shadow.media.network.ResourcePriority

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import com.shadow.media.audio.MAX_AUDIO_QUEUE_SIZE
import com.shadow.media.database.*
import com.shadow.media.model.*
import com.shadow.media.provider.ProviderBrowseRequest
import java.util.UUID

data class MusicFilter(val query: String = "", val album: String = "", val artist: String = "", val folder: String = "",
    val favorite: Boolean = false, val recent: Boolean = false, val playlist: String = "") {
    private val pattern get() = "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
    internal fun page(dao: MusicDao) = if (playlist.isNotBlank()) dao.playlistPage(playlist, pattern)
        else dao.page(pattern, album, artist, folder, favorite, recent)

    internal suspend fun selection(dao: MusicDao, selected: MusicRow?, indexHint: Int = 0): MusicQueue? {
        if (selected != null && (selected.playlistEntryId != null) != playlist.isNotBlank()) return null
        val selectedKey = selected?.let { it.playlistEntryId ?: it.asset.id }
        // The pager may have refreshed or dropped earlier rows. A hint only chooses which window
        // to read first. Match the occurrence ID before playing, even for repeated tracks.
        val hintedWindow = if (selected == null) 0 else indexHint.coerceAtLeast(0) / MAX_AUDIO_QUEUE_SIZE
        val queryPattern = pattern
        var window = hintedWindow
        var lastWindow = Int.MAX_VALUE / MAX_AUDIO_QUEUE_SIZE
        while (window <= lastWindow) {
            val offset = window * MAX_AUDIO_QUEUE_SIZE
            val size: Int
            if (playlist.isNotBlank()) {
                val rows = dao.playlistQueue(playlist, queryPattern, MAX_AUDIO_QUEUE_SIZE, offset)
                val index = if (selectedKey == null) 0 else rows.indexOfFirst { it.entryId == selectedKey }
                if (index in rows.indices) return MusicQueue(rows.map { it.assetId }, index)
                size = rows.size
            } else {
                val ids = dao.catalogQueue(queryPattern, album, artist, folder, favorite, recent, MAX_AUDIO_QUEUE_SIZE, offset)
                val index = if (selectedKey == null) 0 else ids.indexOf(selectedKey)
                if (index in ids.indices) return MusicQueue(ids, index)
                size = ids.size
            }
            if (size < MAX_AUDIO_QUEUE_SIZE) lastWindow = window
            // A stale hint falls back to the original scan, skipping the window already checked.
            window = if (window == hintedWindow && window > 0) 0 else window + 1
            if (window == hintedWindow) window++
        }
        return null
    }
}
internal data class MusicQueue(val ids: List<String>, val startIndex: Int = 0)
data class MusicSource(val providerId: String, val parentId: String, val title: String)

@OptIn(ExperimentalCoroutinesApi::class)
class MusicViewModel(private val container: AppContainer) : ViewModel() {
    val filter = MutableStateFlow(MusicFilter())
    val message = MutableStateFlow<String?>(null)
    val working = MutableStateFlow(false)
    val sources = MutableStateFlow<List<MusicSource>>(emptyList())
    private var job: Job? = null
    val snapshotState = container.music.snapshots.scopes().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val dao = container.music.dao
    val tracks = filter.flatMapLatest { f -> Pager(PagingConfig(60, enablePlaceholders = false)) { f.page(dao) }.flow }.cachedIn(viewModelScope)
    val albums = Pager(PagingConfig(40)) { dao.albums() }.flow.cachedIn(viewModelScope)
    val artists = Pager(PagingConfig(40)) { dao.artists() }.flow.cachedIn(viewModelScope)
    val folders = Pager(PagingConfig(40)) { dao.folders() }.flow.cachedIn(viewModelScope)
    val playlists = dao.playlists().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private fun work(block: suspend () -> Unit) {
        if (working.value) return
        job = viewModelScope.launch {
            working.value = true
            try { block() } catch (e: CancellationException) { throw e }
            catch (_: SecurityException) { message.value = "未获得文件读取权限，请重新选择文件或目录" }
            catch (e: Exception) { message.value = e.message?.takeIf { !it.contains("http", true) } ?: "操作失败，请检查来源连接或文件授权" }
            finally { working.value = false }
        }
    }
    fun cancel() { job?.cancel() }
    fun importFiles(uris: List<Uri>) = work {
        val files = uris.distinct()
        var imported = 0
        for (uri in files) {
            currentCoroutineContext().ensureActive()
            try {
                container.music.importDocument(uri)
                imported++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A missing or unreadable document should not prevent importing the rest.
            }
        }
        message.value = "已导入 $imported 首歌曲" + if (imported == files.size) "" else
            "，${files.size - imported} 个文件失败，请检查格式和读取权限"
    }
    fun importFolder(uri: Uri) = work {
        val count = container.music.importDirectory(uri) { message.value = "已索引 $it 首歌曲" }
        message.value = "目录导入完成，共 $count 首歌曲"
    }
    fun loadSources() = work {
        container.accountScopesReady.await()
        val result = mutableListOf<MusicSource>()
        var failed = 0
        for (session in container.sessionStore.loadAll()) {
            try {
                for (library in container.embyRepository.libraries(session).filter { it.collectionType.equals("music", true) }) {
                    result += MusicSource(session.providerId, library.id, "${session.userName} · ${library.name}")
                }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { failed++ }
        }
        if (failed > 0) message.value = "$failed 个 Emby 账号暂时无法读取，其他来源仍可使用"
        container.catalogs.musicProviders().forEach { provider -> result += MusicSource(provider.descriptor.id, "songs", provider.descriptor.name) }
        sources.value = result
        if (result.isEmpty()) message.value = "请先在来源中连接 Emby、Jellyfin 或 OpenSubsonic 音乐库"
    }
    fun refresh(source: MusicSource) = work {
        val provider = container.providerRegistry.provider(source.providerId) ?: container.catalogs.musicProviders().firstOrNull { it.descriptor.id == source.providerId } ?: error("来源已断开，请重新连接")
        val scopeId = scopedContentId(source.providerId, source.parentId)
        val generation = UUID.randomUUID().toString()
        val snapshots = container.music.snapshots
        snapshots.begin(scopeId, generation)
        try {
            ResourceScheduler.process.run(ResourcePriority.INDEX) {
                var token: String? = null
                val visited = mutableSetOf<String?>()
                val ids = mutableSetOf<String>()
                var expected: Int? = null
                do {
                    currentCoroutineContext().ensureActive()
                    check(container.backgroundResourcesAllowed()) { "后台索引已暂停，请检查网络和设备状态" }
                    check(visited.add(token)) { "来源重复返回相同分页，旧目录已保留" }
                    val page = provider.browse(ProviderBrowseRequest(MediaKey(source.providerId, source.parentId), type = "Audio", pageToken = token, pageSize = 200))
                    check(!page.cached) { "当前显示离线目录，本次刷新未完成，已保留旧记录" }
                    check(page.items.isNotEmpty()) { "来源返回空页，未删除旧目录" }
                    expected = page.totalCount ?: expected
                    val assets = page.items.map { container.music.importRemote(it, collected = false).id }
                    snapshots.append(scopeId, generation, assets)
                    ids += assets
                    token = page.nextPageToken
                    message.value = "已索引 ${ids.size} 首歌曲"
                } while (token != null)
                check(expected == null || ids.size == expected) { "目录分页未完整返回，旧记录已保留" }
                snapshots.finish(scopeId, generation, System.currentTimeMillis(), true)
                sources.value = emptyList()
                message.value = "音乐库索引完成，共 ${ids.size} 首歌曲"
            }
        } catch (e: Exception) {
            withContext(NonCancellable) { snapshots.finish(scopeId, generation, System.currentTimeMillis(), false, "目录可能过期，已保留本机快照") }
            throw e
        }
    }
    fun favorite(row: MusicRow) = work {
        val favorite = !row.asset.favorite
        container.library.dao.favorite(row.asset.id, favorite)
        container.sessionStore.loadAll().firstOrNull { it.providerId == row.asset.providerId }?.let {
            container.embyRepository.setFavorite(it, row.asset.itemId, favorite)
        }
    }
    fun playlist(title: String) = work { dao.putPlaylist(newMusicPlaylist(title)) }
}

internal fun newMusicPlaylist(title: String): MusicPlaylistEntity {
    require(title.isNotBlank())
    return MusicPlaylistEntity(UUID.randomUUID().toString(), title.trim().take(120), System.currentTimeMillis())
}

package com.shadow.media

import androidx.compose.runtime.*
import com.shadow.media.model.UnifiedMediaItem
import kotlinx.coroutines.*

internal data class MdcWorkQuery(val text: String, val filters: MdcFilters) {
    fun request(cursor: String? = null) = filters.request(text, cursor)
}

internal data class MdcPeopleQuery(val text: String, val sort: String = "works")

/** Keep the current connection's pages while the player replaces the catalog composable.
 * Never put artwork, credentials or potentially thousands of rows into saved instance state. */
internal class MdcBrowseSession(private val scope: CoroutineScope) {
    private var connection: String? = null
    private var catalog: MdcCatalogState? = null

    fun forConnection(id: String?, initialError: String?): MdcCatalogState {
        if (id == connection) catalog?.let { return it }
        connection = id
        return MdcCatalogState(scope, initialError).also { catalog = it }
    }
}

@Stable
internal class MdcCatalogState(val scope: CoroutineScope, initialError: String?) {
    private var playlistOwner: String? = null
    private var shelf = MdcPlaylistShelf()
    fun playlistShelfFor(owner: String?): MdcPlaylistShelf {
        if (owner != playlistOwner) {
            shelf = MdcPlaylistShelf()
            playlistOwner = owner
        }
        return shelf
    }
    var people by mutableStateOf(emptyList<MdcPerson>())
    var actorProfile by mutableStateOf<org.json.JSONObject?>(null)
    var total by mutableIntStateOf(0)
    var facetData by mutableStateOf(org.json.JSONObject())
    var rows by mutableStateOf(emptyList<UnifiedMediaItem>())
    var detail by mutableStateOf<UnifiedMediaItem?>(null)
    var cursor by mutableStateOf<String?>(null)
    var error by mutableStateOf(initialError)
    var busy by mutableStateOf(false)
    var job: Job? = null
    var facetJob: Job? = null
    var actorJob: Job? = null
    var facetError by mutableStateOf<String?>(null)
    var actorError by mutableStateOf<String?>(null)
    var loadedQuery by mutableStateOf<MdcWorkQuery?>(null)
    var loadedFacets by mutableStateOf<MdcWorkQuery?>(null)
    var failedCursor by mutableStateOf<String?>(null)
    var loadedPeople by mutableStateOf<MdcPeopleQuery?>(null)
    var peopleCursor by mutableStateOf<String?>(null)
    var peopleError by mutableStateOf<String?>(null)
    var peopleBusy by mutableStateOf(false)
    var peopleGeneration by mutableIntStateOf(0)
    var peoplePageJob: Job? = null

    fun close() {
        job?.cancel()
        facetJob?.cancel()
        actorJob?.cancel()
        peoplePageJob?.cancel()
    }

    /** True only when the original result order was extended without a cursor reset. */
    suspend fun loadWorks(p: MdcMediaProvider, query: MdcWorkQuery, next: String? = null): Boolean {
        if (next != null && (loadedQuery != query || next != cursor)) return false
        if (loadedQuery != query) {
            rows = emptyList()
            cursor = null
            total = 0
            loadedQuery = null
        }
        failedCursor = null
        var append = next != null
        try {
            val (page, count) = try {
                p.catalog(query.request(next))
            } catch (_: MdcStaleCursorException) {
                append = false
                cursor = null
                p.catalog(query.request())
            }
            currentCoroutineContext().ensureActive()
            rows = (if (append) rows + page.items else page.items).distinctBy { it.key }
            loadedQuery = query
            cursor = page.nextPageToken
            total = count
            return append
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            failedCursor = next.takeIf { append }
            throw e
        }
    }

    fun loadFacets(p: MdcMediaProvider, query: MdcWorkQuery) {
        facetJob?.cancel()
        facetError = null
        facetJob = scope.launch {
            try {
                val result = p.facets(query.request())
                ensureActive()
                facetData = result
                loadedFacets = query
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { facetError = e.message ?: "筛选统计暂不可用" }
        }
    }

    fun loadActor(p: MdcMediaProvider, id: String) {
        actorJob?.cancel()
        actorError = null
        actorProfile = null
        if (id.isBlank()) return
        actorJob = scope.launch {
            try {
                val result = p.person(id)
                ensureActive()
                actorProfile = result
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { actorError = e.message ?: "演员资料暂不可用" }
        }
    }

    fun loadPeople(p: MdcMediaProvider, query: MdcPeopleQuery, next: String? = null, debounce: Boolean = false) {
        if (next != null && (loadedPeople != query || next != peopleCursor)) return
        peoplePageJob?.cancel()
        val generation = ++peopleGeneration
        if (query != loadedPeople) {
            people = emptyList()
            peopleCursor = null
            loadedPeople = null
        }
        peopleBusy = true
        peopleError = null
        peoplePageJob = scope.launch {
            try {
                if (debounce) delay(300)
                var append = next != null
                val page = try {
                    p.peoplePage(query.text, next, query.sort)
                } catch (_: MdcStaleCursorException) {
                    append = false
                    peopleCursor = null
                    p.peoplePage(query.text, sort = query.sort)
                }
                ensureActive()
                if (generation != peopleGeneration) return@launch
                people = (if (append) people + page.items else page.items).distinctBy { it.id }
                loadedPeople = query
                peopleCursor = page.next
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (generation == peopleGeneration) peopleError = e.message ?: "演员目录读取失败" }
            finally { if (generation == peopleGeneration) peopleBusy = false }
        }
    }
}

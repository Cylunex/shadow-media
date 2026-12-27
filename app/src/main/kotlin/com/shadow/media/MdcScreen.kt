@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.shadow.media

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.core.content.edit
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.AsyncImage
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.shadow.media.library.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@Composable
internal fun MdcScreen(viewModel: MainViewModel, session: MdcBrowseSession) {
    val context = LocalContext.current.applicationContext
    val store = remember { CatalogConnectionStore(context, "mdc_connections", "shadow_mdc_v1") }
    val stored = remember { runCatching { store.load() } }
    val connections = remember { mutableStateOf(stored.getOrDefault(emptyList())) }
    val selection = rememberSaveable { mutableStateOf<String?>(null) }
    val catalog = remember(session, selection.value) {
        session.forConnection(selection.value, stored.exceptionOrNull()?.message)
    }
    DisposableEffect(catalog) { onDispose(catalog::close) }
    catalog.Browse(viewModel, store, connections, selection)
}

@Composable
private fun MdcCatalogState.Browse(
    viewModel: MainViewModel, store: CatalogConnectionStore,
    connectionState: MutableState<List<CatalogConnection>>, selectedState: MutableState<String?>,
) {
    var connections by connectionState
    var selected by selectedState
    var workId by rememberSaveable(selected) { mutableStateOf<String?>(null) }
    var selection by rememberSaveable(selected) { mutableStateOf(MdcFilters()) }
    var query by rememberSaveable(selected) { mutableStateOf("") }
    var actorQuery by rememberSaveable(selected) { mutableStateOf("") }
    var actorSort by rememberSaveable(selected) { mutableStateOf("works") }
    var mode by rememberSaveable(selected) { mutableStateOf("works") }
    var selectedPlaylist by rememberSaveable(selected) { mutableStateOf("") }
    var directoryText by rememberSaveable(selected) { mutableStateOf("") }
    var memberText by rememberSaveable(selected, selectedPlaylist) { mutableStateOf("") }
    var saveRules by remember(selected) { mutableStateOf<MdcWorkQuery?>(null) }
    var expandedFilters by rememberSaveable(selected) { mutableStateOf(false) }
    val context = LocalContext.current.applicationContext
    val preferences = remember(context) { context.getSharedPreferences("mdc_display", 0) }
    var listLayout by rememberSaveable { mutableStateOf(preferences.getBoolean("list_layout", false)) }
    val search = MdcWorkQuery(query.trim(), selection)
    val personSearch = MdcPeopleQuery(actorQuery.trim(), actorSort)
    var editingConnection by remember { mutableStateOf<CatalogConnection?>(null) }
    var editor by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var preferenceSpace by remember { mutableStateOf("") }
    var includeInSearch by remember { mutableStateOf(false) }
    var allowHttp by remember { mutableStateOf(false) }
    val connection = connections.singleOrNull { it.id == selected }
    val revision by viewModel.mdcRevision.collectAsState()
    LaunchedEffect(revision, connection) {
        if (connection != null && viewModel.artworkProvider("mdc:" + connection.id)?.connection != connection) {
            connections = viewModel.knownMdcConnections().connections
            selected = null
        }
    }
    val provider = remember(connection) { connection?.let(viewModel::mdcProvider) }
    val shared = connection?.takeIf { it.isSharedMdc() }
    val spaceKey = shared?.let { "playlist_space:${it.id}:${it.username}" }
    var space by remember(spaceKey) { mutableStateOf(spaceKey?.let { preferences.getString(it, "") }.orEmpty()) }
    val playlistProvider = remember(provider, space) { provider?.forPlaylistSpace(space) }
    val playlistShelf = remember(playlistProvider) {
        if (playlistProvider == null) MdcPlaylistShelf() else playlistShelfFor(playlistProvider.connection.username)
    }
    val tvbox = remember(provider) { provider?.let(::MdcTvBoxProvider) }
    var showQueue by rememberSaveable(selected) { mutableStateOf(false) }
    var showTvBox by rememberSaveable { mutableStateOf(false) }
    var features by remember(tvbox) { mutableStateOf<Set<String>?>(null) }
    var featureAttempt by remember(tvbox) { mutableIntStateOf(0) }
    var featureFailure by remember(tvbox) { mutableStateOf(false) }
    LaunchedEffect(tvbox, featureAttempt) {
        if (tvbox != null) {
            featureFailure = false
            try { features = tvbox.features() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { featureFailure = true }
        }
    }
    val supportsTvBox = "tvbox_v1" in features.orEmpty()
    val modernLists = "playlist_pages_v1" in features.orEmpty()
    val worksScroll = key(selected) { rememberLazyGridState() }
    val peopleScroll = key(selected) { rememberLazyGridState() }
    val actorScroll = key(selected, selection.actor) { rememberLazyGridState() }
    val playlistsScroll = key(selected) { rememberLazyGridState() }
    val membersScroll = key(selected, selectedPlaylist) { rememberLazyGridState() }
    val detailScroll = key(selected, workId) { rememberLazyGridState() }
    val libraryScroll = when {
        mode == "actors" -> peopleScroll
        mode == "playlists" -> if (selectedPlaylist.isBlank()) playlistsScroll else membersScroll
        selection.actor.isNotBlank() -> actorScroll
        else -> worksScroll
    }
    val supportsQueue = "queue_v1" in features.orEmpty()
    if (showQueue && supportsQueue && provider != null) {
        MdcQueueScreen(provider, workId, onBack = { showQueue = false }) { entry, success, elapsed ->
            viewModel.queueLineResult(provider, entry, success, elapsed)
        }
        return
    }
    if (showTvBox && tvbox != null) {
        MdcTvBoxScreen(tvbox, viewModel, onBack = { showTvBox = false })
        return
    }
    val loader = rememberMdcImageLoader(provider)
    var discoveryAttempt by remember { mutableIntStateOf(0) }
    var discoveryError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(discoveryAttempt) {
        try {
            val discovery = viewModel.discoverMdcConnections(force = discoveryAttempt > 0)
            connections = discovery.connections
            discoveryError = discovery.failedAccounts.takeIf { it.isNotEmpty() }?.joinToString(prefix = "未能连接：")
        }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { discoveryError = e.message ?: "服务发现失败" }
    }

    fun load(next: String? = null) {
        val previous = job
        previous?.cancel()
        val p = provider ?: return
        val requestedWork = workId
        val requestedMode = mode
        job = scope.launch {
            previous?.join()
            busy = true; error = null
            try {
                if (requestedWork != null) {
                    val work = p.detail(com.shadow.media.model.MediaKey(p.descriptor.id, requestedWork)).item
                    ensureActive()
                    val cards = if (requestedMode == "playlists") playlistShelf.page?.rows.orEmpty() else rows
                    val card = cards.firstOrNull { it.key == work.key }
                    detail = work.copy(year = work.year ?: card?.year, rating = work.rating ?: card?.rating,
                        ratingMax = if (work.rating == null) card?.ratingMax else work.ratingMax)
                } else if (requestedMode == "works") loadWorks(p, search, next)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "片库请求失败" }
            finally { busy = false }
        }
    }
    LaunchedEffect(provider, mode, personSearch) {
        peoplePageJob?.cancel()
        if (mode != "actors" || provider == null || loadedPeople == personSearch) return@LaunchedEffect
        loadPeople(provider, personSearch, debounce = personSearch.text.isNotEmpty())
    }
    LaunchedEffect(provider, mode, workId, search, selectedPlaylist) {
        if (provider == null) return@LaunchedEffect
        job?.cancel()
        error = null
        when {
            workId != null -> load()
            mode == "works" && loadedQuery != search -> {
                if (search.text.isNotBlank() && search.text != loadedQuery?.text) delay(300)
                if (loadedQuery != search && job?.isActive != true) load()
            }
        }
    }
    LaunchedEffect(provider, mode, selection.actor) {
        if (provider != null) loadActor(provider, if (mode == "works") selection.actor else "")
    }
    LaunchedEffect(provider, mode, search, expandedFilters, workId) {
        facetJob?.cancel()
        if (provider == null || mode != "works" || !expandedFilters || workId != null || loadedFacets == search) return@LaunchedEffect
        if (search.text.isNotBlank() && loadedFacets?.text != search.text) delay(300)
        loadFacets(provider, search)
    }
    LaunchedEffect(provider, mode, workId, search, personSearch, cursor, peopleCursor) {
        if (provider == null || workId != null) return@LaunchedEffect
        val next = when (mode) {
            "works" -> cursor?.takeIf { loadedQuery == search }
            "actors" -> peopleCursor?.takeIf { loadedPeople == personSearch }
            else -> null
        } ?: return@LaunchedEffect
        snapshotFlow {
            val info = libraryScroll.layoutInfo
            val count = if (mode == "actors") people.size else rows.size
            libraryScroll.firstVisibleItemIndex > 0 && info.totalItemsCount > count &&
                (info.visibleItemsInfo.lastOrNull()?.index ?: -1) >= info.totalItemsCount - 5
        }.first { it }
        if (mode == "actors" && !peopleBusy && peopleError == null) loadPeople(provider, personSearch, next)
        if (mode == "works" && !busy && error == null) load(next)
    }
    fun leaveActor() {
        if (selection.actor.isBlank()) return
        selection = MdcFilters()
        expandedFilters = false
        query = ""
    }
    fun back() {
        job?.cancel()
        when {
            workId != null -> { workId = null; detail = null }
            mode == "playlists" && selectedPlaylist.isNotBlank() -> selectedPlaylist = ""
            mode == "works" && selection.actor.isNotBlank() -> { mode = "actors"; leaveActor() }
            mode != "works" -> mode = "works"
            selected != null -> selected = null
            else -> viewModel.back()
        }
    }
    BackHandler { back() }
    if (playlistProvider != null) saveRules?.let { rules ->
        MdcNewPlaylistDialog(playlistProvider, rules = rules, dismiss = { saveRules = null }) { saved ->
            saveRules = null
            playlistShelf.invalidate(saved.id)
            android.widget.Toast.makeText(context, "已保存到我的片单 · ${saved.name}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    val layoutToggle = mode == "works" || mode == "playlists" && selectedPlaylist.isNotBlank() && modernLists
    val detailList = if (mode == "playlists") MdcListQuery(selectedPlaylist,
        if (modernLists) memberText.trim() else "", modernLists) else null
    val window = remember(provider, workId, search, loadedQuery, rows, total, cursor, detailList, playlistShelf.page) {
        val id = workId ?: return@remember null
        val key = com.shadow.media.model.MediaKey(provider?.descriptor?.id ?: return@remember null, id)
        workWindow(key, search, playlistShelf, detailList)
    }
    fun showWork(source: MdcWorkWindow, index: Int) {
        if (workId != source.current.itemId) return
        val target = source.items.getOrNull(index) ?: return
        detail = null
        error = null
        workId = target.key.itemId
        // The library and playlist grids each have one full-width header before the works.
        libraryScroll.requestScrollToItem(index + 1)
    }
    fun nextPage(source: MdcWorkWindow) {
        val p = (if (detailList == null) provider else playlistProvider) ?: return
        if (busy || job?.isActive == true || workId != source.current.itemId) return
        job = scope.launch {
            busy = true
            error = null
            try {
                val updated = extendWorkWindow(p, source, search, playlistShelf, detailList)
                ensureActive()
                if (updated == null) {
                    libraryScroll.requestScrollToItem(0)
                    error = "列表已变更，请返回查看"
                } else if (updated.index < updated.items.lastIndex) showWork(updated, updated.index + 1)
                else error = if (updated.more) "本页没有新作品，可继续查看下一页" else "已是最后一部作品"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "下一页读取失败，请重试下一部" }
            finally { busy = false }
        }
    }
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        TopAppBar(title = {
            if (window != null && (window.items.size > 1 || window.more)) {
                MdcWorkNavigation(window, loader, busy, more = { nextPage(window) }) { showWork(window, it) }
            } else Text(detail?.title ?: connection?.takeUnless { it.isSharedMdc() }?.name ?: "Shadow MDC",
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        },
            navigationIcon = { TextButton(onClick = ::back) { Text("返回") } },
            actions = { if (connection == null) TextButton(onClick = {
                editingConnection = null; name = ""; url = ""; preferenceSpace = ""; includeInSearch = false; allowHttp = false; editor = true
            }) { Text("添加来源") }
            else if (layoutToggle && workId == null) TextButton(onClick = {
                listLayout = !listLayout
                preferences.edit { putBoolean("list_layout", listLayout) }
            }) { Text(if (listLayout) "海报视图" else "列表视图") } })
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (featureFailure) TextButton(onClick = { featureAttempt++ }) { Text("片库功能读取失败，重试") }
        error?.let { Text(it, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error) }
        if (connection != null && workId == null) {
            LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item { FilterChip(mode == "works" && selection.actor.isBlank(), {
                    leaveActor()
                    mode = "works"
                }, { Text("作品库") }) }
                item { FilterChip(mode == "actors" || mode == "works" && selection.actor.isNotBlank(),
                    { leaveActor(); mode = "actors" }, { Text("演员库") }) }
                item { FilterChip(mode == "playlists", { leaveActor(); selectedPlaylist = ""; mode = "playlists" }, { Text("我的片单") }) }
                if (supportsQueue) item { TextButton(onClick = { showQueue = true }) { Text("混刷") } }
                if (supportsTvBox) item { TextButton(onClick = { showTvBox = true }) { Text("TVBox") } }
            }
        }
        val list = mode == "works" && listLayout && connection != null && workId == null
        if (mode == "playlists" && playlistProvider != null && workId == null) {
            if (features == null) {
                if (!featureFailure) LinearProgressIndicator(Modifier.fillMaxWidth())
            } else key(playlistShelf) { MdcPlaylistPanel(playlistProvider, playlistShelf, modernLists, selectedPlaylist,
                if (selectedPlaylist.isBlank()) directoryText else memberText,
                changeText = { if (selectedPlaylist.isBlank()) directoryText = it else memberText = it },
                select = { selectedPlaylist = it }, scroll = libraryScroll, loader = loader, list = listLayout,
                spaceAction = {
                    if (spaceKey != null) MdcPlaylistSpace(space) { next ->
                        preferences.edit { if (next.isEmpty()) remove(spaceKey) else putString(spaceKey, next) }
                        directoryText = ""
                        space = next
                        scope.launch { playlistsScroll.scrollToItem(0) }
                    }
                },
                open = { detail = null; workId = it })
            }
        } else LazyVerticalGrid(if (list) GridCells.Fixed(1) else GridCells.Adaptive(136.dp), state = if (workId == null) libraryScroll else detailScroll, contentPadding = PaddingValues(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (connection == null) {
                discoveryError?.let { message -> item(span = { GridItemSpan(maxLineSpan) }) {
                    TextButton(onClick = { discoveryAttempt++ }) { Text("$message · 重试") }
                } }
                item(span = { GridItemSpan(maxLineSpan) }) { Text("我的服务共用统一账号。已登录 Novel 后，MDC 自动连接，无需再次认证。") }
                items(connections, key = { it.id }) { c -> Card {
                    TextButton(onClick = { selected = c.id }) { Text(c.name) }
                    if (c.isSharedMdc()) Text("已共用统一账号", Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    else {
                    TextButton(onClick = {
                        editingConnection = c; name = c.name; url = c.url
                        preferenceSpace = c.username; allowHttp = c.allowHttp; includeInSearch = c.includeInSearch; editor = true
                    }) { Text("编辑连接") }
                    TextButton(onClick = {
                        try {
                            store.remove(c.id)
                            connections = connections.filter { it.isSharedMdc() } + store.load()
                            viewModel.refreshProviderConnections()
                        } catch (e: IllegalStateException) { error = e.message }
                    }) { Text("移除连接") }
                    }
                } }
            } else if (workId != null) {
                val work = detail
                if (work != null && provider != null) {
                    if (supportsQueue) item(span = { GridItemSpan(maxLineSpan) }) {
                        OutlinedButton(onClick = { showQueue = true }) { Text("播放与切换来源") }
                    }
                    item(key = work.key.stableId, span = { GridItemSpan(maxLineSpan) }) {
                        MdcWorkDetail(viewModel, provider, work, loader, playlistAction = {
                            if (modernLists && playlistProvider != null) MdcPlaylistAction(playlistProvider, work.key.itemId, playlistShelf)
                        }) { filters ->
                            selection = filters
                            query = ""
                            mode = "works"
                            workId = null
                            detail = null
                        }
                    }
                } else if (!busy && error != null) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        OutlinedButton(onClick = { load() }) { Text("重试作品详情") }
                    }
                }
            } else if (provider != null) {
                item(key = "mdc-header-" + mode, span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.fillMaxWidth()) {
                        when (mode) {
                            "actors" -> {
                                MdcSearchField(actorQuery, "搜索演员姓名或别名", { actorQuery = it }) {
                                    loadPeople(provider, personSearch)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    FilterChip(actorSort == "works", { actorSort = "works" }, { Text("库内作品数") })
                                    FilterChip(actorSort == "name", { actorSort = "name" }, { Text("姓名") })
                                    Text("已显示 ${people.size} 位", style = MaterialTheme.typography.labelLarge)
                                }
                                if (peopleBusy && people.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                                if (people.isEmpty() && !peopleBusy && peopleError == null && loadedPeople == personSearch) {
                                    Text("没有匹配的演员，试试姓名或别名")
                                }
                            }
                            else -> {
                                if (selection.actor.isNotBlank()) {
                                    val profile = actorProfile?.takeIf { it.optString("id") == selection.actor }
                                    when {
                                        profile != null -> {
                                            val portrait = people.find { it.id == selection.actor }?.imageUrl ?: provider.portrait(profile)
                                            MdcActorHeader(profile, portrait, loader, selection) { selection = it }
                                        }
                                        actorError != null -> TextButton(onClick = { loadActor(provider, selection.actor) }) {
                                            Text("演员资料暂不可用 · 重试")
                                        }
                                        else -> Text("正在读取演员资料…")
                                    }
                                }
                                MdcSearchField(query, "片名、番号、演员、片商", { query = it }) { load() }
                                MdcWorkControls(selection, facetData, rows.size, total, expandedFilters,
                                    toggle = { expandedFilters = !expandedFilters }, change = { selection = it },
                                    clear = { selection = MdcFilters(); query = "" },
                                    save = if (modernLists && (expandedFilters || search.text.isNotEmpty() ||
                                            selection != MdcFilters())) ({ saveRules = search }) else null)
                                if (expandedFilters) {
                                    when {
                                        facetError != null -> TextButton(onClick = { loadFacets(provider, search) }) { Text("筛选统计暂不可用 · 重试") }
                                        loadedFacets != search -> LinearProgressIndicator(Modifier.fillMaxWidth())
                                    }
                                    MdcAdvancedFilters(provider, selection, facetData) { selection = it }
                                    OutlinedButton(modifier = Modifier.fillMaxWidth(), onClick = {
                                        expandedFilters = false
                                        scope.launch { libraryScroll.scrollToItem(0) }
                                    }) { Text("收起筛选 · 查看作品") }
                                }
                                if (loadedQuery == search && rows.isEmpty() && !busy && error == null) {
                                    Text("没有匹配的作品，试试其他关键词或筛选条件")
                                    TextButton(onClick = { selection = MdcFilters(); query = "" }) { Text("清除条件") }
                                }
                            }
                        }
                    }
                }
                when (mode) {
                    "actors" -> {
                        items(people, key = { "actor:" + it.id }) { person ->
                            MdcActorCard(person, loader) {
                                selection = MdcFilters(actor = person.id, actorName = person.name)
                                mode = "works"; query = ""; expandedFilters = false
                            }
                        }
                        if (peopleCursor != null || peopleError != null || peopleBusy && people.isNotEmpty()) {
                            item(span = { GridItemSpan(maxLineSpan) }) {
                                if (peopleBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                                else OutlinedButton(onClick = { loadPeople(provider, personSearch, peopleCursor) }) {
                                    Text(if (peopleError == null) "加载更多演员" else "重试演员目录")
                                }
                            }
                        }
                    }
                    else -> {
                        items(rows, key = { it.key.stableId }) { item ->
                            MdcCatalogCard(item, loader, list) { detail = null; workId = item.key.itemId }
                        }
                        if (cursor != null || error != null) item(span = { GridItemSpan(maxLineSpan) }) {
                            OutlinedButton(enabled = !busy && (loadedQuery == search || error != null),
                                onClick = { load(if (error != null) failedCursor else cursor) }) {
                                Text(if (error == null) "加载下一页" else "重试作品")
                            }
                        }
                    }
                }
            }
        }
    }
    if (editor) {
        val token = remember(editingConnection) { TextFieldState(editingConnection?.token.orEmpty()) }
        AlertDialog(onDismissRequest = { if (!busy) editor = false }, title = { Text(if (editingConnection == null) "添加 MDC" else "编辑 MDC") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                OutlinedTextField(name, { name = it }, label = { Text("名称") })
                OutlinedTextField(url, { url = it }, label = { Text("服务地址") }, singleLine = true)
                OutlinedTextField(preferenceSpace, { preferenceSpace = it }, label = { Text("片单标识（可从 Web 片单页复制）") }, singleLine = true)
                CredentialField(token, "移动端访问令牌", enabled = !busy)
                Row { Checkbox(includeInSearch, { includeInSearch = it }); Text("加入聚合搜索") }
                Row { Checkbox(allowHttp, { allowHttp = it }); Text("允许 HTTP 明文连接") }
            } }, confirmButton = { TextButton(enabled = !busy, onClick = {
                job = scope.launch {
                    busy = true; error = null
                    try {
                        require(name.isNotBlank() && token.text.isNotBlank()) { "请填写名称和访问令牌" }
                        require(preferenceSpace.isBlank() || preferenceSpace.matches(Regex("[A-Za-z0-9_-]{1,100}"))) {
                            "片单标识请使用 Web 页面提供的标识"
                        }
                        val c = CatalogConnection(id = editingConnection?.id ?: java.util.UUID.randomUUID().toString(),
                            name = name.trim(), kind = CatalogKind.OPDS, url = url.trim(), username = preferenceSpace.trim(), token = token.text.toString().trim(), allowHttp = allowHttp, includeInSearch = includeInSearch)
                        viewModel.mdcProvider(c).checkConnection()
                        ensureActive()
                        val saved = store.replace(editingConnection, c)
                        connections = connections.filter { it.isSharedMdc() } + store.load(); editor = false; selected = saved.id
                        viewModel.refreshProviderConnections()
                        name = ""; url = ""; preferenceSpace = ""
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { error = e.message }
                    finally { busy = false }
                }
            }) { Text("连接") } }, dismissButton = { TextButton(enabled = !busy, onClick = { editor = false }) { Text("取消") } })
    }
}

@Composable
internal fun MdcArtwork(url: String?, description: String, loader: MdcImageLoader, modifier: Modifier,
    unavailable: String = "暂无封面") {
    var failed by remember(url, loader) { mutableStateOf(url.isNullOrBlank()) }
    Box(modifier, contentAlignment = Alignment.Center) {
        val context = LocalContext.current
        val request = remember(url, loader) {
            val key = "${loader.connectionId}:$url"
            coil3.request.ImageRequest.Builder(context).data(url).memoryCacheKey(key).diskCacheKey(key).build()
        }
        AsyncImage(request, description, imageLoader = loader.images, modifier = Modifier.fillMaxSize(),
            onSuccess = { failed = false }, onError = { failed = true })
        if (failed) Text(unavailable, color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall)
    }
}


internal data class MdcImageLoader(val connectionId: String, val images: ImageLoader)

@Composable
internal fun rememberMdcImageLoader(provider: MdcMediaProvider?): MdcImageLoader? {
    val context = LocalContext.current.applicationContext
    val loader = remember(provider) {
        provider?.let {
            MdcImageLoader(it.connection.id, ImageLoader.Builder(context)
                .components { add(OkHttpNetworkFetcherFactory(callFactory = { it.imageClient })) }.build())
        }
    }
    DisposableEffect(loader) { onDispose { loader?.images?.shutdown() } }
    return loader
}

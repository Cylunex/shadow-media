@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package com.shadow.media

import androidx.core.content.edit
import androidx.core.net.toUri
import android.content.Intent
import androidx.compose.foundation.combinedClickable
import android.content.res.Configuration
import com.shadow.media.library.LibraryResources
import com.shadow.media.network.ResourceScheduler
import com.shadow.media.network.ResourcePriority
import com.shadow.media.audio.embeddedLyrics
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.FormatListBulleted
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import com.shadow.media.library.CatalogKind
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import coil3.compose.AsyncImage
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject
import com.shadow.media.audio.*
import com.shadow.media.model.isAudio
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.compose.itemKey
import com.shadow.media.database.*
import com.shadow.media.library.LibraryRepository
import com.shadow.media.reading.ComicActivity
import com.shadow.media.reading.ReaderActivity

@Composable fun ShadowMediaRoot(viewModel: MainViewModel, container: AppContainer) {
    ObserveDeviceHandoff(container.deviceHandoff, viewModel)
    val state by viewModel.state.collectAsStateWithLifecycle()
    val lanGranted = localNetworkGranted()
    LaunchedEffect(lanGranted, state.waitingForLan) {
        if (lanGranted && state.waitingForLan) viewModel.resumeLocalSession()
    }
    LaunchedEffect(state.screen) { if (state.screen != Screen.EXTERNAL_PLAYER) container.videoQueue.deactivate() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pendingSync by container.library.dao.pendingCount().collectAsStateWithLifecycle(0)
    val progressError by com.shadow.media.library.ProgressWriter.error.collectAsStateWithLifecycle()
    val navigationPreferences = remember { context.getSharedPreferences("media_navigation", 0) }
    var moduleKey by rememberSaveable { mutableStateOf(navigationPreferences.getString("module", MediaModule.VIDEO.name)) }
    val module = MediaModule.restore(moduleKey)
    var destinationKey by rememberSaveable(module.name) { mutableStateOf(navigationPreferences.getString("tab:${module.name}", null)) }
    val destination = module.destination(destinationKey)
    LaunchedEffect(module, destination, state.screen) {
        if (state.screen in setOf(Screen.HOME, Screen.SOURCES) &&
            (module == MediaModule.LIVE || destination == MediaDestination.VIDEO_SOURCES)) viewModel.refreshExternalSources()
    }
    val pageStates = rememberSaveableStateHolder()
    var novelAccountScreen by rememberSaveable { mutableStateOf(false) }
    var continueModule by rememberSaveable { mutableStateOf<MediaModule?>(null) }
    var showContinue by remember(module) { mutableStateOf(navigationPreferences.getBoolean("continue:${module.name}", true)) }
    var generalSettings by rememberSaveable { mutableStateOf(false) }
    var localShelf by rememberSaveable { mutableStateOf(false) }
    var audioExpanded by rememberSaveable { mutableStateOf(false) }
    var controller by remember { mutableStateOf<MediaController?>(null) }
    val audioState = rememberAudioUi(controller, visible = false)
    val queueError by AudioQueueStatus.persistenceError.collectAsStateWithLifecycle()
    val queueMessage by AudioQueueStatus.recoveryMessage.collectAsStateWithLifecycle()
    var message by remember { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf<String?>(null) }
    var importJob by remember { mutableStateOf<Job?>(null) }
    fun startImport(block: suspend CoroutineScope.() -> Unit) {
        val previous = importJob
        previous?.cancel()
        importJob = scope.launch {
            previous?.join() // Old cleanup must finish before the next task owns the dialog/files.
            block()
        }
    }
    var localVideoScreen by rememberSaveable { mutableStateOf(false) }
    var localLinkUri by rememberSaveable { mutableStateOf<String?>(null) }
    val localLink = remember(localLinkUri) { localLinkUri?.let { it.toUri().localMediaLink() } }
    var continueScreen by rememberSaveable { mutableStateOf(false) }
    var workAsset by remember { mutableStateOf<LibraryAssetEntity?>(null) }
    var offlineScreen by rememberSaveable { mutableStateOf(false) }
    var catalogScreen by rememberSaveable { mutableStateOf(false) }
    var allCatalogs by rememberSaveable { mutableStateOf(false) }
    val playerScreen = state.screen in setOf(Screen.PLAYER, Screen.EXTERNAL_PLAYER)
    val inMdc = state.screen == Screen.MDC ||
        state.screen == Screen.PLAYER && state.playerReturnScreen == Screen.MDC ||
        state.screen == Screen.EXTERNAL_PLAYER && state.externalPlayerReturnScreen == Screen.MDC
    val mdcSession = remember(module, inMdc) { MdcBrowseSession(scope) }
    val television = LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK == Configuration.UI_MODE_TYPE_TELEVISION
    DisposableEffect(Unit) {
        val future = AudiobookController.connect(context.applicationContext)
        future.addListener({ runCatching { future.get() }.onSuccess { controller = it } }, ContextCompat.getMainExecutor(context))
        onDispose { MediaController.releaseFuture(future) }
    }
    LaunchedEffect(controller, playerScreen) {
        if (playerScreen) { controller?.pause(); audioExpanded = false }
    }
    LaunchedEffect(queueError, queueMessage) { (queueError ?: queueMessage)?.let { message = it } }
    fun open(item: LibraryAssetEntity) {
        if (item.kind in setOf("MOVIE", "EPISODE")) { viewModel.continueLibraryVideo(item); return }
        if (item.kind in setOf("AUDIOBOOK", "MUSIC", "PODCAST")) {
            val control = controller
            if (control == null) { message = "音频服务正在连接，请稍后重试"; return }
            scope.launch {
                try {
                    AudiobookController.play(control, listOf(item.id), item.id, com.shadow.media.model.AudioMode.valueOf(item.kind))
                    audioExpanded = true
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { message = "无法打开音频，请检查文件授权或重新导入" }
            }
        } else {
            if (item.providerId.startsWith("novel:")) {
                startImport {
                    try {
                        val publication = container.novel.dao.publication(item.id)
                        val connected = runCatching { container.novel.connection(item.providerId) }.getOrNull()
                        val prepared = when {
                            publication == null -> com.shadow.media.library.NovelRepository.Prepared(item, null)
                            connected != null -> container.novel.prepare(connected, publication.workId)
                            else -> requireNotNull(container.novel.resumeCached(publication)) { "本机找不到可读章节，请重新连接并下载" }
                        }
                        context.startActivity(Intent(context, ReaderActivity::class.java).putExtra("assetId", prepared.asset.id).putExtra("novelLocator", prepared.locator))
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) { message = e.message ?: "Novel 图书打开失败" }
                }
                return
            }
            if (item.format == "komga") {
                context.startActivity(Intent(context, ComicActivity::class.java).putExtra("assetId", item.id))
                return
            }
            if (item.localUri.isBlank()) {
                startImport {
                    try {
                        importing = "准备保存到本机，完成后离线阅读"
                        val candidate = com.shadow.media.library.LibraryResources.resolve(item)
                        val saved = container.library.fetchRemote(item, candidate) { read, total -> importing = "已下载 ${read / 1024 / 1024} MiB" + (total?.let { " / ${it / 1024 / 1024} MiB" } ?: "") }
                        ensureActive()
                        val target = if (saved.kind == "COMIC" || saved.format == "pdf") ComicActivity::class.java else ReaderActivity::class.java
                        context.startActivity(Intent(context, target).putExtra("assetId", saved.id))
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { message = "资源获取失败，请检查来源连接、权限和文件格式" }
                    finally { importing = null }
                }
                return
            }
            val target = if (item.kind == "COMIC" || item.format == "pdf") ComicActivity::class.java else ReaderActivity::class.java
            context.startActivity(Intent(context, target).putExtra("assetId", item.id))
        }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            startImport {
                var success = 0; val failed = mutableListOf<String>()
                try {
                    val selected = uris.take(2000)
                    selected.forEachIndexed { index, uri ->
                        importing = "正在导入 ${index + 1} / ${selected.size}"
                        try {
                            container.library.importDocument(uri); success++
                        } catch (e: CancellationException) { throw e }
                        catch (e: Exception) { failed += e.message ?: "文件不受支持" }
                    }
                    message = buildString {
                        append("已导入 $success 个文件")
                        if (failed.isNotEmpty()) append("，${failed.size} 个失败：${failed.first()}")
                        if (uris.size > selected.size) append("，另有 ${uris.size - selected.size} 个超出单次上限，请分批导入")
                    }
                } finally { importing = null }
            }
        }
    }
    val directoryImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            startImport {
                importing = "正在保存漫画目录的离线副本"
                try {
                    container.library.importImageDirectory(uri)
                    message = "漫画目录已导入，原图片未修改"
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { message = e.message ?: "目录导入失败" }
                finally { importing = null }
            }
        }
    }
    fun resetUtility() {
        localLinkUri = null
        localVideoScreen = false; catalogScreen = false; offlineScreen = false; continueScreen = false
        generalSettings = false; localShelf = false; audioExpanded = false; novelAccountScreen = false; continueModule = null; allCatalogs = false
    }
    fun selectModule(value: MediaModule) {
        if (value == module) return
        resetUtility(); moduleKey = value.name
        navigationPreferences.edit { putString("module", value.name) }
        viewModel.showHome()
    }
    fun selectDestination(value: MediaDestination) {
        resetUtility(); destinationKey = value.name
        navigationPreferences.edit { putString("tab:${module.name}", value.name) }
        viewModel.showHome()
    }
    fun resumeRow(row: ContinueRow) {
        val assetId = row.assetId
        if (assetId == null) viewModel.continueLegacy(row) else scope.launch {
            val asset = container.library.dao.asset(assetId)
            if (asset == null) message = "条目已移除" else open(asset)
        }
    }
    LaunchedEffect(container) {
        container.handoffInbox.localIntents.collect {
            resetUtility(); viewModel.showHome(); localLinkUri = it.toString()
        }
    }
    val rootContent = localLink == null && state.screen == Screen.HOME && !audioExpanded && !localVideoScreen &&
        !continueScreen && !offlineScreen && !catalogScreen && !generalSettings && !localShelf && !novelAccountScreen
    val moduleRoot = rootContent && destination != MediaDestination.SETTINGS
    val settingsRoot = rootContent && destination == MediaDestination.SETTINGS
    val resumeCard: @Composable () -> Unit = {
        if (showContinue) HomeContinue(container, state, module, ::resumeRow) { resetUtility(); continueModule = module; continueScreen = true }
    }
    fun returnToModule() { resetUtility(); viewModel.showHome() }
    if (playerScreen) {
        var minimized by remember(state.session, state.screen) { mutableStateOf(false) }
        val small = minimized && (context as? MainActivity)?.inPictureInPicture != true
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 600.dp
            val videoWidth = if (wide) maxWidth * .48f else maxWidth
            val videoHeight = minOf(videoWidth * .5625f, maxHeight * .5f)
            if (small) Box(Modifier.fillMaxSize().then(if (wide) Modifier.padding(end = videoWidth)
                else Modifier.padding(top = videoHeight))) {
                ContinueScreen(container, onBack = { minimized = false },
                    onOpen = { minimized = false; open(it) },
                    onContinue = { row ->
                        minimized = false
                        val entry = state.selectedExternalEntry
                        if (!(entry != null && entry.historyKey.providerId == row.providerId && entry.id == row.itemId ||
                                state.screen == Screen.PLAYER && state.session?.providerId == row.providerId &&
                                state.selectedItem?.id == row.itemId)) resumeRow(row)
                    }, module = MediaModule.VIDEO, state = state)
            }
            // Resizing the same composition preserves the player, its decoder and its history owner.
            Box(if (small) Modifier.align(Alignment.TopEnd).size(videoWidth, videoHeight).clipToBounds() else Modifier.fillMaxSize()) {
                CompositionLocalProvider(LocalMinimizeVideo provides { minimized = true }) {
                    LegacyMediaRoot(viewModel, container, mdcSession)
                }
                if (small) {
                    BackHandler { minimized = false }
                    TextButton(onClick = { minimized = false }, modifier = Modifier.align(Alignment.TopEnd)
                        .statusBarsPadding().background(Color.Black)) { Text("展开", color = Color.White) }
                }
            }
        }
        return
    }
    BackHandler(enabled = audioExpanded) { audioExpanded = false }
    BackHandler(enabled = localShelf || generalSettings) { returnToModule() }
    BackHandler(enabled = settingsRoot) { selectDestination(module.destinations.first()) }
    Scaffold(
        topBar = {
            if (!audioExpanded && state.screen != Screen.MDC && !novelAccountScreen && !(module == MediaModule.NOVEL && destination != MediaDestination.SETTINGS && !localShelf && !generalSettings &&
                    !catalogScreen && !offlineScreen && !continueScreen && !localVideoScreen && localLink == null && state.screen == Screen.HOME)) MediaModuleHeader(
                module, ::selectModule, { selectDestination(MediaDestination.SETTINGS) },
                settingsPage = settingsRoot)

        },
        bottomBar = {
            if (!audioExpanded) Column {
                com.shadow.media.reading.NarrationOrAudioBar(audioState.playing) {
                    if (audioState.id != null) AudioMiniBar(controller, onOpen = { audioExpanded = true }, onToggle = { controller?.let { toggleAudio(it) } })
                }
                if (!television && state.screen != Screen.MDC) MediaModuleNavigation(module, destination, ::selectDestination)
            }
        },
    ) { padding ->
        Row(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
            if (television && !audioExpanded && module.hasBottomNavigation) NavigationRail(containerColor = MaterialTheme.colorScheme.background) {
                module.destinations.forEach { item -> NavigationRailItem(selected = destination == item,
                    onClick = { selectDestination(item) }, icon = { Icon(item.icon, null) }, label = { Text(item.title) }) }
            }
            Column(Modifier.weight(1f)) {
                CastPlaybackBar(container)
                if (state.waitingForLan && !lanGranted && state.screen == Screen.HOME && module == MediaModule.VIDEO) {
                    LocalNetworkRequest(Modifier.padding(horizontal = 20.dp))
                }
                if (moduleRoot && module != MediaModule.NOVEL) resumeCard()
                pageStates.SaveableStateProvider(module.name) {
                when {
                    audioExpanded -> AudioNowPlaying(controller, container.library, onBack = { audioExpanded = false })
                    localLink is LocalMediaLink.Commute -> CommuteScreen(container, state, localLink.minutes,
                        onMinutes = { localLinkUri = "shadowmedia://commute?minutes=$it" }, onBack = ::returnToModule,
                        onPlay = { asset ->
                            val control = controller
                            if (control == null) message = "音频服务正在连接，请稍后重试"
                            else { AudiobookController.playOffline(control, asset); audioExpanded = true }
                        })
                    localLink is LocalMediaLink.Saved -> SavedMediaScreen(container, state, localLink, onMoment = { viewModel.playMoment(it) }, onBack = ::returnToModule)
                    localVideoScreen && !continueScreen -> LocalVideosScreen(container, viewModel, onBack = ::returnToModule, onContinue = { continueModule = MediaModule.VIDEO; continueScreen = true })
                    continueScreen -> ContinueScreen(container, onBack = ::returnToModule, onOpen = ::open, onContinue = ::resumeRow, module = continueModule, state = state)
                    offlineScreen -> OfflineScreen(container, onBack = ::returnToModule, onOpen = { asset ->
                        if (asset.kind in setOf("MOVIE", "EPISODE")) viewModel.playOfflineAsset(asset) else open(asset)
                    })
                    novelAccountScreen -> NovelScreen(container.novel, onBack = ::returnToModule)
                    state.screen != Screen.HOME || destination == MediaDestination.VIDEO_SOURCES -> LegacyMediaRoot(
                        viewModel, container, mdcSession,
                        rootScreen = Screen.SOURCES.takeIf { destination == MediaDestination.VIDEO_SOURCES },
                        videoWarehouse = module != MediaModule.LIVE,
                        onWarehouseBack = {
                            viewModel.back()
                            if (destination == MediaDestination.VIDEO_SOURCES) selectDestination(module.destinations.first())
                        },
                    )
                    catalogScreen || (!generalSettings && destination in setOf(MediaDestination.COMIC_LIBRARY, MediaDestination.AUDIO_LIBRARY)) -> CatalogSourcesScreen(container.catalogs,
                        allowedKinds = if (allCatalogs) CatalogKind.entries.toSet() else module.catalogKinds(),
                        contentModule = if (allCatalogs) null else module,
                        title = if (allCatalogs) "全部内容来源" else if (catalogScreen) "${module.title}来源" else destination.title,
                        onConnectionsChanged = viewModel::refreshProviderConnections, onBack = { if (catalogScreen) catalogScreen = false else selectDestination(module.destinations.first()) }, onOpen = ::open, onQueue = { tracks ->
                        val control = controller
                        if (control != null && tracks.isNotEmpty()) scope.launch {
                            try {
                                com.shadow.media.library.ProgressWriter.flush()
                                val selected = tracks.firstOrNull { track -> container.library.dao.progress(track.id)?.completed != true } ?: tracks.first()
                                AudiobookController.play(control, tracks.map { it.id }, selected.id)
                                audioExpanded = true
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { message = "听书队列加载失败，请检查来源或重新添加" }
                        } else if (control == null) message = "音频服务正在连接，请稍后重试"
                    })
                    generalSettings -> SourcesHub(state, viewModel, pendingSync, onImport = { importer.launch(arrayOf("*/*")) },
                        onCatalogs = { generalSettings = false; catalogScreen = true; allCatalogs = true }, onNovel = { selectModule(MediaModule.NOVEL); generalSettings = false; novelAccountScreen = true },
                        onOffline = { offlineScreen = true }, onContinue = { continueScreen = true }, onVideos = { localVideoScreen = true })
                    destination == MediaDestination.SETTINGS && !localShelf -> ModuleSettingsScreen(module, showContinue,
                        onShowContinue = { value -> showContinue = value; navigationPreferences.edit { putBoolean("continue:${module.name}", value) } },
                        onAction = { action ->
                            resetUtility(); viewModel.showHome()
                            when (action) {
                                ModuleSettingAction.SERVERS -> viewModel.showServers()
                                ModuleSettingAction.MDC -> viewModel.showMdc()
                                ModuleSettingAction.STORAGE -> viewModel.showNetworkStorages()
                                ModuleSettingAction.SUBSCRIPTIONS -> viewModel.showSources()
                                ModuleSettingAction.LOCAL_VIDEO -> localVideoScreen = true
                                ModuleSettingAction.NOVEL_ACCOUNT -> novelAccountScreen = true
                                ModuleSettingAction.SOURCES -> catalogScreen = true
                                ModuleSettingAction.LOCAL_LIBRARY -> localShelf = true
                                ModuleSettingAction.IMPORT -> importer.launch(arrayOf("*/*"))
                                ModuleSettingAction.COMIC_FOLDER -> directoryImporter.launch(null)
                                ModuleSettingAction.COMMUTE -> localLinkUri = "shadowmedia://commute?minutes=20"
                                ModuleSettingAction.HISTORY -> { continueModule = module; continueScreen = true }
                                ModuleSettingAction.OFFLINE -> offlineScreen = true
                                ModuleSettingAction.ADVANCED -> viewModel.showSettings()
                                ModuleSettingAction.SHARED -> generalSettings = true
                            }
                        })
                    module == MediaModule.NOVEL && !localShelf -> NovelScreen(container.novel, onBack = ::returnToModule,
                        rootSection = destination, homeContinue = resumeCard, onLocalShelf = { localShelf = true }, onModule = ::selectModule,
                        onModuleTools = { selectDestination(MediaDestination.SETTINGS) }, onGeneralSettings = { resetUtility(); generalSettings = true; viewModel.showHome() })
                    module == MediaModule.MUSIC -> MusicScreen(container, controller, onPlaying = { audioExpanded = true },
                        rootSection = if (destination == MediaDestination.PLAYLISTS) "歌单" else "音乐库")
                    module in setOf(MediaModule.COMIC, MediaModule.AUDIOBOOK) || localShelf -> PublicationShelf(container.library,
                        module = module, onNovel = { localShelf = false }, onImport = { importer.launch(arrayOf("*/*")) }, onOpen = ::open,
                        onDirectory = { directoryImporter.launch(null) }, onAssociate = { workAsset = it },
                        onOffline = { item -> scope.launch {
                            try { container.offline.enqueue(item); message = "已加入离线任务" }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { message = e.message ?: "无法加入离线任务" }
                        } },
                        onFavorite = { item -> scope.launch { container.library.dao.favorite(item.id, !item.favorite) } },
                        onRemove = { item -> scope.launch {
                            importJob?.cancelAndJoin()
                            controller?.let { control ->
                                for (i in control.mediaItemCount - 1 downTo 0) if (control.getMediaItemAt(i).mediaId == item.id) control.removeMediaItem(i)
                            }
                            container.library.remove(item.id)
                        } })
                    module == MediaModule.LIVE -> LiveLanding(state, viewModel)
                    destination == MediaDestination.LIBRARIES -> VideoLibraryLanding(state, viewModel, onLocal = { localVideoScreen = true })
                    else -> LegacyMediaRoot(viewModel, container, mdcSession)
                }
                }
            }
        }
    }
    importing?.let { label -> AlertDialog(onDismissRequest = {}, title = { Text(label) }, text = { LinearProgressIndicator(Modifier.fillMaxWidth()) }, confirmButton = { TextButton(onClick = { importJob?.cancel() }) { Text("取消") } }) }
    message?.let { text -> AlertDialog(onDismissRequest = { message = null }, text = { Text(text) }, confirmButton = { TextButton(onClick = { message = null }) { Text("知道了") } }) }
    if (progressError != null) Text(progressError!!, Modifier.statusBarsPadding().padding(16.dp), color = MaterialTheme.colorScheme.error)
    workAsset?.let { asset -> WorkAssociationSheet(container, asset, onDismiss = { workAsset = null }, onOpen = { workAsset = null; open(it) }) }
    state.pendingPublication?.let { item ->
        AlertDialog(onDismissRequest = viewModel::clearPendingPublication, title = { Text(item.title) }, text = { Text(if (item.key.providerId == "library") "打开书架中的内容并恢复本机进度。" else if (com.shadow.media.model.contentKind(item.type).isAudio()) "加入听书库并在线播放，不需要下载整本。" else "将下载一份本机副本后打开阅读，最大 1 GiB。会使用网络和本机空间，可随时取消；不修改来源文件。") },
            confirmButton = { TextButton(onClick = {
                viewModel.clearPendingPublication()
                scope.launch {
                  try {
                    if (item.key.providerId == "library") {
                        container.library.dao.asset(item.key.itemId)?.let(::open)
                        return@launch
                    }
                    val format = item.key.itemId.substringBefore('?').substringAfterLast('.', "").lowercase()
                    val extension = if (format in setOf("epub", "txt", "pdf", "cbz", "zip", "m4b", "mp3", "m4a", "aac", "flac", "ogg", "opus", "wav")) format else if (com.shadow.media.model.contentKind(item.type).isAudio()) "m4b" else "epub"
                    val asset = if (com.shadow.media.model.contentKind(item.type) == com.shadow.media.model.ContentKind.MUSIC) container.music.importRemote(item) else container.library.addRemote(item, extension)
                    open(asset)
                  } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { message = "无法加入书库，请检查来源连接或重新导入" }
                }
            }) { Text("加入并打开") } }, dismissButton = { TextButton(onClick = viewModel::clearPendingPublication) { Text("取消") } })
    }
}

@Composable private fun PublicationShelf(
    library: LibraryRepository, module: MediaModule, onNovel: () -> Unit,
    onImport: () -> Unit, onDirectory: () -> Unit, onAssociate: (LibraryAssetEntity) -> Unit, onOffline: (LibraryAssetEntity) -> Unit, onOpen: (LibraryAssetEntity) -> Unit, onFavorite: (LibraryAssetEntity) -> Unit, onRemove: (LibraryAssetEntity) -> Unit,
) {
    val audio = module == MediaModule.AUDIOBOOK
    val localMetadata by remember(library) { library.dao.localShelfMetadata() }.collectAsStateWithLifecycle(emptyList())
    var tag by rememberSaveable(module) { mutableStateOf("") }
    var groupName by rememberSaveable(module) { mutableStateOf("") }
    var managing by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<Set<String>>(emptySet()) }
    var organizing by remember { mutableStateOf(false) }
    var filter by rememberSaveable(module) { mutableStateOf("全部") }
    var query by rememberSaveable(module) { mutableStateOf("") }
    var sort by rememberSaveable(module) { mutableStateOf(false) }
    var selected by remember { mutableStateOf<LibraryAssetEntity?>(null) }
    var removing by remember { mutableStateOf<LibraryAssetEntity?>(null) }
    val kinds = remember(module) { module.assetKinds.toList() }
    val flow = remember(library, kinds, query, filter, sort, groupName, tag) { Pager(PagingConfig(60, enablePlaceholders = false)) {
        library.dao.shelf(kinds, "%" + query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%", filter == "收藏", filter == "未完成", sort, groupName, if (tag.isBlank()) "" else org.json.JSONObject.quote(tag))
    }.flow }
    val books = flow.collectAsLazyPagingItems()
    val recentRow by remember(kinds) { library.dao.continuing(kinds) }.collectAsStateWithLifecycle(null)
    val recent = recentRow?.asset
    LazyVerticalGrid(columns = GridCells.Adaptive(100.dp), Modifier.fillMaxSize().statusBarsPadding(),
        contentPadding = PaddingValues(20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text(if (module == MediaModule.NOVEL) "本机书架" else "我的书架", style = MaterialTheme.typography.headlineLarge); Text(if (audio) "让故事陪你走远一点" else "把时间留给下一章", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    TextButton(onClick = { managing = !managing; chosen = emptySet() }) { Text(if (managing) "完成管理" else "管理") }
                    IconButton(onClick = onImport) { Icon(Icons.Rounded.Add, "导入文件") }
                    if (module == MediaModule.COMIC) IconButton(onClick = onDirectory) { Icon(Icons.Rounded.FolderOpen, "导入漫画图片目录") }
                }
                if (module == MediaModule.NOVEL) TextButton(onClick = onNovel) { Text("返回小说服务书架") }
                LazyRow {
                    item { TextButton(onClick = { groupName = "" }) { Text("全部分组") } }
                    items(localMetadata.map { it.groupName }.filter(String::isNotBlank).distinct()) { group -> TextButton(onClick = { groupName = group }) { Text(group) } }
                }
                LazyRow {
                    item { TextButton(onClick = { tag = "" }) { Text("全部标签") } }
                    val tags = localMetadata.flatMap { row -> runCatching { org.json.JSONArray(row.tagsJson) }.getOrDefault(org.json.JSONArray()).let { list -> (0 until list.length()).map { list.getString(it) } } }.distinct()
                    items(tags) { value -> FilterChip(tag == value, { tag = if (tag == value) "" else value }, label = { Text(value) }) }
                }
                if (managing) Row {
                    TextButton(onClick = { chosen = books.itemSnapshotList.items.map { it.asset.id }.take(500).toSet() }) { Text("选择已显示") }
                    TextButton(enabled = chosen.isNotEmpty(), onClick = { organizing = true }) { Text("整理 ${chosen.size} 本") }
                }
                Spacer(Modifier.height(20.dp))
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), placeholder = { Text("搜索标题、作者") }, leadingIcon = { Icon(Icons.Rounded.Search, null) }, singleLine = true, shape = RoundedCornerShape(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("全部", "未完成", "收藏").forEach { label -> FilterChip(filter == label, { filter = label }, { Text(label) }) }
                }
            }
        }
        if (recent != null && query.isBlank()) item(span = { GridItemSpan(maxLineSpan) }) {
            Card(onClick = { onOpen(recent) }, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = .35f))) {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    PublicationCover(recent, Modifier.width(72.dp).height(96.dp))
                    Column(Modifier.weight(1f).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(if (audio) "继续收听" else "接着读", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                        Text(recent.title, maxLines = 2, style = MaterialTheme.typography.titleMedium)
                        Text("${((recentRow?.progression ?: 0.0) * 100).toInt()}% · 进度已保存在本机", style = MaterialTheme.typography.bodySmall)
                    }
                    Icon(if (audio) Icons.Rounded.PlayArrow else Icons.AutoMirrored.Rounded.MenuBook, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (audio) "我的有声书" else "我的书架", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = { sort = !sort }) { Text(if (sort) "名称排序" else "最近加入") }
        } }
        if (books.itemCount == 0) item(span = { GridItemSpan(maxLineSpan) }) {
            Column(Modifier.fillMaxWidth().padding(vertical = 38.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Icon(if (audio) Icons.Rounded.Headphones else Icons.AutoMirrored.Rounded.MenuBook, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
                Text(if (query.isNotBlank()) "没有匹配的作品" else if (audio) "从第一本有声书开始" else "这里放得下你的整个书架", style = MaterialTheme.typography.titleMedium)
                Text(if (audio) "导入 M4B、MP3、M4A、FLAC 等音频" else if (module == MediaModule.COMIC) "导入 CBZ、ZIP 或图片目录" else "导入 EPUB、TXT 或 PDF", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = onImport) { Text("导入文件") }
            }
        }
        items(books.itemCount, key = books.itemKey { it.asset.id }, contentType = { "publication" }) { index ->
            val row = books[index] ?: return@items
            val item = row.asset
            val entryMetadata = localMetadata.firstOrNull { it.assetId == item.id }
            Column {
            Box(Modifier.combinedClickable(onClick = {
                if (managing) chosen = if (item.id in chosen) chosen - item.id else (chosen + item.id).take(500).toSet() else onOpen(item)
            }, onLongClick = { managing = true; chosen = setOf(item.id); organizing = true })) {
                PublicationCover(item, Modifier.fillMaxWidth().aspectRatio(if (audio) 1f else .69f))
                if (managing) Checkbox(item.id in chosen, { checked -> chosen = if (checked) (chosen + item.id).take(500).toSet() else chosen - item.id }, Modifier.align(Alignment.TopStart))
                if (!managing && item.favorite) Icon(Icons.Rounded.Favorite, "已收藏", Modifier.align(Alignment.TopStart).padding(8.dp).size(18.dp), tint = MaterialTheme.colorScheme.primary)
                IconButton(onClick = { selected = item }, modifier = Modifier.align(Alignment.TopEnd)) {
                    Icon(Icons.Rounded.MoreHoriz, "作品选项", Modifier.background(MaterialTheme.colorScheme.surface.copy(alpha = .92f), RoundedCornerShape(8.dp)).padding(3.dp))
                }
            }
            Text(item.title, Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp).clickable { onOpen(item) }, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
            if (entryMetadata?.pinned == true) Text("置顶", style = MaterialTheme.typography.labelSmall)
            entryMetadata?.readingStatus?.takeIf(String::isNotBlank)?.let { status -> Text(mapOf("want" to "想读", "reading" to "在读", "read" to "已读", "paused" to "暂停")[status].orEmpty(), style = MaterialTheme.typography.labelSmall) }
            entryMetadata?.groupName?.takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.labelSmall) }
            entryMetadata?.tagsJson?.let { tags ->
                val labels = runCatching { org.json.JSONArray(tags) }.getOrDefault(org.json.JSONArray()).let { values -> (0 until values.length()).map { values.getString(it) } }
                if (labels.isNotEmpty()) Text(labels.joinToString(" · "), maxLines = 1, style = MaterialTheme.typography.labelSmall)
            }
            Text(item.author.ifBlank { item.format.uppercase() }, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, style = MaterialTheme.typography.labelSmall)
            AssetAvailabilityLabel(item.providerId, item.itemId, when { entryMetadata?.readingStatus == "read" -> "已读"; row.completed == true -> "已完成"; row.progression != null -> "${(row.progression!!.coerceIn(0.0, 1.0) * 100).toInt()}%"; row.updatedAt != null -> "位置已保存"; else -> null })
            row.progression?.let { LinearProgressIndicator(progress = { it.toFloat() }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp), trackColor = MaterialTheme.colorScheme.surfaceVariant) }
        } }
    }
    if (organizing) {
        val navigation = org.json.JSONObject().put("groups", org.json.JSONArray(localMetadata.map { it.groupName }.filter(String::isNotBlank).distinct()))
            .put("tags", org.json.JSONArray(localMetadata.flatMap { runCatching { org.json.JSONArray(it.tagsJson) }.getOrDefault(org.json.JSONArray()).let { values -> (0 until values.length()).map { values.getString(it) } } }.distinct()))
        NovelShelfActions(chosen, navigation, onDismiss = { organizing = false }, localOnly = true, onApply = { action, value, tags ->
            library.organizeShelf(chosen, action, value, tags)
            organizing = false; chosen = emptySet()
        })
    }
    selected?.let { item -> ModalBottomSheet(onDismissRequest = { selected = null }) {
        Column(Modifier.padding(24.dp)) {
            Text(item.title, style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = { selected = null; onOpen(item) }) { Text(if (audio) "开始收听" else "打开阅读") }
            if (item.providerId != "local" && item.localUri.isBlank()) TextButton(onClick = { selected = null; onOffline(item) }) { Text("保存离线副本（最多 1 GiB）") }
            if (item.localUri.isNotBlank()) Text("此内容可从本机打开", color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { selected = null; chosen = setOf(item.id); organizing = true }) { Text("分组、标签与状态") }
            TextButton(onClick = { selected = null; onAssociate(item) }) { Text("作品与其他版本") }
            TextButton(onClick = { selected = null; onFavorite(item) }) { Text(if (item.favorite) "取消收藏" else "收藏") }
            TextButton(onClick = { selected = null; removing = item }) { Text("从书架移除", color = MaterialTheme.colorScheme.error) }
        }
    } }
    removing?.let { item -> AlertDialog(onDismissRequest = { removing = null }, title = { Text("移除《${item.title}》？") }, text = { Text(if (item.providerId.startsWith("novel:")) "会移除此作品的本机缓存、书签和进度，不会删除服务器作品或来源。" else "会移除本机副本、书签和进度，不会删除原始文件或服务器内容。") },
        confirmButton = { TextButton(onClick = { removing = null; onRemove(item) }) { Text("移除") } }, dismissButton = { TextButton(onClick = { removing = null }) { Text("取消") } }) }
}

@Composable private fun PublicationCover(item: LibraryAssetEntity, modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(14.dp)).background(Brush.linearGradient(listOf(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.colorScheme.surfaceContainer)))) {
        if (item.coverPath.isNotBlank()) AsyncImage(File(item.coverPath), item.title, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Icon(if (item.kind in setOf("AUDIOBOOK", "MUSIC", "PODCAST")) Icons.Rounded.Headphones else Icons.AutoMirrored.Rounded.MenuBook, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(item.title, color = MaterialTheme.colorScheme.onSurface, maxLines = 4, fontWeight = FontWeight.SemiBold)
            Text(item.format.uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable private fun SourcesHub(state: MainUiState, viewModel: MainViewModel, pendingSync: Int, onImport: () -> Unit, onCatalogs: () -> Unit, onNovel: () -> Unit, onOffline: () -> Unit, onContinue: () -> Unit, onVideos: () -> Unit) {
    val networkStorage = viewModel.networkStorage.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val appearance = remember { context.getSharedPreferences("appearance", android.content.Context.MODE_PRIVATE) }
    var theme by remember { mutableStateOf(appearance.getString("theme", "深色")) }
    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { FilledTonalButton(onClick = onContinue, modifier = Modifier.fillMaxWidth()) { Text("继续播放与阅读") } }
        item { OutlinedButton(onClick = onOffline, modifier = Modifier.fillMaxWidth()) { Text("离线任务与存储") } }
        item { Text("通用设置", style = MaterialTheme.typography.headlineLarge); Text("你的内容，按自己的方式连接", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { SourceTile("Emby 媒体服务", "${state.savedSessions.size} 个已保存账号", Icons.Rounded.Dns, viewModel::showServers) }
        item { SourceTile("Shadow MDC", "作品目录与 Emby 一键播放", Icons.Rounded.VideoLibrary, viewModel::showMdc) }
        item { SourceTile("网络存储", "OpenList / WebDAV / SMB · ${networkStorage.value.networkStorages.size} 个连接", Icons.Rounded.FolderOpen, viewModel::showNetworkStorages) }
        item { SourceTile("影视与直播订阅", "${state.externalSources.size} 个订阅 · 导入、更新与诊断", Icons.Rounded.LiveTv, viewModel::showSources) }
        item { SourceTile("本机视频与链接", "手机视频 / 文件夹 / m3u8 · 继续观看", Icons.Rounded.VideoLibrary, onVideos) }
        item { SourceTile("本地书籍与音频", "系统文件选择器 · 不需要全盘存储权限", Icons.Rounded.FileOpen, onImport) }
        item { SourceTile("Shadow Novel", "书城 / 书单 / 作家 / 原生阅读与进度同步", Icons.AutoMirrored.Rounded.MenuBook, onNovel) }
        item { SourceTile("图书与音乐服务", "OPDS / Komga / ABS / Jellyfin / OpenSubsonic", Icons.AutoMirrored.Rounded.MenuBook, onCatalogs) }
        item { SourceTile("聚合搜索", "搜索已连接的内容服务", Icons.Rounded.Search, viewModel::showDiscover) }
        item { SourceTile("设置与诊断", "功能开关、播放记录与问题排查", Icons.Rounded.Tune, viewModel::showSettings) }
        item { Text(if (pendingSync > 0) "待发送进度：$pendingSync 条 · 应用打开时自动重试，已移除账号的记录保留在本机" else "当前没有待发送的进度记录", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { Text("界面外观", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { listOf("深色", "浅色", "跟随系统").forEach { value ->
                FilterChip(theme == value, { theme = value; appearance.edit { putString("theme", value) } }, { Text(value) })
            } }
        }
    }
}

@Composable private fun SourceTile(title: String, subtitle: String, icon: ImageVector, onClick: () -> Unit) {
    Card(onClick = onClick, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Row(Modifier.fillMaxWidth().padding(20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(icon, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f)) { Text(title, style = MaterialTheme.typography.titleMedium); Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
            Icon(Icons.Rounded.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal fun MediaModule.catalogKinds(): Set<CatalogKind> = when (this) {
    MediaModule.NOVEL -> setOf(CatalogKind.OPDS)
    MediaModule.COMIC -> setOf(CatalogKind.KOMGA, CatalogKind.OPDS)
    MediaModule.AUDIOBOOK -> setOf(CatalogKind.AUDIOBOOKSHELF)
    MediaModule.MUSIC -> setOf(CatalogKind.JELLYFIN, CatalogKind.OPENSUBSONIC)
    else -> emptySet()
}

@Composable private fun VideoLibraryLanding(state: MainUiState, viewModel: MainViewModel, onLocal: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text("媒体库", style = MaterialTheme.typography.headlineMedium) }
        item { Text("浏览自己的电影与剧集", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { SourceTile("私人影视库", if (state.session == null) "连接影视服务" else "电影、剧集与合集", Icons.Rounded.VideoLibrary,
            if (state.session == null) viewModel::showServers else viewModel::showLibraries) }
        item { SourceTile("网络媒体库", "浏览已连接的网络存储", Icons.Rounded.FolderOpen, viewModel::showNetworkStorages) }
        item { SourceTile("本机视频", "文件、文件夹与播放链接", Icons.Rounded.PhoneAndroid, onLocal) }
    }
}

@Composable private fun LiveLanding(state: MainUiState, viewModel: MainViewModel) {
    val sources = remember(state.externalSources) { state.externalSources.filter { it.liveCount > 0 || it.kind == com.shadow.media.model.ExternalSourceKind.LIVE_PLAYLIST } }
    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { Row(verticalAlignment = Alignment.CenterVertically) { Text("直播", Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge); IconButton(onClick = viewModel::showSources) { Icon(Icons.Rounded.Add, "导入直播订阅") } }; Text("频道、节目单与回看", color = MaterialTheme.colorScheme.onSurfaceVariant) }
        state.externalSourceReadError?.let { item { TextButton(onClick = viewModel::refreshExternalSources) { Text("$it · 重试") } } }
        if (sources.isEmpty() && state.externalSourceReadError == null) item { SourceTile("添加直播订阅", "支持 M3U、TXT 与 XMLTV 节目单", Icons.Rounded.AddLink, viewModel::showSources) }
        items(sources, key = { it.id }) { source -> SourceTile(source.name, "${source.liveCount} 个直播条目 · 查看频道与节目单", Icons.Rounded.LiveTv) { viewModel.openExternalSource(source, fromLiveHome = true) } }
    }
}

private fun toggleAudio(player: Player) {
    if (player.playerError == null && player.playWhenReady && player.playbackState != Player.STATE_ENDED) player.pause()
    else {
        if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
        if (player.playerError != null || player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }
}

private fun playerScreenForAudio(screen: Screen) = screen in setOf(Screen.PLAYER, Screen.EXTERNAL_PLAYER)

@Composable private fun rememberAudioUi(controller: MediaController?, visible: Boolean): AudioUi {
    var state by remember(controller) { mutableStateOf(AudioUi()) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    fun snapshot(player: Player): AudioUi = AudioUi(player.currentMediaItem?.mediaId,
        player.mediaMetadata.title?.toString().orEmpty(), player.playerError == null && player.playWhenReady && player.playbackState != Player.STATE_ENDED,
        player.currentPosition.coerceAtLeast(0), player.duration.takeIf { it > 0 } ?: 0,
        player.playbackParameters.speed, player.playbackState == Player.STATE_BUFFERING,
        player.playerError?.let { "播放失败，请检查来源连接或文件权限。" },
        (0 until player.mediaItemCount).map { player.getMediaItemAt(it) }, player.currentMediaItemIndex, player.isPlaying, player.audioChapters())
    DisposableEffect(controller) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) { state = snapshot(player) }
        }
        controller?.let { it.addListener(listener); state = snapshot(it) }
        onDispose { controller?.removeListener(listener) }
    }
    LaunchedEffect(controller, visible, state.advancing, lifecycle) {
        val player = controller ?: return@LaunchedEffect
        if (!visible) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            state = snapshot(player)
            if (player.isPlaying) while (isActive) {
                delay(500)
                // Metadata and the queue are event-driven; ticks only update the visible position.
                state = state.copy(position = player.currentPosition.coerceAtLeast(0))
            }
        }
    }
    return state
}

private data class AudioUi(val id: String? = null, val title: String = "", val playing: Boolean = false, val position: Long = 0, val duration: Long = 0, val speed: Float = 1f, val buffering: Boolean = false, val error: String? = null, val queue: List<androidx.media3.common.MediaItem> = emptyList(), val currentIndex: Int = 0, val advancing: Boolean = false, val chapters: List<AudioChapter> = emptyList())
private fun audioTime(value: Long): String { val seconds = value.coerceAtLeast(0) / 1000; return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60) else "%d:%02d".format(seconds / 60, seconds % 60) }

@Composable private fun AudioMiniBar(controller: MediaController?, onOpen: () -> Unit, onToggle: () -> Unit) {
    val state = rememberAudioUi(controller, visible = true)
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Column { Row(Modifier.padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.GraphicEq, null, tint = MaterialTheme.colorScheme.primary)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) { Text(state.title, maxLines = 1, overflow = TextOverflow.Ellipsis); Text("${audioTime(state.position)} · ${state.speed}×", style = MaterialTheme.typography.labelSmall) }
            IconButton(onClick = onToggle) { Icon(if (state.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (state.playing) "暂停" else "继续收听") }
        }; if (state.duration > 0) LinearProgressIndicator(progress = { (state.position.toFloat() / state.duration).coerceIn(0f, 1f) }, Modifier.fillMaxWidth().height(2.dp)) }
    }
}

@Composable private fun AudioNowPlaying(controller: MediaController?, library: LibraryRepository, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    val state = rememberAudioUi(controller, visible = true)
    val track = state.queue.getOrNull(state.currentIndex)
    val entry = track?.mediaMetadata?.extras?.getString("shadow.audio.entry")
    val revision = track?.mediaMetadata?.extras?.getString("shadow.audio.revision")
    var item by remember(state.id, revision) { mutableStateOf<LibraryAssetEntity?>(null) }
    LaunchedEffect(state.id, revision) { item = state.id?.let { library.dao.asset(it) } }
    fun seekTrack(point: Long) {
        val player = controller ?: return
        val current = player.currentMediaItem ?: return
        if (entry == null || current.mediaId != state.id || current.mediaMetadata.extras?.getString("shadow.audio.entry") != entry ||
            current.mediaMetadata.extras?.getString("shadow.audio.revision") != revision ||
            !player.isCurrentMediaItemSeekable || player.duration <= 0 || point !in 0L..player.duration) return
        player.seekTo(point)
    }
    val currentChapter = state.chapters.chapterAt(state.position)
    val sleep by AudioSleep.remainingMs.collectAsStateWithLifecycle()
    var panel by remember { mutableStateOf<String?>(null) }
    var drag by remember(entry, revision, state.duration) { mutableStateOf<Float?>(null) }
    LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
        item { Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回") }; Text("正在收听", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium); IconButton(onClick = { panel = "队列" }) { Icon(Icons.AutoMirrored.Rounded.QueueMusic, "播放队列") } } }
        item { if (item != null) PublicationCover(requireNotNull(item), Modifier.widthIn(max = 360.dp).fillMaxWidth().aspectRatio(1f)) else Icon(Icons.Rounded.Headphones, null, Modifier.size(140.dp)) }
        item { Column(horizontalAlignment = Alignment.CenterHorizontally) { Text(item?.title ?: state.title.ifBlank { "选择一本有声书" }, style = MaterialTheme.typography.headlineSmall, maxLines = 3); Text(item?.author.orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant) } }
        if (state.chapters.isNotEmpty()) item {
            TextButton(onClick = { panel = "章节" }) {
                Icon(Icons.AutoMirrored.Rounded.FormatListBulleted, null)
                Text("${currentChapter?.title ?: "查看章节"} · ${state.chapters.size} 章", maxLines = 2)
            }
        }
        item { Column(Modifier.fillMaxWidth()) {
            key(entry, revision, state.duration) {
                MediaSlider(value = drag ?: if (state.duration > 0) state.position.toFloat() / state.duration else 0f,
                    onValueChange = { drag = it },
                    onValueChangeFinished = { drag?.let { seekTrack((it.toDouble() * state.duration).toLong()) }; drag = null },
                    enabled = entry != null && state.duration > 0 && controller?.isCurrentMediaItemSeekable == true)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text(audioTime(state.position)); Text(audioTime(state.duration)) }
        } }
        item { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { controller?.seekToPreviousMediaItem() }, enabled = controller?.hasPreviousMediaItem() == true) { Icon(Icons.Rounded.SkipPrevious, "上一轨") }
            IconButton(onClick = { controller?.seekTo((state.position - 10000).coerceAtLeast(0)) }) { Icon(Icons.Rounded.Replay10, "后退 10 秒") }
            FilledIconButton(onClick = { controller?.let { toggleAudio(it) } }, Modifier.size(76.dp)) { if (state.buffering) CircularProgressIndicator(Modifier.size(30.dp)) else Icon(if (state.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (state.playing) "暂停" else "播放", Modifier.size(42.dp)) }
            IconButton(onClick = { controller?.seekTo((state.position + 30000).coerceAtMost(state.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)) }) { Icon(Icons.Rounded.Forward30, "前进 30 秒") }
            IconButton(onClick = { controller?.seekToNextMediaItem() }, enabled = controller?.hasNextMediaItem() == true) { Icon(Icons.Rounded.SkipNext, "下一轨") }
        } }
        item { Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            if (item?.kind != "MUSIC") TextButton(onClick = { panel = "倍速" }) { Text("${state.speed}× 倍速") }
            TextButton(onClick = { panel = "睡眠" }) { Text(if (sleep == -2L) "本章结束" else if (sleep == -1L) "本轨结束" else if (sleep > 0) audioTime(sleep) else "睡眠定时") }
            TextButton(onClick = { scope.launch { state.id?.let { library.bookmark(it, JSONObject().put("positionMs", state.position).toString(), audioTime(state.position)) }; panel = "书签" } }) { Text("标记") }
        } }
        state.error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        item {
            val recovery by AudioDiagnostics.playbackRecovery.collectAsStateWithLifecycle()
            recovery.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
            val method by AudioDiagnostics.playbackMethod.collectAsStateWithLifecycle()
            val format by AudioDiagnostics.decoderInput.collectAsStateWithLifecycle()
            if (format.isNotBlank()) Text("${method.ifBlank { "本机" }} · 解码输入 $format", style = MaterialTheme.typography.bodySmall)
        }
        item { Row {
            if (item?.kind == "MUSIC") {
                TextButton(onClick = { controller?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled } }) { Text(if (controller?.shuffleModeEnabled == true) "随机播放 · 开" else "随机播放 · 关") }
                TextButton(onClick = { controller?.let { it.repeatMode = (it.repeatMode + 1) % 3 } }) { Text(when (controller?.repeatMode) { Player.REPEAT_MODE_ONE -> "单曲循环"; Player.REPEAT_MODE_ALL -> "列表循环"; else -> "顺序播放" }) }
                TextButton(onClick = { panel = "歌词" }) { Text("歌词") }
            } else {
                TextButton(onClick = { panel = "书签" }) { Text("查看所有书签") }
                if (item != null) TextButton(onClick = { panel = "文稿" }) { Text("本轨文稿") }
            }
        } }
        if (currentChapter != null) item { Row {
            TextButton(onClick = { controller?.let { AudiobookController.chapter(it, false) } }) { Text("上一章") }
            Text("本章剩余 ${audioTime((currentChapter.endMs ?: state.duration) - state.position)}", Modifier.padding(12.dp))
            TextButton(enabled = state.chapters.any { it.startMs > currentChapter.startMs } || controller?.hasNextMediaItem() == true, onClick = { controller?.let { AudiobookController.chapter(it, true) } }) { Text("下一章") }
        } }
    }
    if (panel != null) ModalBottomSheet(onDismissRequest = { panel = null }) {
        Column(Modifier.padding(24.dp)) {
            Text(panel!!, style = MaterialTheme.typography.titleLarge)
            when (panel) {
                "文稿" -> item?.takeIf { it.id == state.id && it.kind != "MUSIC" }?.let { current ->
                    if (current.revision != revision || entry == null) Text("音轨已变化，请重新打开有声书")
                    else key(entry) { AudioTranscript(current, state.position, state.duration, ::seekTrack) }
                }
                "歌词" -> {
                    val context = LocalContext.current
                    var lyrics by remember(state.id) { mutableStateOf("") }
                    var lyricSource by remember(state.id) { mutableStateOf("") }
                    LaunchedEffect(state.id, controller?.currentTracks) {
                        val id = state.id ?: return@LaunchedEffect
                        val dao = ShadowMediaDatabase.create(context).musicDao()
                        val embedded = controller?.embeddedLyrics()
                        lyrics = embedded ?: dao.track(id)?.lyrics.orEmpty()
                        lyricSource = if (embedded != null) "内嵌歌词" else if (lyrics.isNotBlank()) "本机歌词" else ""
                        if (lyrics.isBlank() && !LibraryResources.offlineOnly) {
                            try {
                                val asset = library.dao.asset(id) ?: return@LaunchedEffect
                                val remote = ResourceScheduler.process.run(ResourcePriority.VISIBLE) { LibraryResources.lyricsResolver?.invoke(asset) }
                                if (!remote.isNullOrBlank() && remote.length <= 512 * 1024) {
                                    dao.fillLyrics(id, remote); lyrics = remote; lyricSource = "服务端歌词"
                                }
                            } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Lyrics must not interrupt playback. */ }
                        }
                    }
                    if (lyricSource.isNotBlank()) Text(lyricSource, style = MaterialTheme.typography.labelSmall)
                    AudioLyricsPanel(lyrics, state.position) { controller?.seekTo(it) }
                }
                "章节" -> LazyColumn(Modifier.heightIn(max = 480.dp)) { items(state.chapters, key = { it.startMs }) { chapter ->
                    TextButton(enabled = controller?.isCurrentMediaItemSeekable == true, onClick = { controller?.seekTo(chapter.startMs); panel = null }, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text((if (currentChapter == chapter) "正在收听 · " else "") + chapter.title)
                            Text(audioTime(chapter.startMs) + (chapter.endMs?.let { " — ${audioTime(it)}" } ?: ""), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                } }
                "倍速" -> listOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f, 2.5f, 3f).forEach { speed -> TextButton(onClick = { controller?.setPlaybackSpeed(speed); panel = null }) { Text("$speed×") } }
                "睡眠" -> (listOf(0 to "关闭", 15 to "15 分钟", 30 to "30 分钟", 45 to "45 分钟", 60 to "60 分钟", -1 to "当前轨道结束") + if (currentChapter?.endMs != null) listOf(-2 to "当前章节结束") else emptyList()).forEach { (minutes, title) -> TextButton(onClick = { controller?.let { AudiobookController.sleep(it, minutes) }; panel = null }) { Text(title) } }
                "队列" -> LazyColumn(Modifier.heightIn(max = 480.dp)) { items(state.queue.size, key = { index -> state.queue[index].mediaMetadata.extras?.getString("shadow.audio.entry") ?: index }) { index ->
                    val media = state.queue[index]
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { controller?.seekToDefaultPosition(index); controller?.let { if (it.playbackState == Player.STATE_IDLE) it.prepare(); it.play() }; panel = null }, modifier = Modifier.weight(1f)) {
                            Text((if (index == state.currentIndex) "正在收听 · " else "") + (media.mediaMetadata.title?.toString() ?: "轨道 ${index + 1}"), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton(onClick = { controller?.moveMediaItem(index, index - 1) }, enabled = index > 0) { Icon(Icons.Rounded.ArrowUpward, "上移") }
                        IconButton(onClick = { controller?.moveMediaItem(index, index + 1) }, enabled = index < state.queue.lastIndex) { Icon(Icons.Rounded.ArrowDownward, "下移") }
                        IconButton(onClick = { controller?.removeMediaItem(index) }) { Icon(Icons.Rounded.Close, "从队列移除") }
                    }
                } }
                "书签" -> state.id?.let { id ->
                    val marks by library.dao.annotations(id).collectAsState(emptyList())
                    LazyColumn(Modifier.heightIn(max = 480.dp)) { items(marks, key = { it.id }) { mark -> Row {
                        TextButton(onClick = { controller?.seekTo(runCatching { JSONObject(mark.locatorJson).optLong("positionMs") }.getOrDefault(0)); panel = null }, Modifier.weight(1f)) { Text(mark.note) }
                        IconButton(onClick = { scope.launch { library.dao.removeAnnotation(mark.id) } }) { Icon(Icons.Rounded.DeleteOutline, "删除书签") }
                    } } }
                }
            }
        }
    }
}

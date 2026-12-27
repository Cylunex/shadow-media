@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package com.shadow.media.reading

import androidx.core.content.edit
import android.graphics.PointF
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import com.shadow.media.database.LibraryAssetEntity
import com.shadow.media.library.*
import com.shadow.media.network.ResourceScheduler
import com.shadow.media.network.ResourcePriority

/** CBZ uses tile decoding from a bounded on-disk page, never a full-size in-memory bitmap. */
class ComicActivity : ComponentActivity() {
    private lateinit var library: LibraryRepository
    private var asset by mutableStateOf<LibraryAssetEntity?>(null)
    private var pages by mutableStateOf<List<String>>(emptyList())
    private var initialPage = 0
    private var initialOffset = 0f
    private var error by mutableStateOf<String?>(null)
    private var mode by mutableStateOf("LTR")
    private var currentPage by mutableIntStateOf(0)
    private var currentOffset = 0f
    private var reflowBlock = 0
    private var cropBorders by mutableStateOf(false)
    private var stripReachedEnd: Boolean? = null
    private var reflowReachedEnd: Boolean? = null
    private val loadedPages = mutableMapOf<Int, SubsamplingScaleImageView>()
    private val visiblePages = mutableSetOf<Int>()
    private var textSize by mutableFloatStateOf(20f)
    private val adjacentCache = ComicAdjacentCache(::preparePage)
    private var sourceAdapter: ComicSourceAdapter? = null
    private val renderAdapter: ComicRenderAdapter = PlatformComicRenderer()
    private var progressSession: ProgressSession? = null
    private var lastSavedPage = -1
    private var lastSaveTime = 0L
    private var lastCompleted = false
    private var restoreEpoch by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        library = LibraryRepository(this)
        mode = savedInstanceState?.getString("mode") ?: "LTR"
        lifecycleScope.launch {
            try {
                val item = requireNotNull(intent.getStringExtra("assetId")?.let { library.dao.asset(it) }) { "文件已移除" }
                if (savedInstanceState == null) mode = getPreferences(MODE_PRIVATE).getString("mode:" + item.id, "LTR") ?: "LTR"
                if (mode == "REFLOW" && (item.format != "pdf" || android.os.Build.VERSION.SDK_INT < 35)) mode = "LTR"
                cropBorders = getPreferences(MODE_PRIVATE).getBoolean("crop:" + item.id, false)
                val source = LibraryComicSource(item, library)
                val manifest = withContext(Dispatchers.IO) { source.pages() }
                require(manifest.isNotEmpty()) { "未找到可显示的页面" }
                progressSession = ProgressWriter.begin(library, item)
                val saved = savedInstanceState?.takeIf { it.getString("revision") == item.revision }
                val progress = library.dao.progress(item.id)?.let { runCatching { JSONObject(it.locatorJson) }.getOrNull() }
                initialPage = (saved?.getInt("page") ?: progress?.optInt("pageIndex") ?: 0).coerceIn(manifest.indices)
                initialOffset = (saved?.getFloat("offset") ?: progress?.optDouble("offset", 0.0)?.toFloat() ?: 0f).coerceIn(0f, 1f)
                reflowBlock = (saved?.getInt("reflowBlock") ?: progress?.optInt("reflowBlock") ?: 0).coerceAtLeast(0)
                currentPage = initialPage; currentOffset = initialOffset
                sourceAdapter = source; asset = item; pages = manifest
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "页面读取失败" }
        }
        setContent { ComicReader() }
    }
    override fun onSaveInstanceState(outState: Bundle) { outState.putString("revision", asset?.revision); outState.putString("mode", mode); outState.putInt("page", currentPage); outState.putInt("reflowBlock", reflowBlock); outState.putFloat("offset", currentOffset); super.onSaveInstanceState(outState) }
    private fun save(force: Boolean = false) {
        val item = asset ?: return
        val page = currentPage; val offset = currentOffset
        val completed = if (mode == "REFLOW") {
            val atBottom = reflowReachedEnd ?: return
            page == pages.lastIndex && atBottom
        } else comicImageCompletion(page, pages.size, mode, stripReachedEnd, loadedPages.keys) ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && page == lastSavedPage && completed == lastCompleted && now - lastSaveTime < 250) return
        lastSavedPage = page; lastSaveTime = now; lastCompleted = completed
        ProgressWriter.save(library, progressSession ?: return, "page", JSONObject().put("chapterId", item.id).put("pageIndex", page).put("offset", offset).put("reflowBlock", reflowBlock),
            if (completed) 1.0 else (page + offset.toDouble()) / pages.size.coerceAtLeast(1), completed = completed)
    }
    override fun onStop() { save(force = true); super.onStop() }
    override fun onDestroy() { adjacentCache.close(); super.onDestroy() }

    @Composable private fun ComicReader() {
        MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF78ABED), background = Color(0xFF101114))) {
            val scope = rememberCoroutineScope()
            var settings by remember { mutableStateOf(false) }
            var marksVisible by remember { mutableStateOf(false) }
            fun spreadFor(page: Int) = comicSpreadIndex(page, mode)
            fun firstInSpread(spread: Int) = comicSpreadStart(spread, mode)
            val perSpread = if (comicDouble(mode)) 2 else 1
            val pager = rememberPagerState(initialPage = spreadFor(initialPage)) { (if (comicDouble(mode)) 1 + pages.size / 2 else pages.size).coerceAtLeast(1) }
            LaunchedEffect(pager, pages, perSpread, mode) {
                if (mode == "长图" || pages.isEmpty()) return@LaunchedEffect
                pager.scrollToPage(spreadFor(currentPage).coerceAtMost(pager.pageCount - 1))
                snapshotFlow { pager.settledPage }.distinctUntilChanged().collect { page ->
                    val index = firstInSpread(page)
                    if (spreadFor(currentPage) != page) { currentPage = index; currentOffset = 0f; reflowBlock = 0; reflowReachedEnd = null; save() }
                }
            }
            LaunchedEffect(currentPage, mode, pages) {
                val next = nextComicPage(currentPage, pages.size, mode) ?: return@LaunchedEffect
                delay(350)
                if (next in visiblePages) return@LaunchedEffect
                try {
                    withContext(Dispatchers.IO) {
                        if (!ResourceDevicePolicy.backgroundAllowed(this@ComicActivity)) return@withContext
                        if (asset?.format == "komga" && getSystemService(android.net.ConnectivityManager::class.java).isActiveNetworkMetered) return@withContext
                        adjacentCache.warm(next)
                    }
                }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Visible page can retry independently. */ }
            }
            Scaffold(topBar = { TopAppBar(title = { Text(asset?.title ?: "漫画", maxLines = 1) }, navigationIcon = {
                IconButton(onClick = { save(); finish() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回书架") }
            }, actions = {
                IconButton(onClick = { marksVisible = true }) { Icon(Icons.Rounded.Bookmarks, "书签") }
                IconButton(onClick = { settings = true }) { Icon(Icons.Rounded.Tune, "阅读方向与模式") }
            }) }, bottomBar = {
                Column(Modifier.navigationBarsPadding().padding(horizontal = 20.dp)) {
                    if (pages.size > 1) {
                        val slider = remember(pages.lastIndex) { SliderState(trackRange = 0f..pages.lastIndex.toFloat()) }
                        slider.value = currentPage.toFloat()
                        Slider(state = slider, onValueChange = { target ->
                            if (mode == "长图") {
                                initialPage = target.toInt()
                                initialOffset = 0f
                                restoreEpoch++
                            } else scope.launch { pager.scrollToPage(spreadFor(target.toInt())) }
                        })
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${if (pages.isEmpty()) 0 else currentPage + 1} / ${pages.size}")
                        TextButton(onClick = { scope.launch { asset?.let { library.bookmark(it.id, JSONObject().put("pageIndex", currentPage).put("offset", currentOffset).put("reflowBlock", reflowBlock).toString(), "第 ${currentPage + 1} 页") } } }) { Text("添加书签") }
                    }
                }
            }) { padding ->
                Box(Modifier.fillMaxSize().padding(padding).background(Color.Black)) {
                    if (error != null) Text(error!!, Modifier.padding(24.dp))
                    else if (pages.isEmpty()) CircularProgressIndicator(Modifier.padding(24.dp))
                    else if (mode == "长图") StripReader()
                    else HorizontalPager(pager, reverseLayout = mode == "RTL" || mode == "双页RTL", beyondViewportPageCount = 0, modifier = Modifier.fillMaxSize()) { spread ->
                        Row(Modifier.fillMaxSize()) {
                            repeat(perSpread) { slot ->
                                val offset = if (mode == "双页RTL" && spread > 0) perSpread - 1 - slot else slot
                                val index = firstInSpread(spread) + offset
                                if ((spread != 0 || perSpread == 1 || offset == 0) && index in pages.indices) {
                                    if (mode == "REFLOW") ReflowPage(index, Modifier.weight(1f).fillMaxHeight())
                                    else PageImage(index, Modifier.weight(1f).fillMaxHeight())
                                }
                            }
                        }
                    }
                }
            }
            if (settings) AlertDialog(onDismissRequest = { settings = false }, title = { Text("阅读模式") }, text = {
                Column { listOf("LTR" to "从左向右", "RTL" to "从右向左", "长图" to "条漫 · 连续上下滚动", "双页" to "双页对开", "双页RTL" to "双页右开").forEach { (key, label) ->
                    TextButton(onClick = { initialPage = currentPage; initialOffset = currentOffset; stripReachedEnd = null; mode = key; restoreEpoch++; save(force = true); getPreferences(MODE_PRIVATE).edit { putString("mode:" + asset?.id, key) }; settings = false }) { Text(label) }
                }
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Checkbox(cropBorders, onCheckedChange = {
                        initialPage = currentPage; initialOffset = currentOffset
                        cropBorders = it; restoreEpoch++
                        getPreferences(MODE_PRIVATE).edit { putBoolean("crop:" + asset?.id, it) }
                    })
                    Text("自动裁白边")
                }
                if (asset?.format == "pdf" && android.os.Build.VERSION.SDK_INT >= 35) TextButton(onClick = {
                    initialPage = currentPage; initialOffset = currentOffset; reflowReachedEnd = null; mode = "REFLOW"; restoreEpoch++
                    getPreferences(MODE_PRIVATE).edit { putString("mode:" + asset?.id, mode) }
                    save(force = true); settings = false
                }) { Text("文字重排（实验）") }
                }
            }, confirmButton = { TextButton(onClick = { settings = false }) { Text("关闭") } })
            if (marksVisible) asset?.let { item ->
                val marks by library.dao.annotations(item.id).collectAsState(emptyList())
                ModalBottomSheet(onDismissRequest = { marksVisible = false }) {
                    androidx.compose.foundation.lazy.LazyColumn(Modifier.heightIn(max = 480.dp).padding(20.dp)) {
                        item { Text("阅读书签", style = MaterialTheme.typography.titleLarge) }
                        items(marks.size) { index -> val mark = marks[index]
                            Row {
                                TextButton(onClick = { scope.launch {
                                    val value = runCatching { JSONObject(mark.locatorJson) }.getOrNull()
                                    val target = (value?.optInt("pageIndex") ?: 0).coerceIn(pages.indices)
                                    initialPage = target; initialOffset = (value?.optDouble("offset", 0.0)?.toFloat() ?: 0f).coerceIn(0f, 1f)
                                    reflowBlock = value?.optInt("reflowBlock", 0)?.coerceAtLeast(0) ?: 0
                                    stripReachedEnd = null; reflowReachedEnd = null
                                    currentPage = target; currentOffset = initialOffset; restoreEpoch++
                                    marksVisible = false
                                    if (mode != "长图") pager.scrollToPage(spreadFor(target))
                                    save(force = true)
                                } }, Modifier.weight(1f)) { Text(mark.note) }
                                IconButton(onClick = { scope.launch { library.dao.removeAnnotation(mark.id) } }) { Icon(Icons.Rounded.DeleteOutline, "删除书签") }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable private fun ReflowPage(index: Int, modifier: Modifier) {
        var blocks by remember(index, asset?.revision) { mutableStateOf<List<PdfTextBlock>?>(null) }
        var failure by remember(index) { mutableStateOf<String?>(null) }
        val list = androidx.compose.foundation.lazy.rememberLazyListState()
        LaunchedEffect(index, asset?.revision) {
            try {
                if (android.os.Build.VERSION.SDK_INT >= 35) blocks = withContext(Dispatchers.IO) {
                    ResourceScheduler.process.run(ResourcePriority.FOREGROUND) { extractPdfText(library.localFile(requireNotNull(asset)), index) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { failure = "本页无法提取文字，请查看原页" }
        }
        val active = index == currentPage
        LaunchedEffect(blocks, restoreEpoch, active) {
            val rows = blocks ?: return@LaunchedEffect
            if (!active || rows.isEmpty()) return@LaunchedEffect
            list.scrollToItem(reflowBlock.coerceIn(rows.indices))
            snapshotFlow {
                if (list.layoutInfo.visibleItemsInfo.isEmpty()) null else list.firstVisibleItemIndex to !list.canScrollForward
            }.collect { position ->
                if (position != null && index == currentPage) {
                    reflowBlock = position.first
                    reflowReachedEnd = position.second
                    save(force = true)
                }
            }
        }
        Column(modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { mode = "LTR"; currentPage = index; currentOffset = 0f; initialPage = index; initialOffset = 0f; restoreEpoch++ }) { Text("查看原页 ${index + 1}") }
                TextButton(onClick = { textSize = (textSize - 2).coerceAtLeast(14f) }) { Text("字小") }
                TextButton(onClick = { textSize = (textSize + 2).coerceAtMost(36f) }) { Text("字大") }
            }
            if (failure != null) Text(failure!!)
            else if (blocks == null) CircularProgressIndicator()
            else if (blocks!!.isEmpty()) Text("本页没有可提取文字，扫描页请使用原页阅读。")
            else androidx.compose.foundation.text.selection.SelectionContainer {
                androidx.compose.foundation.lazy.LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(16.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                    items(blocks!!.size, key = { blocks!![it].ordinal }) { row ->
                        Text(blocks!![row].text, fontSize = androidx.compose.ui.unit.TextUnit(textSize, androidx.compose.ui.unit.TextUnitType.Sp), lineHeight = androidx.compose.ui.unit.TextUnit(textSize * 1.6f, androidx.compose.ui.unit.TextUnitType.Sp))
                    }
                }
            }
        }
    }

    @Composable private fun StripReader() {
        val list = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = initialPage)
        val ratios = remember(asset?.revision) { mutableStateMapOf<Int, Float>() }
        var viewportWidth by remember { mutableIntStateOf(0) }
        LaunchedEffect(restoreEpoch, pages) {
            if (pages.isEmpty()) return@LaunchedEffect
            stripReachedEnd = null
            val target = initialPage.coerceIn(pages.indices)
            val savedOffset = initialOffset
            // A drag may also cancel scrollToItem itself. Only the restore job should be interrupted.
            launch {
                list.scrollToItem(target)
                val shift = snapshotFlow {
                    val visible = list.layoutInfo.visibleItemsInfo
                    comicStripRestoreOffset(list.isScrollInProgress, visible.isNotEmpty(),
                        visible.firstOrNull { it.index == target }?.size, viewportWidth, ratios[target], savedOffset)
                }.first { it != null }!!
                if (shift > 0 && !list.isScrollInProgress) list.scrollToItem(target, shift)
            }.join()
            snapshotFlow {
                val visible = list.layoutInfo.visibleItemsInfo
                val first = visible.firstOrNull() ?: return@snapshotFlow null
                val offset = (list.firstVisibleItemScrollOffset.toFloat() / first.size.coerceAtLeast(1)).coerceIn(0f, 1f)
                Triple(list.firstVisibleItemIndex, offset, comicStripCompleted(visible.last().index, pages.size, list.canScrollForward))
            }.collect { position ->
                if (position != null) {
                    val (index, offset, atEnd) = position
                    val changedEnd = stripReachedEnd != atEnd
                    stripReachedEnd = atEnd
                    currentPage = index
                    currentOffset = offset
                    save(force = changedEnd)
                }
            }
        }
        androidx.compose.foundation.lazy.LazyColumn(state = list, modifier = Modifier.fillMaxSize().onSizeChanged { viewportWidth = it.width }) {
            items(pages.size, key = { pages[it] }) { index ->
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val height = maxWidth * (ratios[index] ?: 1.5f).coerceAtLeast(.05f)
                    PageImage(index, Modifier.fillMaxWidth().height(height), strip = true, onAspect = { if (it > 0) ratios[index] = it else if (index !in ratios) ratios[index] = 1.5f })
                }
            }
        }
    }

    @Composable private fun PageImage(index: Int, modifier: Modifier, strip: Boolean = false, onAspect: (Float) -> Unit = {}) {
        var retry by remember(index) { mutableIntStateOf(0) }
        val local = remember(index, asset?.revision, retry) { mutableStateOf<File?>(null) }
        var failure by remember(local) { mutableStateOf<String?>(null) }
        var crop by remember(local) { mutableStateOf<android.graphics.Rect?>(null) }
        DisposableEffect(local) {
            visiblePages += index
            onDispose {
                visiblePages -= index
                local.value?.delete()
            }
        }
        LaunchedEffect(index, asset?.revision, retry, cropBorders) {
            failure = null
            // Changing the crop only needs the current raster, including for PDF and Komga.
            val retained = local.value
            var prepared: File? = null
            try {
                val (ratio, region) = withContext(Dispatchers.IO) {
                    val file = retained?.takeIf { it.isFile } ?: adjacentCache.take(index).also { prepared = it }
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeFile(file.path, bounds)
                    val region = if (cropBorders) comicContentRegion(file, bounds.outWidth, bounds.outHeight) else null
                    val ratio = if (region != null) region.height().toFloat() / region.width()
                        else if (bounds.outWidth > 0) bounds.outHeight.toFloat() / bounds.outWidth else 1.5f
                    ratio to region
                }
                crop = region
                onAspect(ratio)
                prepared?.let { local.value = it; prepared = null }
            }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { onAspect(-1f); failure = "第 ${index + 1} 页读取失败" }
            finally { prepared?.delete() }
        }
        Box(modifier) {
            val image = local.value
            if (image != null) key(image.path, mode, crop) {
                AndroidView(factory = { context -> SubsamplingScaleImageView(context).apply {
                    setMaxTileSize(1024)
                    if (strip) { isPanEnabled = false; isZoomEnabled = false }
                    setMinimumScaleType(if (mode == "长图") SubsamplingScaleImageView.SCALE_TYPE_START else SubsamplingScaleImageView.SCALE_TYPE_CENTER_INSIDE)
                    setOnImageEventListener(object : SubsamplingScaleImageView.DefaultOnImageEventListener() {
                        override fun onImageLoaded() {
                            loadedPages[index] = this@apply
                            if (strip || comicSpreadIndex(index, mode) == comicSpreadIndex(currentPage, mode)) save()
                        }
                        override fun onImageLoadError(e: Exception) { failure = "图片格式损坏或设备不支持" }
                        override fun onTileLoadError(e: Exception) { failure = "页面局部解码失败" }
                    })
                    setOnStateChangedListener(object : SubsamplingScaleImageView.OnStateChangedListener {
                        override fun onScaleChanged(newScale: Float, origin: Int) {}
                        override fun onCenterChanged(newCenter: PointF, origin: Int) {
                            if (!strip && index == currentPage && scale > 0 && origin != 0) {
                                val visible = height / scale
                                if (sHeight > visible) {
                                    currentOffset = ((newCenter.y - visible / 2) / (sHeight - visible)).coerceIn(0f, 1f)
                                    save()
                                }
                            }
                        }
                    })
                    setImage(ImageSource.uri(Uri.fromFile(image)).apply { crop?.let { region(it) } })
                } }, modifier = Modifier.fillMaxSize(), onRelease = { view ->
                    if (loadedPages[index] === view) loadedPages.remove(index)
                    view.setOnImageEventListener(null)
                    view.setOnStateChangedListener(null)
                    view.recycle()
                })
            }
            if (failure != null) Column(Modifier.padding(16.dp)) {
                Text(failure!!)
                TextButton(onClick = { retry++ }) { Text("重试本页") }
            }
            else if (image == null) CircularProgressIndicator(Modifier.padding(16.dp))
        }
    }

    private suspend fun preparePage(index: Int, priority: ResourcePriority): File = ResourceScheduler.process.run(priority) {
        val directory = File(cacheDir, "comic-pages").apply { mkdirs() }
        val result = File.createTempFile("page-", ".img", directory)
        try {
            val resource = requireNotNull(sourceAdapter).page(pages[index], result)
            renderAdapter.render(resource, result)
        } catch (e: Exception) { result.delete(); throw e }
    }
}

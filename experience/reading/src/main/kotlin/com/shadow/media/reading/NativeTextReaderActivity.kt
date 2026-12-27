@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.shadow.media.reading

import android.content.ClipData
import android.content.ClipboardManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.shadow.media.database.LibraryAssetEntity
import com.shadow.media.database.NovelPublicationEntity
import com.shadow.media.database.NovelReadingStateEntity
import com.shadow.media.library.*
import com.shadow.media.library.novelRowOffset
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/** TXT and Novel share the Legado-derived native layout and the existing atomic progress writer. */
class NativeTextReaderActivity : ComponentActivity() {
    private lateinit var library: LibraryRepository
    private lateinit var novel: NovelRepository
    private lateinit var source: NativeTextSource
    private lateinit var store: ReaderSettingsStore
    private val settingsBinding = ReaderSettingsBinding { key ->
        ReaderSettingsStore(getSharedPreferences("reader_book_" + key, MODE_PRIVATE),
            ReaderSettingsStore(getSharedPreferences("reader_preferences", MODE_PRIVATE)))
    }
    private var style by mutableStateOf(ReaderSettings())
    private val appearance get() = style.nativeAppearance()
    private val scriptConverter by lazy { ChineseDisplayConverter(assets) }
    private var chineseDisplay by mutableStateOf(ChineseDisplay.ORIGINAL)

    private fun storedChineseDisplay(key: String): ChineseDisplay {
        val stored = getSharedPreferences("reading_script", MODE_PRIVATE).getString(key, null)
        return ChineseDisplay.entries.firstOrNull { it.name == stored } ?: ChineseDisplay.ORIGINAL
    }

    private fun changeChineseDisplay(mode: ChineseDisplay) = navigate(flushProgress = false) {
        val item = requireNotNull(asset)
        val position = chapter?.locator(offset)
        val key = readerBookSettingsKey(item.id, publication)
        getSharedPreferences("reading_script", MODE_PRIVATE).edit { putString(key, mode.name) }
        open(item, position)
    }
    private var asset by mutableStateOf<LibraryAssetEntity?>(null)
    private var publication by mutableStateOf<NovelPublicationEntity?>(null)
    private var chapter by mutableStateOf<NativeTextChapter?>(null)
    private var state by mutableStateOf<NovelReadingStateEntity?>(null)
    private var menu by mutableStateOf(false)
    private var panel by mutableStateOf<String?>(null)
    private var busy by mutableStateOf(true)
    private var acquiring = true
    private var navigationJob: Job? = null
    private var message by mutableStateOf<String?>(null)
    private var unavailableChapter by mutableStateOf<NativeChapterRef?>(null)
    private var fatal by mutableStateOf<String?>(null)
    private var offset by mutableIntStateOf(0)
    private var pageLabel by mutableStateOf("")
    private var jumpHistory by mutableStateOf(NativeJumpHistory())
    private var preview by mutableStateOf<NativeReaderLocation?>(null)
    private var view: NativeTextView? = null
    private var session: ProgressSession? = null
    private var resumeWriter: Job? = null
    private var ignoredNarration: ProgressSession? = null
    private var observer: Job? = null
    private var sync: Job? = null
    private var prefetch: Job? = null
    private var narrationOffset by mutableIntStateOf(0)
    private var narrationChapter: String? = null
    private var followNarration by mutableStateOf(true)
    private var narrationAttached = false
    private var followJob: Job? = null
    private var narrating by mutableStateOf(false)
    private var excerpt by mutableStateOf<Pair<String, Int>?>(null)
    private var readerSearch = NativeSearchSession()
    private var earlierQuery by mutableStateOf<Pair<NativeSearchTarget, NativeMentionQuery>?>(null)
    private var nativeSaved: JSONObject? = null
    private var pendingShow: Triple<NativeTextChapter, String, Int>? = null
    private data class PreparedChapter(
        val asset: LibraryAssetEntity, val publication: NovelPublicationEntity?, val content: NativeTextChapter,
        val display: ChineseDisplay? = null, val rendered: NativeTextChapter? = null,
    )
    // Only the two verified neighbours; reuse their text and package metadata on a warm turn.
    private val warmedChapters = mutableMapOf<Int, PreparedChapter>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installReaderBackNavigation({ view?.selectedText?.isNotEmpty() == true || panel != null || excerpt != null || menu || acquiring && chapter != null }) {
            when { view?.clearSelection() == true -> Unit; excerpt != null -> excerpt = null; panel != null -> panel = null; menu -> menu = false; else -> navigationJob?.cancel() }
            applyWindow()
        }
        library = LibraryRepository(this); novel = NovelRepository(this, library); source = NativeTextSource(library, novel)
        store = ReaderSettingsStore(getSharedPreferences("reader_preferences", MODE_PRIVATE)); style = store.load()
        if (savedInstanceState?.getBoolean("contents_open") == true) {
            menu = true
            panel = "目录"
        }
        readerSearch = NativeSearchSession(savedInstanceState?.getInt("search_index") ?: 0, savedInstanceState?.getInt("search_pixels") ?: 0)
        readerSearch.executed = savedInstanceState?.getBoolean("search_executed") ?: false
        readerSearch.query.value = savedInstanceState?.getString("search_query").orEmpty()
        readerSearch.includeFuture.value = false
        readerSearch.confirmedOnly = savedInstanceState?.getBoolean("search_confirmed_only") == true
        jumpHistory = NativeJumpHistory.restore(savedInstanceState?.getString("jump_history"))
        nativeSaved = savedInstanceState?.getString("native_locator")?.let { runCatching { JSONObject(it) }.getOrNull() }
        lifecycleScope.launch {
            ReaderNarrationService.state.collectLatest { playing ->
                if (playing.session == null || ReaderNarrationService.activeSession?.second?.let { it === ignoredNarration } == true) {
                    narrationAttached = false
                    narrating = false
                    followJob?.cancel()
                    view?.highlightSentence(null)
                    return@collectLatest
                }
                val id = playing.assetId ?: return@collectLatest
                if (!sameNarrationBook(id)) {
                    narrating = false
                    narrationAttached = false
                    view?.highlightSentence(null)
                    return@collectLatest
                }
                narrationAttached = true
                resumeWriter?.cancel()
                session = ReaderNarrationService.activeSession?.takeIf { it.first == asset?.id }?.second
                narrating = playing.playing
                if (playing.error != null) message = playing.error
                val locator = playing.locator?.let(::JSONObject) ?: return@collectLatest
                narrationChapter = locator.optJSONObject("native_text")?.optString("chapter_id")
                narrationOffset = chapter?.takeIf { it.ref.id == narrationChapter }?.restore(locator)
                    ?: locator.optJSONObject("native_text")?.optInt("offset") ?: 0
                if (!playing.playing) view?.highlightSentence(null)
                if (!canFollowSpeech() || narrationChapter == null) return@collectLatest
                if (chapter?.ref?.id != narrationChapter) loadSpeechPosition(playing.session)
                else view?.followSpeech(narrationOffset, playing.playing)
            }
        }
        val transparent = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = transparent, navigationBarStyle = transparent)
        applyWindow()
        setContent { Chrome() }
        lifecycleScope.launch {
            try {
                val item = requireNotNull((savedInstanceState?.getString("active_asset") ?: intent.getStringExtra("assetId"))?.let { library.dao.asset(it) }) { "图书已移除" }
                val pub = novel.dao.publication(item.id)
                val locator = nativeSaved ?: intent.getStringExtra("novelLocator")?.let(::JSONObject)
                    ?: pub?.let { novel.dao.state(NovelRepository.stateId(it.scope, it.workId))?.localPosition?.takeIf(String::isNotBlank)?.let(::JSONObject)?.let { p -> NovelPublicationMap(JSONObject(it.mappingJson)).locator(p) } }
                    ?: library.dao.progress(item.id)?.locatorJson?.let(::JSONObject)
                open(item, locator, savePosition = savedInstanceState == null && item.format == "txt" &&
                    intent.getBooleanExtra("continueRevisit", false))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { acquiring = false; busy = false; fatal = e.message ?: "正文打开失败" }
        }
    }
    private suspend fun open(item: LibraryAssetEntity, locator: JSONObject?, lastPage: Boolean = false, savePosition: Boolean = false,
        forceNewSession: Boolean = false) {
        val pub = novel.dao.publication(item.id)
        require(item.format == "txt" || pub != null) { "此阅读器支持 TXT 和 Novel 正文" }
        val content = source.chapter(item, pub, locator?.optString("href"),
            if (locator?.optJSONObject("native_text") == null) locator?.optJSONObject("locations")?.optDouble("progression", 0.0)?.takeIf { it.isFinite() } else null)
        openPrepared(PreparedChapter(item, pub, content), locator, lastPage, savePosition, forceNewSession)
    }
    private suspend fun openPrepared(prepared: PreparedChapter, locator: JSONObject?, lastPage: Boolean = false, savePosition: Boolean = false,
        forceNewSession: Boolean = false, following: Long? = null) {
        val (item, pub, raw) = prepared
        val display = storedChineseDisplay(readerBookSettingsKey(item.id, pub))
        val content = prepared.rendered?.takeIf { prepared.display == display } ?: scriptConverter.chapter(raw, display)
        val target = if (following == null) locator else {
            if (!canFollowSpeech() || ReaderNarrationService.activeSession?.first != item.id) return
            ReaderNarrationService.state.value.locationFor(following, item.id, content.ref.id) ?: return
        }
        chineseDisplay = display
        val restored = if (lastPage) content.text.length else content.restore(target)
        val sameWork = pub != null && pub.scope == publication?.scope && pub.workId == publication?.workId
        if (pub != null && !sameWork) novel.beginReading(pub, locator ?: content.locator(restored))
        val voiceState = ReaderNarrationService.state.value
        val voiceAsset = voiceState.assetId
        val voiceWindow = if (voiceAsset != null && pub != null && voiceAsset != item.id && voiceState.session != null)
            novel.dao.publication(voiceAsset) else null
        val speech = ReaderNarrationService.activeSession?.takeIf { it.first == item.id && it.second !== ignoredNarration }
        narrationAttached = !forceNewSession && voiceState.session != null && ReaderNarrationService.state.value.session == voiceState.session &&
            (voiceAsset == item.id || pub != null && voiceWindow != null && pub.scope == voiceWindow.scope &&
                pub.workId == voiceWindow.workId && pub.versionId == voiceWindow.versionId) &&
            (ignoredNarration == null || ReaderNarrationService.activeSession?.second !== ignoredNarration)
        resumeWriter?.cancel()
        val newSession = when {
            forceNewSession -> ProgressWriter.begin(library, item)
            speech != null -> speech.second
            // Browsing a different window must leave the narrator's writer in charge.
            narrationAttached -> null
            sameWork && savePosition && asset?.id != item.id -> ProgressWriter.beginChapter(library, item)
            asset?.id != item.id || session == null -> ProgressWriter.begin(library, item)
            else -> session
        }
        val (bookStore, bookStyle) = settingsBinding.bind(readerBookSettingsKey(item.id, pub), style)
        store = bookStore; style = bookStyle
        asset = item; publication = pub; chapter = content; offset = restored; session = newSession
        if (!sameWork && !savePosition && content.rulesWarning.isNotBlank()) message = content.rulesWarning
        if (!narrationAttached && narrationChapter != content.ref.id) {
            val saved = getSharedPreferences("reader_narration", MODE_PRIVATE).getString(item.id, null)
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
            narrationOffset = if (saved?.optJSONObject("native_text")?.optString("chapter_id") == content.ref.id) content.restore(saved) else restored
            narrationChapter = content.ref.id
        }
        if (pub != null && !sameWork) {
            observer?.cancel()
            observer = lifecycleScope.launch { novel.observe(pub.scope, pub.workId).collectLatest { state = it } }
        } else if (pub == null) { observer?.cancel(); state = null }
        prefetch?.cancel()
        warmedChapters.clear()
        saveAfterLayout = savePosition
        pendingShow = Triple(content, item.title, restored)
        acquiring = false
        view?.let { it.isEnabled = false; it.show(content, item.title, restored, appearance); pendingShow = null }
        prefetchFollowing(pub, content.ref.rowOffset)
        val hints = getSharedPreferences("reader_hints", MODE_PRIVATE)
        if (!hints.getBoolean("gestures", false)) {
            message = "轻点中间打开菜单，左右两侧翻页；长按文字可选句。更多中可再次查看手势帮助。"
            hints.edit { putBoolean("gestures", true) }
        }
    }
    private fun prefetchFollowing(pub: NovelPublicationEntity?, ordinal: Int) {
        prefetch?.cancel()
        prefetch = lifecycleScope.launch {
            warmAdjacent(pub, ordinal)
            if (pub == null || LibraryResources.offlineOnly) return@launch
            repeat(3) { attempt ->
                try {
                    withContext(Dispatchers.IO) {
                        novel.cache.prefetch(novel.connection(pub.scope), pub, ordinal) {
                            withContext(Dispatchers.Main.immediate) { warmAdjacent(pub, ordinal) }
                        }
                    }
                    return@launch
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { if (attempt < 2) delay(5_000L * (attempt + 1)) }
            }
        }
    }

    private suspend fun warmAdjacent(pub: NovelPublicationEntity?, ordinal: Int) {
        val item = asset ?: return
        val origin = chapter ?: return
        val display = chineseDisplay
        for (direction in listOf(1, -1)) {
            try {
                val cached = warmedChapters[direction]?.takeIf { it.display == display }
                val prepared = cached ?: withContext(Dispatchers.IO) {
                    val neighbour = if (pub == null) {
                        val ref = source.local(item).getOrNull(ordinal + direction)?.ref ?: return@withContext null
                        PreparedChapter(item, null, source.chapter(item, null, ref.href))
                    } else {
                        val mapping = NovelPublicationMap(JSONObject(pub.mappingJson))
                        val row = mapping.chapters.firstOrNull { it.novelRowOffset() == ordinal + direction }
                            ?: novel.cache.adjacent(pub.scope, pub.workId, pub.versionId, ordinal, direction)?.chapter
                            ?: novel.cache.cachedChapterAt(pub, ordinal + direction)
                            ?: return@withContext null
                        val id = row.getString("id")
                        val target = if (mapping.chapter(id) != null) item else
                            novel.cachedChapter(pub.scope, pub.workId, pub.versionId, id)?.asset ?: return@withContext null
                        val window = if (target.id == item.id) pub else novel.dao.publication(target.id) ?: return@withContext null
                        PreparedChapter(target, window, source.chapter(target, window, "chapters/" + id + ".xhtml").also { require(it.ref.id == id) })
                    }
                    neighbour.copy(display = display, rendered = scriptConverter.chapter(neighbour.content, display))
                } ?: continue
                currentCoroutineContext().ensureActive()
                if (origin !== chapter || display != chineseDisplay) return
                warmedChapters[direction] = prepared
                view?.prepareChapter(requireNotNull(prepared.rendered), direction == 1, prepared.asset.title)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* One missing neighbour must not prevent the other from warming. */ }
        }
    }

    private fun positionChanged(value: Int, user: Boolean) {
        offset = value
        pageLabel = view?.let { "${it.pageIndex + 1} / ${it.document?.pages?.size ?: 1} 页" }.orEmpty()
        if (user && narrationAttached) detachSpeechPosition()
        if (!user || busy || narrationAttached) return
        val content = chapter ?: return
        if (session == null) {
            val item = asset ?: return
            if (resumeWriter?.isActive == true) return
            resumeWriter = lifecycleScope.launch {
                try {
                    val next = ProgressWriter.begin(library, item)
                    if (chapter === content && asset == item && !busy && !narrationAttached && session == null) {
                        session = next
                        positionChanged(offset, true)
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { message = "未能接管本机进度，请重新打开本书" }
            }
            return
        }
        val locator = content.locator(value)
        val fraction = (content.ref.rowOffset + value.toDouble() / content.text.length.coerceAtLeast(1)) / content.total.coerceAtLeast(1)
        session?.let { ProgressWriter.save(library, it, "text", locator, fraction, publication == null && value >= content.text.length - 1 && content.ref.ordinal == content.total - 1) }
        if (publication != null) {
            sync?.cancel(); sync = lifecycleScope.launch { delay(1000); ProgressWriter.flush(); NovelRepository.schedule(this@NativeTextReaderActivity) }
        }
    }
    private fun invalidateSource() { prefetch?.cancel(); warmedChapters.clear(); source.invalidate() }
    private fun navigate(flushProgress: Boolean = true, browsing: Boolean = false, block: suspend () -> Unit) {
        if (busy) return
        resumeWriter?.cancel()
        if (narrationAttached) detachSpeechPosition()
        if (!browsing) stopAloud()
        acquiring = true; busy = true; view?.isEnabled = false
        navigationJob = lifecycleScope.launch {
            try { if (flushProgress) ProgressWriter.flush(); block() }
            catch (e: CancellationException) { busy = false; view?.isEnabled = true; view?.boundaryResolved(); throw e }
            catch (e: Exception) {
                busy = false
                view?.isEnabled = true
                view?.boundaryResolved()
                if (e is NovelChapterMissing) unavailableChapter = e.chapter
                else message = e.message ?: "章节获取失败，当前内容已保留"
            }
            finally { acquiring = false }
        }
    }
    private fun location(): NativeReaderLocation? = asset?.let { item -> chapter?.let { NativeReaderLocation(item.id, it.locator(offset).toString()) } }
    private fun closePanel() { panel = null; menu = false; applyWindow() }
    private fun seekChapter(ratio: Float) {
        val origin = location()
        if (narrationAttached) detachSpeechPosition()
        view?.seek(((chapter?.text?.length ?: 0) * ratio).toInt())
        jumpHistory = jumpHistory.remember(origin, location())
    }
    private fun openChapter(ref: NativeChapterRef) {
        if (ref.id == chapter?.ref?.id) {
            closePanel()
            return
        }
        navigate(flushProgress = false, browsing = true) {
            val origin = location()
            loadChapter(ref, false)
            jumpHistory = jumpHistory.remember(origin, location())
            closePanel()
        }
    }
    private fun continuePreview(prepared: NovelRepository.Prepared) {
        ignoredNarration = ReaderNarrationService.activeSession?.second
        narrationAttached = false
        followJob?.cancel()
        narrating = false
        followNarration = false
        navigate {
            val origin = location()
            // continueRevisit already committed Novel progress and revoked the old writer.
            // TXT uses the same one-shot post-layout save as an explicit chapter turn.
            open(prepared.asset, JSONObject(requireNotNull(prepared.locator)),
                savePosition = prepared.asset.format == "txt", forceNewSession = true)
            jumpHistory = jumpHistory.remember(origin, location())
            closePanel()
        }
    }
    private fun returnFromJump(ahead: Boolean = false) = navigate(browsing = true) {
        val origin = location()
        val target = (if (ahead) jumpHistory.forward else jumpHistory.locations).lastOrNull()
        if (target == null) { busy = false; view?.isEnabled = true }
        else {
            val pub = publication
            if (pub == null) check(target.assetId == asset?.id) { "本机文件已经变化" }
            else {
                val previous = novel.dao.publication(target.assetId)
                check(previous != null && previous.scope == pub.scope && previous.workId == pub.workId) {
                    "跳转记录不属于当前账号或作品"
                }
            }
            val prepared = novel.bookmarkTarget(target.assetId, target.locator)
            open(prepared.asset, JSONObject(prepared.locator ?: target.locator), savePosition = true)
            jumpHistory = jumpHistory.moved(origin, ahead)
            closePanel()
        }
    }
    private suspend fun loadChapter(ref: NativeChapterRef, end: Boolean = false) {
        warmedChapters.values.firstOrNull { it.content.ref.id == ref.id }?.let {
            openPrepared(it, JSONObject().put("href", ref.href), end, savePosition = true)
            return
        }
        val currentAsset = requireNotNull(asset)
        val pub = publication
        if (pub == null) open(currentAsset, JSONObject().put("href", ref.href), end, savePosition = true)
        else {
            val inPackage = withContext(Dispatchers.IO) {
                NovelPublicationMap(JSONObject(pub.mappingJson)).chapter(ref.id) != null
            }
            val prepared = if (inPackage) NovelRepository.Prepared(currentAsset, null) else {
                try {
                    novel.cachedChapter(pub.scope, pub.workId, pub.versionId, ref.id)
                        ?: novel.prepare(novel.connection(pub.scope), pub.workId, pub.versionId, ref.id)
                } catch (error: NovelApiException) {
                    if (error.isMissingNovelChapter()) throw NovelChapterMissing(ref, error)
                    throw error
                }
            }
            open(prepared.asset, JSONObject().put("href", ref.href), end, savePosition = true)
        }
    }
    private var saveAfterLayout = false
    private fun boundary(direction: Int) = navigate(flushProgress = false, browsing = true) {
        val current = requireNotNull(chapter)
        val next = adjacent(current.ref.rowOffset, direction)
        if (next == null) {
            busy = false; view?.isEnabled = true
            if (direction > 0 && publication == null) view?.seek(current.text.length)
            view?.boundaryResolved(if (direction > 0) "已到本书末尾" else "已到本书开头")
        } else loadChapter(next, direction < 0)
    }
    private fun skipChapter(direction: Int) = navigate(flushProgress = false, browsing = true) {
        val origin = location()
        val next = adjacent(requireNotNull(chapter).ref.rowOffset, direction)
        if (next == null) {
            busy = false; view?.isEnabled = true
            message = if (direction > 0) "已到本书末尾" else "已到本书开头"
        } else {
            loadChapter(next)
            jumpHistory = jumpHistory.remember(origin, location())
            closePanel()
        }
    }
    private suspend fun adjacent(ordinal: Int, direction: Int): NativeChapterRef? {
        warmedChapters[direction]?.takeIf { chapter?.ref?.rowOffset == ordinal }?.let { return it.content.ref }
        val pub = publication ?: return source.local(requireNotNull(asset)).getOrNull(ordinal + direction)?.ref
        return withContext(Dispatchers.IO) {
            val mapping = NovelPublicationMap(JSONObject(pub.mappingJson))
            val row = mapping.chapters.firstOrNull { it.novelRowOffset() == ordinal + direction }
                ?: novel.adjacentChapter(pub, ordinal, direction)
            row?.let(::ref)
        }
    }
    private fun ref(json: JSONObject) = NativeChapterRef(json.getString("id"), json.optString("title"), json.getInt("ordinal"),
        "chapters/${json.getString("id")}.xhtml", json.optBoolean("readable", true), json.novelRowOffset())
    private fun update(value: ReaderSettings) {
        if (value.leftHanded != style.leftHanded) message = if (value.leftHanded) "左手点击：左侧下一页，中央菜单，右侧上一页" else "常规点击：左侧上一页，中央菜单，右侧下一页"
        style = value.normalized(); store.save(style); view?.configure(appearance); applyWindow() }
    private fun applyWindow() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            isAppearanceLightStatusBars = appearance.paper != ReaderPaper.NIGHT; isAppearanceLightNavigationBars = appearance.paper != ReaderPaper.NIGHT
            // Keep the clock and battery visible without changing the viewport when opening menus.
            show(WindowInsetsCompat.Type.statusBars())
            if (style.fullScreen) hide(WindowInsetsCompat.Type.navigationBars()) else show(WindowInsetsCompat.Type.navigationBars())
        }
        window.setBackgroundDrawable(appearance.paper.background.toDrawable())
        if (style.keepAwake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply { screenBrightness = style.brightness }
    }
    private fun toggleMenu() {
        if (style.haptics) view?.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        menu = !menu; applyWindow()
    }
    private var savingMark by mutableStateOf(false)
    private var undoMark: String? = null
    private fun mark(location: JSONObject, note: String) {
        if (savingMark) return
        val item = asset ?: return
        savingMark = true
        lifecycleScope.launch {
            try {
                val id = java.util.UUID.randomUUID().toString()
                library.dao.putAnnotation(com.shadow.media.database.ContentAnnotationEntity(id, item.id,
                    location.toString(), note, System.currentTimeMillis()))
                undoMark = id
                excerpt = null
                message = "已保存书签或摘录"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "尚未保存，请重试或复制文字" }
            finally { savingMark = false }
        }
    }
    private fun resolve(remote: Boolean) = navigate {
        val pub = requireNotNull(publication)
        if (remote) {
            val prepared = novel.useRemote(pub.scope, pub.workId, session)
            open(prepared.asset, prepared.locator?.let(::JSONObject))
        } else { novel.keepLocal(pub.scope, pub.workId); busy = false; view?.isEnabled = true }
    }
    private fun switchSource(version: String, chapterId: String?, expectedHash: String? = null) = navigate(browsing = true) {
        val pub = requireNotNull(publication)
        val origin = location()
        val connection = novel.connection(pub.scope)
        val prepared = novel.prepare(connection, pub.workId, version, chapterId, deferProgress = true)
        val next = requireNotNull(novel.dao.publication(prepared.asset.id))
        require(next.scope == pub.scope && next.workId == pub.workId && next.versionId == version)
        val locator = prepared.locator?.let(::JSONObject)
        val content = source.chapter(prepared.asset, next, locator?.optString("href"))
        require(chapterId == null || chapterId == content.ref.id)
        check(expectedHash == null || content.rulesWarning.isBlank() && expectedHash == content.textHash) {
            "本机正文与试读内容不一致，请先更新缓存，当前书源已保留"
        }
        currentCoroutineContext().ensureActive()
        check(novel.connection(pub.scope) == connection && publication == pub) { "书源已变更，请重新选择" }
        val voice = ReaderNarrationService.state.value
        val speech = ReaderNarrationService.activeSession?.takeIf { narrationAttached && it.first == voice.assetId }
        check(!narrationAttached || voice.session == null || speech != null) { "朗读正在换章，请稍后再切换书源" }
        openPrepared(PreparedChapter(prepared.asset, next, content), locator, savePosition = true, forceNewSession = true)
        if (speech != null && ReaderNarrationService.activeSession?.second === speech.second) {
            ignoredNarration = speech.second
            ReaderNarrationService.command(this, ReaderNarrationService.STOP)
        }
        narrationAttached = false
        narrating = false
        jumpHistory = jumpHistory.remember(origin, location())
        closePanel()
    }
    private fun stopAloud() {
        if (narrating) ReaderNarrationService.command(this, ReaderNarrationService.PAUSE)
        narrating = false
    }
    private fun speak(fromHere: Boolean = false) {
        if (narrating && !fromHere) { stopAloud(); return }
        val current = chapter ?: return
        val item = asset ?: return
        val ticket = ReaderNarrationService.requests.reserve()
        val pub = publication
        val start = current.locator(offset).toString()
        followNarration = true
        lifecycleScope.launch {
            val preferences = getSharedPreferences("reader_narration", MODE_PRIVATE)
            val saved = if (fromHere) null else (preferences.getString("resume:" + narrationBookKey(item.id, pub), null)
                ?: pub?.let { preferences.getString("resume:" + LibraryRepository.digest(it.scope + ":" + it.workId), null) })
                ?.let { runCatching { JSONObject(it) }.getOrNull() }
            val legacy = if (fromHere) null else preferences.getString(item.id, null)
            val resumed = saved?.optString("asset")?.let { library.dao.asset(it) }
            val resumedPub = resumed?.let { novel.dao.publication(it.id) }
            if (asset?.id != item.id || chapter !== current) return@launch
            val sameBook = resumed != null && narrationBookKey(resumed.id, resumedPub) == narrationBookKey(item.id, pub)
            val target = if (sameBook) resumed.id else item.id
            val locator = if (sameBook) saved.optJSONObject("locator")?.toString() else null
            ReaderNarrationService.command(this@NativeTextReaderActivity, ReaderNarrationService.PLAY, target,
                locator ?: legacy ?: start, ticket) { putExtra("book_key", narrationBookKey(item.id, pub)) }
        }
    }
    private suspend fun sameNarrationBook(id: String): Boolean {
        if (id == asset?.id) return true
        val pub = novel.dao.publication(id) ?: return false
        return pub.scope == publication?.scope && pub.workId == publication?.workId && pub.versionId == publication?.versionId
    }

    private fun canFollowSpeech() = followNarration && !busy && !menu && panel == null && excerpt == null &&
        lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) && view?.canFollowSpeech == true

    private fun detachSpeechPosition() {
        followNarration = false
        followJob?.cancel()
        view?.highlightSentence(null)
    }

    private fun followSpeech() {
        val current = ReaderNarrationService.state.value.session ?: return
        closePanel()
        followNarration = true
        followJob?.cancel()
        view?.postOnAnimation {
            if (followNarration && !busy && panel == null && excerpt == null && !menu) {
                view?.gesturesEnabled = true
                loadSpeechPosition(current)
            }
        }
    }

    private fun loadSpeechPosition(expected: Long) {
        if (followJob?.isActive == true) return
        followJob = lifecycleScope.launch {
            try {
                while (isActive && canFollowSpeech()) {
                    val state = ReaderNarrationService.state.value.takeIf { it.session == expected } ?: return@launch
                    val id = state.assetId ?: return@launch
                    if (!sameNarrationBook(id)) return@launch
                    val locator = state.locator?.let(::JSONObject) ?: return@launch
                    val chapterId = locator.optJSONObject("native_text")?.optString("chapter_id") ?: return@launch
                    val current = chapter
                    if (id == asset?.id && current != null && current.ref.id == chapterId) {
                        val latest = ReaderNarrationService.state.value.locationFor(expected, id, chapterId) ?: continue
                        if (canFollowSpeech()) view?.followSpeech(current.restore(latest), state.playing)
                        return@launch
                    }
                    val item = library.dao.asset(id) ?: return@launch
                    val pub = novel.dao.publication(id)
                    val content = source.chapter(item, pub, locator.optString("href"))
                    if (content.ref.id != chapterId) return@launch
                    openPrepared(PreparedChapter(item, pub, content), locator, following = expected)
                    if (chapter?.ref?.id == chapterId || ReaderNarrationService.activeSession?.first != ReaderNarrationService.state.value.assetId) return@launch
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "暂时无法回到朗读位置" }
        }
    }

    @Composable private fun Chrome() {
        MaterialTheme(colorScheme = readerColorScheme(appearance.paper)) {
            val writerError by ProgressWriter.error.collectAsState()
            val snackbar = remember { SnackbarHostState() }
            val sourceState = remember(publication?.scope, publication?.workId) { NovelReaderSourceState() }
            var wordOptions by remember(asset?.id, chapter) { mutableStateOf<NativeMentionQuery?>(null) }
            val gesturesAllowed by rememberUpdatedState(!menu && panel == null && excerpt == null && wordOptions == null)
            wordOptions?.let { selected ->
                val current = chapter
                val id = asset?.id
                if (id != null && current != null && selected.boundary.accepts(current)) {
                    ReaderSelectionOptions(readerBookSettingsKey(id, publication), current, selected, novel, publication,
                        close = { wordOptions = null }, refresh = {
                            view?.refreshWords()
                            if (readerSearch.confirmedOnly) readerSearch.edit(readerSearch.query.value, false)
                        })
                }
            }
            fun showPanel(target: String) {
                if (target == "书源") sourceState.selectedVersion = null
                panel = target
                applyWindow()
            }
            val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                if (uri != null) lifecycleScope.launch {
                    try { val (id, name) = ReaderFonts(this@NativeTextReaderActivity).import(uri); update(style.copy(customFontId = id, customFontName = name)); message = "已应用字体：$name" }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { message = e.message ?: "字体导入失败，原设置已保留" }
                }
            }
            LaunchedEffect(message) {
                val text = message ?: return@LaunchedEffect
                val undo = undoMark
                undoMark = null
                val result = snackbar.showSnackbar(text, actionLabel = if (undo != null) "撤销" else null)
                if (result == SnackbarResult.ActionPerformed && undo != null) library.dao.removeAnnotation(undo)
                if (message == text) message = null
            }
            LaunchedEffect(publication?.scope) {
                val scope = publication?.scope ?: return@LaunchedEffect
                val previous = novel.textRules(scope).optInt("revision")
                try {
                    val fresh = novel.textRules(scope, refresh = true)
                    if (fresh.optInt("revision") != previous) {
                        snapshotFlow { busy }.first { !it }
                        if (publication?.scope == scope) {
                            val locator = chapter?.locator(offset)
                            invalidateSource()
                            navigate { asset?.let { open(it, locator) } }
                        }
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { /* Cached rules remain available when offline or on an older service. */ }
            }
            BoxWithConstraints(Modifier.fillMaxSize().background(Color(appearance.paper.background))
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))) {
                ReaderPaperBackground(appearance, Modifier.matchParentSize())
                val density = LocalDensity.current
                val paperTopInset = WindowInsets.statusBars.getTop(density)
                val paperBottomInset = if (style.fullScreen) 0 else WindowInsets.navigationBars.getBottom(density)
                val compactControls = maxHeight < 480.dp
                AndroidView(factory = { context -> NativeTextView(context).also { reader ->
                    view = reader
                    reader.onMenu = ::toggleMenu; reader.onBoundary = ::boundary; reader.onPosition = ::positionChanged
                    reader.onSettings = { gesture ->
                        update(style.copy(fontSize = gesture.fontSize, brightness = gesture.brightness))
                    }
                    reader.onReadFromSelection = { point ->
                        followNarration = true
                        asset?.let { item -> chapter?.let { current ->
                            ReaderNarrationService.command(this@NativeTextReaderActivity, ReaderNarrationService.PLAY,
                                item.id, current.locator(point).toString()) {
                                putExtra("book_key", narrationBookKey(item.id, publication))
                            }
                        } }
                    }
                    reader.onExcerpt = { text, position -> excerpt = text to position }
                    reader.onWordOptions = { selected -> if (!busy) wordOptions = selected }
                    reader.onEarlierMentions = { selected, lookup ->
                        val item = asset
                        val current = chapter
                        if (item != null && current != null && current.ref.id == selected.ref.id &&
                            current.layoutHash == selected.layoutHash && lookup.boundary.accepts(current) && !busy) {
                            earlierQuery = nativeSearchTarget(item, publication, lookup.boundary) to lookup
                            showPanel("前面出现过吗")
                        } else message = "章节已变化，请重新选择正文"
                    }
                    reader.onBrightnessPreview = { brightness -> window.attributes = window.attributes.apply { screenBrightness = brightness ?: style.brightness } }
                    reader.onError = { fatal = it; busy = false }
                    reader.onReady = ready@{
                        if (acquiring) return@ready
                        busy = false
                        reader.isEnabled = true
                        // Cached chapters can finish before the next AndroidView update.
                        reader.gesturesEnabled = gesturesAllowed
                        // A resize or initial zero-size view may have missed the first warm layout.
                        warmedChapters[1]?.let { next ->
                            next.rendered?.let { rendered ->
                                lifecycleScope.launch {
                                    try { reader.prepareChapter(rendered, true, next.asset.title) }
                                    catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { /* A preview failure must not interrupt reading. */ }
                                }
                            }
                        }
                        if (saveAfterLayout) { saveAfterLayout = false; positionChanged(reader.readingOffset, true) }
                    }
                    pendingShow?.let { (content, title, restored) -> reader.show(content, title, restored, appearance); pendingShow = null }
                } }, update = {
                    it.onWordOptions = { selected -> if (!busy) wordOptions = selected }
                    it.wordScope = asset?.let { item -> readerBookSettingsKey(item.id, publication) }
                    it.gesturesEnabled = !busy && gesturesAllowed
                    it.setPaperInsets(paperTopInset, paperBottomInset)
                }, modifier = Modifier.fillMaxSize().statusBarsPadding()
                    .then(if (style.fullScreen) Modifier else Modifier.navigationBarsPadding()))
                var showLoading by remember { mutableStateOf(false) }
                val openingBook = busy && chapter == null
                LaunchedEffect(openingBook) {
                    showLoading = false
                    if (openingBook) { delay(220); showLoading = true }
                }
                if (openingBook && showLoading) LinearProgressIndicator(Modifier.fillMaxWidth().statusBarsPadding().align(Alignment.TopCenter))
                fatal?.let { text -> Column(Modifier.align(Alignment.Center).padding(28.dp)) { Text(text); TextButton(onClick = { finish() }) { Text("返回书架") } } }
                if (menu) {
                    Box(Modifier.fillMaxSize().clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { menu = false; applyWindow() })
                }
                    AnimatedVisibility(menu, Modifier.align(Alignment.TopCenter), enter = fadeIn(tween(160)) + slideInVertically(tween(160)) { -it / 3 }, exit = fadeOut(tween(120))) {
                        val status = when {
                            state?.conflictJson?.isNotBlank() == true -> "进度有冲突，请选择保留的位置"
                            state?.message?.isNotBlank() == true -> state?.message
                            else -> chapter?.rulesWarning?.takeIf { it.isNotBlank() }
                        }
                        NativeReaderHeader(asset?.title.orEmpty(), chapter?.ref?.title.orEmpty(), writerError ?: status, menu && !busy,
                            onBack = { finish() }, onClose = { menu = false; applyWindow() },
                            onBookmark = { chapter?.let { mark(it.locator(offset), it.ref.title) } },
                            night = style.paper == ReaderPaper.NIGHT, onToggleNight = { update(style.toggleNight()) },
                            sources = publication != null,
                            onPanel = ::showPanel,
                            conflict = if (state?.conflictJson?.isNotBlank() == true) ({
                                FlowRow(Modifier.padding(horizontal = 12.dp)) {
                                    TextButton(onClick = { showPanel("核对进度") }, enabled = !busy) { Text("核对原文") }
                                    TextButton(onClick = { resolve(false) }, enabled = !busy) { Text("保留本机进度") }
                                    TextButton(onClick = { resolve(true) }, enabled = !busy) { Text("使用云端进度") }
                                }
                            }) else null)
                    }
                    AnimatedVisibility(menu, Modifier.align(Alignment.BottomCenter), enter = fadeIn(tween(180)) + slideInVertically(tween(180)) { it / 3 }, exit = fadeOut(tween(120))) {
                        NativeReaderControls(chapter?.ref?.title.orEmpty(), pageLabel,
                            (offset.toFloat() / (chapter?.text?.length ?: 1).coerceAtLeast(1)).coerceIn(0f, 1f),
                            menu && !busy && chapter != null, narrating, jumpHistory.locations.isNotEmpty(),
                            onReturn = { returnFromJump() }, onForward = if (jumpHistory.forward.isEmpty()) null else ({ returnFromJump(true) }),
                            onSeek = ::seekChapter, onPrevious = { skipChapter(-1) }, onNext = { skipChapter(1) },
                            onSpeak = { speak() }, onPanel = ::showPanel, compact = compactControls)
                    }
                if (panel == null) SnackbarHost(snackbar, Modifier.align(if (menu) Alignment.Center else Alignment.BottomCenter)
                    .navigationBarsPadding().padding(12.dp))
            }
            val browsingContents = panel == "目录" || (panel == "书源" && sourceState.selectedVersion != null)
            if (panel != null) ReaderModalBottomSheet(
                heightFraction = if (panel == "排版") .58f else .92f,
                sheetGesturesEnabled = !browsingContents,
                dragHandle = if (browsingContents) null else ({ BottomSheetDefaults.DragHandle() }),
                onDismissRequest = { panel = null; applyWindow() },
            ) {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
                        Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(panel.orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                            IconButton(onClick = { panel = null; applyWindow() }) { Icon(Icons.Rounded.Close, "关闭面板") }
                        }
                        when (panel) {
                            "核对进度" -> state?.takeIf { it.conflictJson.isNotBlank() }?.let { snapshot ->
                                NovelProgressComparison(novel, snapshot) { panel = null; applyWindow() }
                            } ?: Text("进度已更新")
                            "听读" -> NarrationControls(onFromHere = { speak(true) }, onFollow = ::followSpeech, onContinue = { speak() })
                            "排版" -> Column(Modifier.weight(1f)) {
                                Row {
                                    TextButton(onClick = { store.followDefaults(); style = store.load(); view?.configure(appearance); applyWindow() }) { Text("跟随默认") }
                                    TextButton(onClick = { store.makeDefault(style) }) { Text("设为默认排版") }
                                }
                                FlowRow {
                                    ChineseDisplay.entries.forEach { display ->
                                        FilterChip(chineseDisplay == display, { if (chineseDisplay != display) changeChineseDisplay(display) },
                                            label = { Text(display.label) })
                                    }
                                }
                                ReaderPreferencesPanel(style, ::update, nativeText = true,
                                importFont = { fontPicker.launch(arrayOf("font/*", "application/x-font-ttf", "application/vnd.ms-opentype", "application/octet-stream")) }, encoding = if (asset?.format == "txt") ({
                                Text("文本编码：${asset?.let { library.textEncoding(it.id) }}")
                                FlowRow { listOf("自动", "UTF-8", "GB18030", "Big5", "UTF-16LE", "UTF-16BE").forEach { encoding -> TextButton(onClick = {
                                    navigate { val item = requireNotNull(asset); val locator = chapter?.locator(offset); library.setTextEncoding(item.id, encoding); invalidateSource(); session = null; open(item, locator) }
                                }) { Text(encoding) } } }
                            }) else null) }
                            "更多" -> NativeReaderMoreTools(publication != null, !busy,
                                onStart = { seekChapter(0f); closePanel() }, onPanel = ::showPanel)
                            "目录" -> asset?.let { item -> chapter?.let { content ->
                                Row {
                                    TextButton(onClick = { panel = "目录" }) { Text("目录") }
                                    TextButton(onClick = { panel = "书签" }) { Text("书签与摘录") }
                                }
                                NativeReaderContentsPanel(item, publication, content, source, novel, !busy, ::openChapter) { point ->
                                    if (chapter === content && !busy) {
                                        val origin = location()
                                        view?.seek(point)
                                        jumpHistory = jumpHistory.remember(origin, location())
                                        closePanel()
                                    }
                                }
                            } }
                            "书源" -> publication?.let { pub -> chapter?.let { content ->
                                NovelReaderSourcesPanel(novel, pub, asset?.title.orEmpty(), content.ref.title, !busy, sourceState,
                                    content.ref.id, content.ref.rowOffset,
                                    onVerifiedOpen = { version, chapterId, hash -> switchSource(version, chapterId, hash) },
                                    onOpen = { version, chapterId -> switchSource(version, chapterId) })
                            } }
                            "替换" -> NovelTextRulesPanel(novel, publication?.scope,
                                sample = view?.selectedText?.takeIf(String::isNotBlank) ?: chapter?.let { it.originalText ?: it.text }.orEmpty(),
                                onSaved = {
                                    val locator = chapter?.locator(offset)
                                    invalidateSource(); panel = null
                                    navigate { asset?.let { open(it, locator) } }
                                })
                            "前面出现过吗" -> earlierQuery?.let { (origin, lookup) ->
                                val item = asset
                                val current = chapter
                                if (item == null || current == null || current.ref.id != lookup.boundary.chapterId ||
                                    !lookup.boundary.accepts(current) || nativeSearchTarget(item, publication, lookup.boundary) != origin) {
                                    Text("章节已变化，请重新选择正文")
                                } else NativeMentionsPanel(item, publication, source, lookup, !busy) { hit ->
                                    preview = NativeReaderLocation(hit.assetId, hit.locator)
                                }
                            }
                            "搜索" -> asset?.let { item ->
                                chapter?.let { current ->
                                    NativeReaderSearchPanel(item, publication, source, !busy, current.searchBoundary(offset), session = readerSearch) { hit ->
                                        preview = NativeReaderLocation(hit.assetId, hit.locator)
                                    }
                                }
                            }
                            "书签" -> asset?.let {
                                TextButton(onClick = { panel = "目录" }) { Text("返回目录") }
                                val pub = publication
                                val bookmarkAssets by produceState(listOf(it.id), it.id, pub) {
                                    if (pub != null) value = withContext(Dispatchers.IO) {
                                        novel.dao.windows(pub.scope, pub.workId, pub.versionId).map { window -> window.assetId }
                                    }
                                }
                                val marks by library.dao.annotationsForAssets(bookmarkAssets).collectAsState(emptyList())
                                NativeReaderBookmarks(marks, !busy, onOpen = { mark ->
                                    preview = NativeReaderLocation(mark.assetId, mark.locatorJson)
                                }, onDelete = { mark -> lifecycleScope.launch {
                                    deleteReaderBookmark(library, mark, snackbar)
                                } })
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    // Transient feedback must not resize the chapter list under the reader’s finger.
                    SnackbarHost(snackbar, Modifier.align(Alignment.TopStart).padding(start = 12.dp, end = 72.dp))
                    var showWaiting by remember { mutableStateOf(false) }
                    LaunchedEffect(panel, busy) {
                        showWaiting = false
                        if (panel == "目录" && busy) {
                            delay(500)
                            showWaiting = acquiring
                        }
                    }
                    if (showWaiting && panel == "目录" && acquiring) ReaderChapterLoading(onCancel = { navigationJob?.cancel() },
                        modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp))
                }
            }
            val failed = unavailableChapter
            val pub = publication
            preview?.let { location ->
                CachedRevisitDialog(novel, location.assetId, location.locator, pub?.scope, pub?.workId, pub?.versionId,
                    onDismiss = { preview = null }, onContinued = ::continuePreview, canContinue = !busy)
            }
            if (failed != null && pub != null) NovelChapterRecoveryDialog(
                failed, pub.versionId,
                load = { novel.live(novel.connection(pub.scope), listOf("chapters", failed.id, "alternatives")) },
                onDismiss = { unavailableChapter = null },
                onOpenSources = {
                    unavailableChapter = null
                    sourceState.selectedVersion = null
                    menu = true
                    panel = "书源"
                    applyWindow()
                },
                onOpenChapter = { version, id ->
                    unavailableChapter = null
                    switchSource(version, id)
                },
            )
            excerpt?.let { (text, position) -> AlertDialog(onDismissRequest = { excerpt = null }, title = { Text("摘录") }, text = { androidx.compose.foundation.text.selection.SelectionContainer { Text(if (text.length > 1000) "最多保存 1000 字，请返回缩短选区。\n\n$text" else text) } },
                confirmButton = { TextButton(enabled = !savingMark && text.length <= 1000, onClick = {
                    chapter?.let { current ->
                        val selected = current.mentionQuery(position, position + text.length) ?: return@let
                        mark(current.locator(position).put("selection_end", selected.endExclusive)
                            .put("original_quote", selected.original), text)
                    }
                }) { Text("保存摘录") } },
                dismissButton = { TextButton(onClick = { (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("正文", text)); message = "已复制正文"; excerpt = null }) { Text("复制") } }) }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("contents_open", panel == "目录")
        outState.putInt("search_index", readerSearch.list.firstVisibleItemIndex)
        outState.putInt("search_pixels", readerSearch.list.firstVisibleItemScrollOffset)
        outState.putBoolean("search_executed", readerSearch.executed)
        outState.putBoolean("search_confirmed_only", readerSearch.confirmedOnly)
        outState.putString("search_query", readerSearch.query.value); outState.putString("jump_history", jumpHistory.toJson()); chapter?.let { outState.putString("native_locator", it.locator(offset).toString()) }; asset?.let { outState.putString("active_asset", it.id) }; super.onSaveInstanceState(outState) }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (style.volumeToTurn && !menu && panel == null && excerpt == null && !narrating && keyCode in setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN)) { if (event.repeatCount == 0) view?.turn(if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) 1 else -1); return true }
        return super.onKeyDown(keyCode, event)
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean = if (style.volumeToTurn && !menu && panel == null && excerpt == null && !narrating && keyCode in setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN)) true else super.onKeyUp(keyCode, event)
    private var foregroundCheck: Job? = null
    private var checkAgain = false
    private var foregroundGeneration = 0L
    override fun onStart() {
        super.onStart()
        chapter?.let { prefetchFollowing(publication, it.ref.rowOffset) }
        if (publication == null || preview != null) return
        if (foregroundCheck?.isActive == true) { checkAgain = true; return }
        foregroundCheck = lifecycleScope.launch {
            do {
                checkAgain = false
                val generation = foregroundGeneration
                val pub = publication ?: break
                try {
                    novel.checkForeground(pub) { foregroundGeneration == generation && publication == pub && preview == null }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { /* Offline reading remains available. */ }
            } while (checkAgain)
        }
    }
    override fun onStop() {
        foregroundGeneration++
        checkAgain = false
        prefetch?.cancel()
        warmedChapters.clear()
        view?.pause()
        if (publication != null) lifecycleScope.launch { ProgressWriter.flush(); NovelRepository.schedule(this@NativeTextReaderActivity) }
        super.onStop()
    }
    override fun onDestroy() { view?.dispose(); view = null; super.onDestroy() }

}

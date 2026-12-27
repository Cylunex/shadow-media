package com.shadow.media.reading

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.VelocityTracker
import androidx.core.view.ViewCompat
import androidx.core.graphics.withClip
import androidx.core.graphics.withTranslation
import androidx.core.view.WindowInsetsCompat
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.OverScroller
import kotlinx.coroutines.*
import com.shadow.media.reading.legado.LegadoPageCurl
import kotlin.math.abs

/** Three real Canvas pages, including while dragging. No browser or document screenshot. */
internal class NativeTextView(context: Context) : View(context) {
    var gesturesEnabled = true
        set(value) { if (field && !value) pause(); field = value }
    var onMenu: () -> Unit = {}
    var onBoundary: (Int) -> Unit = {}
    var onPosition: (Int, Boolean) -> Unit = { _, _ -> }
    var onReady: () -> Unit = {}
    var onError: (String) -> Unit = {}
    var onSettings: (ReaderSettings) -> Unit = {}
    var onWordOptions: (NativeMentionQuery) -> Unit = {}
    var onReadFromSelection: (Int) -> Unit = {}
    var onEarlierMentions: (NativeTextChapter, NativeMentionQuery) -> Unit = { _, _ -> }
    var onExcerpt: (String, Int) -> Unit = { _, _ -> }
    var onBrightnessPreview: (Float?) -> Unit = {}
    internal val selectedText get() = document?.chapter?.text?.let { if (selectionStart >= 0) it.substring(selectionStart, selectionEnd) else "" }.orEmpty()
    private var spokenRange: IntRange? = null
    var wordScope: String? = null
        set(value) { if (field != value) { field = value; refreshWords() } }
    private var words = emptyList<Pair<String, Int>>()
    fun refreshWords() {
        val marks = wordScope?.let { ReaderAnnotations(context, it) }
        words = if (marks == null) emptyList() else listOf(false, true).flatMap { global ->
            marks.words(global).filter(String::isNotEmpty).sortedByDescending { it.length }
                .map { it to if (global) 0xFF6F64D4.toInt() else 0xFFD87722.toInt() }
        }
        invalidate()
    }
    private val spread get() = settings.spreads && settings.pageMode != ReaderPageMode.SCROLL &&
        width >= resources.displayMetrics.density * 720
    private val pageWidth get() = if (spread) width / 2 else width
    private val leftPage get() = if (spread) pageIndex - pageIndex % 2 else pageIndex
    private fun targetPage(direction: Int) = if (spread) leftPage + 2 * direction else pageIndex + direction
    private fun pageAtX(x: Float) = if (!spread) pageIndex else leftPage + if (x >= pageWidth) 1 else 0
    val canFollowSpeech get() = !touchActive && !dragging && selectionStart < 0 && gesturesEnabled
    fun followSpeech(offset: Int, playing: Boolean) {
        val doc = document ?: return
        if (!canFollowSpeech) return
        if (doc.pageAt(offset) != pageIndex) seek(offset, user = false)
        highlightSentence(offset.takeIf { playing })
    }
    fun highlightSentence(offset: Int?) {
        val range = offset?.let { document?.chapter?.sentences?.containing(it) }
        if (spokenRange == range) return
        spokenRange = range
        invalidate()
    }
    private val startHandle = android.graphics.PointF(Float.NaN, Float.NaN)
    private val endHandle = android.graphics.PointF(Float.NaN, Float.NaN)
    private var selectionStart = -1
    private var selectionEnd = -1
    private var selectionMode: android.view.ActionMode? = null
    private var movingStart = false
    private var movingSelection = false
    private var selectionEdge = 0
    private val advanceSelection = object : Runnable {
        override fun run() {
            val doc = document ?: return
            val target = pageIndex + selectionEdge
            if (!movingSelection || selectionEdge == 0 || target !in doc.pages.indices) return
            pageIndex = target
            val point = if (selectionEdge > 0) doc.pages[target].end else doc.pages[target].start
            moveSelectionHandle(point)
            invalidate()
            postDelayed(this, 500)
        }
    }
    private fun moveSelectionHandle(point: Int) {
        val text = document?.chapter?.text ?: return
        if (selectionStart !in text.indices || selectionEnd !in 1..text.length) return
        val safe = safeTextOffset(text, point)
        if (movingStart && safe > selectionEnd) {
            selectionStart = selectionEnd; selectionEnd = safe; movingStart = false
        } else if (!movingStart && safe < selectionStart) {
            selectionEnd = selectionStart; selectionStart = safe; movingStart = true
        } else if (movingStart) selectionStart = safeTextOffset(text, point.coerceIn(0, selectionEnd - 1))
        else {
            val minimum = selectionStart + Character.charCount(Character.codePointAt(text, selectionStart))
            selectionEnd = safeTextOffset(text, point.coerceIn(minimum, text.length))
        }
    }
    fun clearSelection(): Boolean {
        if (selectionStart < 0) return false
        selectionMode?.finish()
        selectionStart = -1; selectionEnd = -1; movingSelection = false
        removeCallbacks(advanceSelection); invalidate()
        return true
    }
    private fun offsetAtTouch(x: Float, y: Float): Int? {
        val doc = document ?: return null
        val index = if (settings.pageMode == ReaderPageMode.SCROLL) (pageIndex + ((y + scrollOffset - doc.topInset) / scrollStride).toInt()).coerceIn(doc.pages.indices) else pageAtX(x)
        if (index !in doc.pages.indices) return null
        val localX = if (spread) x - (index - leftPage) * pageWidth else x
        val localY = y + (if (settings.pageMode == ReaderPageMode.SCROLL) scrollOffset - (index - pageIndex) * scrollStride else 0f)
        val line = doc.pages[index].lines.minByOrNull { abs(it.baseline - localY) } ?: return null
        var offset = line.start
        for ((i, glyph) in line.glyphs.withIndex()) {
            val nextX = line.glyphs.getOrNull(i + 1)?.x ?: (glyph.x + 24 * resources.displayMetrics.scaledDensity)
            if (localX - doc.margin < (glyph.x + nextX) / 2) return safeTextOffset(doc.chapter.text, offset)
            offset += glyph.text.length
        }
        return safeTextOffset(doc.chapter.text, line.end)
    }
    private fun startSelectionMenu() {
        selectionMode?.finish()
        val original = document?.chapter ?: return
        selectionMode = startActionMode(object : android.view.ActionMode.Callback {
            override fun onCreateActionMode(mode: android.view.ActionMode, menu: android.view.Menu): Boolean {
                menu.add(0, 1, 0, "复制")
                menu.add(0, 2, 1, "摘录")
                menu.add(0, 3, 2, "从这里听")
                menu.add(0, 4, 3, "前面出现过吗")
                menu.add(0, 5, 4, "已读、分色与音色")
                return true
            }
            override fun onPrepareActionMode(mode: android.view.ActionMode, menu: android.view.Menu) = false
            override fun onActionItemClicked(mode: android.view.ActionMode, item: android.view.MenuItem): Boolean {
                val chapter = document?.chapter ?: return false
                if (chapter !== original || selectionStart < 0 || selectionEnd > chapter.text.length) return false
                val text = chapter.text
                if (item.itemId == 4 || item.itemId == 5) {
                    val query = chapter.mentionQuery(selectionStart, selectionEnd)
                    mode.finish()
                    if (query == null) showNotice("请重新选择正文")
                    else if (item.itemId == 5) onWordOptions(query) else onEarlierMentions(chapter, query)
                    return true
                }
                val selected = text.substring(selectionStart, selectionEnd)
                if (item.itemId == 1) {
                    (context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                        .setPrimaryClip(android.content.ClipData.newPlainText("正文", selected))
                    showNotice("已复制")
                } else if (item.itemId == 3) onReadFromSelection(selectionStart)
                else onExcerpt(selected, selectionStart)
                mode.finish()
                return true
            }
            override fun onDestroyActionMode(mode: android.view.ActionMode) {
                selectionMode = null; selectionStart = -1; selectionEnd = -1
                movingSelection = false; removeCallbacks(advanceSelection); invalidate()
            }
        }, android.view.ActionMode.TYPE_FLOATING)
    }
    private fun drawSelection(canvas: Canvas) {
        val doc = document ?: return
        val selected = selectionStart >= 0
        val from = if (selected) selectionStart else spokenRange?.first ?: return
        val to = if (selected) selectionEnd else (spokenRange?.last ?: return) + 1
        startHandle.set(Float.NaN, Float.NaN); endHandle.set(Float.NaN, Float.NaN)
        feedbackPaint.color = settings.paper.foreground
        val radius = 7 * resources.displayMetrics.density
        for (index in (pageIndex - 1)..(pageIndex + 1)) {
            if (index !in doc.pages.indices || settings.pageMode != ReaderPageMode.SCROLL && index !in leftPage..(if (spread) leftPage + 1 else pageIndex)) continue
            val margin = doc.margin + if (spread) (index - leftPage) * pageWidth else 0
            val shift = if (settings.pageMode == ReaderPageMode.SCROLL) (index - pageIndex) * scrollStride - scrollOffset else 0f
            for (line in doc.pages[index].lines) {
                var offset = line.start
                for ((i, glyph) in line.glyphs.withIndex()) {
                    val end = offset + glyph.text.length
                    val x = margin + glyph.x
                    val right = margin + (line.glyphs.getOrNull(i + 1)?.x ?: (glyph.x + 22 * resources.displayMetrics.scaledDensity))
                    if (end > from && offset < to) {
                        if (settings.inkDisplay) {
                            val bottom = line.baseline + shift + 4
                            feedbackPaint.alpha = 255
                            canvas.drawRect(x, bottom, right, bottom + 2, feedbackPaint)
                            if (selected) canvas.drawRect(x, bottom + 4, right, bottom + 6, feedbackPaint)
                        } else {
                            feedbackPaint.alpha = 45
                            canvas.drawRect(x, line.baseline + shift - 22 * resources.displayMetrics.scaledDensity, right, line.baseline + shift + 4, feedbackPaint)
                        }
                    }
                    feedbackPaint.alpha = 255
                    if (selected && offset == selectionStart) {
                        startHandle.set(x, line.baseline + shift + radius)
                        canvas.drawCircle(startHandle.x, startHandle.y, radius, feedbackPaint)
                    }
                    if (selected && end == selectionEnd) {
                        endHandle.set(right, line.baseline + shift + radius)
                        canvas.drawCircle(endHandle.x, endHandle.y, radius, feedbackPaint)
                    }
                    offset = end
                }
            }
        }
    }
    private var touchActive = false
    private var gestureCancelled = false
    private var boundaryPending = false
    private var edgeDragX = 0f
    private var edgeAnimation: ValueAnimator? = null
    private var notice: String? = null
    private val clearNotice = Runnable { notice = null; invalidate() }
    private val feedbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fonts = ReaderFonts(context)
    private val scrollStride get() = (height - 2 * (document?.topInset ?: 0f)).coerceAtLeast(1f)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var layoutJob: Job? = null
    private val layouts = NativeTextLayoutCache(scope)
    private fun layoutCacheKey(content: NativeTextChapter, w: Int, h: Int, style: ReaderSettings) =
        "${content.version}:${content.ref.id}:${content.layoutHash}:${content.ref.title}:${content.total}:$w:$h:${layoutKey(style)}"

    private data class NextPage(
        val layout: NativeTextLayout, val style: ReaderSettings, val title: String,
        val top: Int, val bottom: Int, val bitmap: Bitmap,
    )
    private var nextPage: NextPage? = null
    private var renderNext: Job? = null

    /** Only the next chapter gets one prepared bitmap. No position is reported until the turn commits. */
    suspend fun prepareChapter(content: NativeTextChapter, forward: Boolean = false, title: String = bookTitle) {
        val origin = chapter ?: return
        val w = pageWidth; val h = height; val style = settings
        if (w <= 0 || h <= 0) return
        val key = layoutCacheKey(content, w, h, style)
        val layout = layouts.get(key) {
            NativeTextLayout.paginate(content, w, h, style, resources.displayMetrics.density,
                resources.displayMetrics.scaledDensity, fonts.typeface(style))
        }
        if (!forward || chapter !== origin || style != settings || w.toLong() * h > 3_145_728L ||
            context.getSystemService(android.app.ActivityManager::class.java)?.isLowRamDevice == true ||
            nextPage?.layout === layout || renderNext?.isActive == true) return
        val top = paperTopInset
        val bottom = paperBottomInset
        val app = context.applicationContext
        renderNext = scope.launch {
            var buffer: Bitmap? = null
            try {
                val bitmap = withContext(Dispatchers.Default) {
                    // TextPaint is mutable. Share the immutable page geometry, never the drawing state.
                    val renderer = NativeTextLayout(content, w, h, style, layout.density, layout.scaledDensity,
                        layout.pages, layout.fontTypeface)
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also {
                        buffer = it
                        renderer.draw(Canvas(it), 0, title, ReaderPaperTexture.bitmap(app), style, top.toFloat(), bottom.toFloat())
                        it.prepareToDraw()
                    }
                }
                if (chapter === origin && settings == style && paperTopInset == top && paperBottomInset == bottom &&
                    w == pageWidth && h == height) {
                    nextPage?.bitmap?.recycle()
                    nextPage = NextPage(layout, style, title, top, bottom, bitmap)
                    buffer = null
                }
            } catch (e: CancellationException) { throw e }
            catch (_: OutOfMemoryError) { /* Fall back to normal drawing under memory pressure. */ }
            catch (_: Exception) { /* Optional preview. */ }
            finally { buffer?.recycle() }
        }
    }
    private var chapter: NativeTextChapter? = null
    private var bookTitle = ""
    private var settings = ReaderSettings()
    internal var document: NativeTextLayout? = null; private set
    internal var pageIndex = 0; private set
    var readingOffset = 0; private set
    private var turnProgress = 0f
    private var turnDirection = 0
    private var scrollOffset = 0f
    private var scrollLastY = 0
    private var overScroll = 0f
    private val scroller = OverScroller(context)
    private var animation: ValueAnimator? = null
    private var queuedTurn = 0
    private var waitingTap = 0
    private var peakDistance = 0f
    private val bitmaps = mutableMapOf<Int, Bitmap>()
    private var paperTexture: Bitmap? = null
    private var paperTopInset = 0
    private var paperBottomInset = 0
    fun setPaperInsets(top: Int, bottom: Int) {
        if (paperTopInset == top && paperBottomInset == bottom) return
        paperTopInset = top; paperBottomInset = bottom
        clearBitmaps(); invalidate()
    }
    private val curl = LegadoPageCurl()
    private val pageShadow = Paint().apply {
        shader = LinearGradient(0f, 0f, 20f, 0f, 0x44000000, 0, Shader.TileMode.CLAMP)
    }
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var dragging = false
    private var scaling = false
    private var multiTouch = false
    private var longPress = false
    private var systemEdge = false
    private var stoppedInertia = false
    private var velocity: VelocityTracker? = null
    private var brightnessDrag = false
    private var gestureBrightness = .5f
    private var pinchFont = 115f
    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            if (!settings.pinchToResize) return false
            scaling = true; pinchFont = settings.fontSize; stopMotion(); return true
        }
        override fun onScale(detector: ScaleGestureDetector): Boolean { pinchFont = (pinchFont * detector.scaleFactor).coerceIn(80f, 220f); showNotice("字号 ${(pinchFont / 5).toInt()} sp"); return true }
        override fun onScaleEnd(detector: ScaleGestureDetector) { if (!gestureCancelled) onSettings(settings.copy(fontSize = pinchFont)) }
    })
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (!touchActive || stoppedInertia || !gesturesEnabled || systemEdge || multiTouch || longPress || scaling || dragging || brightnessDrag) return true
            val direction = readerTap(if (settings.leftHanded) 1f - e.x / width.coerceAtLeast(1) else e.x / width.coerceAtLeast(1), settings.tapToTurn, settings.pageMode == ReaderPageMode.SCROLL, false)
            if (direction == 0) onMenu()
            else if (settings.ruler && spokenRange == null && settings.pageMode != ReaderPageMode.SCROLL &&
                e.x in width * .12f..width * .88f) offsetAtTouch(e.x, e.y)?.let { seek(it) }
            else turn(direction)
            return true
        }
        override fun onLongPress(e: MotionEvent) {
            if (!touchActive || !gesturesEnabled || systemEdge || multiTouch || dragging || scaling || brightnessDrag) return
            longPress = true
            val doc = document ?: return
            val localX = if (spread && e.x >= pageWidth) e.x - pageWidth else e.x
            if (localX < doc.margin || localX > pageWidth - doc.margin || e.y < doc.topInset || e.y > height - doc.topInset) return
            val stride = (height - 2 * doc.topInset).coerceAtLeast(1f)
            val index = if (settings.pageMode == ReaderPageMode.SCROLL && e.y + scrollOffset >= doc.topInset + stride) (pageIndex + 1).coerceAtMost(doc.pages.lastIndex) else pageAtX(e.x)
            if (index !in doc.pages.indices) return
            val localY = if (spread) e.y else e.y + scrollOffset - (index - pageIndex) * stride
            val line = doc.pages[index].lines.minByOrNull { abs(it.baseline - localY) } ?: return
            val fontHeight = 20 * resources.displayMetrics.scaledDensity * settings.fontSize / 100
            if (localY < line.baseline - fontHeight || localY > line.baseline + fontHeight * .35f) return
            if (settings.haptics) performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            val text = doc.chapter.text
            if (text.isEmpty()) return
            val hit = safeTextOffset(text, (offsetAtTouch(e.x, e.y) ?: return).coerceAtMost(text.lastIndex))
            var start = hit
            var end = hit
            while (start > 0 && text[start - 1] !in "。！？\n.!?") start--
            while (end < text.length && text[end] !in "。！？\n.!?") end++
            if (end < text.length) end++
            selectionStart = safeTextOffset(text, start)
            selectionEnd = safeTextOffset(text, end)
            startSelectionMenu()
            invalidate()
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            if (!touchActive || !dragging || overScroll != 0f || settings.pageMode != ReaderPageMode.SCROLL || systemEdge || multiTouch || longPress || scaling || brightnessDrag) return false
            scrollLastY = 0
            scroller.fling(0, 0, 0, -velocityY.toInt(), 0, 0, -height * 4, height * 4)
            postInvalidateOnAnimation(); return true
        }
    })
    init { isFocusable = true; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES }

    fun show(chapter: NativeTextChapter, title: String, offset: Int, value: ReaderSettings) {
        spokenRange = null
        clearSelection()
        cancelTurn(); boundaryPending = false
        this.chapter = chapter; bookTitle = title; readingOffset = safeTextOffset(chapter.text, offset)
        settings = value
        reflow()
    }
    fun configure(value: ReaderSettings) {
        if (value == settings) return
        val previous = settings
        val previousWidth = pageWidth
        settings = value
        val reflow = layoutKey(previous) != layoutKey(value) || previousWidth != pageWidth
        if (reflow) { cancelTurn(); reflow() }
        else {
            if (previous.paper != value.paper || previous.paperTexture != value.paperTexture) { pause(); clearBitmaps() }
            if (previous.pageMode != value.pageMode) seek(readingOffset, user = false)
            invalidate()
        }
    }
    private fun layoutKey(s: ReaderSettings) = s.typographyKey() + listOf(s.comfortableWidth, s.showProgress)
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); if (w != oldw || h != oldh) reflow() }
    private fun reflow() {
        val content = chapter ?: return
        if (width <= 0 || height <= 0) return
        layoutJob?.cancel()
        val w = pageWidth; val h = height; val style = settings
        layoutJob = scope.launch {
            try {
                val key = layoutCacheKey(content, w, h, style)
                val result = layouts.get(key) {
                    ReaderPaperTexture.bitmap(context.applicationContext)
                    NativeTextLayout.paginate(content, w, h, style, resources.displayMetrics.density, resources.displayMetrics.scaledDensity, fonts.typeface(style))
                }
                paperTexture = ReaderPaperTexture.bitmap(context.applicationContext)
                val prepared = nextPage?.takeIf {
                    it.layout === result && it.style == settings && it.title == bookTitle &&
                        it.top == paperTopInset && it.bottom == paperBottomInset && readingOffset == 0
                }
                if (prepared != null) nextPage = null
                cancelTurn(); clearBitmaps(); document = result
                pageIndex = result.pageAt(readingOffset)
                if (prepared != null) bitmaps[0] = prepared.bitmap
                if (settings.pageMode == ReaderPageMode.SCROLL && readingOffset > 0) {
                    val line = result.pages[pageIndex].lines.lastOrNull { it.start <= readingOffset }
                    scrollOffset = if (pageIndex == result.pages.lastIndex) 0f else ((line?.baseline ?: result.topInset) - result.topInset).coerceIn(0f, scrollStride - 1f)
                }
                updateDescription(); invalidate(); onPosition(readingOffset, false); onReady()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { onError(e.message ?: "文本排版失败") }
        }
    }
    fun seek(offset: Int, user: Boolean = true) {
        val doc = document ?: return
        cancelTurn(); readingOffset = safeTextOffset(doc.chapter.text, offset); pageIndex = doc.pageAt(readingOffset)
        if (settings.pageMode == ReaderPageMode.SCROLL && readingOffset > 0) {
            scrollOffset = if (pageIndex == doc.pages.lastIndex) 0f else ((doc.pages[pageIndex].lines.lastOrNull { it.start <= readingOffset }?.baseline ?: doc.topInset) - doc.topInset).coerceIn(0f, scrollStride - 1f)
        }
        pruneBitmaps(); updateDescription(); invalidate(); onPosition(readingOffset, user)
    }
    private fun changePage(target: Int) {
        val doc = document ?: return
        if (target !in doc.pages.indices) { requestBoundary(if (target < 0) -1 else 1); return }
        pageIndex = target; readingOffset = doc.pages[target].start
        pruneBitmaps(); updateDescription(); onPosition(readingOffset, true); invalidate()
    }
    fun turn(direction: Int) {
        val doc = document ?: return
        if (!isEnabled || !gesturesEnabled || boundaryPending || layoutJob?.isActive == true || selectionStart >= 0) return
        if (animation != null) { queuedTurn = direction; return }
        scroller.abortAnimation()
        if (targetPage(direction) !in doc.pages.indices && (spread || !canPreviewNext(direction))) { requestBoundary(direction); return }
        if (spread) { cancelTurn(); changePage(targetPage(direction)); return }
        if (settings.pageMode == ReaderPageMode.NONE || settings.pageMode == ReaderPageMode.SCROLL) { cancelTurn(); changePage(pageIndex + direction); return }
        turnDirection = direction; animateTurn(true)
    }
    private fun animateTurn(complete: Boolean) {
        val start = turnProgress
        animation?.cancel()
        val direction = turnDirection
        animation = ValueAnimator.ofFloat(start, if (complete) 1f else 0f).apply {
            val fullDuration = if (settings.pageMode == ReaderPageMode.SCROLL) 160 else 240
            duration = (fullDuration * abs((if (complete) 1f else 0f) - start)).toLong().coerceAtLeast(60)
            addUpdateListener { turnProgress = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationCancel(animation: android.animation.Animator) { cancelled = true }
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    this@NativeTextView.animation = null; turnProgress = 0f; turnDirection = 0
                    if (!cancelled && complete) changePage(pageIndex + direction)
                    val next = queuedTurn
                    queuedTurn = 0
                    if (!cancelled && next != 0) turn(next)
                    invalidate()
                }
            })
        }
        animation?.start()
    }
    private fun stopMotion() {
        queuedTurn = 0; waitingTap = 0; peakDistance = 0f
        animation?.cancel(); animation = null; edgeAnimation?.cancel(); edgeAnimation = null
        scroller.abortAnimation(); overScroll = 0f; edgeDragX = 0f; turnProgress = 0f; turnDirection = 0; invalidate()
    }
    fun pause() {
        gestureCancelled = true; touchActive = false
        val now = android.os.SystemClock.uptimeMillis()
        MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, downX, downY, 0).also {
            gestures.onTouchEvent(it); scale.onTouchEvent(it); it.recycle()
        }
        if (brightnessDrag) onBrightnessPreview(null)
        brightnessDrag = false; dragging = false; velocity?.recycle(); velocity = null
        stopMotion()
    }
    fun boundaryResolved(message: String? = null) { boundaryPending = false; pause(); message?.let(::showNotice) }
    private fun requestBoundary(direction: Int) {
        if (boundaryPending) return
        pause(); boundaryPending = true
        notice = null; removeCallbacks(clearNotice)
        onBoundary(direction)
    }
    fun showNotice(message: String) {
        notice = message; removeCallbacks(clearNotice); postDelayed(clearNotice, 1400); invalidate()
    }
    private fun drawNotice(canvas: Canvas) {
        val text = notice ?: return
        feedbackPaint.textSize = 13 * resources.displayMetrics.scaledDensity
        val padding = 14 * resources.displayMetrics.density
        val w = feedbackPaint.measureText(text) + padding * 2
        val top = height - 104 * resources.displayMetrics.density
        feedbackPaint.color = settings.paper.background; feedbackPaint.alpha = 240
        canvas.drawRoundRect((width - w) / 2, top, (width + w) / 2, top + padding * 2.5f, padding, padding, feedbackPaint)
        feedbackPaint.color = settings.paper.foreground; feedbackPaint.alpha = 255
        canvas.drawText(text, (width - w) / 2 + padding, top + padding * 1.55f, feedbackPaint)
    }
    private fun rebound() {
        notice = null; removeCallbacks(clearNotice)
        val x = edgeDragX; val y = overScroll
        edgeAnimation?.cancel()
        edgeAnimation = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 160
            addUpdateListener { val fraction = it.animatedValue as Float; edgeDragX = x * fraction; overScroll = y * fraction; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) { edgeAnimation = null; edgeDragX = 0f; overScroll = 0f; invalidate() }
            }); start()
        }
    }
    fun cancelTurn() { pause(); scrollOffset = 0f }
    private fun bitmap(page: Int): Bitmap = bitmaps.getOrPut(page) {
        Bitmap.createBitmap(pageWidth, height, Bitmap.Config.ARGB_8888).also {
            document!!.draw(Canvas(it), page, bookTitle, paperTexture, settings, paperTopInset.toFloat(), paperBottomInset.toFloat())
        }
    }
    private fun clearBitmaps() {
        renderNext?.cancel()
        renderNext = null
        nextPage?.bitmap?.recycle()
        nextPage = null
        bitmaps.values.forEach { it.recycle() }
        bitmaps.clear()
    }
    private fun canPreviewNext(direction: Int) = direction == 1 && nextPage != null &&
        settings.pageMode != ReaderPageMode.NONE && settings.pageMode != ReaderPageMode.SCROLL
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun drawReadingMarks(canvas: Canvas, doc: NativeTextLayout) {
        if (selectionStart >= 0 || spokenRange != null || !settings.ruler && !settings.dialogueColor && words.isEmpty()) return
        val scroll = settings.pageMode == ReaderPageMode.SCROLL
        val first = if (scroll) maxOf(0, pageIndex - 1) else leftPage
        val last = minOf(doc.pages.lastIndex, if (scroll) pageIndex + 1 else if (spread) first + 1 else first)
        val density = resources.displayMetrics.density
        val text = doc.chapter.text
        for (index in first..last) {
            val page = doc.pages[index]
            val dx = doc.margin + if (spread) (index - first) * pageWidth else 0
            val dy = if (scroll) (index - pageIndex) * scrollStride - scrollOffset else 0f
            val focus = if (index == pageIndex && settings.ruler) page.lines.lastOrNull { it.start <= readingOffset } else null
            val colors = IntArray((page.end - page.start).coerceAtLeast(0))
            fun color(from: Int, to: Int, value: Int) {
                val start = maxOf(from, page.start) - page.start
                val end = minOf(to, page.end) - page.start
                if (start < end && (start until end).none { colors[it] != 0 }) colors.fill(value, start, end)
            }
            if (words.isNotEmpty() || settings.dialogueColor) {
                val start = maxOf(0, page.start - 128)
                val window = text.substring(start, minOf(text.length, page.end + 128))
                for ((word, tint) in words) {
                    var pos = window.indexOf(word)
                    while (pos >= 0) {
                        color(start + pos, start + pos + word.length, tint)
                        pos = window.indexOf(word, pos + word.length)
                    }
                }
                if (settings.dialogueColor) dialoguePattern.findAll(window).forEach {
                    for (point in it.range) color(start + point, start + point + 1, 0xFF009688.toInt())
                }
            }
            for (line in page.lines) {
                val y = line.baseline + dy
                if (y < doc.topInset || y > height - doc.topInset) continue
                if (line === focus) {
                    markPaint.color = settings.paper.foreground
                    markPaint.alpha = if (settings.inkDisplay) 255 else 120
                    canvas.drawRect(dx, y + 4 * density, dx + doc.contentWidth, y + 5 * density, markPaint)
                }
                var point = line.start
                for (glyph in line.glyphs) {
                    val tint = colors.getOrNull(point - page.start) ?: 0
                    if (tint != 0) {
                        markPaint.color = if (settings.inkDisplay) settings.paper.foreground else tint
                        markPaint.alpha = if (settings.inkDisplay) 255 else 70
                        canvas.drawRect(dx + glyph.x, if (settings.inkDisplay) y + density else y - 15 * doc.scaledDensity,
                            dx + glyph.x + 12 * doc.scaledDensity, y + 2 * density, markPaint)
                    }
                    point += glyph.text.length
                }
            }
        }
    }
    private fun pruneBitmaps() { bitmaps.keys.filter { abs(it - pageIndex) > 1 }.forEach { bitmaps.remove(it)?.recycle() } }
    override fun onDraw(canvas: Canvas) {
        // AndroidView can receive a canvas whose clip extends into the Compose inset area.
        // Keep the native page within its viewport so it cannot erase the system-bar paper.
        canvas.clipRect(0, 0, width, height)
        canvas.drawColor(settings.paper.background)
        val doc = document ?: return
        if (doc.width != pageWidth || doc.height != height) return
        if (spread) {
            for (index in leftPage..minOf(leftPage + 1, doc.pages.lastIndex)) {
                canvas.withTranslation(((index - leftPage) * pageWidth).toFloat(), 0f) { drawBitmap(bitmap(index), 0f, 0f, null) }
            }
            drawReadingMarks(canvas, doc)
            drawSelection(canvas); drawNotice(canvas)
            return
        }
        val current = bitmap(pageIndex)
        if (settings.pageMode == ReaderPageMode.SCROLL) {
            drawReaderPaper(canvas, width.toFloat(), height.toFloat(), settings, paperTexture, paperTopInset.toFloat(), paperBottomInset.toFloat())
            val viewportWidth = width.toFloat(); val viewportHeight = height.toFloat()
            canvas.withClip(0f, doc.topInset, viewportWidth, viewportHeight - doc.topInset) {
                val preview = nextPage?.takeIf { pageIndex == doc.pages.lastIndex && (overScroll > 0f || turnDirection == 1) }
                val pull = if (preview != null) -maxOf(overScroll, turnProgress * scrollStride).coerceAtMost(scrollStride)
                    else (-overScroll * .22f).coerceIn(-viewportHeight * .08f, viewportHeight * .08f)
                for (index in (pageIndex - 1)..(pageIndex + 1)) if (index in doc.pages.indices) {
                    val y = (index - pageIndex) * scrollStride - scrollOffset + pull
                    if (y >= scrollStride || y <= -scrollStride) continue
                    withClip(0f, doc.topInset + y, viewportWidth, viewportHeight - doc.topInset + y) {
                        drawBitmap(bitmap(index), 0f, y, null)
                    }
                }
                if (preview != null && pull < 0f) {
                    val y = scrollStride + pull
                    withClip(0f, doc.topInset + y, viewportWidth, viewportHeight - doc.topInset) {
                        drawBitmap(preview.bitmap, 0f, y, null)
                    }
                }
            }
            doc.drawFurniture(canvas, pageIndex, bookTitle, settings)
        } else if (turnProgress > 0 && (pageIndex + turnDirection in doc.pages.indices || canPreviewNext(turnDirection))) {
            val adjacent = if (pageIndex + turnDirection in doc.pages.indices) bitmap(pageIndex + turnDirection)
                else requireNotNull(nextPage).bitmap
            when (settings.pageMode) {
                ReaderPageMode.CURL -> curl.draw(canvas, current, adjacent, turnProgress, turnDirection > 0, settings.paper.background)
                ReaderPageMode.SLIDE -> {
                    val x = -turnDirection * width * turnProgress
                    canvas.drawBitmap(current, x, 0f, null); canvas.drawBitmap(adjacent, x + turnDirection * width, 0f, null)
                }
                else -> {
                    val x = if (turnDirection > 0) -width * turnProgress else -width * (1f - turnProgress)
                    canvas.drawBitmap(if (turnDirection > 0) adjacent else current, 0f, 0f, null)
                    canvas.drawBitmap(if (turnDirection > 0) current else adjacent, x, 0f, null)
                    canvas.withTranslation(x + width, 0f) {
                        drawRect(0f, 0f, 20f, height.toFloat(), pageShadow)
                    }
                }
            }
        } else canvas.drawBitmap(current, edgeDragX, 0f, null)
        if (turnProgress == 0f) drawReadingMarks(canvas, doc)
        drawSelection(canvas)
        drawNotice(canvas)
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !gesturesEnabled || document == null || layoutJob?.isActive == true || boundaryPending) return true
        if (selectionStart >= 0) {
            val hit = offsetAtTouch(event.x, event.y) ?: selectionStart
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val reach = 24 * resources.displayMetrics.density
                    fun near(point: android.graphics.PointF) = kotlin.math.hypot(event.x - point.x, event.y - point.y) <= reach
                    if (!near(startHandle) && !near(endHandle)) { clearSelection(); return true }
                    movingStart = near(startHandle)
                    movingSelection = true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!movingSelection) return true
                    moveSelectionHandle(hit)
                    selectionEdge = when { event.y < height * .1f -> -1; event.y > height * .9f -> 1; else -> 0 }
                    removeCallbacks(advanceSelection)
                    if (selectionEdge != 0) postDelayed(advanceSelection, 500)
                    invalidate()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    movingSelection = false; removeCallbacks(advanceSelection)
                }
            }
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (animation != null) {
                touchActive = false
                val insets = ViewCompat.getRootWindowInsets(this)?.getInsets(WindowInsetsCompat.Type.systemGestures())
                downX = event.x; downY = event.y
                val x = downX / width.coerceAtLeast(1)
                waitingTap = if (readerSystemBackEdge(downX, width, insets?.left ?: 0, insets?.right ?: 0)) 0
                    else readerTap(if (settings.leftHanded) 1f - x else x, settings.tapToTurn, false, false)
                return true
            }
            stoppedInertia = !scroller.isFinished
            stopMotion(); touchActive = true; gestureCancelled = false
            downX = event.x; downY = event.y; lastY = event.y
            dragging = false; scaling = false; brightnessDrag = false; multiTouch = false; longPress = false
            val insets = ViewCompat.getRootWindowInsets(this)?.getInsets(WindowInsetsCompat.Type.systemGestures())
            systemEdge = readerSystemBackEdge(downX, width, insets?.left ?: 0, insets?.right ?: 0)
            gestureBrightness = settings.brightness.takeIf { it >= 0 } ?: (
                android.provider.Settings.System.getInt(context.contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
            velocity?.recycle(); velocity = VelocityTracker.obtain()
        }
        if (!touchActive) {
            if (event.actionMasked == MotionEvent.ACTION_CANCEL) { queuedTurn = 0; waitingTap = 0 }
            if (event.pointerCount != 1 || abs(event.x - downX) > slop || abs(event.y - downY) > slop) waitingTap = 0
            if (event.actionMasked == MotionEvent.ACTION_UP && waitingTap != 0) {
                if (event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) turn(waitingTap)
                waitingTap = 0
            }
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) gestureCancelled = true
        if (systemEdge) {
            if (event.actionMasked in setOf(MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)) pause()
            return true
        }
        velocity?.addMovement(event)
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) { multiTouch = true; dragging = false; stopMotion() }
        scale.onTouchEvent(event)
        if (!multiTouch) gestures.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (scaling || multiTouch || longPress) return true
                val dx = event.x - downX; val dy = event.y - downY
                if (!dragging && abs(dy) > slop * 2 && abs(dy) > abs(dx) * 1.6 && downX < 24 * resources.displayMetrics.density && settings.brightnessGesture) brightnessDrag = true
                if (brightnessDrag) {
                    val brightness = (gestureBrightness - dy / height).coerceIn(.02f, 1f)
                    onBrightnessPreview(brightness); showNotice("亮度 ${(brightness * 100).toInt()}%")
                    return true
                }
                if (settings.pageMode == ReaderPageMode.SCROLL) {
                    if (!dragging && abs(dy) > slop && abs(dy) > abs(dx) * 1.3f) dragging = true
                    if (dragging) scrollByPixels(lastY - event.y, fromTouch = true)
                    lastY = event.y
                } else {
                    val direction = readerSwipe(dx, dy, slop.toFloat(), false)
                    if (!dragging && direction != 0) { dragging = true; turnDirection = direction }
                    if (dragging) {
                        peakDistance = maxOf(peakDistance, -turnDirection * dx)
                        if (settings.inkDisplay || spread) return true
                        if (pageIndex + turnDirection in document!!.pages.indices || canPreviewNext(turnDirection)) {
                            edgeDragX = 0f
                            turnProgress = (-turnDirection * dx / width).coerceIn(0f, .999f)
                        } else {
                            turnProgress = 0f
                            edgeDragX = (dx * .22f).coerceIn(-width * .08f, width * .08f)
                        }
                        invalidate()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (brightnessDrag) {
                    onSettings(settings.copy(brightness = (gestureBrightness - (event.y - downY) / height).coerceIn(.02f, 1f)))
                    brightnessDrag = false
                } else if (dragging && !multiTouch && !longPress && !scaling) {
                    if (settings.pageMode == ReaderPageMode.SCROLL) {
                        if (overScroll > slop * 2 && nextPage != null) finishScrollIntoNext(overScroll)
                        else if (overScroll != 0f) rebound()
                    } else {
                        velocity?.computeCurrentVelocity(1000)
                        val commit = readerCommitSwipe(event.x - downX, velocity?.xVelocity ?: 0f, width, slop.toFloat(),
                            ViewConfiguration.get(context).scaledMinimumFlingVelocity.toFloat(), turnDirection,
                            peakDistance, resources.displayMetrics.density)
                        if (targetPage(turnDirection) !in document!!.pages.indices) {
                            if (turnProgress > 0f && canPreviewNext(turnDirection)) animateTurn(commit)
                            else if (commit) requestBoundary(turnDirection) else rebound()
                        } else if (settings.pageMode == ReaderPageMode.NONE || spread) {
                            val target = targetPage(turnDirection); stopMotion(); if (commit) changePage(target)
                        } else animateTurn(commit)
                    }
                }
                velocity?.recycle(); velocity = null; touchActive = false
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> { onBrightnessPreview(null); pause(); rebound() }
        }
        return true
    }
    private fun finishScrollIntoNext(distance: Float) {
        scroller.abortAnimation()
        overScroll = 0f
        turnDirection = 1
        turnProgress = (distance / scrollStride).coerceIn(0f, 1f)
        animateTurn(true)
    }
    private fun scrollByPixels(delta: Float, fromTouch: Boolean = false) {
        val doc = document ?: return
        scrollOffset += delta + overScroll
        overScroll = 0f
        while (scrollOffset >= scrollStride && pageIndex < doc.pages.lastIndex) { scrollOffset -= scrollStride; changePage(pageIndex + 1) }
        while (scrollOffset < 0 && pageIndex > 0) { scrollOffset += scrollStride; changePage(pageIndex - 1) }
        if (pageIndex == 0 && scrollOffset < 0 || pageIndex == doc.pages.lastIndex && scrollOffset > 0) {
            val distance = scrollOffset
            scrollOffset = 0f
            if (distance > 0f && nextPage != null) {
                if (fromTouch) overScroll = distance.coerceAtMost(scrollStride)
                else finishScrollIntoNext(distance)
            } else if (!fromTouch || abs(distance) > slop * 2) {
                requestBoundary(if (distance > 0) 1 else -1)
            } else {
                overScroll = distance
            }
            invalidate(); return
        }
        val newOffset = doc.offsetAt(pageIndex, scrollOffset)
        if (newOffset != readingOffset) { readingOffset = newOffset; updateDescription(); onPosition(readingOffset, true) }
        invalidate()
    }
    override fun computeScroll() {
        if (scroller.computeScrollOffset()) { val y = scroller.currY; scrollByPixels((y - scrollLastY).toFloat()); scrollLastY = y; postInvalidateOnAnimation() }
    }
    override fun performClick(): Boolean { super.performClick(); return true }
    private fun updateDescription() {
        val doc = document ?: return
        contentDescription = "${doc.chapter.ref.title}，第 ${pageIndex + 1} 页，共 ${doc.pages.size} 页。" + doc.chapter.text.substring(doc.pages[pageIndex].start, doc.pages[pageIndex].end)
    }
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "阅读菜单"))
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(0x01020001, "选择当前段落"))
        info.isScrollable = true
    }
    override fun performAccessibilityAction(action: Int, args: android.os.Bundle?): Boolean { return when (action) {
        0x01020001 -> {
            val text = document?.chapter?.text ?: return false
            val start = text.lastIndexOf('\n', (readingOffset - 1).coerceAtLeast(0)).let { if (it < 0) 0 else it + 1 }
            val end = text.indexOf('\n', readingOffset).let { if (it < 0) text.length else it }
            onExcerpt(text.substring(start, end), start)
            true
        }
        AccessibilityNodeInfo.ACTION_CLICK -> { onMenu(); true }
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> { turn(1); true }
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> { turn(-1); true }
        else -> super.performAccessibilityAction(action, args)
    } }
    fun dispose() { clearSelection(); removeCallbacks(clearNotice); cancelTurn(); velocity?.recycle(); velocity = null; scope.cancel(); clearBitmaps(); layouts.clear(); document = null }
}

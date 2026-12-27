package com.shadow.media.reading

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.icu.text.BreakIterator
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.DisplayMetrics
import android.util.TypedValue
import androidx.core.graphics.withTranslation
import com.shadow.media.reading.legado.LineColumnLayout
import com.shadow.media.reading.legado.ZhLayout
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.Locale

/** Resolve each sp size once. Android may use a different scale for each size. */
internal data class NativeTextMetrics(
    val density: Float,
    val bodyPx: Float,
    val headingPx: Float,
    val furniturePx: Float,
) {
    companion object {
        fun resolve(style: ReaderSettings, metrics: DisplayMetrics): NativeTextMetrics {
            fun px(sp: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, metrics)
            val bodySp = 20f * style.fontSize / 100f
            return NativeTextMetrics(metrics.density, px(bodySp), px(bodySp * style.titleScale), px(11f))
        }
    }
}

internal data class NativeGlyph(val text: String, val x: Float, val right: Float)
internal data class NativeTextLine(val start: Int, val end: Int, val baseline: Float, val glyphs: List<NativeGlyph>)
internal data class NativeTextPage(val start: Int, val end: Int, val lines: List<NativeTextLine>, val title: Boolean)

/** A page is a projection of immutable text offsets. Reflow never changes the stored reading anchor. */
internal class NativeTextLayout(
    val chapter: NativeTextChapter,
    val width: Int,
    val height: Int,
    val settings: ReaderSettings,
    val metrics: NativeTextMetrics,
    val pages: List<NativeTextPage>,
    val fontTypeface: Typeface? = null,
) {
    private val density = metrics.density
    internal val contentWidth = textWidth(width, settings, metrics)
    internal val margin = (width - contentWidth) / 2f
    internal val topInset = bodyTop(settings, density)
    private val bodyPaint = textPaint(settings, metrics, fontTypeface)
    private val furniture = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = metrics.furniturePx
        color = settings.paper.foreground
        alpha = 185
    }
    private val titlePaint = headingPaint(bodyPaint, height, metrics)
    fun pageAt(offset: Int): Int {
        var low = 0; var high = pages.lastIndex
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (pages[mid].start <= offset) low = mid else high = mid - 1
        }
        return low
    }
    fun offsetAt(page: Int, vertical: Float): Int = pages[page].lines.firstOrNull { it.baseline >= vertical + topInset }?.start ?: pages[page].end
    fun draw(canvas: Canvas, page: Int, bookTitle: String, texture: Bitmap? = null, appearance: ReaderSettings = settings,
        paperTopInset: Float = 0f, paperBottomInset: Float = 0f) {
        drawReaderPaper(canvas, width.toFloat(), height.toFloat(), appearance, texture, paperTopInset, paperBottomInset)
        bodyPaint.color = appearance.paper.foreground
        titlePaint.color = appearance.paper.foreground
        furniture.color = appearance.paper.foreground; furniture.alpha = 185
        if (pages[page].title && settings.showChapterTitle) {
            val title = titleLayout(chapter.ref.title, titlePaint, contentWidth, settings)
            canvas.withTranslation(margin, bodyTop(settings, density) + 4f * density) { title.draw(this) }
        }
        for (line in pages[page].lines) for (glyph in line.glyphs) canvas.drawText(glyph.text, margin + glyph.x, line.baseline, bodyPaint)
        drawFurniture(canvas, page, bookTitle, appearance)
    }
    fun drawFurniture(canvas: Canvas, page: Int, bookTitle: String, appearance: ReaderSettings = settings) {
        furniture.color = appearance.paper.foreground; furniture.alpha = 185
        if (settings.showProgress) {
            val header = TextUtils.ellipsize(if (pages[page].title) bookTitle else chapter.ref.title, furniture, contentWidth.toFloat(), TextUtils.TruncateAt.END)
            canvas.drawText(header.toString(), margin, 24f * density, furniture)
        }
        if (settings.showProgress) {
            val progress = (page + 1f) / pages.size
            canvas.drawText("本章 ${(progress * 100).toInt()}%", margin, height - 16f * density, furniture)
            val number = "${page + 1} / ${pages.size} 页"
            canvas.drawText(number, width - margin - furniture.measureText(number), height - 16f * density, furniture)
            furniture.strokeWidth = density
            furniture.alpha = 35
            canvas.drawLine(margin, height - 34f * density, width - margin, height - 34f * density, furniture)
            furniture.alpha = 145
            canvas.drawLine(margin, height - 34f * density, margin + contentWidth * progress, height - 34f * density, furniture)
        }
    }

    companion object {
        private fun bodyTop(settings: ReaderSettings, density: Float) = ((if (settings.showProgress) 32f else 8f) + 16f * settings.verticalMargins) * density
        private fun textWidth(width: Int, settings: ReaderSettings, metrics: NativeTextMetrics): Int {
            val density = metrics.density
            val minEdge = minOf(8f * density, width / 8f)
            val fontSize = metrics.bodyPx
            val minContent = minOf(fontSize * 5f, width - 2f * minEdge)
            val edge = (22f * density * settings.margins).coerceAtMost((width - minContent) / 2f)
            val available = width - 2f * edge
            val preferred = if (settings.comfortableWidth) minOf(640f * density, fontSize * 28f) else available
            return minOf(available, preferred).toInt().coerceIn(1, width)
        }
        private fun textPaint(settings: ReaderSettings, metrics: NativeTextMetrics, fontTypeface: Typeface?) = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = metrics.bodyPx
            color = settings.paper.foreground
            typeface = fontTypeface ?: Typeface.create(settings.font.css, if (settings.bold) Typeface.BOLD else Typeface.NORMAL)
        }
        private fun headingPaint(body: TextPaint, height: Int, metrics: NativeTextMetrics) = TextPaint(body).apply {
            val density = metrics.density
            textSize = minOf(metrics.headingPx, (height - 100f * density).coerceAtLeast(40f * density) * .4f)
            typeface = Typeface.create(body.typeface, Typeface.BOLD)
        }
        private fun titleLayout(title: String, paint: TextPaint, width: Int, settings: ReaderSettings) = StaticLayout.Builder.obtain(title, 0, title.length, paint, width)
            .setAlignment(if (settings.titleAlignment == ReaderTitleAlignment.CENTER) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false).setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).build()

        suspend fun paginate(
            chapter: NativeTextChapter,
            width: Int,
            height: Int,
            settings: ReaderSettings,
            metrics: NativeTextMetrics,
            fontTypeface: Typeface? = null,
        ): NativeTextLayout {
            require(width > 0 && height > 0)
            val density = metrics.density
            val paint = textPaint(settings, metrics, fontTypeface)
            val contentWidth = textWidth(width, settings, metrics)
            val titlePaint = headingPaint(paint, height, metrics)
            val top = bodyTop(settings, density)
            val bottom = height - top
            val lineHeight = paint.textSize * settings.lineHeight
            val fm = paint.fontMetrics
            val pages = mutableListOf<NativeTextPage>()
            var lines = mutableListOf<NativeTextLine>()
            var y = if (settings.showChapterTitle) top + 4f * density + titleLayout(chapter.ref.title, titlePaint, contentWidth, settings).height + paint.textSize * settings.titleSpacing else top
            var firstPage = true
            var firstParagraph = true
            val breaker = BreakIterator.getCharacterInstance(Locale.CHINA)
            var paragraphStart = 0
            fun emitLine(start: Int, end: Int, glyphs: List<NativeGlyph>) {
                if (y - fm.ascent + fm.descent > bottom && (lines.isNotEmpty() || firstPage)) {
                    pages += NativeTextPage(if (pages.isEmpty()) 0 else lines.first().start, start, lines, firstPage)
                    firstPage = false; lines = mutableListOf(); y = top
                }
                lines += NativeTextLine(start, end, y - fm.ascent, glyphs)
                y += lineHeight
            }
            for (paragraph in chapter.text.splitToSequence('\n')) {
                currentCoroutineContext().ensureActive()
                val leading = paragraph.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) paragraph.length else it }
                val end = paragraph.indexOfLast { !it.isWhitespace() } + 1
                if (end > leading) {
                    val duplicateHeading = firstParagraph && paragraph.substring(leading, end) == chapter.ref.title
                    firstParagraph = false
                    if (!duplicateHeading) {
                        var chunkStart = leading
                        while (chunkStart < end) {
                            currentCoroutineContext().ensureActive()
                            var chunkEnd = safeTextOffset(paragraph, (chunkStart + 4096).coerceAtMost(end))
                            if (chunkEnd < end) {
                                chunkEnd = preferredChunkEnd(paragraph, chunkStart, chunkEnd)
                                val boundary = BreakIterator.getCharacterInstance(Locale.CHINA).apply { setText(paragraph) }
                                if (!boundary.isBoundary(chunkEnd)) {
                                    val previous = boundary.preceding(chunkEnd)
                                    chunkEnd = if (previous > chunkStart) previous else boundary.following(chunkEnd).coerceAtMost(end)
                                }
                            }
                            val indent = if (chunkStart == leading && settings.indent) "　".repeat(settings.indentSize) else ""
                            val display = indent + paragraph.substring(chunkStart, chunkEnd)
                            breaker.setText(display)
                            val words = mutableListOf<String>()
                            val starts = mutableListOf<Int>()
                            var a = breaker.first(); var b = breaker.next()
                            while (b != BreakIterator.DONE) { starts += a; words += display.substring(a, b); a = b; b = breaker.next() }
                            starts += display.length
                            val widths = words.map { paint.measureText(it) + paint.textSize * settings.letterSpacing }
                            val layout = ZhLayout(display, paint, contentWidth, words, widths, indent.length)
                            for (line in 0 until layout.lineCount) {
                                val from = starts.binarySearch(layout.getLineStart(line)).coerceAtLeast(0)
                                val until = starts.binarySearch(layout.getLineStart(line + 1)).let { if (it >= 0) it else words.size }
                                if (until <= from) continue
                                val lineWords = words.subList(from, until)
                                val lineWidths = widths.subList(from, until)
                                val glyphs = mutableListOf<NativeGlyph>()
                                val emit: (Int, Float, Float, Int) -> Unit = { index, x, right, _ ->
                                    // Indentation affects x positions but occupies no source characters.
                                    if (starts[from + index] >= indent.length) glyphs += NativeGlyph(lineWords[index], x, right)
                                }
                                val desired = lineWidths.sum()
                                // The last line of each paragraph stays naturally spaced, as in Legado.
                                if (settings.justify && (line < layout.lineCount - 1 || chunkEnd < end)) {
                                    if (line == 0 && indent.isNotEmpty() && lineWords.size > indent.length) {
                                        LineColumnLayout.justifiedFirst(lineWords, lineWidths, contentWidth.toFloat(), desired,
                                            indent.length, paint.measureText("　") + paint.textSize * settings.letterSpacing,
                                            0f, onIndentWidth = {}, onJustify = { _, _, _ -> }, emit = emit)
                                    } else LineColumnLayout.justified(lineWords, lineWidths, contentWidth.toFloat(), desired, 0f, { _, _, _ -> }, emit)
                                } else LineColumnLayout.natural(lineWidths, 0f, false, 0, 0f, onIndentWidth = {}, emit = emit)
                                val rawStart = paragraphStart + chunkStart + (layout.getLineStart(line) - indent.length).coerceAtLeast(0)
                                val rawEnd = paragraphStart + chunkStart + (layout.getLineStart(line + 1) - indent.length).coerceAtLeast(0)
                                emitLine(rawStart, rawEnd, glyphs)
                            }
                            chunkStart = chunkEnd
                        }
                        y += paint.textSize * settings.paragraphSpacing
                    }
                }
                paragraphStart += paragraph.length + 1
            }
            pages += NativeTextPage(if (pages.isEmpty()) 0 else lines.firstOrNull()?.start ?: chapter.text.length, chapter.text.length, lines, firstPage)
            return NativeTextLayout(chapter, width, height, settings, metrics, pages, fontTypeface)
        }
    }
}

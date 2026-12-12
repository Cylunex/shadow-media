package com.shadow.media.reading

import kotlin.math.abs
import kotlin.math.roundToInt

/** null waits for the target's measured height. Zero skips the second jump once the reader has scrolled. */
internal fun comicStripRestoreOffset(
    scrolling: Boolean, hasVisiblePages: Boolean, targetHeight: Int?,
    viewportWidth: Int, aspectRatio: Float?, savedOffset: Float,
): Int? {
    if (scrolling || (hasVisiblePages && targetHeight == null)) return 0
    if (targetHeight == null || targetHeight <= 0 || viewportWidth <= 0 || aspectRatio == null) return null
    val expected = (viewportWidth * aspectRatio.coerceAtLeast(.05f)).roundToInt()
    if (abs(targetHeight - expected) > 1) return null
    return (targetHeight * savedOffset).toInt().coerceIn(0, targetHeight - 1)
}

internal fun comicSpreadCompleted(page: Int, count: Int, mode: String): Boolean =
    page in 0 until count && comicSpreadIndex(page, mode) == comicSpreadIndex(count - 1, mode)

internal fun comicStripCompleted(lastVisible: Int, count: Int, canScrollForward: Boolean): Boolean =
    count > 0 && lastVisible == count - 1 && !canScrollForward

internal fun comicSpreadIndex(page: Int, mode: String): Int = if (comicDouble(mode)) (page + 1) / 2 else page
internal fun comicSpreadStart(spread: Int, mode: String): Int = if (comicDouble(mode)) (spread * 2 - 1).coerceAtLeast(0) else spread

internal fun comicDouble(mode: String) = mode == "双页" || mode == "双页RTL"

/** A settled pager or a strip placeholder is not proof that the last image was decoded. */
internal fun comicImageCompletion(
    page: Int, count: Int, mode: String, stripReachedEnd: Boolean?, loadedPages: Set<Int>,
): Boolean? {
    if (page !in 0 until count || page !in loadedPages) return null
    if (mode == "长图") {
        if (stripReachedEnd == true && count - 1 !in loadedPages) return null
        return stripReachedEnd
    }
    val spread = comicSpreadIndex(page, mode)
    val start = comicSpreadStart(spread, mode)
    val end = minOf(comicSpreadStart(spread + 1, mode), count)
    for (index in start until end) if (index !in loadedPages) return null
    return comicSpreadCompleted(page, count, mode)
}

internal fun nextComicPage(page: Int, count: Int, mode: String): Int? {
    if (mode == "REFLOW" || page !in 0 until count) return null
    return comicSpreadStart(comicSpreadIndex(page, mode) + 1, mode).takeIf { it < count }
}

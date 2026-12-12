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

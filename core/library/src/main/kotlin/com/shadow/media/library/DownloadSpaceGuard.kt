package com.shadow.media.library

import android.annotation.SuppressLint
import java.io.File

// This is a hard free-space floor for background work. Counting evictable caches via
// getAllocatableBytes would allow downloads to displace offline media and other apps' data.
@SuppressLint("UsableSpace")
internal fun File.freeBytesForDownloads(): Long = try {
    usableSpace.coerceAtLeast(0)
} catch (_: SecurityException) {
    0L
}

/** Per transfer. Account for every write between filesystem probes, including slow streams. */
class DownloadSpaceGuard internal constructor(
    private val reserveBytes: Long,
    private val available: () -> Long,
) {
    constructor(directory: File, reserveBytes: Long = 32L * 1024 * 1024) :
        this(reserveBytes, directory::freeBytesForDownloads)

    init {
        require(reserveBytes >= 0)
    }

    private var remaining = 0L
    private var sampledAt = 0L

    fun allowsWrite(bytes: Int, nowNanos: Long = System.nanoTime()): Boolean {
        require(bytes >= 0)
        if (bytes > remaining || nowNanos - sampledAt >= 1_000_000_000L) {
            val free = available().coerceAtLeast(0) - reserveBytes
            if (free < bytes) {
                remaining = 0
                return false
            }
            remaining = minOf(free, 1024L * 1024)
            sampledAt = nowNanos
        }
        remaining -= bytes
        return true
    }
}

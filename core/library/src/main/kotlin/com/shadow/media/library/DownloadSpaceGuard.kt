package com.shadow.media.library

import java.io.File

/** Per transfer. Account for every write between filesystem probes, including slow streams. */
class DownloadSpaceGuard internal constructor(
    private val reserveBytes: Long,
    private val available: () -> Long,
) {
    constructor(directory: File, reserveBytes: Long = 32L * 1024 * 1024) :
        this(reserveBytes, { directory.usableSpace })

    private var remaining = 0L
    private var sampledAt = 0L

    fun allowsWrite(bytes: Int, nowNanos: Long = System.nanoTime()): Boolean {
        require(bytes >= 0)
        if (bytes > remaining || nowNanos - sampledAt >= 1_000_000_000L) {
            val free = available() - reserveBytes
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

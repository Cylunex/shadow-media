package com.shadow.media.reading

import java.io.Closeable
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.shadow.media.network.ResourcePriority

/** Own only an unclaimed adjacent page. The visible view owns and disposes the file it takes. */
internal class ComicAdjacentCache(private val create: suspend (Int, ResourcePriority) -> File) : Closeable {
    private val locks = Array(8) { Mutex() }
    private var cached: Pair<Int, File>? = null
    private var generation = 0L
    @Volatile private var closed = false

    suspend fun take(index: Int): File = locks[index % locks.size].withLock {
        currentCoroutineContext().ensureActive()
        val file = synchronized(this) {
            if (closed) throw CancellationException("漫画已关闭")
            cached?.takeIf { it.first == index && it.second.isFile }?.also { cached = null }?.second
        } ?: create(index, ResourcePriority.FOREGROUND)
        if (closed || !currentCoroutineContext().isActive) {
            file.delete()
            throw CancellationException("页面加载已取消")
        }
        file
    }

    suspend fun warm(index: Int) = locks[index % locks.size].withLock {
        val context = currentCoroutineContext()
        context.ensureActive()
        val attempt = synchronized(this) {
            if (closed || cached?.first == index) return@withLock
            ++generation
        }
        val file = create(index, ResourcePriority.ADJACENT)
        synchronized(this) {
            // The platform PDF renderer may finish after cancellation or a newer request.
            if (closed || !context.isActive || generation != attempt) file.delete()
            else { cached?.second?.delete(); cached = index to file }
        }
    }

    override fun close() = synchronized(this) { closed = true; cached?.second?.delete(); cached = null }
}

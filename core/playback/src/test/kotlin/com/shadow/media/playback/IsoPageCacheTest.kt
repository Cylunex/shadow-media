package com.shadow.media.playback

import com.fongmi.android.tv.player.iso.IsoRandomAccessSource
import com.fongmi.android.tv.player.iso.IsoSessionManager
import com.fongmi.android.tv.player.iso.IsoSourceStats
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IsoPageCacheTest {
    private val pageSize = 4 * 1024 * 1024
    private val url = "https://example.com/movie.iso"

    @Test fun crossPageFailureLeavesNativeBufferUntouchedAndCanRetry() {
        var secondPageAttempts = 0
        val uri = IsoSessionManager.create(object : IsoRandomAccessSource {
            override fun length() = pageSize + 2L
            override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
                if (offset >= pageSize && ++secondPageAttempts == 1) return 0
                buffer.fill(if (offset == 0L) 1 else 2)
                return length
            }
            override fun stats() = IsoSourceStats()
            override fun close() = Unit
        })
        try {
            val id = IsoSessionManager.parseId(uri)
            val target = ByteBuffer.allocateDirect(8)
            target.position(1)
            target.limit(5)
            assertEquals(-1, IsoSessionManager.readAt(id, pageSize - 2L, target, 8))
            assertEquals(1, target.position())
            assertEquals(0, target.get(1).toInt())
            assertEquals(4, IsoSessionManager.readAt(id, pageSize - 2L, target, 8))
            assertEquals(5, target.position())
            assertEquals(listOf(1, 1, 2, 2), (1..4).map { target.get(it).toInt() })
            assertEquals(1L, IsoSessionManager.stats(uri).cacheHits)
            target.clear()
            assertEquals(1, IsoSessionManager.readAt(id, pageSize + 1L, target, 8))
            assertEquals(0, IsoSessionManager.readAt(id, pageSize + 2L, target, 8))
            assertEquals(1, target.position())
        } finally {
            IsoSessionManager.closeUri(uri)
        }
    }

    @Test fun closeReleasesCoalescedReadersWhileTheOwnerIsStillBlocked() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val uri = IsoSessionManager.create(object : IsoRandomAccessSource {
            override fun length() = 1L
            override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                return 1
            }
            override fun stats() = IsoSourceStats()
            override fun close() = Unit
        })
        val id = IsoSessionManager.parseId(uri)
        val workers = Executors.newFixedThreadPool(2)
        fun read() = workers.submit<Int> { IsoSessionManager.readAt(id, 0, ByteBuffer.allocate(1), 1) }
        try {
            val owner = read()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            val waiter = read()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (IsoSessionManager.stats(uri).cacheMisses < 2 && System.nanoTime() < deadline) Thread.sleep(1)
            assertEquals(2L, IsoSessionManager.stats(uri).cacheMisses)
            IsoSessionManager.closeUri(uri)
            assertEquals(-1, waiter.get(2, TimeUnit.SECONDS))
            assertFalse(owner.isDone)
            release.countDown()
            assertEquals(-1, owner.get(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            IsoSessionManager.closeUri(uri)
            workers.shutdownNow()
        }
    }

    @Test fun closeCancelsTheLengthProbeWithoutWaitingForNetworkTimeout() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        lateinit var call: okhttp3.Call
        IsoSessionManager.configure(OkHttpClient.Builder().addInterceptor { chain ->
            call = chain.call()
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            throw IOException("probe stopped")
        }.build())
        val uri = IsoSessionManager.create(url, emptyMap())
        val workers = Executors.newFixedThreadPool(2)
        try {
            val probe = workers.submit<Long> { IsoSessionManager.length(IsoSessionManager.parseId(uri)) }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            workers.submit { IsoSessionManager.closeUri(uri) }.get(2, TimeUnit.SECONDS)
            assertTrue(call.isCanceled())
            release.countDown()
            assertEquals(-1L, probe.get(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            IsoSessionManager.closeUri(uri)
            workers.shutdownNow()
        }
    }

    @Test fun onlyTransientPageFailuresRetry() {
        for (error in listOf(InterruptedIOException(), SSLHandshakeException("test"), SocketTimeoutException())) {
            val attempts = AtomicInteger()
            IsoSessionManager.configure(OkHttpClient.Builder().addInterceptor { chain ->
                if (attempts.incrementAndGet() == 2) throw error
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(206).message("Partial Content").header("Content-Range", "bytes 0-0/1")
                    .body("x".toResponseBody()).build()
            }.build())
            val uri = IsoSessionManager.create(url, emptyMap())
            try {
                val read = IsoSessionManager.readAt(IsoSessionManager.parseId(uri), 0, ByteBuffer.allocate(1), 1)
                val timeout = error is SocketTimeoutException
                assertEquals(if (timeout) 1 else -1, read)
                assertEquals(if (timeout) 3 else 2, attempts.get())
                assertFalse(IsoSessionManager.stats(uri).recoverableNetworkFailure)
            } finally {
                IsoSessionManager.closeUri(uri)
            }
        }
    }
}

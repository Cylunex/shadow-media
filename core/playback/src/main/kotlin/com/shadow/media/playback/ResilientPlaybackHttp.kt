package com.shadow.media.playback

import com.shadow.media.model.NetworkPolicy
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownServiceException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

data class PlaybackHttpTrace(
    val resolvedHost: String? = null,
    val responseCode: Int? = null,
    val redirectCount: Int = 0,
    val attempt: Int = 1,
    val responseHeadersMs: Long? = null,
    val lastNetworkError: String? = null,
)

/**
 * Reopens an original Emby route when its redirected CDN response is temporary. A candidate that
 * already starts at an external URL is not retried here; the player can immediately fall back to
 * the canonical Emby route or refresh PlaybackInfo instead of waiting on the same expired lease.
 */
internal class ResilientPlaybackHttpInterceptor(
    private val embyOrigin: HttpUrl,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val onTrace: (PlaybackHttpTrace) -> Unit = {},
) : Interceptor {
    init { require(maxAttempts > 0) }
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        if (original.method !in IDEMPOTENT_METHODS) return chain.proceed(original)
        val canReopen = original.url.sameOriginAs(embyOrigin)

        var attempt = 1
        while (true) {
            val startedAt = System.nanoTime()
            val delayMs = try {
                val response = chain.proceed(original)
                val trace = PlaybackHttpTrace(
                    resolvedHost = response.request.url.host,
                    responseCode = response.code,
                    redirectCount = response.redirectCount(),
                    attempt = attempt,
                    responseHeadersMs = System.nanoTime().elapsedMillisecondsSince(startedAt),
                )
                onTrace(trace)
                if (!canReopen || !response.shouldRetry(attempt)) return response
                response.use { it.retryDelayMs(attempt) }
            } catch (error: IOException) {
                onTrace(
                    PlaybackHttpTrace(
                        attempt = attempt,
                        responseHeadersMs = System.nanoTime().elapsedMillisecondsSince(startedAt),
                        lastNetworkError = error.javaClass.simpleName,
                    )
                )
                if (!canReopen || attempt >= maxAttempts || chain.call().isCanceled() ||
                    generateSequence<Throwable>(error) { it.cause }.take(16).any {
                        it is SSLException || it is UnknownServiceException ||
                            (it is InterruptedIOException && it !is SocketTimeoutException)
                    }) throw error
                backoffMs(attempt)
            }
            chain.call().waitForRetry(delayMs)
            attempt++
        }
    }

    // A page change can cancel a call during Retry-After. Do not hold the loader or issue another GET.
    private fun Call.waitForRetry(delayMs: Long) {
        var remaining = delayMs
        while (true) {
            if (isCanceled()) throw IOException("Canceled")
            if (NetworkPolicy.offlineOnly) throw IOException("仅离线模式已开启")
            if (remaining <= 0) return
            val interval = minOf(remaining, 50L)
            try {
                Thread.sleep(interval)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("播放链路重试已中断").apply { initCause(interrupted) }
            }
            remaining -= interval
        }
    }

    private fun Response.shouldRetry(attempt: Int): Boolean {
        if (attempt >= maxAttempts) return false
        return when (code) {
            403, 404 -> !request.url.sameOriginAs(embyOrigin)
            408, 425, 429, 500, 502, 503, 504 -> true
            else -> false
        }
    }

    private fun Response.retryDelayMs(attempt: Int): Long {
        val retryAfterSeconds = header("Retry-After")?.toLongOrNull()
        return retryAfterSeconds?.let { TimeUnit.SECONDS.toMillis(it).coerceIn(0, MAX_RETRY_AFTER_MS) }
            ?: backoffMs(attempt)
    }

    private fun HttpUrl.sameOriginAs(other: HttpUrl): Boolean =
        scheme == other.scheme && host == other.host && port == other.port

    private fun Response.redirectCount(): Int = generateSequence(priorResponse) { it.priorResponse }.count()

    private fun backoffMs(attempt: Int): Long = BASE_RETRY_DELAY_MS * attempt

    private fun Long.elapsedMillisecondsSince(startedAt: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(this - startedAt).coerceAtLeast(0L)

    private companion object {
        const val DEFAULT_MAX_ATTEMPTS = 3
        const val BASE_RETRY_DELAY_MS = 350L
        const val MAX_RETRY_AFTER_MS = 3_000L
        val IDEMPOTENT_METHODS = setOf("GET", "HEAD")
    }
}

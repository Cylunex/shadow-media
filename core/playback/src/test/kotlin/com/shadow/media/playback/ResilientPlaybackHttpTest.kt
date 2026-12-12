package com.shadow.media.playback

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import com.shadow.media.model.EmbySession
import com.shadow.media.model.NetworkPolicy
import com.shadow.media.network.ClientIdentity

class ResilientPlaybackHttpTest {
    private val origin = "https://example.com/".toHttpUrl()

    @Test fun directExternalFailuresDoNotRepeatTheSameLease() {
        val attempts = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor(ResilientPlaybackHttpInterceptor(origin))
            .addInterceptor { chain ->
                attempts.incrementAndGet()
                if (chain.request().url.encodedPath == "/disconnected") throw IOException("disconnected")
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(502)
                    .message("Unavailable").header("Retry-After", "0").build()
            }.build()
        val response = client.newCall(Request.Builder().url("https://cdn.example.com/video").build())
        response.execute().use { assertEquals(502, it.code) }
        assertEquals(1, attempts.get())
        val disconnected = client.newCall(Request.Builder().url("https://cdn.example.com/disconnected").build())
        assertThrows(IOException::class.java) { disconnected.execute().close() }
        assertEquals(2, attempts.get())
    }

    @Test fun wrappedCertificateFailureDoesNotRetryTheEmbyRoute() {
        val attempts = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor(ResilientPlaybackHttpInterceptor(origin))
            .addInterceptor {
                attempts.incrementAndGet()
                throw IOException(SSLHandshakeException("certificate"))
            }.build()
        assertThrows(IOException::class.java) { client.newCall(Request.Builder().url(origin).build()).execute().close() }
        assertEquals(1, attempts.get())
    }

    @Test fun cancelledPageDoesNotReopenAfterAServiceError() {
        val call = AtomicReference<Call>()
        val attempts = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor(ResilientPlaybackHttpInterceptor(origin) { call.get().cancel() })
            .addInterceptor { chain ->
                attempts.incrementAndGet()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(503)
                    .message("Unavailable").header("Retry-After", "3").build()
            }.build()
        call.set(client.newCall(Request.Builder().url(origin).build()))
        assertThrows(IOException::class.java) { call.get().execute().close() }
        assertEquals(1, attempts.get())
    }

    @Test fun switchingToOfflineDuringAnErrorPreventsAnotherNetworkRequest() {
        val attempts = AtomicInteger()
        val initial = NetworkPolicy.offlineOnly
        try {
            NetworkPolicy.offlineOnly = false
            val client = OkHttpClient.Builder()
                .addInterceptor(ResilientPlaybackHttpInterceptor(origin) { NetworkPolicy.offlineOnly = true })
                .addInterceptor { chain ->
                    attempts.incrementAndGet()
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(503)
                        .message("Unavailable").header("Retry-After", "0").build()
                }.build()
            assertThrows(IOException::class.java) { client.newCall(Request.Builder().url(origin).build()).execute().close() }
            assertEquals(1, attempts.get())
        } finally {
            NetworkPolicy.offlineOnly = initial
        }
    }

    @Test fun `negative retry-after does not crash network loader`() {
        val attempts = AtomicInteger()
        val server = TestHttpServer {
            if (attempts.incrementAndGet() == 1) TestResponse(status = 503, reason = "Unavailable", headers = mapOf("Retry-After" to "-1"))
            else TestResponse(status = 200, reason = "OK")
        }
        try {
            playbackClient(testSession(server.port)).newCall(Request.Builder().url("http://127.0.0.1:${server.port}/video").build()).execute().use {
                assertEquals(200, it.code)
            }
            assertEquals(2, attempts.get())
        } finally { server.close() }
    }
    @Test
    fun `cdn 403 reopens original emby url and resolves a fresh redirect`() {
        val embyRequests = AtomicInteger()
        val cdnRequests = AtomicInteger()
        val cdnToken = AtomicReference<String?>()
        val cdn = TestHttpServer { request ->
            cdnToken.set(request.header("X-Emby-Token"))
            if (cdnRequests.incrementAndGet() == 1) {
                TestResponse(status = 403, reason = "Expired")
            } else {
                TestResponse(status = 206, reason = "Partial Content", body = byteArrayOf(1))
            }
        }
        val emby = TestHttpServer {
            embyRequests.incrementAndGet()
            TestResponse(
                status = 302,
                reason = "Found",
                headers = mapOf("Location" to "http://127.0.0.1:${cdn.port}/video.mkv"),
            )
        }
        val session = testSession(emby.port)
        val latestTrace = AtomicReference<PlaybackHttpTrace>()
        val client = playbackClient(session) { latestTrace.set(it) }

        try {
            client.newCall(
                Request.Builder().url("http://127.0.0.1:${emby.port}/video.mkv").build()
            ).execute().use { response -> assertEquals(206, response.code) }

            assertEquals(2, embyRequests.get())
            assertEquals(2, cdnRequests.get())
            assertNull(cdnToken.get())
            assertEquals(2, latestTrace.get().attempt)
            assertEquals(1, latestTrace.get().redirectCount)
        } finally {
            emby.close()
            cdn.close()
        }
    }

    @Test
    fun `cdn 404 reopens original emby url instead of caching missing lease`() {
        val embyRequests = AtomicInteger()
        val cdnRequests = AtomicInteger()
        val cdn = TestHttpServer {
            if (cdnRequests.incrementAndGet() == 1) {
                TestResponse(status = 404, reason = "Expired")
            } else {
                TestResponse(status = 206, reason = "Partial Content", body = byteArrayOf(1))
            }
        }
        val emby = TestHttpServer {
            embyRequests.incrementAndGet()
            TestResponse(
                status = 302,
                reason = "Found",
                headers = mapOf("Location" to "http://127.0.0.1:${cdn.port}/video.mkv"),
            )
        }
        val session = testSession(emby.port)
        val client = playbackClient(session)

        try {
            client.newCall(
                Request.Builder().url("http://127.0.0.1:${emby.port}/video.mkv").build()
            ).execute().use { response -> assertEquals(206, response.code) }
            assertEquals(2, embyRequests.get())
            assertEquals(2, cdnRequests.get())
        } finally {
            emby.close()
            cdn.close()
        }
    }

    @Test
    fun `emby 403 is not retried`() {
        val requests = AtomicInteger()
        val emby = TestHttpServer {
            requests.incrementAndGet()
            TestResponse(status = 403, reason = "Forbidden")
        }
        val session = testSession(emby.port)
        val client = playbackClient(session)

        try {
            client.newCall(
                Request.Builder().url("http://127.0.0.1:${emby.port}/video.mkv").build()
            ).execute().use { response -> assertEquals(403, response.code) }
            assertEquals(1, requests.get())
        } finally {
            emby.close()
        }
    }

    @Test
    fun `advertised external url fails fast instead of retrying same expired lease`() {
        val requests = AtomicInteger()
        val cdn = TestHttpServer {
            requests.incrementAndGet()
            TestResponse(status = 403, reason = "Expired")
        }
        val emby = TestHttpServer { TestResponse(status = 200, reason = "OK") }
        val client = playbackClient(testSession(emby.port))

        try {
            client.newCall(
                Request.Builder().url("http://127.0.0.1:${cdn.port}/temporary.mkv").build()
            ).execute().use { response -> assertEquals(403, response.code) }
            assertEquals(1, requests.get())
        } finally {
            emby.close()
            cdn.close()
        }
    }

    private fun playbackClient(
        session: EmbySession,
        onTrace: (PlaybackHttpTrace) -> Unit = {},
    ): OkHttpClient {
        val origin = session.serverUrl.toHttpUrl()
        return OkHttpClient.Builder()
            .addInterceptor(ResilientPlaybackHttpInterceptor(origin, onTrace = onTrace))
            .addNetworkInterceptor(
                ScopedPlaybackHeadersInterceptor(
                    PlaybackHeaderPolicy(
                        origin,
                        session,
                        ClientIdentity("Test", "device", "test"),
                    )
                )
            )
            .build()
    }

    private fun testSession(port: Int) = EmbySession(
        serverUrl = "http://127.0.0.1:$port/",
        serverId = "server",
        userId = "user",
        userName = "Viewer",
        accessToken = "secret-token",
        allowInsecureHttp = true,
    )
}

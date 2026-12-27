package com.shadow.media.playback

import java.net.InetAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.shadow.media.model.ExternalMediaEntry

@RunWith(RobolectricTestRunner::class) @Config(manifest = Config.NONE, sdk = [28])
class MediaCastProxyTest {
    private val context: android.content.Context get() = RuntimeEnvironment.getApplication()
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val client = OkHttpClient()
    private val prefix = ByteArray(64 * 1024) { it.toByte() }

    private fun ServerSocket.movie(id: String) =
        ExternalMediaEntry(id, "source", "movie", "http://127.0.0.1:$localPort/$id.mp4")

    // Keep the upstream socket open after the prefix. The proxy must enforce its own deadline.
    private fun ServerSocket.withPartialRange(
        proxy: MediaCastProxy,
        length: Int = 1024 * 1024,
        check: (Socket, Response) -> Unit,
    ) {
        soTimeout = 5_000
        val request = Request.Builder().url(proxy.url).header("Range", "bytes=0-${length - 1}").build()
        val pending = CompletableFuture.supplyAsync { client.newCall(request).execute() }
        accept().use { origin ->
            origin.soTimeout = 5_000
            val reader = origin.getInputStream().bufferedReader(Charsets.US_ASCII)
            while (reader.readLine()?.isNotEmpty() == true) { /* consume request headers */ }
            origin.getOutputStream().apply {
                write(("HTTP/1.1 206 Partial Content\r\nContent-Length: $length\r\n" +
                    "Content-Range: bytes 0-${length - 1}/1048576\r\nContent-Type: video/mp4\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII))
                write(prefix)
                flush()
            }
            pending.get(5, TimeUnit.SECONDS).use { response ->
                assertEquals(206, response.code)
                assertEquals("bytes 0-${length - 1}/1048576", response.header("Content-Range"))
                assertEquals(length.toLong(), response.body.contentLength())
                assertArrayEquals(prefix, response.body.source().readByteArray(prefix.size.toLong()))
                check(origin, response)
            }
        }
    }

    @Test fun silentRangeTruncatesTheResponseAndFreesTheFourthSlot() {
        ServerSocket(0, 4, loopback).use { upstream ->
            MediaCastProxy(context, upstream.movie("stall"), loopback, loopback, null, readTimeoutMs = 750).use { proxy ->
                upstream.withPartialRange(proxy) { origin, response ->
                    assertEquals(-1, origin.getInputStream().read())
                    assertThrows(ProtocolException::class.java) { response.body.source().readByte() }
                }
                // Hold three requests in the header reader until the fourth range has finished.
                val waiting = List(3) { Socket(loopback, proxy.url.toHttpUrl().port).apply { soTimeout = 5_000 } }
                try {
                    upstream.withPartialRange(proxy, prefix.size) { _, response ->
                        assertTrue(response.body.source().exhausted())
                    }
                    waiting.forEach { socket ->
                        socket.getOutputStream().write("GET /unknown HTTP/1.1\r\n\r\n".toByteArray())
                        assertTrue(socket.getInputStream().bufferedReader().readLine().startsWith("HTTP/1.1 404"))
                    }
                } finally {
                    waiting.forEach { it.close() }
                }
            }
        }
    }

    @Test fun switchingSourceCancelsAnOpenBodyWithoutInterruptingTheNewProxy() {
        ServerSocket(0, 4, loopback).use { upstream ->
            MediaCastProxy(context, upstream.movie("old"), loopback, loopback, null).use { old ->
                upstream.withPartialRange(old) { first, previous ->
                    MediaCastProxy(context, upstream.movie("new"), loopback, loopback, null).use { next ->
                        upstream.withPartialRange(next, prefix.size + 1) { second, current ->
                            old.close()
                            assertEquals(-1, first.getInputStream().read())
                            assertThrows(ProtocolException::class.java) { previous.body.source().readByte() }
                            second.getOutputStream().write(42)
                            assertArrayEquals(byteArrayOf(42), current.body.source().readByteArray())
                        }
                    }
                }
            }
        }
    }

    @Test fun prematureCloseFailsMidBodyWhileContinuousSmallReadsSurviveTheIdleTimeout() {
        ServerSocket(0, 4, loopback).use { upstream ->
            MediaCastProxy(context, upstream.movie("slow"), loopback, loopback, null, readTimeoutMs = 750).use { proxy ->
                upstream.withPartialRange(proxy) { origin, response ->
                    origin.shutdownOutput()
                    assertThrows(ProtocolException::class.java) { response.body.source().readByte() }
                }
                upstream.withPartialRange(proxy, prefix.size + 5) { origin, response ->
                    repeat(5) { n ->
                        Thread.sleep(180)
                        origin.getOutputStream().write(n)
                        assertEquals(n.toByte(), response.body.source().readByte())
                    }
                    assertTrue(response.body.source().exhausted())
                }
            }
        }
    }

    private fun range(proxy: MediaCastProxy, bytes: String? = null, head: Boolean = false): Response {
        val request = Request.Builder().url(proxy.url)
        if (bytes != null) request.header("Range", "bytes=$bytes")
        if (head) request.head()
        return client.newCall(request.build()).execute()
    }

    @Test fun boundedRangesUseExactBytesForBoth206AndAnUpstreamIgnoringRange() {
        MockWebServer().use { upstream ->
            val body = ByteArray(5_640) { (it % 251).toByte() }
            fun full() = MockResponse().setBody(okio.Buffer().write(body))
            upstream.enqueue(full())
            upstream.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 1880-3759/5640")
                .setBody(okio.Buffer().write(body, 1880, 1880)))
            upstream.enqueue(full())
            upstream.enqueue(full())
            upstream.enqueue(full())
            upstream.enqueue(full())
            val entry = ExternalMediaEntry("id", "source", "movie", upstream.url("/slice.ts").toString())
            MediaCastProxy(context, entry, loopback, loopback, null).use { proxy ->
                for (start in listOf(0, 1880, 1880)) {
                    val requested = "$start-${start + 1879}"
                    range(proxy, requested).use {
                        assertEquals(206, it.code)
                        assertEquals("bytes $requested/5640", it.header("Content-Range"))
                        assertArrayEquals(body.copyOfRange(start, start + 1880), it.body.bytes())
                    }
                    assertEquals("bytes=$requested", upstream.takeRequest().getHeader("Range"))
                }
                range(proxy).use { assertArrayEquals(body, it.body.bytes()) }
                range(proxy, "5636-6000", head = true).use {
                    assertEquals(206, it.code)
                    assertEquals("bytes 5636-5639/5640", it.header("Content-Range"))
                    assertEquals("4", it.header("Content-Length"))
                    assertTrue(it.body.source().exhausted())
                }
                range(proxy, "5636-6000").use { assertArrayEquals(body.takeLast(4).toByteArray(), it.body.bytes()) }
            }
        }
    }

    @Test fun missingShiftedOrShortContentRangeFailsAndOutOfBoundsIs416() {
        MockWebServer().use { upstream ->
            for (contentRange in listOf(null, "bytes 2-5/12", "bytes 4-6/12", "bytes 4-7/12")) {
                val response = MockResponse().setResponseCode(206).setBody(if (contentRange == "bytes 4-7/12") "456" else "4567")
                if (contentRange != null) response.setHeader("Content-Range", contentRange)
                upstream.enqueue(response)
            }
            repeat(2) { upstream.enqueue(MockResponse().setResponseCode(416).setHeader("Content-Range", "bytes */12")) }
            val entry = ExternalMediaEntry("id", "source", "movie", upstream.url("/wrong.mp4").toString())
            MediaCastProxy(context, entry, loopback, loopback, null).use { proxy ->
                repeat(4) { range(proxy, "4-7").use { assertEquals(502, it.code) } }
                for (outside in listOf("12-", "13-14")) range(proxy, outside).use { assertEquals(416, it.code) }
            }
        }
        val file = java.io.File(context.cacheDir, "edge.mp4").apply { writeText("1234") }
        val entry = ExternalMediaEntry("id", "local", "movie", file.toURI().toString())
        MediaCastProxy(context, entry, loopback, loopback, null).use { proxy ->
            for (outside in listOf("4-", "5-7")) range(proxy, outside).use { assertEquals(416, it.code) }
        }
    }

    @Test fun redirectedMasterKeepsExtensionlessPlaylistsOpaqueAndFailuresLocalToTheirResource() {
        MockWebServer().use { origin -> MockWebServer().use { cdn ->
            val master = """#EXTM3U
                |#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="中文",DEFAULT=YES,URI="zh?key=private"
                |#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="English",URI="en"
                |#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="s",NAME="Optional",URI="sub"
                |#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="mux",NAME="Embedded"
                |#EXT-X-STREAM-INF:BANDWIDTH=350000,AUDIO="a",SUBTITLES="s"
                |video
                |#EXT-X-STREAM-INF:BANDWIDTH=250000,AUDIO="mux"
                |fallback""".trimMargin()
            cdn.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val body = when (request.requestUrl?.encodedPath) {
                        "/live/master" -> master
                        "/live/en" -> "#EXTM3U\n#EXT-X-ENDLIST"
                        "/live/video" -> "#EXTM3U\n#EXT-X-MAP:URI=\"init\"\n#EXTINF:1,\npart"
                        "/live/fallback" -> "#EXTM3U\n#EXTINF:1,\nmuxed?key=private"
                        "/live/muxed" -> "muxed bytes"
                        else -> return MockResponse().setResponseCode(404)
                    }
                    return MockResponse().setHeader("Content-Type", "application/octet-stream").setBody(body)
                }
            }
            cdn.start()
            origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", cdn.url("/live/master")))
            val entry = ExternalMediaEntry("id", "source", "live", origin.url("/stream").toString(),
                requestHeaders = mapOf("Authorization" to "Bearer private", "Cookie" to "private"),
                mimeType = "application/vnd.apple.mpegurl")
            fun read(url: String, expected: Int = 200): String =
                client.newCall(Request.Builder().url(url).build()).execute().use {
                    assertEquals(expected, it.code)
                    it.body.string().also { body -> assertFalse(body.contains("private")) }
                }
            fun refs(text: String) = Regex("URI=\"([^\"]+)\"").findAll(text).map { it.groupValues[1] }.toList()
            MediaCastProxy(context, entry, loopback, loopback, null).use { proxy ->
                val root = read(proxy.url)
                val (zh, en, sub) = refs(root)
                val (video, embedded) = root.lines().filter { it.startsWith("http:") }
                read(zh, 404)
                read(en, 502)
                read(sub, 404)
                read(refs(read(video)).single(), 404)
                assertEquals("muxed bytes", read(read(embedded).lines().last()))
            }
            assertEquals("Bearer private", origin.takeRequest().getHeader("Authorization"))
            repeat(cdn.requestCount) {
                val request = cdn.takeRequest()
                assertNull(request.getHeader("Authorization"))
                assertNull(request.getHeader("Cookie"))
            }
        } }
    }

    @Test fun explicitHlsOnlyOverridesGenericMimeAtTheRoot() {
        MockWebServer().use { upstream ->
            val generic = "application/octet-stream"
            val playlist = "application/vnd.apple.mpegurl"
            upstream.enqueue(MockResponse().setHeader("Content-Type", "$generic; charset=UTF-8")
                .setBody("#EXTM3U\n#EXTINF:2,\nchunk?signature=private\n#EXT-X-ENDLIST"))
            upstream.enqueue(MockResponse().setHeader("Content-Type", generic).setBody("binary media"))
            upstream.enqueue(MockResponse().setHeader("Content-Type", "video/mp4").setBody("explicit video"))
            val entry = ExternalMediaEntry("id", "mdc:test", "Movie", upstream.url("/stream").toString(), mimeType = playlist)
            MediaCastProxy(context, entry, loopback, loopback, null, playlist).use { proxy ->
                val manifest = client.newCall(Request.Builder().url(proxy.url).build()).execute().use {
                    assertEquals(playlist, it.header("Content-Type"))
                    it.body.string()
                }
                assertFalse(manifest.contains("private"))
                val chunk = manifest.lineSequence().first { it.startsWith("http:") }
                client.newCall(Request.Builder().url(chunk).build()).execute().use {
                    assertEquals(generic, it.header("Content-Type"))
                    assertEquals("binary media", it.body.string())
                }
                client.newCall(Request.Builder().url(proxy.url).build()).execute().use {
                    assertEquals("video/mp4", it.header("Content-Type"))
                    assertEquals("explicit video", it.body.string())
                }
            }
        }
    }

    @Test fun `file bridge serves bounded inclusive ranges and HEAD then closes its listener`() {
        val file = java.io.File(context.cacheDir, "cast.mp4").apply { writeText("0123456789") }
        val proxy = MediaCastProxy(context, ExternalMediaEntry("id", "local", "movie", file.toURI().toString()), loopback, loopback, null)
        client.newCall(Request.Builder().url(proxy.url).header("Range", "bytes=3-6").build()).execute().use {
            assertEquals(206, it.code); assertEquals("bytes 3-6/10", it.header("Content-Range")); assertEquals("3456", it.body!!.string())
        }
        client.newCall(Request.Builder().url(proxy.url).head().build()).execute().use { assertEquals("10", it.header("Content-Length")) }
        client.newCall(Request.Builder().url(proxy.url).header("Range", "bytes=-3").build()).execute().use { assertEquals("789", it.body!!.string()) }
        proxy.close()
        try { client.newCall(Request.Builder().url(proxy.url).build()).execute().close(); fail() } catch (_: java.io.IOException) { }
    }
    @Test fun `opaque bridge rejects unknown resource tokens before touching media`() {
        val proxy = MediaCastProxy(context, ExternalMediaEntry("id", "local", "movie", "file:///does-not-exist.mp4"), loopback, loopback, null)
        proxy.use { client.newCall(Request.Builder().url(it.url.substringBeforeLast('/') + "/unknown").build()).execute().use { response -> assertEquals(404, response.code) } }
    }
    @Test fun `redirected media does not send origin credentials to another server`() {
        MockWebServer().use { origin -> MockWebServer().use { cdn ->
            cdn.enqueue(MockResponse().setBody("video").setHeader("Content-Type", "video/mp4")); cdn.start()
            origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", cdn.url("/video.mp4"))); origin.start()
            val entry = ExternalMediaEntry("id", "source", "movie", origin.url("/video.mp4").toString(), requestHeaders = mapOf("Authorization" to "Bearer secret", "X-Emby-Token" to "secret"), credentialOrigin = origin.url("/").toString())
            MediaCastProxy(context, entry, loopback, loopback, null).use { proxy ->
                assertFalse(proxy.url.contains("secret"))
                client.newCall(Request.Builder().url(proxy.url).build()).execute().use { assertEquals("video", it.body!!.string()) }
            }
            assertEquals("secret", origin.takeRequest().getHeader("X-Emby-Token"))
            val request = cdn.takeRequest(); assertNull(request.getHeader("X-Emby-Token")); assertNull(request.getHeader("Authorization"))
        } }
    }
    @Test fun `HLS manifests segments and key URIs are all bridged without exposing signatures`() {
        MockWebServer().use { upstream ->
            upstream.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse =
                if (request.path!!.startsWith("/index")) MockResponse().setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    .setBody("#EXTM3U\n#EXT-X-KEY:METHOD=AES-128,URI=\"key?signature=secret\"\n#EXTINF:2,\npart.ts?signature=secret\n#EXT-X-ENDLIST")
                else MockResponse().setBody(if (request.path!!.startsWith("/key")) "0123456789abcdef" else "segment") }
            upstream.start()
            MediaCastProxy(context, ExternalMediaEntry("id", "source", "live", upstream.url("/index.m3u8?signature=secret").toString()), loopback, loopback, null).use { proxy ->
                val manifest = client.newCall(Request.Builder().url(proxy.url).build()).execute().use { it.body!!.string() }
                assertTrue(manifest.startsWith("#EXTM3U")); assertFalse(manifest.contains("secret")); assertFalse(manifest.contains(upstream.url("/").toString()))
                val segment = manifest.lineSequence().first { it.startsWith("http:") }
                client.newCall(Request.Builder().url(segment).build()).execute().use { assertEquals("segment", it.body!!.string()) }
                val key = Regex("URI=\"([^\"]+)\"").find(manifest)!!.groupValues[1]
                client.newCall(Request.Builder().url(key).build()).execute().use { assertEquals("0123456789abcdef", it.body!!.string()) }
            }
        }
    }
    @Test fun `empty files return an empty body and invalid ranges return 416`() {
        val file = java.io.File(context.cacheDir, "empty.mp4").apply { writeBytes(byteArrayOf()) }
        MediaCastProxy(context, ExternalMediaEntry("id", "local", "empty", file.toURI().toString()), loopback, loopback, null).use { proxy ->
            client.newCall(Request.Builder().url(proxy.url).build()).execute().use { assertEquals(200, it.code); assertEquals("", it.body!!.string()) }
            client.newCall(Request.Builder().url(proxy.url).header("Range", "bytes=3-1").build()).execute().use { assertEquals(416, it.code) }
        }
    }
    @Test fun `range validation rejects multipart reversed and oversized values`() {
        assertEquals(Triple(0L, null, null), parseCastRange(null))
        for (value in listOf("bytes=9-1", "bytes=0-1,3-5", "bytes=-0", "bytes=-", "bytes=999999999999999999999-")) {
            try { parseCastRange(value); fail(value) } catch (_: IllegalArgumentException) { }
        }
    }
}

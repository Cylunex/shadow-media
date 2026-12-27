package com.shadow.media.playback

import android.content.Context
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.network.NetworkStorageRepository
import com.shadow.media.network.OfflineModeInterceptor

/** Receiver-scoped, in-memory bridge. Only opaque resource IDs cross the LAN; credentials stay here. */
class MediaCastProxy(
    context: Context,
    entry: ExternalMediaEntry,
    bindAddress: InetAddress,
    private val receiverAddress: InetAddress,
    repository: NetworkStorageRepository?,
    val mimeType: String = castMimeType(entry.url),
    readTimeoutMs: Long = 30_000,
) : Closeable {
    init { require(readTimeoutMs > 0) }

    private val token = UUID.randomUUID().toString().replace("-", "")
    private val declaredPlaylist = externalVideoMimeType(entry.mimeType) == androidx.media3.common.MimeTypes.APPLICATION_M3U8
    private data class Resource(val url: String, val playlist: Boolean)
    private val rootResource = Resource(entry.url, declaredPlaylist || mimeType.contains("mpegurl", true))
    private val resources = ConcurrentHashMap<String, Resource>().apply { put("0", rootResource) }
    private val resourceIds = ConcurrentHashMap<Resource, String>().apply { put(rootResource, "0") }
    private val closed = AtomicBoolean()
    private data class Gap(val resource: Resource, val first: Long, val last: Long?)
    private val incomplete = linkedSetOf<Gap>()
    val transferInterrupted get() = synchronized(incomplete) { incomplete.isNotEmpty() && !closed.get() }

    private fun interrupted(resource: Resource, first: Long, last: Long?) = synchronized(incomplete) {
        if (!closed.get()) {
            if (incomplete.size >= 64) incomplete.remove(incomplete.first())
            incomplete.add(Gap(resource, first, last))
        }
    }
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val slots = Semaphore(4)
    private val workers = Executors.newFixedThreadPool(4) { task -> Thread(task, "media-cast-resource").apply { isDaemon = true } }
    // A call can leave the dispatcher as soon as headers arrive. Keep it cancellable through body reads.
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()
    private val client = OkHttpClient.Builder().addInterceptor(OfflineModeInterceptor())
        .connectTimeout(15, TimeUnit.SECONDS).readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .eventListener(object : EventListener() {
            override fun callStart(call: Call) {
                activeCalls += call
                if (closed.get()) call.cancel()
            }
            override fun callEnd(call: Call) { activeCalls -= call }
            override fun callFailed(call: Call, ioe: IOException) { activeCalls -= call }
        })
        .addNetworkInterceptor { chain ->
            val origin = (entry.credentialOrigin ?: entry.url).toHttpUrlOrNull()
            val request = chain.request()
            if (origin?.isHttps == true && !request.url.isHttps) throw IOException("拒绝媒体连接降级")
            val response = chain.proceed(request.newBuilder().headers(externalHeaders(origin, request.url, request.headers)).build())
            val invalidRange = when (response.code) {
                206 -> !matchesCastRange(request.header("Range"), response.header("Content-Range"), response.body.contentLength())
                200 -> response.header("Content-Range") != null
                else -> false
            }
            if (invalidRange) {
                response.close()
                throw IOException("上游返回的媒体范围与请求不符")
            }
            response
        }.build()
    private val factory = OkHttpDataSource.Factory(client).setDefaultRequestProperties(
        entry.requestHeaders.filterKeys { !it.equals("Range", true) && !it.equals("Accept-Encoding", true) }
    ).setUserAgent("Shadow Media")
    private val sources = DataSource.Factory { DefaultDataSource(context.applicationContext, RoutingDataSource(factory.createDataSource(), repository)) }
    private val server = ServerSocket(0, 4, bindAddress)
    private val host = requireNotNull(bindAddress.hostAddress).let { if (it.contains(':')) "[$it]" else it }
    val url: String = "http://$host:${server.localPort}/$token/0"
    private val resourceOrder = LinkedHashSet<String>()
    private val acceptor = Thread({
        while (!closed.get()) {
            val socket = try { server.accept() } catch (_: Exception) { break }
            if (closed.get() || socket.inetAddress != receiverAddress || !slots.tryAcquire()) { socket.close(); continue }
            sockets += socket
            try { workers.execute {
                socket.use {
                    try { if (!closed.get()) serve(it) }
                    finally { sockets -= socket; slots.release() }
                }
            } }
            catch (_: RuntimeException) { sockets -= socket; slots.release(); socket.close() }
        }
    }, "media-cast-listener").apply { isDaemon = true; start() }

    private fun serve(socket: Socket) {
        socket.soTimeout = 10_000
        val output = socket.getOutputStream()
        var sent = false
        val source = sources.createDataSource()
        try {
            val input = socket.getInputStream()
            val header = ByteArrayOutputStream()
            var ending = 0
            while (header.size() < 16_384) {
                val next = input.read(); if (next < 0) return
                header.write(next)
                ending = (ending shl 8) or next
                if (ending == 0x0d0a0d0a) break
            }
            require(header.size() < 16_384)
            val lines = header.toString("US-ASCII").split("\r\n")
            val request = lines.first().split(' ')
            require(request.size == 3 && request[0] in setOf("GET", "HEAD"))
            val path = request[1].substringBefore('?')
            if (!path.startsWith("/$token/")) { respond(output, 404, emptyMap()); return }
            val resource = resources[path.removePrefix("/$token/")] ?: run { respond(output, 404, emptyMap()); return }
            val explicitPlaylist = resource != rootResource && resource.playlist ||
                resource.url.substringBefore('?').endsWith(".m3u8", true)
            val knownPlaylist = explicitPlaylist || resource.playlist
            val ranges = lines.drop(1).filter { it.startsWith("Range:", true) }
            if (ranges.size > 1) { respond(output, 416, emptyMap()); return }
            val range = ranges.singleOrNull()?.substringAfter(':')?.trim()?.takeUnless { knownPlaylist }
            val parsed = try { parseCastRange(range) } catch (_: IllegalArgumentException) { respond(output, 416, emptyMap()); return }
            var start = parsed.first ?: 0L
            var total = source.openCastResource(resource.url, start, parsed.second)
            if (parsed.third != null) {
                if (total < 0) { respond(output, 416, emptyMap()); return }
                start = (total - parsed.third!!).coerceAtLeast(0)
                if (start > 0) {
                    source.close()
                    require(total == source.openCastResource(resource.url, start, null))
                }
            }
            val headerMime = source.responseHeaders.entries.firstOrNull { it.key.equals("Content-Type", true) }
                ?.value?.firstOrNull()?.substringBefore(';')?.trim()
            val root = resource == rootResource
            val responseMime = when {
                // Only explicit playlist references inherit HLS. Keys, maps and segments can be binary.
                explicitPlaylist || knownPlaylist && (headerMime.isNullOrEmpty() || headerMime.equals("application/octet-stream", true) ||
                    headerMime.equals("binary/octet-stream", true) || headerMime.equals("text/plain", true)) -> "application/vnd.apple.mpegurl"
                !headerMime.isNullOrEmpty() -> headerMime
                root -> mimeType
                else -> castMimeType(resource.url)
            }
            if (responseMime.contains("mpegurl", true)) {
                if (range != null) {
                    source.close()
                    total = source.openCastResource(resource.url, 0, null)
                }
                val content = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = source.read(buffer, 0, buffer.size); if (n == C.RESULT_END_OF_INPUT) break
                    require(content.size() + n <= 2 * 1024 * 1024)
                    content.write(buffer, 0, n)
                }
                require(total < 0 || content.size().toLong() == total)
                val base = source.uri?.toString()?.toHttpUrlOrNull() ?: resource.url.toHttpUrlOrNull() ?: error("Invalid manifest")
                val rewritten = rewriteCastPlaylist(content.toString("UTF-8")) { reference, playlist ->
                    val target = base.resolve(reference)?.takeIf { it.username.isEmpty() && it.password.isEmpty() } ?: error("Invalid resource")
                    val id = resourceId(Resource(target.toString(), playlist))
                    "http://$host:${server.localPort}/$token/$id"
                }.toByteArray()
                respond(output, 200, mapOf("Content-Type" to responseMime, "Content-Length" to rewritten.size.toString()))
                sent = true
                if (request[0] != "HEAD") output.write(rewritten)
                return
            }
            if (range != null && total >= 0 && start >= total) {
                respond(output, 416, mapOf("Content-Range" to "bytes */$total", "Content-Length" to "0"))
                return
            }
            if (total == 0L) {
                respond(output, 200, mapOf("Content-Length" to "0", "Content-Type" to responseMime))
                return
            }
            val end = when { total < 0 -> parsed.second; parsed.second == null -> total - 1; else -> minOf(parsed.second!!, total - 1) }
            require(end == null && start == 0L || end != null && end >= start && end - start < Long.MAX_VALUE)
            var remaining = end?.let { it - start + 1 } ?: -1L
            val headers = linkedMapOf("Content-Type" to responseMime, "Accept-Ranges" to "bytes", "transferMode.dlna.org" to "Streaming", "contentFeatures.dlna.org" to "DLNA.ORG_OP=01;DLNA.ORG_CI=0")
            if (remaining >= 0) headers["Content-Length"] = remaining.toString()
            if (range != null && end != null) headers["Content-Range"] = "bytes $start-$end/${if (total < 0) "*" else total}"
            respond(output, if ("Content-Range" in headers) 206 else 200, headers)
            sent = true
            if (request[0] == "HEAD") return
            val buffer = ByteArray(64 * 1024)
            var nextByte = start
            while (!closed.get() && remaining != 0L) {
                val limit = if (remaining < 0) buffer.size else minOf(buffer.size.toLong(), remaining).toInt()
                val n = try { source.read(buffer, 0, limit) }
                catch (e: IOException) {
                    interrupted(resource, nextByte, end)
                    throw e
                }
                if (n == C.RESULT_END_OF_INPUT) {
                    if (remaining > 0) interrupted(resource, nextByte, end)
                    break
                }
                output.write(buffer, 0, n)
                nextByte += n
                if (remaining > 0) remaining -= n
            }
            if (remaining <= 0L && !closed.get()) synchronized(incomplete) {
                incomplete.removeAll { gap ->
                    gap.resource == resource && start <= gap.first &&
                        (gap.last?.let { nextByte > it } ?: (end == null && nextByte > gap.first))
                }
            }
        } catch (e: Exception) {
            if (!sent && !closed.get()) runCatching {
                val code = (e as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                val status = when {
                    code == 404 -> 404
                    code == 416 -> 416
                    e is IOException && DataSourceException.isCausedByPositionOutOfRange(e) -> 416
                    else -> 502
                }
                respond(output, status, mapOf("Content-Length" to "0"))
            }
        }
        finally { runCatching { source.close() } }
    }
    // Sliding live playlists must not exhaust a lifetime quota. Keep recent opaque references only.
    @Synchronized private fun resourceId(target: Resource): String {
        resourceIds[target]?.let { id ->
            if (id != "0") { resourceOrder.remove(id); resourceOrder.add(id) }
            return id
        }
        while (resourceOrder.size >= 4095) {
            val oldest = resourceOrder.first()
            resourceOrder.remove(oldest)
            resources.remove(oldest)?.let { resourceIds.remove(it) }
        }
        return UUID.randomUUID().toString().also { id -> resources[id] = target; resourceIds[target] = id; resourceOrder.add(id) }
    }
    private fun respond(output: OutputStream, status: Int, headers: Map<String, String>) {
        val text = "HTTP/1.1 $status ${if (status in 200..299) "OK" else "Unavailable"}\r\nConnection: close\r\n" + headers.entries.joinToString("") { "${it.key}: ${it.value.replace("\r", "").replace("\n", "")}\r\n" } + "\r\n"
        output.write(text.toByteArray(Charsets.US_ASCII))
    }
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        server.close()
        sockets.forEach { runCatching { it.close() } }
        activeCalls.forEach(Call::cancel)
        workers.shutdownNow()
        resources.clear(); resourceIds.clear(); client.connectionPool.evictAll()
    }
}

private val castContentRange = Regex("""bytes\s+(\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)

/** Never relay a shifted or truncated upstream slice as though it satisfied the requested range. */
private fun matchesCastRange(request: String?, header: String?, length: Long): Boolean {
    val match = header?.let(castContentRange::matchEntire) ?: return false
    val first = match.groupValues[1].toLongOrNull() ?: return false
    val last = match.groupValues[2].toLongOrNull() ?: return false
    val total = match.groupValues[3].toLongOrNull() ?: return false
    val range = runCatching { parseCastRange(request) }.getOrNull() ?: return false
    return total > first && range.first == first && last == minOf(range.second ?: Long.MAX_VALUE, total - 1) &&
        (length < 0 || length == last - first + 1)
}

/** Media3 skips the prefix on 200, but a bounded DataSpec returns the requested size, not the file size. */
private fun DataSource.openCastResource(url: String, start: Long, end: Long?): Long {
    val http = url.toHttpUrlOrNull() != null
    val spec = DataSpec.Builder().setUri(url).setPosition(start)
    if (http && end != null && end < Long.MAX_VALUE) spec.setLength(end - start + 1)
    val available = open(spec.build())
    if (http) {
        fun header(name: String) = responseHeaders.entries.firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()
        // A 416 at exactly EOF is returned as a successful open by OkHttpDataSource.
        return header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
            ?: header("Content-Length")?.toLongOrNull() ?: -1L
    }
    return if (available >= 0) Math.addExact(start, available) else -1L
}

/** start/end/suffix, with inclusive end. Invalid/multipart ranges never reach the source. */
internal fun parseCastRange(value: String?): Triple<Long?, Long?, Long?> {
    if (value == null) return Triple(0, null, null)
    val match = Regex("bytes=(\\d*)-(\\d*)").matchEntire(value) ?: throw IllegalArgumentException("Invalid range")
    val start = match.groupValues[1].takeIf { it.isNotEmpty() }?.toLong()
    val end = match.groupValues[2].takeIf { it.isNotEmpty() }?.toLong()
    require(start != null || end != null)
    if (start == null) { require(end!! > 0); return Triple(null, null, end) }
    require(start >= 0 && (end == null || end >= start))
    return Triple(start, end, null)
}
internal fun rewriteCastPlaylist(text: String, resolve: (String, Boolean) -> String): String {
    require(text.trimStart().lineSequence().first().trimEnd() == "#EXTM3U")
    val uri = Regex("URI=\"([^\"]+)\"")
    var variant = false
    var hasMedia = false
    val rewritten = text.lineSequence().joinToString("\n") { raw ->
        val line = raw.trim()
        when {
            line.isBlank() -> ""
            !line.startsWith('#') -> {
                hasMedia = true
                resolve(line, variant).also { variant = false }
            }
            else -> {
                if (line.startsWith("#EXT-X-STREAM-INF:")) variant = true
                val playlist = line.startsWith("#EXT-X-MEDIA:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:") ||
                    line.startsWith("#EXT-X-RENDITION-REPORT:")
                uri.replace(line) {
                    if (line.startsWith("#EXT-X-PART:") || line.startsWith("#EXT-X-I-FRAME-STREAM-INF:")) hasMedia = true
                    "URI=\"${resolve(it.groupValues[1], playlist)}\""
                }
            }
        }
    }
    require(hasMedia && !variant) { "清单没有可播放条目" }
    return rewritten
}
fun castMimeType(url: String): String = when (url.substringBefore('?').substringAfterLast('.').lowercase()) {
    "m3u8" -> "application/vnd.apple.mpegurl"; "mkv" -> "video/x-matroska"; "webm" -> "video/webm"; "ts", "m2ts" -> "video/mp2t"
    "mp3" -> "audio/mpeg"; "aac" -> "audio/aac"; "vtt" -> "text/vtt"; else -> "video/mp4"
}

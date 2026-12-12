package com.shadow.media.network

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.time.DateTimeException
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.xml.parsers.SAXParserFactory
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import com.shadow.media.model.LiveProgram

interface LiveGuideRepository {
    suspend fun load(
        sourceId: String, url: String, allowInsecureHttp: Boolean, channelIds: Set<String>? = null,
    ): List<LiveProgram>
}

class DefaultLiveGuideRepository(
    private val client: OkHttpClient,
) : LiveGuideRepository {
    override suspend fun load(
        sourceId: String,
        url: String,
        allowInsecureHttp: Boolean,
        channelIds: Set<String>?,
    ): List<LiveProgram> = withContext(Dispatchers.IO) {
        val address = url.trim().toHttpUrlOrNull() ?: throw IllegalArgumentException("节目单地址格式无效")
        require(address.username.isEmpty() && address.password.isEmpty()) { "节目单地址不能包含账号密码" }
        require(address.scheme == "https" || address.scheme == "http") { "节目单仅支持 HTTP 或 HTTPS" }
        require(address.scheme == "https" || allowInsecureHttp) { "HTTP 节目单需要在订阅时明确允许" }
        require(!address.host.isLoopbackHost()) { "节目单不能指向本机回环地址" }

        val request = Request.Builder()
            .url(address)
            .header("Accept", "application/xml, text/xml, application/gzip;q=0.9")
            .build()
        val call = client.newCall(request)
        val cancellation = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { call.cancel() }
        }
        try { call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("节目单读取失败（HTTP ${response.code}）")
            if (address.scheme == "https" && response.request.url.scheme != "https") {
                throw IOException("已拒绝节目单从 HTTPS 降级到 HTTP")
            }
            val body = response.body
            if (body.contentLength() > MAX_COMPRESSED_EPG_BYTES) throw IOException("节目单文件过大")
            decodeGuide(body.byteStream(), MAX_COMPRESSED_EPG_BYTES, MAX_EXPANDED_EPG_BYTES).use {
                XmlTvParser.parse(sourceId, it, channelIds)
            }
        } } finally { cancellation.cancel() }
    }

    private fun String.isLoopbackHost(): Boolean =
        equals("localhost", true) || this == "127.0.0.1" || this == "::1"

    private companion object {
        const val MAX_COMPRESSED_EPG_BYTES = 32L * 1024 * 1024
        const val MAX_EXPANDED_EPG_BYTES = 96L * 1024 * 1024
    }
}

/** OkHttp may have already decoded Content-Encoding even when the path still ends in .gz. */
internal fun decodeGuide(source: InputStream, compressedLimit: Long, expandedLimit: Long): InputStream {
    val peek = PushbackInputStream(source, 2)
    val first = peek.read(); val second = if (first >= 0) peek.read() else -1
    if (second >= 0) peek.unread(second)
    if (first >= 0) peek.unread(first)
    val decoded = if (first == 0x1f && second == 0x8b) GZIPInputStream(BoundedInputStream(peek, compressedLimit)) else peek
    return BoundedInputStream(decoded, expandedLimit)
}

object XmlTvParser {
    fun parse(sourceId: String, input: InputStream, channelIds: Set<String>? = null): List<LiveProgram> {
        val handler = ProgramHandler(sourceId, channelIds)
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = false
            isValidating = false
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        factory.newSAXParser().parse(input, handler)
        return handler.schedule()
    }

    private class ProgramHandler(
        private val sourceId: String,
        private val channelIds: Set<String>?,
    ) : DefaultHandler() {
        private val programs = mutableListOf<LiveProgram>()
        private val now = System.currentTimeMillis()
        // Different channels often share the same half-hour boundaries.
        private val dates = object : LinkedHashMap<String, Long>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 1024
        }

        private fun parseTime(value: String): Long? = dates[value] ?: parseXmlTvDate(value)?.also { dates[value] = it }

        fun schedule(): List<LiveProgram> {
            programs.sortBy(LiveProgram::startEpochMs)
            if (programs.none { it.endEpochMs == MISSING_STOP }) return programs
            // XMLTV permits an omitted stop. Use only a nearby boundary on this same channel.
            val next = mutableMapOf<String, Long>()
            for (index in programs.indices.reversed()) {
                val row = programs[index]
                val end = next.put(row.channelId, row.startEpochMs) ?: continue
                if (row.endEpochMs == MISSING_STOP && end - row.startEpochMs in 1..MAX_INFERRED_MS &&
                    end >= now - PAST_WINDOW_MS) programs[index] = row.copy(endEpochMs = end)
            }
            return programs.filter { it.endEpochMs != MISSING_STOP }
        }

        private var channelId: String? = null
        private var startMs = 0L
        private var endMs = 0L
        private var title: String? = null
        private var description: String? = null
        private var category: String? = null
        private var iconUrl: String? = null
        private var capture: String? = null
        private val text = StringBuilder()

        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            val tag = qName.lowercase()
            if (tag == "programme") {
                channelId = null
                if (programs.size >= MAX_PROGRAMS) return
                val channel = attributes.getValue("channel")?.trim()?.takeIf(String::isNotEmpty) ?: return
                // Skip unrelated rows before date parsing, text allocation and the programme limit.
                if (channelIds != null && channel !in channelIds) return
                val start = attributes.getValue("start")?.let(::parseTime) ?: return
                if (start > now + FUTURE_WINDOW_MS) return
                val stop = attributes.getValue("stop")
                val end = if (stop.isNullOrBlank()) MISSING_STOP else parseTime(stop) ?: return
                if (end == MISSING_STOP) {
                    if (start < now - PAST_WINDOW_MS - MAX_INFERRED_MS) return
                } else if (end <= start || end < now - PAST_WINDOW_MS) return
                channelId = channel
                startMs = start
                endMs = end
                title = null
                description = null
                category = null
                iconUrl = null
                return
            }
            if (channelId == null) return
            when (tag) {
                "title", "desc", "category" -> {
                    capture = tag
                    text.setLength(0)
                }
                "icon" -> iconUrl = attributes.getValue("src")?.trim()?.takeIf(String::isNotEmpty)
            }
        }

        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (capture != null) text.append(ch, start, length)
        }

        override fun endElement(uri: String?, localName: String?, qName: String) {
            if (channelId == null) return
            if (qName.equals("programme", true)) {
                addProgram()
                channelId = null
                capture = null
            } else if (qName.equals(capture, true)) {
                val value = text.toString().trim().takeIf(String::isNotEmpty)
                when (capture) {
                    "title" -> title = value
                    "desc" -> description = value
                    "category" -> category = value
                }
                capture = null
            }
        }

        private fun addProgram() {
            val channel = channelId ?: return
            val name = title ?: return
            programs += LiveProgram(
                sourceId = sourceId,
                channelId = channel,
                title = name,
                description = description,
                category = category,
                startEpochMs = startMs,
                endEpochMs = endMs,
                iconUrl = iconUrl,
            )
        }
    }

    private val seconds = DateTimeFormatter.ofPattern("uuuuMMddHHmmss", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)
    private val minutes = DateTimeFormatter.ofPattern("uuuuMMddHHmm", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)

    private fun parseXmlTvDate(value: String): Long? {
        val text = value.trim()
        val date = text.takeWhile { it in '0'..'9' }
        val format = when (date.length) {
            12 -> minutes
            14 -> seconds
            else -> return null
        }
        return try {
            val zone = when (val suffix = text.drop(date.length).trim()) {
                "", "UTC", "GMT", "Z" -> ZoneOffset.UTC
                "BST" -> ZoneOffset.ofHours(1)
                else -> {
                    if (suffix.first().isLetter()) {
                        // Retain legacy XMLTV feeds with named zones understood by the platform.
                        val full = (if (date.length == 12) date + "00" else date) + " " + suffix
                        val parser = SimpleDateFormat("yyyyMMddHHmmss z", Locale.US).apply { isLenient = false }
                        val pos = ParsePosition(0)
                        return parser.parse(full, pos)?.time?.takeIf { pos.index == full.length }
                    }
                    ZoneOffset.of(suffix)
                }
            }
            LocalDateTime.parse(date, format).toInstant(zone).toEpochMilli()
        } catch (_: DateTimeException) { null }
    }

    private const val MISSING_STOP = Long.MIN_VALUE
    private const val MAX_INFERRED_MS = 12L * 60 * 60 * 1_000
    private const val MAX_PROGRAMS = 100_000
    private const val PAST_WINDOW_MS = 7L * 24 * 60 * 60 * 1_000
    private const val FUTURE_WINDOW_MS = 14L * 24 * 60 * 60 * 1_000
}

private class BoundedInputStream(
    delegate: InputStream,
    private val maxBytes: Long,
) : FilterInputStream(delegate) {
    private var count = 0L

    override fun read(): Int = super.read().also { if (it >= 0) account(1) }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        super.read(buffer, offset, length).also { if (it > 0) account(it.toLong()) }

    private fun account(read: Long) {
        count += read
        if (count > maxBytes) throw IOException("节目单解压后超过安全上限")
    }
}

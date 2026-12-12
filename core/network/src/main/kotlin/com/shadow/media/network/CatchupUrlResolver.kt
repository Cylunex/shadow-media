package com.shadow.media.network

import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.LiveProgram
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object CatchupUrlResolver {
    private val token = Regex("""\$?\{([A-Za-z]+)(?::([0-9]+))?\}""")
    private val calendar = DateTimeFormatter.ofPattern("yyyyMMddHHmmss", Locale.US).withZone(ZoneOffset.UTC)

    fun inWindow(entry: ExternalMediaEntry, program: LiveProgram, nowMs: Long): Boolean {
        if (entry.catchupSource.isNullOrBlank() || entry.sourceId != program.sourceId ||
            entry.epgId?.let { it != program.channelId } == true ||
            program.startEpochMs >= program.endEpochMs || program.endEpochMs > nowMs) return false
        val days = entry.catchupDays ?: return true
        return days > 0 && program.startEpochMs >= nowMs - days * 86_400_000L
    }

    fun resolve(
        entry: ExternalMediaEntry,
        program: LiveProgram,
        nowMs: Long = System.currentTimeMillis(),
        allowInsecureHttp: Boolean = false,
    ): ExternalMediaEntry? {
        if (!inWindow(entry, program, nowMs)) return null
        val template = entry.catchupSource?.trim() ?: return null
        val start = program.startEpochMs / 1_000
        val end = program.endEpochMs / 1_000
        val now = nowMs / 1_000
        val date by lazy { calendar.format(Instant.ofEpochMilli(program.startEpochMs)) }
        val expanded = token.replace(template) { match ->
            val key = match.groupValues[1]
            val unit = match.groups[2]?.value
            val divider = unit?.toLongOrNull() ?: if (unit == null) 1L else return@replace match.value
            if (divider == 0L || (unit != null && key != "offset" && key != "duration")) return@replace match.value
            when (key) {
                "utc", "start" -> start.toString()
                "lutc", "now" -> now.toString()
                // Keep the original bare {timestamp} alias for existing playlists.
                "timestamp" -> if (match.value.startsWith('$')) now.toString() else start.toString()
                "utcend", "end" -> end.toString()
                "duration" -> ((end - start).coerceAtLeast(1) / divider).toString()
                "offset" -> ((now - start) / divider).toString()
                "Y" -> date.substring(0, 4)
                "m" -> date.substring(4, 6)
                "d" -> date.substring(6, 8)
                "H" -> date.substring(8, 10)
                "M" -> date.substring(10, 12)
                "S" -> date.substring(12, 14)
                else -> match.value
            }
        }
        if ('{' in expanded || '}' in expanded) return null
        val live = entry.url.toHttpUrlOrNull() ?: return null
        val replay = if (expanded.startsWith('?') || expanded.startsWith('&')) {
            val query = expanded.drop(1).takeIf { it.isNotBlank() } ?: return null
            live.newBuilder().encodedQuery(listOfNotNull(live.encodedQuery?.ifEmpty { null }, query).joinToString("&")).build()
        } else expanded.toHttpUrlOrNull() ?: return null
        if (replay.username.isNotEmpty() || replay.password.isNotEmpty() ||
            replay.host.trimEnd('.') in setOf("localhost", "::1") || replay.host.startsWith("127.") ||
            !replay.isHttps && (!allowInsecureHttp || live.isHttps)) return null
        return entry.copy(
            id = "${entry.id}:catchup:${program.startEpochMs}",
            title = "${entry.title} · ${program.title}",
            url = replay.toString(),
        )
    }
}

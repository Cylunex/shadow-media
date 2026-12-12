package com.shadow.media.network

import com.shadow.media.model.ExternalMediaEntry
import com.shadow.media.model.LiveProgram
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class CatchupPlaylistTest {
    private val now = 1_800_000_000_000L
    private val program = LiveProgram("m", "ch", "电影", startEpochMs = now - 7_200_000L, endEpochMs = now - 1_800_000L)
    private val line = ExternalMediaEntry("line", "m", "台", "https://example.com/live?quality=hd",
        epgId = "ch", catchupSource = "&start={utc}&now={lutc}&dur={duration:60}&ago={offset:60}", catchupDays = 1)

    @Test fun appendPreservesQueryAndUsesCurrentTimeForTheLiveEdge() {
        val replay = CatchupUrlResolver.resolve(line, program, now)!!
        assertEquals("https://example.com/live?quality=hd&start=1799992800&now=1800000000&dur=90&ago=120", replay.url)
        assertEquals("line:catchup:1799992800000", replay.id)
        val template = "https://example.com/${'$'}{start}/${'$'}{end}/${'$'}{timestamp}/${'$'}{duration}?offset={offset}"
        assertEquals("https://example.com/1799992800/1799998200/1800000000/5400?offset=7200",
            CatchupUrlResolver.resolve(line.copy(catchupSource = template), program, now)?.url)
    }

    @Test fun onlyFinishedProgramsOnTheRightChannelWithinTheWindowCanReplay() {
        val cutoff = program.startEpochMs + 86_400_000
        assertNotNull(CatchupUrlResolver.resolve(line, program, cutoff))
        assertNull(CatchupUrlResolver.resolve(line, program, cutoff + 1))
        assertNull(CatchupUrlResolver.resolve(line, program, program.endEpochMs - 1))
        assertNull(CatchupUrlResolver.resolve(line.copy(catchupDays = 0), program, now))
        assertNull(CatchupUrlResolver.resolve(line, program.copy(sourceId = "other"), now))
        assertNull(CatchupUrlResolver.resolve(line, program.copy(channelId = "other"), now))
    }

    @Test fun rejectUnsupportedTokensAndUnsafeOrDowngradedReplayAddresses() {
        for (template in listOf("?t={offset:0}", "?t={utc:100}", "?t={unknown}", "https://user@example.com/replay",
            "https://localhost/replay", "http://example.com/replay", "file:///replay")) {
            assertNull(template, CatchupUrlResolver.resolve(line.copy(catchupSource = template), program, now, true))
        }
        val http = line.copy(url = "http://example.com/live")
        assertNull(CatchupUrlResolver.resolve(http, program, now))
        assertNotNull(CatchupUrlResolver.resolve(http, program, now, true))
    }

    @Test fun m3uShiftAndTimeshiftBuildAppendTemplateWhileDisabledStaysDisabled() {
        val repository = SafeExternalSourceRepository(OkHttpClient())
        val source = repository.importPayload("https://example.com/tv.m3u", """
            #EXTM3U
            #EXTINF:-1 tvg-id="ch" catchup="shift" catchup-days="2",甲
            a.m3u8
            #EXTINF:-1 tvg-id="ch" timeshift="3",乙
            b.m3u8
            #EXTINF:-1 tvg-id="ch" catchup="disabled" catchup-source="?utc={utc}",丙
            c.m3u8
        """.trimIndent())
        val rows = repository.entries(source)
        assertEquals(listOf(2, 3, null), rows.map { it.catchupDays })
        for (entry in rows.take(2)) {
            val result = CatchupUrlResolver.resolve(entry, program.copy(sourceId = entry.sourceId), now)
            assertEquals(entry.url + "?utc=1799992800&lutc=1800000000", result?.url)
        }
        assertNull(rows.last().catchupSource)
    }
}

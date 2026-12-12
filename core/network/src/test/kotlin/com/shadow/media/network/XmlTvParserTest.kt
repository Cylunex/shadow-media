package com.shadow.media.network

import java.io.ByteArrayInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class XmlTvParserTest {
    @Test
    fun `parses current programme metadata`() {
        val now = System.currentTimeMillis()
        val start = format(now - 60_000)
        val stop = format(now + 30 * 60_000)
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <programme start="$start" stop="$stop" channel="cctv1">
                <title lang="zh">新闻直播间</title>
                <desc>实时新闻</desc>
                <category>新闻</category>
                <icon src="https://example.com/program.png" />
              </programme>
            </tv>
        """.trimIndent()

        val programs = XmlTvParser.parse("source", ByteArrayInputStream(xml.encodeToByteArray()))

        assertEquals(1, programs.size)
        assertEquals("cctv1", programs.single().channelId)
        assertEquals("新闻直播间", programs.single().title)
        assertTrue(programs.single().endEpochMs > programs.single().startEpochMs)
    }

    @Test fun minutePrecisionInfersMissingEndOnlyFromNextSlotOnTheSameChannel() {
        val start = System.currentTimeMillis() / 60_000 * 60_000
        val local = SimpleDateFormat("yyyyMMddHHmm", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT+08:00") }
        fun at(minutes: Int) = local.format(Date(start + minutes * 60_000L)) + " +08:00"
        val xml = """
            <tv>
              <programme start="${at(30)}" stop="${format(start + 3_600_000)}" channel="a"><title>下一档</title></programme>
              <programme start="${at(0)}" channel="a"><title>首档</title></programme>
              <programme start="${at(5)}" channel="b"><title>缺少边界</title></programme>
              <programme start="${at(6)}" stop="bad" channel="a"><title>损坏时间</title></programme>
              <programme start="${at(1440)}" channel="b"><title>隔日</title></programme>
              <programme start="${at(90)}" channel="a"><title>未知末档</title></programme>
            </tv>
        """.trimIndent()
        val rows = XmlTvParser.parse("source", xml.byteInputStream())
        assertEquals(listOf("首档", "下一档"), rows.map { it.title })
        assertEquals(start, rows.first().startEpochMs)
        assertEquals(start + 1_800_000, rows.first().endEpochMs)
        assertEquals(start + 3_600_000, rows.last().endEpochMs)
    }

    @Test fun unrelatedChannelsDoNotUseUpTheProgrammeLimitOrLeakMetadata() {
        val now = System.currentTimeMillis()
        val times = """start="${format(now)}" stop="${format(now + 60_000)}" """
        val ignored = """<programme ${times}channel="other"><title>Other</title><desc>Unrelated</desc></programme>"""
        val wanted = """<programme ${times}channel=" news "><title>News</title></programme>"""
        val xml = "<tv>" + ignored.repeat(100_000) + wanted + "</tv>"
        val row = XmlTvParser.parse("source", xml.byteInputStream(), setOf("news")).single()
        assertEquals("news", row.channelId)
        assertEquals("News", row.title)
        assertEquals(null, row.description)
    }

    private fun format(epochMs: Long): String = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date(epochMs))
}

class CatchupUrlResolverTest {
    @Test fun `calendar placeholders distinguish month minute day and seconds`() {
        val start = java.time.Instant.parse("2026-09-10T13:27:45Z").toEpochMilli()
        val entry = com.shadow.media.model.ExternalMediaEntry("news", "source", "News", "https://example.com/live", catchupSource = "https://example.com/{Y}/{m}/{d}/{H}/{M}/{S}")
        val program = com.shadow.media.model.LiveProgram("source", "news", "News", startEpochMs = start, endEpochMs = start + 60000)
        assertEquals("https://example.com/2026/09/10/13/27/45", CatchupUrlResolver.resolve(entry, program, start + 60_000)?.url)
    }
    @Test
    fun `resolves common timestamp template`() {
        val entry = com.shadow.media.model.ExternalMediaEntry(
            id = "news",
            sourceId = "source",
            title = "新闻",
            url = "https://live.example.com/news.m3u8",
            catchupSource = "https://replay.example.com/news?start={utc}&duration={duration}",
        )
        val program = com.shadow.media.model.LiveProgram(
            sourceId = "source",
            channelId = "news",
            title = "晚间新闻",
            startEpochMs = 1_700_000_000_000,
            endEpochMs = 1_700_001_800_000,
        )

        val resolved = CatchupUrlResolver.resolve(entry, program, program.endEpochMs)

        requireNotNull(resolved)
        assertEquals(
            "https://replay.example.com/news?start=1700000000&duration=1800",
            resolved.url,
        )
    }
}

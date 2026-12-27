package com.shadow.media

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimedTextTest {
    @Test fun searchPreservesOriginalTextAndReturnsFirstMatchingLineAtEachTime() = runTest {
        val first = TimedCue(100, 500, "龍門ＡＢＣ")
        val last = TimedCue(200, 600, "龙门abc 再见")
        val search = TimedCueSearch(listOf(
            first.copy(text = "无关台词"), first, first.copy(text = "龙门abc"), last,
        ))
        assertEquals(listOf(first, last), search.matches(" 龙门abc "))
        assertEquals(listOf(last), search.matches("再見"))
        assertTrue(search.matches("  ").isEmpty())
        assertTrue(search.matches("不存在").isEmpty())
    }
}

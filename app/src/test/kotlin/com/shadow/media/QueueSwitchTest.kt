package com.shadow.media

import com.shadow.media.model.ExternalMediaEntry
import org.junit.Assert.*
import org.junit.Test

class QueueSwitchTest {
    private val a = QueueChoice("1", "summer", "A")
    private val b = QueueChoice("1", "winter", "B")
    private val card = QueueCard("queue", "work", "ticket", "title", "source")
    private val stopped = QueuePosition(31_217, false, 90_000, 1.5f)

    private fun result(target: QueueChoice, confirmed: Boolean = true) = QueuePlayback(
        listOf(a, b), target, listOf("HD", "SD").map {
            it to ExternalMediaEntry(target.id, "catalog", target.label, "https://example.com/video")
        }, requested = a, confirmed = confirmed)

    private fun playing(): QueueSwitch {
        val preparing = QueueSwitch().resolved(0, result(a), QueuePosition())
        return preparing.presented(preparing.candidate!!, 90_000)
    }

    @Test fun pausedQualitySwitchAndDecoderFailureKeepOriginalSnapshotAndMenu() {
        val original = playing()
        val switching = original.quality(1, stopped)
        val next = switching.candidate!!
        assertEquals(31_217L, next.entry.startPositionMs)
        assertFalse(next.entry.playWhenReady)
        assertEquals(1.5f, next.start.speed)
        assertEquals(0, switching.current!!.quality)
        assertEquals(1, switching.presented(next, 90_000).current!!.quality)
        val restored = switching.failed(next, QueuePosition())
        assertEquals(stopped, restored.display!!.start)
        assertEquals(listOf(a, b), restored.menu!!.choices)
        assertSame(restored, restored.presented(next, 90_000))
        assertEquals(0, switching.presented(next, 30_000).display!!.quality)
    }

    @Test fun aThenBThenARejectsOldResolutionFailureFrameAndEof() {
        val original = playing()
        val end = QueueEnd(card, original.current!!)
        val first = original.request(b)
        val last = first.request(a)
        assertSame(last, last.resolved(first.generation, result(b), stopped))
        assertSame(last, last.rejected(first.generation, true))
        val preparing = last.resolved(last.generation, result(a), stopped)
        val current = preparing.presented(preparing.candidate!!, 90_000)
        assertSame(current, current.failed(original.current!!, stopped))
        assertSame(current, current.presented(original.current!!, 90_000))
        assertFalse(end.canAdvance(card, current.current))
        assertFalse(end.canAdvance(card.copy(id = "different"), original.current))
        assertFalse(end.canAdvance(card.copy(), original.current))
        assertTrue(end.canAdvance(card, original.current))
    }

    @Test fun sameIdAcrossPlaylistsDoesNotInheritAnotherCutsTime() {
        val request = playing().request(b)
        val resolving = request.resolved(request.generation, result(b), stopped)
        assertEquals(0L, resolving.candidate!!.start.positionMs)
        assertEquals(stopped, resolving.current!!.start)
        assertEquals(a, resolving.current!!.result.selected)
        assertEquals(b, resolving.presented(resolving.candidate!!, 30_000).current!!.result.selected)
        assertTrue(result(b).label.startsWith("B"))
        assertTrue(result(a, false).label.contains("未确认"))
        val failed = request.rejected(request.generation, false)
        assertSame(request.current, failed.display)
        assertNotNull(failed.failure)
    }
}

package com.shadow.media.library

import org.junit.Assert.*
import org.junit.Test

class DownloadSpaceGuardTest {
    @Test fun invalidFreeSpaceCannotOverflowAndNegativeReservationsAreRejected() {
        assertFalse(DownloadSpaceGuard(100) { Long.MIN_VALUE }.allowsWrite(1))
        assertThrows(IllegalArgumentException::class.java) { DownloadSpaceGuard(-1) { 0 } }
    }

    @Test fun largeTransfersProbeOncePerMiBAndSlowTransfersRecheckAfterOneSecond() {
        var probes = 0
        val guard = DownloadSpaceGuard(1024) { probes++; 10L * 1024 * 1024 }
        repeat(32) { assertTrue(guard.allowsWrite(64 * 1024, 0)) }
        assertEquals(2, probes)
        assertTrue(guard.allowsWrite(10, 1))
        assertTrue(guard.allowsWrite(10, 1_000_000_001))
        assertEquals(4, probes)
    }

    @Test fun insufficientMarginRechecksSpaceBeforeTheNextWriteAndCanRecover() {
        var space = 120L
        val guard = DownloadSpaceGuard(100) { space }
        assertTrue(guard.allowsWrite(15, 0))
        space = 105L
        assertFalse(guard.allowsWrite(6, 1))
        space = 106L
        assertTrue(guard.allowsWrite(6, 2))
    }
}

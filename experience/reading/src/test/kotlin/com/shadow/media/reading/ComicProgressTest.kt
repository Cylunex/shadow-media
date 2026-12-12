package com.shadow.media.reading

import org.junit.Assert.*
import org.junit.Test

class ComicProgressTest {
    @Test fun failedOrPendingImagesCannotMarkAComicFinished() {
        assertNull(comicImageCompletion(0, 1, "LTR", null, emptySet()))
        assertEquals(true, comicImageCompletion(0, 1, "LTR", null, setOf(0)))
        assertEquals(false, comicImageCompletion(0, 3, "双页", null, setOf(0)))
        assertNull(comicImageCompletion(1, 3, "双页", null, setOf(1)))
        assertNull(comicImageCompletion(2, 3, "双页RTL", null, setOf(2)))
        assertEquals(true, comicImageCompletion(2, 3, "双页RTL", null, setOf(1, 2)))
        assertEquals(true, comicImageCompletion(3, 4, "双页", null, setOf(3)))
    }

    @Test fun stripWaitsForTheLastImageWhenSeveralPagesFit() {
        assertNull(comicImageCompletion(1, 3, "长图", null, setOf(1, 2)))
        assertNull(comicImageCompletion(1, 3, "长图", true, setOf(1)))
        assertEquals(false, comicImageCompletion(1, 3, "长图", false, setOf(1, 2)))
        assertEquals(true, comicImageCompletion(1, 3, "长图", true, setOf(1, 2)))
    }

    @Test fun prefetchFollowsTheNextPhysicalSpreadFromCoverAndSecondPage() {
        assertEquals(1, nextComicPage(0, 5, "双页"))
        assertEquals(3, nextComicPage(1, 5, "双页"))
        assertEquals(3, nextComicPage(2, 5, "双页RTL"))
        assertNull(nextComicPage(3, 5, "双页"))
        assertNull(nextComicPage(0, 2, "REFLOW"))
        assertEquals(2, nextComicPage(1, 3, "RTL"))
    }

    @Test fun stripRestoreYieldsToScrollingEvenBeforeImageDimensionsArrive() {
        assertNull(comicStripRestoreOffset(false, false, null, 600, null, .5f))
        assertNull(comicStripRestoreOffset(false, true, 900, 600, null, .5f))
        assertEquals(0, comicStripRestoreOffset(true, true, 900, 600, null, .5f))
        assertEquals(0, comicStripRestoreOffset(false, true, null, 600, 3f, .5f))
        assertEquals(0, comicStripRestoreOffset(true, true, 1800, 600, 3f, .5f))
    }

    @Test fun stripRestoreUsesRealHeightAndStaysInsideTheSavedPage() {
        assertNull(comicStripRestoreOffset(false, true, 900, 600, 3f, .5f))
        assertEquals(900, comicStripRestoreOffset(false, true, 1800, 600, 3f, .5f))
        assertEquals(1799, comicStripRestoreOffset(false, true, 1800, 600, 3f, 1f))
    }

    @Test fun `single page and final page complete when visible`() {
        assertTrue(comicSpreadCompleted(0, 1, "LTR"))
        assertTrue(comicSpreadCompleted(9, 10, "RTL"))
        assertFalse(comicSpreadCompleted(8, 10, "LTR"))
    }
    @Test fun `final double spread completes for even and odd page counts`() {
        assertFalse(comicSpreadCompleted(8, 10, "双页"))
        assertTrue(comicSpreadCompleted(9, 10, "双页"))
        assertTrue(comicSpreadCompleted(9, 10, "双页RTL"))
        assertEquals(3, comicSpreadStart(2, "双页RTL"))
        assertTrue(comicSpreadCompleted(10, 11, "双页"))
        assertFalse(comicSpreadCompleted(8, 11, "双页"))
    }
    @Test fun stripCompletesWhenTheLastPageFitsEvenWithEarlierPagesVisible() {
        assertFalse(comicStripCompleted(8, 10, false))
        assertFalse(comicStripCompleted(9, 10, true))
        assertTrue(comicStripCompleted(9, 10, false))
        assertTrue(comicStripCompleted(0, 1, false))
        assertFalse(comicStripCompleted(-1, 0, false))
    }
    @Test fun `empty or invalid page does not complete`() {
        assertFalse(comicSpreadCompleted(0, 0, "LTR"))
        assertFalse(comicSpreadCompleted(-1, 10, "LTR"))
        assertFalse(comicSpreadCompleted(10, 10, "LTR"))
    }
}

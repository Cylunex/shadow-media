package com.shadow.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RevisitQueueTest {
    @Test fun deletingAnExcerptPreservesTheFilteredOrderAndCurrentIdentity() {
        val queue = RevisitQueue(listOf("first", "middle", "last"), "middle")
        assertEquals(RevisitQueue(listOf("middle", "last"), "middle"), queue.retain(setOf("new", "last", "middle")))
        assertEquals(RevisitQueue(listOf("first", "last"), "last"), queue.retain(setOf("first", "last")))
        assertEquals(RevisitQueue(listOf("first"), "first"), queue.retain(setOf("first")))
        assertNull(queue.retain(setOf("new")))
    }
}

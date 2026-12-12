package com.shadow.media

import org.junit.Assert.*
import org.junit.Test
import com.shadow.media.model.*

class WallPaginationTest {
    private val query = BrowseRequest("library", setOf("Movie"), searchTerm = "submitted")
    @Test fun `next page retains submitted filters and uses backend cursor`() {
        val pagination = WallPagination(); pagination.reset(query)
        val duplicate = MediaItem("same", "Movie", "Movie", null, null, null, null, 0, false, false)
        pagination.advance(MediaPage(listOf(duplicate, duplicate), 60, 100))
        assertEquals(query.copy(startIndex = 62), pagination.request())
        // A text field edit is not a new submitted search.
        query.copy(searchTerm = "draft")
        assertEquals("submitted", pagination.request()?.searchTerm)
    }
    @Test fun `fresh append replaces cached preview without reverting earlier favorite changes`() {
        fun card(id: String) = MediaItem(id, id, "Movie", null, null, null, null, 0, false, false)
        val first = listOf(card("a"))
        val target = WallPage(first)
        val preview = target.merge(first, MediaPage(listOf(card("b"), card("old")), 1, 5, cached = true))
        val visible = preview.map { if (it.id == "a") it.copy(favorite = true) else it }
        val fresh = MediaPage(listOf(card("a"), card("b").copy(name = "new"), card("c")), 1, 8, sourceCount = 4)
        val result = target.merge(visible, fresh)
        assertEquals(listOf("a", "b", "c"), result.map { it.id })
        assertTrue(result.first().favorite)
        assertEquals("new", result[1].name)
        val pagination = WallPagination()
        pagination.reset(query)
        pagination.advance(fresh)
        assertEquals(5, pagination.request()?.startIndex)
    }

    @Test fun `new sort restarts pagination at zero`() {
        val pagination = WallPagination(); pagination.reset(query)
        pagination.advance(MediaPage(emptyList(), 120, 300))
        pagination.reset(query.copy(sort = MediaSort.NAME, startIndex = 120))
        assertEquals(0, pagination.request()?.startIndex)
        assertEquals(MediaSort.NAME, pagination.request()?.sort)
    }
    @Test fun `uninitialized pagination cannot load arbitrary default library`() {
        assertNull(WallPagination().request())
    }
}

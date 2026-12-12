package com.shadow.media.library

import org.json.JSONObject

/** The server pages notes and reactions independently, with one shared offset. */
data class NovelPersonalQuery(
    val section: String,
    val workId: String = "",
    val text: String = "",
    val filter: String = "all",
    val month: String = "",
    val day: Int = 0,
) {
    val path get() = listOf("me", when (section) {
        "calendar" -> "reading-calendar"
        "updates" -> "updates"
        "journal" -> "reading"
        else -> error("未知阅读页面")
    })

    fun parameters(offset: Int? = null): List<Pair<String, String>> = buildList {
        if (text.isNotBlank()) add("q" to text.trim().take(200))
        if (workId.isNotBlank() && section != "updates") add("work_id" to workId)
        when (section) {
            "updates" -> add("scope" to filter)
            "journal" -> add("kind" to filter)
            "calendar" -> {
                if (month.isNotBlank()) add("month" to month)
                if (day > 0) add("day" to day.toString())
            }
        }
        if (offset != null) {
            add("offset" to offset.toString())
            add("limit" to "30")
        }
    }

    fun pageTotal(page: JSONObject): Int = when {
        section != "journal" -> page.optInt("total")
        filter in setOf("notes", "bookmarks") -> page.optInt("note_total")
        filter == "all" -> maxOf(page.optInt("note_total"), page.optInt("reaction_total"))
        else -> page.optInt("reaction_total")
    }
}

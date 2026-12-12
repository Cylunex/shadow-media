package com.shadow.media

import org.json.JSONArray
import org.json.JSONObject

internal data class MdcFilters(
    val terms: Map<String, Map<String, String>> = emptyMap(),
    val category: String = "all",
    val duration: String = "",
    val missing: String = "",
    val unknownYear: Boolean = false,
    val status: String = "all",
    val wanted: Boolean? = null,
    val actor: String = "",
    val actorName: String = "",
    val otherActors: Map<String, String> = emptyMap(),
    val actorsAll: Boolean = false,
    val year: String = "",
    val decade: String = "",
    val studio: String = "",
    val series: String = "",
    val label: String = "",
    val platform: String = "",
    val tags: Map<String, String> = emptyMap(),
    val excludeTags: Map<String, String> = emptyMap(),
    val tagsAll: Boolean = false,
    val sort: String = "added",
    val seed: Int = 0,
) : java.io.Serializable {
    fun reshuffle() = copy(sort = "random", seed = (seed + kotlin.random.Random.nextInt(1, 1_000_001)) % 1_000_001)

    fun toggleTerm(dimension: String, id: String, name: String): MdcFilters {
        require(dimension in mdcDimensions)
        val values = terms[dimension].orEmpty().toggle(id, name)
        return copy(terms = if (values.isEmpty()) terms - dimension else terms + (dimension to values))
    }

    fun toggleTag(id: String, name: String, exclude: Boolean = false): MdcFilters {
        val included = if (exclude) tags - id else tags.toggle(id, name)
        val excluded = if (exclude) excludeTags.toggle(id, name) else excludeTags - id
        return copy(tags = included, excludeTags = excluded, tagsAll = tagsAll && included.size > 1)
    }

    fun toggleActor(id: String, name: String): MdcFilters {
        if (id == actor) return this
        val others = otherActors.toggle(id, name)
        return copy(otherActors = others, actorsAll = actorsAll && (others.size > 1 || actor.isNotBlank() && others.isNotEmpty()))
    }

    fun collaboration(id: String, name: String) =
        if (id in otherActors) toggleActor(id, name) else copy(otherActors = mapOf(id to name), actorsAll = true)

    fun request(query: String, cursor: String? = null) = JSONObject().apply {
        put("q", query.trim().take(200)).put("sort", sort).put("unknown_year", unknownYear)
        put("status", status).put("availability", status)
        if (wanted != null) put("wanted", wanted)
        if (sort == "random") put("seed", seed)
        if (category != "all") put("category", category)
        if (missing.isNotBlank()) put("missing_metadata", missing)
        if (cursor != null) put("cursor", cursor)
        when (duration) {
            "under30" -> put("duration_max", 1800)
            "30to60" -> put("duration_min", 1800).put("duration_max", 3600)
            "60to120" -> put("duration_min", 3600).put("duration_max", 7200)
            "over120" -> put("duration_min", 7200)
            "unknown" -> put("unknown_duration", true)
        }
        for ((key, value) in listOf("organizations" to studio, "series" to series, "labels" to label, "platforms" to platform)) {
            if (value.isNotBlank()) put(key, JSONArray().put(value))
        }
        for ((key, selections) in terms) if (key in mdcDimensions && selections.isNotEmpty()) put(key, JSONArray(selections.keys))
        val actors = (listOf(actor) + otherActors.keys).filter(String::isNotBlank).distinct()
        if (actors.isNotEmpty()) put("actors", JSONArray(actors)).put("actors_all", actorsAll && actors.size > 1)
        if (tags.isNotEmpty()) put("tags", JSONArray(tags.keys)).put("tags_all", tagsAll && tags.size > 1)
        if (excludeTags.isNotEmpty()) put("exclude_tags", JSONArray(excludeTags.keys))
        if (!unknownYear) (year.toIntOrNull() ?: decade.toIntOrNull())?.let {
            put("year_from", it).put("year_to", if (year.toIntOrNull() != null) it else it + 9)
        }
    }
}

internal val mdcDimensions = linkedMapOf(
    "contents" to "内容分区", "types" to "作品类型", "forms" to "表现形式", "languages" to "语言",
    "regions" to "制作地区", "genres" to "题材",
)

private fun Map<String, String>.toggle(id: String, name: String) = if (containsKey(id)) this - id else this + (id to name)

internal data class MdcWorkFilter(val caption: String, val filters: MdcFilters) {
    companion object {
        fun from(dimension: String, id: String, name: String): MdcWorkFilter? = when (dimension) {
            "actor" -> MdcWorkFilter("演员 · " + name, MdcFilters(actor = id, actorName = name))
            "series" -> MdcWorkFilter("系列 · " + name, MdcFilters(series = id))
            "studio" -> MdcWorkFilter("制作 · " + name, MdcFilters(studio = id))
            "label" -> MdcWorkFilter("厂牌 · " + name, MdcFilters(label = id))
            else -> null
        }
    }
}

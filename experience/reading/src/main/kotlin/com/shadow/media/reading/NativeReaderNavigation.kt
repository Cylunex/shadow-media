package com.shadow.media.reading

import org.json.JSONArray
import org.json.JSONObject

internal data class NativeReaderLocation(val assetId: String, val locator: String) {
    fun json(): JSONObject = JSONObject().put("asset", assetId).put("locator", JSONObject(locator))
}

/** Explicit jumps are reversible; normal page turns and automatic chapter boundaries are not jumps. */
internal data class NativeJumpHistory(
    val locations: List<NativeReaderLocation> = emptyList(),
    val forward: List<NativeReaderLocation> = emptyList(),
) {
    private fun List<NativeReaderLocation>.push(origin: NativeReaderLocation?) =
        if (origin == null || lastOrNull() == origin) this else (this + origin).takeLast(20)

    fun remember(origin: NativeReaderLocation?, destination: NativeReaderLocation?): NativeJumpHistory =
        if (origin == null || origin == destination) this else NativeJumpHistory(locations.push(origin))

    fun moved(origin: NativeReaderLocation?, ahead: Boolean) =
        if (ahead) NativeJumpHistory(locations.push(origin), forward.dropLast(1))
        else NativeJumpHistory(locations.dropLast(1), forward.push(origin))

    private fun encode(stack: List<NativeReaderLocation>) = JSONArray().also { array -> stack.forEach { array.put(it.json()) } }
    fun toJson(): String = JSONObject().put("back", encode(locations)).put("forward", encode(forward)).toString()
    companion object {
        private fun decode(array: JSONArray) = ((array.length() - 20).coerceAtLeast(0) until array.length()).map { index ->
            val item = array.getJSONObject(index)
            NativeReaderLocation(item.getString("asset"), item.getJSONObject("locator").toString())
        }
        fun restore(json: String?): NativeJumpHistory = runCatching {
            if (json == null || json.trimStart().startsWith("[")) NativeJumpHistory(decode(JSONArray(json ?: "[]")))
            else JSONObject(json).let { NativeJumpHistory(decode(it.getJSONArray("back")), decode(it.getJSONArray("forward"))) }
        }.getOrDefault(NativeJumpHistory())
    }
}

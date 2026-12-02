package com.minis.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.roundToInt

/**
 * Total, exception-free JSON parser for untrusted LLM tool arguments and SSE chunks.
 * Never throws on malformed numbers such as `"[500]"`, `"500.0"`, or `[500]`.
 */
object SafeJson {

    val codec = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        isLenient = true
    }

    private val numberRegex = Regex("-?\\d+(?:\\.\\d+)?")
    private val pairRegex = Regex("(-?\\d+(?:\\.\\d+)?)\\s*[,\\s]\\s*(-?\\d+(?:\\.\\d+)?)")

    fun parseObjectOrEmpty(raw: String?): JsonObject {
        if (raw.isNullOrBlank()) return JsonObject(emptyMap())
        return runCatching {
            codec.parseToJsonElement(raw) as? JsonObject
        }.getOrNull() ?: JsonObject(emptyMap())
    }

    fun string(obj: JsonObject, key: String, default: String = ""): String {
        val el = obj[key] ?: return default
        if (el is JsonNull) return default
        return when (el) {
            is JsonPrimitive -> el.content
            else -> el.toString()
        }
    }

    fun bool(obj: JsonObject, key: String, default: Boolean = false): Boolean {
        val el = obj[key] ?: return default
        if (el is JsonNull) return default
        if (el is JsonPrimitive) {
            el.booleanOrNull?.let { return it }
            return when (el.content.trim().lowercase()) {
                "true", "1", "yes" -> true
                "false", "0", "no" -> false
                else -> default
            }
        }
        return default
    }

    fun int(obj: JsonObject, key: String): Int? = parseIntElement(obj[key])

    fun long(obj: JsonObject, key: String, default: Long): Long {
        val el = obj[key] ?: return default
        return parseIntElement(el)?.toLong() ?: default
    }

    fun parseIntElement(el: JsonElement?): Int? {
        if (el == null || el is JsonNull) return null
        return when (el) {
            is JsonArray -> if (el.isNotEmpty()) parseIntElement(el[0]) else null
            is JsonPrimitive -> {
                el.doubleOrNull?.let { return it.roundToInt() }
                parseIntText(el.content)
            }
            else -> parseIntText(el.toString())
        }
    }

    fun parseIntText(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val trimmed = raw.trim()
        trimmed.toIntOrNull()?.let { return it }
        trimmed.toDoubleOrNull()?.let { return it.roundToInt() }
        val hit = numberRegex.find(trimmed) ?: return null
        return hit.value.toDoubleOrNull()?.roundToInt()
    }

    fun point(obj: JsonObject, key: String): Pair<Int, Int>? {
        val el = obj[key] ?: return null
        if (el is JsonNull) return null
        if (el is JsonArray && el.size >= 2) {
            val x = parseIntElement(el[0]) ?: return null
            val y = parseIntElement(el[1]) ?: return null
            return x to y
        }
        val text = if (el is JsonPrimitive) el.content else el.toString()
        val m = pairRegex.find(text.trim()) ?: return null
        val x = m.groupValues[1].toDoubleOrNull()?.roundToInt() ?: return null
        val y = m.groupValues[2].toDoubleOrNull()?.roundToInt() ?: return null
        return x to y
    }
}

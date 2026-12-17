package com.phoebe.app.ai.json

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * Tolerant JSON extraction for LLM output: models often wrap JSON in markdown fences,
 * prose, or think blocks. This finds and decodes the first embedded JSON value.
 */
object TolerantJson {

    val json: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
        coerceInputValues = true
    }

    /** Returns the first JSON object found in [text], or null when none parses. */
    fun extractObject(text: String): JsonObject? = extract(text, '{', '}') as? JsonObject

    /** Returns the first JSON array found in [text], or null when none parses. */
    fun extractArray(text: String): JsonArray? = extract(text, '[', ']') as? JsonArray

    /** Extracts the first JSON object and decodes it into [T]; null on any failure. */
    inline fun <reified T> decodeObject(text: String): T? {
        val element = extractObject(text) ?: return null
        return runCatching { json.decodeFromJsonElement<T>(element) }.getOrNull()
    }

    private fun extract(text: String, open: Char, close: Char): JsonElement? {
        val cleaned = stripThinkBlocks(text)
        var index = cleaned.indexOf(open)
        while (index >= 0) {
            val end = matchingIndex(cleaned, index, open, close)
            if (end != null) {
                val candidate = cleaned.substring(index, end + 1)
                val parsed = runCatching { json.parseToJsonElement(candidate) }.getOrNull()
                if (parsed != null) return parsed
            }
            index = cleaned.indexOf(open, index + 1)
        }
        return null
    }

    private fun stripThinkBlocks(text: String): String {
        val openTag = "<" + "think"
        val closeTag = "</" + "think" + ">"
        var result = text
        while (true) {
            val start = result.indexOf(openTag)
            if (start < 0) return result
            val close = result.indexOf(closeTag, start)
            if (close < 0) return result
            val closeEnd = close + closeTag.length
            result = result.substring(0, start) + result.substring(closeEnd)
        }
    }

    /** Returns the index of the matching [close] for the [open] at [startIndex], string- and escape-aware. */
    private fun matchingIndex(text: String, startIndex: Int, open: Char, close: Char): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in startIndex until text.length) {
            val c = text[i]
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    open -> depth++
                    close -> {
                        depth--
                        if (depth == 0) return i
                    }
                }
            }
        }
        return null
    }
}

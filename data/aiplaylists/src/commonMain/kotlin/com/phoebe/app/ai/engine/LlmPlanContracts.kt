package com.phoebe.app.ai.engine

import com.phoebe.app.ai.json.TolerantJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Parsed LLM track selection (deep and curate mode). Ids are normalized but not yet validated against the library. */
data class LlmSelection(
    val title: String?,
    val rationale: String?,
    val items: List<SelectionItem>,
) {
    data class SelectionItem(val id: String, val reason: String? = null)
}

/** LLM plan for fast mode, decoded tolerantly. Values are sanitized by the engine before use. */
@Serializable
data class FastPlanDto(
    val title: String? = null,
    val rationale: String? = null,
    val seedQueries: List<String> = emptyList(),
    val genres: List<String> = emptyList(),
    val moods: List<String> = emptyList(),
    val styles: List<String> = emptyList(),
    val yearMin: Int? = null,
    val yearMax: Int? = null,
    val nearestPerSeed: Int = 20,
    val maxDistance: Double = 0.25,
    val avoidArtists: List<String> = emptyList(),
)

/** Sanitized fast plan: everything the engine actually executes, clamped and filtered against the vocabulary. */
data class SanitizedFastPlan(
    val seedQueries: List<String>,
    val genres: List<String>,
    val moods: List<String>,
    val styles: List<String>,
    val yearMin: Int?,
    val yearMax: Int?,
    val nearestPerSeed: Int,
    val maxDistance: Double,
    val avoidArtists: List<String>,
)

object LlmPlanParser {

    /**
     * Parses a selection from LLM output. Tolerates markdown fences, prose and think blocks.
     * Track items may be `{"id": 123}`, `{"id": "123"}`, plain `"123"` or `123`.
     */
    fun parseSelection(text: String): LlmSelection? {
        val obj = TolerantJson.extractObject(text) ?: return null
        val tracksElement = obj["tracks"] as? JsonArray ?: return null
        val items = ArrayList<LlmSelection.SelectionItem>(tracksElement.size)
        for (element in tracksElement) {
            val id = when (element) {
                is JsonPrimitive -> element.content
                is JsonObject -> (element["id"] as? JsonPrimitive)?.content
                else -> null
            }?.trim()?.trim('"', '\'').orEmpty()
            if (id.isEmpty()) continue
            val reason = (element as? JsonObject)?.let { o -> (o["reason"] as? JsonPrimitive)?.content }
            items += LlmSelection.SelectionItem(id, reason)
        }
        return LlmSelection(
            title = obj.string("title"),
            rationale = obj.string("rationale"),
            items = items,
        )
    }

    /** Parses a fast-mode plan; null when the output contains no decodable plan object. */
    fun parseFastPlan(text: String): FastPlanDto? = TolerantJson.decodeObject<FastPlanDto>(text)

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
}

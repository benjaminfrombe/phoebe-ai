package com.phoebe.app.ai

import com.phoebe.app.ai.json.TolerantJson
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TolerantJsonTest {

    @Serializable
    data class Playlist(val name: String, val tracks: Int)

    @Test
    fun extractsFencedJson() {
        val text = """
            Here you go:
            ```json
            {"name": "Rainy Day", "tracks": 12}
            ```
            Enjoy!
        """.trimIndent()

        val result = TolerantJson.decodeObject<Playlist>(text)

        assertEquals(Playlist("Rainy Day", 12), result)
    }

    @Test
    fun extractsJsonSurroundedByProse() {
        val text = """Sure! The playlist follows. {"name": "Mix", "tracks": 3} Let me know."""

        val result = TolerantJson.decodeObject<Playlist>(text)

        assertEquals(Playlist("Mix", 3), result)
    }

    @Test
    fun handlesNestedBracesAndBracesInsideStrings() {
        val text = """prefix {"name": "brace } { inside", "tracks": 2, "extra": {"nested": true}} suffix"""

        val obj = TolerantJson.extractObject(text)

        assertEquals("brace } { inside", obj?.get("name")?.toString()?.trim('"'))
        assertEquals(2, obj?.get("tracks")?.toString()?.toInt())
    }

    @Test
    fun handlesEscapedQuotes() {
        val text = """{"name": "The \"Best\" of }", "tracks": 5}"""

        val obj = TolerantJson.extractObject(text)

        assertEquals(5, obj?.get("tracks")?.toString()?.toInt())
    }

    @Test
    fun ignoresThinkBlocks() {
        val openTag = "<" + "think"
        val closeTag = "</" + "think" + ">"
        val text = "$openTag I could pick these songs... {\"name\": \"Wrong\", \"tracks\": 0} hmm$closeTag\n" +
            """{"name": "Right", "tracks": 7}"""

        val result = TolerantJson.decodeObject<Playlist>(text)

        assertEquals(Playlist("Right", 7), result)
    }

    @Test
    fun keepsTextWhenThinkBlockIsUnclosed() {
        val openTag = "<" + "think"
        val text = """{"name": "Right", "tracks": 7} $openTag still thinking"""

        val result = TolerantJson.decodeObject<Playlist>(text)

        assertEquals(Playlist("Right", 7), result)
    }

    @Test
    fun returnsNullWhenNoJsonPresent() {
        assertNull(TolerantJson.extractObject("There is no JSON here at all."))
        assertNull(TolerantJson.extractObject("Unbalanced { brace only"))
        assertNull(TolerantJson.decodeObject<Playlist>("nothing"))
    }

    @Test
    fun extractsArrays() {
        val text = """Songs: ["one", "two"] done"""

        val array = TolerantJson.extractArray(text)

        assertEquals(2, array?.size)
        assertEquals("one", array?.get(0)?.toString()?.trim('"'))
    }

    @Test
    fun decodeObjectToleratesUnknownKeys() {
        val text = """{"name": "Extra", "tracks": 9, "unknown_key": {"deep": [1,2,3]}}"""

        val result = TolerantJson.decodeObject<Playlist>(text)

        assertEquals(Playlist("Extra", 9), result)
    }
}

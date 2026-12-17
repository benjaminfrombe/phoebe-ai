package com.phoebe.app.ai

import com.phoebe.app.domain.AiPlaylistMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AiSmokeConfigTest {
    @Test
    fun parsesFullValidJson() {
        val config = parseAiSmokeConfig(
            """
            {
              "plexToken": "token-abc",
              "plexServerMachineId": "machine-1",
              "plexSectionId": "12",
              "llmBaseUrl": "https://llm.example.invalid/v1",
              "llmApiKey": "key-abc",
              "llmModel": "test-model",
              "prompt": "slow grooves",
              "mode": "Deep",
              "saveToPlex": "false"
            }
            """.trimIndent(),
        )
        assertNotNull(config)
        assertEquals("token-abc", config.plexToken)
        assertEquals("machine-1", config.plexServerMachineId)
        assertEquals("12", config.plexSectionId)
        assertEquals("https://llm.example.invalid/v1", config.llmBaseUrl)
        assertEquals("key-abc", config.llmApiKey)
        assertEquals("test-model", config.llmModel)
        assertEquals("slow grooves", config.prompt)
        assertEquals(AiPlaylistMode.Deep, config.aiMode)
        assertEquals(false, config.shouldSaveToPlex)
        assertFalse(config.wantsUniqueArtists)
    }

    @Test
    fun missingOptionalFieldsFallBackToDefaults() {
        val config = parseAiSmokeConfig(
            """
            {
              "plexToken": "token-abc",
              "plexServerMachineId": "machine-1",
              "plexSectionId": "12",
              "llmBaseUrl": "https://llm.example.invalid/v1",
              "llmApiKey": "key-abc",
              "llmModel": "test-model",
              "prompt": "slow grooves"
            }
            """.trimIndent(),
        )
        assertNotNull(config)
        assertEquals(AiPlaylistMode.Curate, config.aiMode)
        assertTrue(config.shouldSaveToPlex)
        assertFalse(config.wantsUniqueArtists)
    }

    @Test
    fun uniqueArtistsParsesTrueAndFalse() {
        val on = parseAiSmokeConfig(validJson(uniqueArtists = "true"))
        assertNotNull(on)
        assertTrue(on.wantsUniqueArtists)

        val off = parseAiSmokeConfig(validJson(uniqueArtists = "false"))
        assertNotNull(off)
        assertFalse(off.wantsUniqueArtists)

        val bogus = parseAiSmokeConfig(validJson(uniqueArtists = "yes"))
        assertNotNull(bogus)
        assertFalse(bogus.wantsUniqueArtists)
    }

    @Test
    fun seedFromTrackParsesTrueAndFalse() {
        val on = parseAiSmokeConfig(validJson(seedFromTrack = "true"))
        assertNotNull(on)
        assertTrue(on.wantsSeedFromTrack)

        val off = parseAiSmokeConfig(validJson(seedFromTrack = "false"))
        assertNotNull(off)
        assertFalse(off.wantsSeedFromTrack)

        val bogus = parseAiSmokeConfig(validJson(seedFromTrack = "yes"))
        assertNotNull(bogus)
        assertFalse(bogus.wantsSeedFromTrack)
    }

    @Test
    fun unknownModeFallsBackToCurate() {
        val config = parseAiSmokeConfig(validJson(mode = "Bogus"))
        assertNotNull(config)
        assertEquals(AiPlaylistMode.Curate, config.aiMode)
    }

    @Test
    fun invalidJsonReturnsNull() {
        assertNull(parseAiSmokeConfig("not json at all"))
        assertNull(parseAiSmokeConfig("{"))
    }

    @Test
    fun blankOrMissingRequiredFieldReturnsNull() {
        assertNull(parseAiSmokeConfig(""))
        assertNull(parseAiSmokeConfig(null))
        assertNull(parseAiSmokeConfig("{}"))
        assertNull(parseAiSmokeConfig(validJson(plexToken = "")))
        assertNull(parseAiSmokeConfig(validJson(prompt = null)))
    }

    private fun validJson(
        plexToken: String = "token-abc",
        mode: String = "Curate",
        prompt: String? = "slow grooves",
        uniqueArtists: String? = null,
        seedFromTrack: String? = null,
    ): String = """
        {
          "plexToken": "$plexToken",
          "plexServerMachineId": "machine-1",
          "plexSectionId": "12",
          "llmBaseUrl": "https://llm.example.invalid/v1",
          "llmApiKey": "key-abc",
          "llmModel": "test-model"${if (prompt != null) ",\n  \"prompt\": \"$prompt\"" else ""},
          "mode": "$mode"${if (uniqueArtists != null) ",\n  \"uniqueArtists\": \"$uniqueArtists\"" else ""}${if (seedFromTrack != null) ",\n  \"seedFromTrack\": \"$seedFromTrack\"" else ""}
        }
    """.trimIndent()
}

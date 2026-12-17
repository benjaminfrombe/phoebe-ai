package com.phoebe.app.ai.engine

import com.phoebe.app.domain.AiPlaylistMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AiPromptsTest {

    private val tracks = listOf(
        testTrack("1", title = "Song One", artist = "Artist One", year = 1999),
        testTrack("2", title = "Song Two", artist = "Artist Two", year = null),
    )

    private val vocabulary = AiVocabulary(genres = listOf("Rock"), moods = listOf("Chill"), styles = listOf("Funk"))

    private val bpmSentence =
        "Tempo/BPM data is NOT available. If the user asks for a tempo or BPM range, " +
            "approximate it with genre, mood, era and your knowledge of the songs, and mention this in the rationale."

    @Test
    fun deepSystemPromptContainsRulesVocabularyAndStableLibraryBlock() {
        val system = AiPrompts.deepMessages(tracks, vocabulary, "any prompt", 40).first().content

        assertTrue(system.contains(bpmSentence))
        assertTrue(system.contains("Available genres: Rock"))
        assertTrue(system.contains("Available moods: Chill"))
        assertTrue(system.contains("Available styles: Funk"))
        assertTrue(system.contains("1\tSong One - Artist One (1999)"))
        assertTrue(system.contains("2\tSong Two - Artist Two"))
        assertFalse(system.contains("any prompt"), "system message must not contain the prompt")
        assertTrue(system.contains("at most 3 tracks per artist"))
        assertTrue(system.contains("Never invent tracks"))
    }

    @Test
    fun curateUserMessageContainsCandidateLinesAndPrompt() {
        val messages = AiPrompts.curateMessages(tracks, "90s hip hop party", 20)
        assertTrue(messages[0].content.contains(bpmSentence))
        val user = messages[1].content
        assertTrue(user.contains("1\tSong One - Artist One | Album 1 | 1999"))
        assertTrue(user.contains("2\tSong Two - Artist Two | Album 2"))
        assertTrue(user.contains("90s hip hop party"))
        assertTrue(user.contains("Number of tracks: 20"))
    }

    @Test
    fun fastPlanSystemPromptExplainsSchemaAndTruncatesVocabulary() {
        val bigVocabulary = AiVocabulary(
            genres = (0 until 500).map { "g$it" },
            moods = listOf("Chill"),
            styles = emptyList(),
        )
        val system = AiPrompts.fastPlanMessages(bigVocabulary, "party", 30).first().content

        assertTrue(system.contains(bpmSentence))
        assertTrue(system.contains("seedQueries"))
        assertTrue(system.contains("nearestPerSeed"))
        assertTrue(system.contains("maxDistance"))
        assertTrue(system.contains("g399"), "vocabulary truncated to 400 entries")
        assertFalse(system.contains("g400"), "vocabulary truncated to 400 entries")
        assertTrue(system.contains("Available moods: Chill"))
    }

    @Test
    fun regenerateContextMentionsPreviousPlaylistAndTracks() {
        val previous = AiPlaylistResult(
            title = "Old Mix",
            rationale = "",
            tracks = tracks,
            mode = AiPlaylistMode.Deep,
            planLog = emptyList(),
            usage = null,
            elapsedMs = 0,
            candidateCount = 2,
        )
        val user = AiPrompts.deepMessages(tracks, vocabulary, "make it faster", 40, previous)[1].content

        assertTrue(user.contains("The user wants to modify the previous playlist 'Old Mix'"))
        assertTrue(user.contains("Song One - Artist One"))
        assertTrue(user.contains("Modification request: make it faster"))
    }

    @Test
    fun deepSystemMessageIsByteIdenticalForSameLibraryAndVocabulary() {
        val a = AiPrompts.deepMessages(tracks, vocabulary, "prompt a", 40).first().content
        val b = AiPrompts.deepMessages(tracks, vocabulary, "prompt b", 20).first().content
        assertEquals(a, b)
    }
}

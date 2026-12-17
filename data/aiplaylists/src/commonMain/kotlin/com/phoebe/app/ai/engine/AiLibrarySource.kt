package com.phoebe.app.ai.engine

import com.phoebe.app.domain.Track

/** Read access to the user's music library for AI playlist generation. Implemented on top of Plex. */
interface AiLibrarySource {
    /** All library tracks sorted by numeric id ascending. Implementations cache this. */
    suspend fun allTracks(): List<Track>
    suspend fun vocabulary(): AiVocabulary
    suspend fun searchTracks(query: String, limit: Int = 20): List<Track>

    /** Sonically similar tracks (Plex /nearest). Smaller distance = more similar. */
    suspend fun nearest(trackId: String, limit: Int = 30, maxDistance: Double = 0.25): List<AiScoredTrack>

    /** Tracks carrying a tag; [value] is the human-readable tag title from [vocabulary]. */
    suspend fun tracksByTag(kind: AiTagKind, value: String, limit: Int = 200): List<Track>
}

enum class AiTagKind { Genre, Mood, Style }

data class AiVocabulary(
    val genres: List<String> = emptyList(),
    val moods: List<String> = emptyList(),
    val styles: List<String> = emptyList(),
)

data class AiScoredTrack(val track: Track, val distance: Double?)

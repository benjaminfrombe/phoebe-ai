package com.phoebe.app.ai.engine

import com.phoebe.app.ai.llm.LlmMessage
import com.phoebe.app.ai.llm.LlmRole
import com.phoebe.app.domain.Track

/** Pure prompt builders for AI playlist generation. All prompt text is English. */
object AiPrompts {

    private const val SELECTION_SCHEMA =
        """{"title": "short playlist title", "rationale": "1-3 sentences explaining the choices", "tracks": [{"id": "<id from the list>", "reason": "why this track fits"}]}"""

    private const val PLAN_SCHEMA =
        """{"title": "short playlist title", "rationale": "1-3 sentences explaining the approach", "seeds": [{"title": "song title", "artist": "artist name"}], "seedQueries": [], "genres": [], "moods": [], "styles": [], "yearMin": null, "yearMax": null, "nearestPerSeed": 40, "maxDistance": 0.4, "avoidArtists": []}"""

    fun deepMessages(
        tracks: List<Track>,
        vocabulary: AiVocabulary,
        prompt: String,
        targetCount: Int,
        previous: AiPlaylistResult? = null,
        uniqueArtists: Boolean = false,
        recentTracks: List<Track> = emptyList(),
        eraConstraint: String? = null,
    ): List<LlmMessage> = listOf(
        LlmMessage(LlmRole.System, selectionRules() + vocabularyBlock(vocabulary) + libraryBlock(tracks)),
        LlmMessage(LlmRole.User, selectionUserBlock(prompt, targetCount, previous, uniqueArtists, recentTracks, eraConstraint)),
    )

    fun curateMessages(
        candidates: List<Track>,
        prompt: String,
        targetCount: Int,
        previous: AiPlaylistResult? = null,
        uniqueArtists: Boolean = false,
        eraConstraint: String? = null,
    ): List<LlmMessage> = listOf(
        LlmMessage(LlmRole.System, selectionRules()),
        LlmMessage(LlmRole.User, buildString {
            appendLine("Candidate tracks:")
            candidates.forEach { appendLine(candidateLine(it)) }
            appendLine()
            append(selectionUserBlock(prompt, targetCount, previous, uniqueArtists, eraConstraint = eraConstraint))
        }),
    )

    fun fastPlanMessages(
        vocabulary: AiVocabulary,
        prompt: String,
        targetCount: Int,
        previous: AiPlaylistResult? = null,
        uniqueArtists: Boolean = false,
        eraConstraint: String? = null,
    ): List<LlmMessage> = listOf(
        LlmMessage(LlmRole.System, buildString {
            appendLine("You are a music playlist curator for a personal music library.")
            appendLine("You do not see the library itself. Instead you produce a retrieval plan that the app executes against the library.")
            appendLine("Answer ONLY with a single JSON object matching this schema:")
            appendLine(PLAN_SCHEMA)
            appendLine("Field meanings:")
            appendLine("- seeds: 3 to 8 well-known songs that match the request, each with a separate \"title\" and \"artist\" field. They should be songs likely present in a typical personal music library, and serve as sonic seeds. Always fill seeds this way instead of seedQueries.")
            appendLine("- seedQueries: legacy alternative to seeds as single \"song title + artist\" strings; leave empty when seeds is filled.")
            appendLine("- genres, moods, styles: copy values EXACTLY from the vocabulary lists below. Only use values that appear there. Leave a list empty when not relevant.")
            appendLine("- yearMin, yearMax: optional release-year bounds, null when not relevant.")
            appendLine("- nearestPerSeed: how many sonically similar tracks to pull per seed (10 to 50).")
            appendLine("- maxDistance: similarity threshold, lower is more similar (0.15 to 0.6).")
            appendLine("- avoidArtists: artists to exclude, empty when not requested.")
            appendLine("Rules:")
            appendLine("- Pick seeds from different artists and prefer variety. Never place two tracks by the same artist next to each other; spread artists evenly across the whole playlist so it does not feel like a various-artists dump, unless the user explicitly asks for a single artist.")
            appendLine("- Never invent genres, moods or styles that are not in the vocabulary lists.")
            appendLine("- The mood vocabulary uses descriptive names such as Relaxed, Calm/Peaceful, Gentle, Energetic, Exciting, Celebratory, Fun, Happy, Gloomy, Bittersweet, Cerebral, Atmospheric. Genres are coarse umbrella labels (for example Pop/Rock, R&B, Rap); prefer moods to express finer intent.")
            appendLine("- Tempo/BPM data is NOT available. If the user asks for a tempo or BPM range, approximate it with genre, mood, era and your knowledge of the songs, and mention this in the rationale.")
            appendLine("- The playlist title must be short and written in the language of the user's prompt.")
            append(vocabularyBlock(vocabulary, maxEntries = 400))
        }),
        LlmMessage(LlmRole.User, planUserBlock(prompt, targetCount, previous, uniqueArtists, eraConstraint)),
    )

    private fun selectionRules(): String = buildString {
        appendLine("You are a music playlist curator for a personal music library.")
        appendLine("You select tracks from the provided candidates. The app validates every id you return.")
        appendLine("Answer ONLY with a single JSON object matching this schema:")
        appendLine(SELECTION_SCHEMA)
        appendLine("Rules:")
        appendLine("- Use ONLY ids from the provided list. Never invent tracks or ids.")
        appendLine("- No duplicate tracks.")
        appendLine("- Never place two tracks by the same artist next to each other; spread artists evenly across the whole playlist so it does not feel like a various-artists dump, unless the user explicitly asks for a single artist.")
        appendLine("- Prefer artist variety: aim for at least one distinct artist per 2-3 playlist slots; avoid taking 4 or more tracks from the same artist unless the user explicitly asks for that artist.")
        appendLine("- Vary your picks between generations: prefer lesser-known tracks and deeper album cuts over the most obvious popular hits when they fit the request equally well.")
        appendLine("- Tempo/BPM data is NOT available. If the user asks for a tempo or BPM range, approximate it with genre, mood, era and your knowledge of the songs, and mention this in the rationale.")
        appendLine("- The playlist title must be short and written in the language of the user's prompt.")
    }

    private fun libraryBlock(tracks: List<Track>): String = buildString {
        appendLine()
        appendLine("LIBRARY:")
        tracks.forEach { appendLine(libraryLine(it)) }
    }

    private fun libraryLine(track: Track): String = buildString {
        append(track.id)
        append('\t')
        append(track.title)
        append(" - ")
        append(track.artist)
        track.year?.let { append(" ($it)") }
    }

    private fun candidateLine(track: Track): String = buildString {
        append(track.id)
        append('\t')
        append(track.title)
        append(" - ")
        append(track.artist)
        track.album.takeIf { it.isNotBlank() }?.let { append(" | ").append(it) }
        track.year?.let { append(" | ").append(it) }
        track.genre?.takeIf { it.isNotBlank() }?.let { append(" | ").append(it) }
        track.mood?.takeIf { it.isNotBlank() }?.let { append(" | ").append(it) }
    }

    private fun vocabularyBlock(vocabulary: AiVocabulary, maxEntries: Int = Int.MAX_VALUE): String = buildString {
        appendLine()
        appendLine("Available genres: ${vocabulary.genres.take(maxEntries).joinToString(", ")}")
        appendLine("Available moods: ${vocabulary.moods.take(maxEntries).joinToString(", ")}")
        appendLine("Available styles: ${vocabulary.styles.take(maxEntries).joinToString(", ")}")
    }

    private fun selectionUserBlock(
        prompt: String,
        targetCount: Int,
        previous: AiPlaylistResult?,
        uniqueArtists: Boolean = false,
        recentTracks: List<Track> = emptyList(),
        eraConstraint: String? = null,
    ): String = buildString {
        appendLine("Playlist request: $prompt")
        appendLine("Number of tracks: $targetCount")
        eraConstraint?.let { appendLine(it) }
        if (uniqueArtists) {
            appendLine("Use each artist at most once in the playlist: return exactly $targetCount tracks, each by a different artist.")
        }
        if (recentTracks.isNotEmpty()) {
            appendLine()
            appendLine("Variety: the tracks below were used in recent playlists; avoid picking them again unless they are essential to the request:")
            recentTracks.take(150).forEach { appendLine("- ${it.title} - ${it.artist}") }
        }
        previousContext(previous, prompt)?.let {
            appendLine()
            append(it)
        }
    }

    private fun planUserBlock(
        prompt: String,
        targetCount: Int,
        previous: AiPlaylistResult?,
        uniqueArtists: Boolean = false,
        eraConstraint: String? = null,
    ): String = buildString {
        appendLine("Playlist request: $prompt")
        appendLine("Number of tracks: $targetCount")
        eraConstraint?.let { appendLine(it) }
        if (uniqueArtists) {
            appendLine("Use each artist at most once in the playlist. Seeds must all be by different artists.")
        }
        previousContext(previous, prompt)?.let {
            appendLine()
            append(it)
        }
    }

    private fun previousContext(previous: AiPlaylistResult?, prompt: String): String? {
        previous ?: return null
        return buildString {
            append("The user wants to modify the previous playlist '${previous.title}'. Previous tracks: ")
            previous.tracks.take(50).forEachIndexed { index, track ->
                if (index > 0) append("; ")
                append("${track.title} - ${track.artist}")
            }
            append(" Modification request: $prompt.")
        }
    }
}

package com.phoebe.app.ai.engine

import com.phoebe.app.domain.Track

internal fun testTrack(
    id: String,
    title: String = "Title $id",
    artist: String = "Artist $id",
    album: String = "Album $id",
    year: Int? = null,
    genre: String? = null,
    mood: String? = null,
    style: String? = null,
): Track = Track(
    id = id,
    title = title,
    artist = artist,
    album = album,
    durationMs = 200_000L,
    streamUrl = "https://stream.example.test/$id",
    downloadUrl = "https://download.example.test/$id",
    year = year,
    genre = genre,
    mood = mood,
    style = style,
)

internal class FakeAiLibrarySource(
    private val tracks: List<Track>,
    private val vocab: AiVocabulary = AiVocabulary(),
    private val nearest: Map<String, List<AiScoredTrack>> = emptyMap(),
    private val tags: Map<Pair<AiTagKind, String>, List<Track>> = emptyMap(),
    private val searchOverride: ((query: String) -> List<Track>)? = null,
) : AiLibrarySource {

    override suspend fun allTracks(): List<Track> =
        tracks.sortedBy { it.id.toIntOrNull() ?: Int.MAX_VALUE }

    override suspend fun vocabulary(): AiVocabulary = vocab

    override suspend fun searchTracks(query: String, limit: Int): List<Track> {
        searchOverride?.let { return it(query).take(limit) }
        val q = query.lowercase()
        return tracks
            .filter { it.title.lowercase().contains(q) || it.artist.lowercase().contains(q) }
            .take(limit)
    }

    override suspend fun nearest(trackId: String, limit: Int, maxDistance: Double): List<AiScoredTrack> =
        (nearest[trackId] ?: emptyList())
            .filter { (it.distance ?: 0.0) <= maxDistance }
            .take(limit)

    override suspend fun tracksByTag(kind: AiTagKind, value: String, limit: Int): List<Track> =
        (tags[kind to value] ?: emptyList()).take(limit)
}

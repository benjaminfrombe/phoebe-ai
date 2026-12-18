package com.phoebe.app.ai.engine

import com.phoebe.app.ai.llm.LlmEndpoint
import com.phoebe.app.ai.llm.LlmUsage
import com.phoebe.app.domain.AiPlaylistMode
import com.phoebe.app.domain.Track

data class AiPlaylistRequest(
    val prompt: String,
    val mode: AiPlaylistMode,
    val endpoint: LlmEndpoint,
    val targetCount: Int = 40,
    /** When true the final playlist contains at most one track per artist. */
    val uniqueArtists: Boolean = false,
    /** Set when the user regenerates with a modified prompt. */
    val previous: AiPlaylistResult? = null,
    /** Per-generation variety seed; 0 keeps the historical deterministic behaviour (tests). */
    val seed: Int = 0,
    /** Track ids used in recent playlists, so the engine can vary its picks. */
    val recentTrackIds: Set<String> = emptySet(),
)

data class AiPlaylistResult(
    val title: String,
    val rationale: String,
    val tracks: List<Track>,
    val mode: AiPlaylistMode,
    val planLog: List<String>,
    val usage: LlmUsage?,
    val elapsedMs: Long,
    val candidateCount: Int,
    /** Ids the LLM returned that were not in the candidate list (hallucinations), dropped. */
    val droppedIds: List<String> = emptyList(),
    val model: String = "",
)

sealed interface AiPlaylistEvent {
    data class Log(val message: String) : AiPlaylistEvent
    data class LlmDelta(val text: String) : AiPlaylistEvent
    data class Completed(val result: AiPlaylistResult) : AiPlaylistEvent
    data class Failed(val error: AiPlaylistError) : AiPlaylistEvent
}

data class AiPlaylistError(val kind: Kind, val message: String) {
    enum class Kind { NotConfigured, Llm, InvalidPlan, NoCandidates, TooFewTracks, Library, DeepModeUnavailable }
}

/** Retrieval tuning passed from the engine to the candidate retriever. */
data class RetrievalOptions(
    /** Requested playlist size; retrievers use it to size the candidate pool. */
    val targetCount: Int = 40,
    /** When true the retriever gathers enough distinct artists for one track per artist. */
    val uniqueArtists: Boolean = false,
    /**
     * Per-generation variety seed. 0 keeps the historical fully-deterministic order
     * (derived from the prompt); any other value shuffles within relevance tiers so
     * successive generations surface different tracks from the same pools.
     */
    val seed: Int = 0,
    /** Track ids used in recent playlists; retrievers demote them to the end of the pool. */
    val recentTrackIds: Set<String> = emptySet(),
)

/** Deterministic candidate retrieval for curate mode (implemented by another task). */
fun interface CandidateRetriever {
    suspend fun retrieve(prompt: String, options: RetrievalOptions, log: (String) -> Unit): CandidateSet

    /** Convenience overload for callers that do not pass retrieval options. */
    suspend fun retrieve(prompt: String, log: (String) -> Unit): CandidateSet =
        retrieve(prompt, RetrievalOptions(), log)
}

data class CandidateSet(
    val candidates: List<Track>,
    val seeds: List<Track> = emptyList(),
    val distances: Map<String, Double> = emptyMap(),
)

package com.phoebe.app.domain

import kotlinx.serialization.Serializable

@Serializable
enum class AiPlaylistMode { Deep, Curate, Fast }

@Serializable
data class AiPlaylistSettings(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val model: String = "",
    val mode: AiPlaylistMode = AiPlaylistMode.Curate,
    /** True when an API key is stored in SecureCredentialStore (the key itself is never stored here). */
    val apiKeyConfigured: Boolean = false,
    val targetTrackCount: Int = DefaultTargetTrackCount,
    /** When true the generated playlist contains at most one track per artist. */
    val uniqueArtists: Boolean = false,
    /** Rolling list of track ids used by recent AI playlists (variety: avoid immediate reuse). */
    val recentTrackIds: List<String> = emptyList(),
) {
    fun normalized(): AiPlaylistSettings = copy(
        baseUrl = baseUrl.trim().trimEnd('/'),
        model = model.trim(),
        targetTrackCount = targetTrackCount.coerceIn(MinTargetTrackCount, MaxTargetTrackCount),
    )

    val isReady: Boolean
        get() = enabled && baseUrl.isNotBlank() && model.isNotBlank() && apiKeyConfigured

    companion object {
        val Default = AiPlaylistSettings()
        const val DefaultTargetTrackCount = 40
        const val MinTargetTrackCount = 10
        const val MaxTargetTrackCount = 100

        /** Deep mode sends the whole library to the LLM; only offered below this track count. */
        const val DeepModeMaxTracks = 10_000
    }
}

/** Where the AI Playlists API key currently lives. The key itself is never exposed here. */
sealed interface AiApiKeyStorage {
    data object None : AiApiKeyStorage
    data object Secure : AiApiKeyStorage

    /** Secure storage write failed; the key is held in memory for the current app session only. */
    data class SessionOnly(val reason: String) : AiApiKeyStorage
}

/** Outcome of saving an API key. */
sealed interface AiApiKeySaveResult {
    data object Stored : AiApiKeySaveResult

    /** Secure storage write failed; the key is kept in memory for this session only. */
    data class SessionOnly(val reason: String) : AiApiKeySaveResult

    /** Blank input; nothing was stored. */
    data object Rejected : AiApiKeySaveResult
}

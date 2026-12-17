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

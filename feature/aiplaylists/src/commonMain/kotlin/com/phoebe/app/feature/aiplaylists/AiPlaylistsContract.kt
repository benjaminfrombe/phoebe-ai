package com.phoebe.app.feature.aiplaylists

import androidx.compose.runtime.Immutable
import com.phoebe.app.domain.AiPlaylistMode

@Immutable
data class AiPlaylistTrackUi(
    val id: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val thumbUrl: String? = null,
)

sealed interface AiPlaylistSaveState {
    data object Idle : AiPlaylistSaveState
    data object Saving : AiPlaylistSaveState
    data class Saved(val playlistTitle: String) : AiPlaylistSaveState
    data class Failed(val message: String) : AiPlaylistSaveState
}

sealed interface AiPlaylistsPhase {
    data object Idle : AiPlaylistsPhase
    data class Generating(
        val startedAtMs: Long,
        val logLines: List<String> = emptyList(),
        /** Tail of the raw LLM output streamed so far (may be empty in fast mode). */
        val streamedText: String = "",
    ) : AiPlaylistsPhase
    data class Ready(
        val title: String,
        val rationale: String,
        val tracks: List<AiPlaylistTrackUi>,
        val totalDurationMs: Long,
        val planLog: List<String>,
        val modelLabel: String,
        val mode: AiPlaylistMode,
        val elapsedMs: Long,
        val droppedCount: Int,
        val saveState: AiPlaylistSaveState = AiPlaylistSaveState.Idle,
    ) : AiPlaylistsPhase
    data class Failed(val message: String, val logLines: List<String> = emptyList()) : AiPlaylistsPhase
}

@Immutable
data class AiPlaylistsUiState(
    val enabled: Boolean = false,
    /** Endpoint, model and API key present. */
    val configured: Boolean = false,
    val prompt: String = "",
    val examplePrompts: List<String> = DefaultExamplePrompts,
    val mode: AiPlaylistMode = AiPlaylistMode.Curate,
    val deepModeAvailable: Boolean = true,
    val uniqueArtists: Boolean = false,
    val phase: AiPlaylistsPhase = AiPlaylistsPhase.Idle,
) {
    val canRegenerate: Boolean get() = phase is AiPlaylistsPhase.Ready || phase is AiPlaylistsPhase.Failed
    companion object {
        val DefaultExamplePrompts = listOf(
            "Slow groove songs like Sexual Healing",
            "90s hip hop party",
            "Ambient music for deep focus",
            "Energetic rock for a workout",
            "Relaxed jazz for a dinner party",
        )
    }
}

class AiPlaylistsActions(
    val onPromptChange: (String) -> Unit = {},
    val onModeChange: (AiPlaylistMode) -> Unit = {},
    val onUniqueArtistsChange: (Boolean) -> Unit = {},
    val onGenerate: () -> Unit = {},
    val onCancel: () -> Unit = {},
    /** Regenerate using the current prompt as a modification of the previous result. */
    val onRegenerate: () -> Unit = {},
    val onRemoveTrack: (String) -> Unit = {},
    val onPlay: () -> Unit = {},
    val onSaveToPlex: (title: String) -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onBack: () -> Unit = {},
)

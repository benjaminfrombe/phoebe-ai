package com.phoebe.app.ai

import com.phoebe.app.ai.engine.AiPlaylistEvent
import com.phoebe.app.ai.engine.AiPlaylistRequest
import com.phoebe.app.ai.engine.AiPlaylistResult
import com.phoebe.app.ai.llm.LlmEndpoint
import com.phoebe.app.domain.AiPlaylistMode
import com.phoebe.app.domain.AiPlaylistSettings
import com.phoebe.app.domain.Track
import com.phoebe.app.feature.aiplaylists.AiPlaylistSaveState
import com.phoebe.app.feature.aiplaylists.AiPlaylistTrackUi
import com.phoebe.app.feature.aiplaylists.AiPlaylistsActions
import com.phoebe.app.feature.aiplaylists.AiPlaylistsPhase
import com.phoebe.app.feature.aiplaylists.AiPlaylistsUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Prompt seeded from a track for "Create AI playlist based on this song":
 * `more songs like '<title>' by <artist>`, or `more songs like '<title>'` when the
 * artist is blank. Inputs are trimmed.
 */
fun aiSeedPrompt(title: String, artist: String): String {
    val trimmedTitle = title.trim()
    val trimmedArtist = artist.trim()
    return if (trimmedArtist.isBlank()) {
        "more songs like '$trimmedTitle'"
    } else {
        "more songs like '$trimmedTitle' by $trimmedArtist"
    }
}

/** Uses the track's primary artist, falling back to the album artist when it is blank. */
fun aiSeedPrompt(track: Track): String =
    aiSeedPrompt(track.title, track.artist.ifBlank { track.albumArtist.orEmpty() })

/**
 * State holder for the AI Playlists screen: turns engine events into [AiPlaylistsUiState],
 * and forwards save / play requests into the existing playlist and playback paths.
 */
class AiPlaylistsController(
    private val scope: CoroutineScope,
    settings: Flow<AiPlaylistSettings>,
    private val endpointProvider: suspend () -> LlmEndpoint?,
    private val generator: (AiPlaylistRequest) -> Flow<AiPlaylistEvent>,
    private val trackCountProvider: () -> Int?,
    private val savePlaylist: suspend (title: String, tracks: List<Track>) -> Result<String>,
    private val playTracks: (List<Track>) -> Unit,
    private val persistUniqueArtists: suspend (Boolean) -> Unit = {},
    private val recentTrackIdsProvider: () -> List<String> = { emptyList() },
    private val persistRecentTracks: suspend (List<String>) -> Unit = {},
    private val clock: () -> Long,
) {
    private val mutableState = MutableStateFlow(AiPlaylistsUiState())
    val state: StateFlow<AiPlaylistsUiState> = mutableState.asStateFlow()

    val actions: AiPlaylistsActions = AiPlaylistsActions(
        onPromptChange = ::onPromptChange,
        onModeChange = ::onModeChange,
        onUniqueArtistsChange = ::onUniqueArtistsChange,
        onGenerate = ::generate,
        onCancel = ::cancel,
        onRegenerate = ::regenerate,
        onRemoveTrack = ::removeTrack,
        onPlay = ::play,
        onSaveToPlex = ::saveToPlex,
    )

    /** Latest completed result, kept for regenerate / play / save. */
    private var lastResult: AiPlaylistResult? = null

    private var generationJob: Job? = null

    /** Set once the user picks a mode for a run; settings then stop overriding it. */
    private var modeOverridden = false

    private var currentTargetCount: Int = AiPlaylistSettings.DefaultTargetTrackCount

    init {
        settings.onEach { settingsValue ->
            currentTargetCount = settingsValue.targetTrackCount
            val mode = if (modeOverridden) mutableState.value.mode else settingsValue.mode
            mutableState.update {
                it.copy(
                    enabled = settingsValue.enabled,
                    configured = settingsValue.isReady,
                    mode = mode,
                    uniqueArtists = settingsValue.uniqueArtists,
                    deepModeAvailable = deepModeAvailable(),
                )
            }
        }.launchIn(scope)
    }

    fun onPromptChange(text: String) {
        mutableState.update { it.copy(prompt = text) }
    }

    /**
     * Seeds the prompt from a track ("Create AI playlist based on this song"): cancels any
     * running generation, clears the previous result and fills the prompt box, but does NOT
     * start generating; the user reviews the prompt and presses Generate. Mode and
     * uniqueArtists are kept as they are.
     */
    fun startFromSeed(prompt: String) {
        generationJob?.cancel()
        generationJob = null
        lastResult = null
        mutableState.update { state ->
            state.copy(prompt = prompt, phase = AiPlaylistsPhase.Idle)
        }
    }

    /** Per-run mode override; does not write back into the persisted settings. */
    fun onModeChange(mode: AiPlaylistMode) {
        modeOverridden = true
        mutableState.update { it.copy(mode = mode) }
    }

    /** Updates the UI state immediately and persists the setting. */
    fun onUniqueArtistsChange(enabled: Boolean) {
        mutableState.update { it.copy(uniqueArtists = enabled) }
        scope.launch { persistUniqueArtists(enabled) }
    }

    fun generate() {
        startGeneration(previous = null)
    }

    fun regenerate() {
        startGeneration(previous = lastResult)
    }

    fun cancel() {
        generationJob?.cancel()
        generationJob = null
        mutableState.update { state ->
            if (state.phase is AiPlaylistsPhase.Generating) state.copy(phase = AiPlaylistsPhase.Idle) else state
        }
    }

    fun removeTrack(id: String) {
        val result = lastResult ?: return
        val removed = result.tracks.firstOrNull { it.id == id } ?: return
        lastResult = result.copy(tracks = result.tracks.filterNot { it.id == id })
        mutableState.update { state ->
            val phase = state.phase as? AiPlaylistsPhase.Ready ?: return@update state
            state.copy(
                phase = phase.copy(
                    tracks = phase.tracks.filterNot { it.id == id },
                    totalDurationMs = phase.totalDurationMs - removed.durationMs,
                ),
            )
        }
    }

    fun play() {
        val result = lastResult ?: return
        playTracks(result.tracks)
    }

    fun saveToPlex(title: String) {
        val result = lastResult ?: return
        val current = mutableState.value.phase as? AiPlaylistsPhase.Ready ?: return
        if (current.saveState is AiPlaylistSaveState.Saving) return
        mutableState.update { state ->
            val phase = state.phase as? AiPlaylistsPhase.Ready ?: return@update state
            state.copy(phase = phase.copy(saveState = AiPlaylistSaveState.Saving))
        }
        val saveTitle = title.ifBlank { result.title }
        scope.launch {
            val outcome = savePlaylist(saveTitle, result.tracks)
            mutableState.update { state ->
                val phase = state.phase as? AiPlaylistsPhase.Ready ?: return@update state
                state.copy(
                    phase = phase.copy(
                        saveState = outcome.fold(
                            onSuccess = { savedTitle -> AiPlaylistSaveState.Saved(savedTitle) },
                            onFailure = { error ->
                                AiPlaylistSaveState.Failed(error.message ?: "Couldn't create playlist")
                            },
                        ),
                    ),
                )
            }
        }
    }

    // ---- Generation ----------------------------------------------------------

    private fun startGeneration(previous: AiPlaylistResult?) {
        val prompt = mutableState.value.prompt
        if (prompt.isBlank()) return
        generationJob?.cancel()
        var logLines: List<String> = emptyList()
        var streamedText = ""
        generationJob = scope.launch {
            val endpoint = resolveEndpoint()
            if (endpoint == null) {
                mutableState.update {
                    it.copy(phase = AiPlaylistsPhase.Failed(NotConfiguredMessage, logLines = emptyList()))
                }
                return@launch
            }
            val startedAt = clock()
            mutableState.update {
                it.copy(
                    phase = AiPlaylistsPhase.Generating(startedAtMs = startedAt),
                    deepModeAvailable = deepModeAvailable(),
                )
            }
            val request = AiPlaylistRequest(
                prompt = prompt,
                mode = mutableState.value.mode,
                endpoint = endpoint,
                targetCount = currentTargetCount,
                uniqueArtists = mutableState.value.uniqueArtists,
                previous = previous,
                seed = kotlin.random.Random.nextInt(),
                recentTrackIds = recentTrackIdsProvider().toSet(),
            )
            try {
                generator(request).collect { event ->
                    when (event) {
                        is AiPlaylistEvent.Log -> {
                            logLines = (logLines + event.message).takeLast(MaxLogLines)
                            mutableState.update { state ->
                                val phase = state.phase as? AiPlaylistsPhase.Generating ?: return@update state
                                state.copy(phase = phase.copy(logLines = logLines))
                            }
                        }
                        is AiPlaylistEvent.LlmDelta -> {
                            streamedText = (streamedText + event.text).takeLast(MaxStreamedChars)
                            mutableState.update { state ->
                                val phase = state.phase as? AiPlaylistsPhase.Generating ?: return@update state
                                state.copy(phase = phase.copy(streamedText = streamedText))
                            }
                        }
                        is AiPlaylistEvent.Completed -> {
                            lastResult = event.result
                            persistRecentTracks(event.result.tracks.map { it.id })
                            mutableState.update { it.copy(phase = event.result.toReadyPhase()) }
                        }
                        is AiPlaylistEvent.Failed -> {
                            mutableState.update { state ->
                                state.copy(phase = AiPlaylistsPhase.Failed(event.error.message, logLines = logLines))
                            }
                        }
                    }
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                mutableState.update { state ->
                    if (state.phase is AiPlaylistsPhase.Generating) {
                        state.copy(
                            phase = AiPlaylistsPhase.Failed(
                                error.message ?: "Playlist generation failed",
                                logLines = logLines,
                            ),
                        )
                    } else {
                        state
                    }
                }
            }
        }
    }

    private suspend fun resolveEndpoint(): LlmEndpoint? = endpointProvider()

    private fun deepModeAvailable(): Boolean =
        trackCountProvider()?.let { it <= AiPlaylistSettings.DeepModeMaxTracks } ?: true

    private fun AiPlaylistResult.toReadyPhase(): AiPlaylistsPhase.Ready = AiPlaylistsPhase.Ready(
        title = title,
        rationale = rationale,
        tracks = tracks.map { track ->
            AiPlaylistTrackUi(
                id = track.id,
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationMs = track.durationMs,
                thumbUrl = track.thumbUrl,
            )
        },
        totalDurationMs = tracks.sumOf { it.durationMs },
        planLog = planLog,
        modelLabel = model,
        mode = mode,
        elapsedMs = elapsedMs,
        droppedCount = droppedIds.size,
    )

    private companion object {
        const val MaxLogLines = 200
        const val MaxStreamedChars = 2_000
        const val NotConfiguredMessage = "Set up the LLM endpoint in Settings"
    }
}

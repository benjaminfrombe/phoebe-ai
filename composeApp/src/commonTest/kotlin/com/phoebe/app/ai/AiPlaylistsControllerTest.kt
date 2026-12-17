package com.phoebe.app.ai

import com.phoebe.app.ai.engine.AiPlaylistError
import com.phoebe.app.ai.engine.AiPlaylistEvent
import com.phoebe.app.ai.engine.AiPlaylistRequest
import com.phoebe.app.ai.engine.AiPlaylistResult
import com.phoebe.app.ai.llm.LlmEndpoint
import com.phoebe.app.domain.AiPlaylistMode
import com.phoebe.app.domain.AiPlaylistSettings
import com.phoebe.app.domain.Track
import com.phoebe.app.feature.aiplaylists.AiPlaylistsPhase
import com.phoebe.app.feature.aiplaylists.AiPlaylistsUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AiPlaylistsControllerTest {

    private val endpoint = LlmEndpoint(baseUrl = "https://llm.example", apiKey = "key", model = "test-model")

    private fun track(id: String, durationMs: Long = 180_000L) = Track(
        id = id,
        title = "Title $id",
        artist = "Artist $id",
        album = "Album $id",
        durationMs = durationMs,
        streamUrl = "https://stream/$id",
        downloadUrl = "https://download/$id",
        thumbUrl = "https://thumb/$id.jpg",
    )

    private fun result(vararg trackIds: String) = AiPlaylistResult(
        title = "Test Playlist",
        rationale = "Because",
        tracks = trackIds.map { track(it) },
        mode = AiPlaylistMode.Curate,
        planLog = listOf("plan line"),
        usage = null,
        elapsedMs = 1_500L,
        candidateCount = 100,
        droppedIds = listOf("ghost-1"),
        model = "test-model",
    )

    private class Harness(
        val scope: TestScope,
        val requests: MutableList<AiPlaylistRequest>,
        val savedTitles: MutableList<String>,
        val playedTracks: MutableList<List<Track>>,
        val persistedUniqueArtists: MutableList<Boolean>,
        val controller: AiPlaylistsController,
        val settings: MutableStateFlow<AiPlaylistSettings>,
        val saveGate: CompletableDeferred<Unit>,
        val completedResult: AiPlaylistResult,
    )

    private fun TestScope.harness(
        endpointOrNull: LlmEndpoint? = endpoint,
        trackCount: Int? = null,
        script: suspend (AiPlaylistRequest, suspend (AiPlaylistEvent) -> Unit) -> Unit =
            { _, emit -> emit(AiPlaylistEvent.Completed(result("t1", "t2"))) },
    ): Harness {
        val requests = mutableListOf<AiPlaylistRequest>()
        val savedTitles = mutableListOf<String>()
        val playedTracks = mutableListOf<List<Track>>()
        val persistedUniqueArtists = mutableListOf<Boolean>()
        val settings = MutableStateFlow(
            AiPlaylistSettings(enabled = true, baseUrl = "https://llm.example", model = "m", apiKeyConfigured = true),
        )
        val completed = result("t1", "t2")
        val saveGate = CompletableDeferred<Unit>()
        // A sibling scope on the same scheduler: advanceUntilIdle drives it, and its
        // never-ending collectors do not fail runTest the way backgroundScope children would.
        val controllerScope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
        val controller = AiPlaylistsController(
            scope = controllerScope,
            settings = settings,
            endpointProvider = { endpointOrNull },
            generator = { request ->
                requests.add(request)
                flow {
                    script(request) { event -> emit(event) }
                }
            },
            trackCountProvider = { trackCount },
            savePlaylist = { title, _ ->
                saveGate.await()
                savedTitles.add(title)
                Result.success("Saved: $title")
            },
            playTracks = { playedTracks.add(it) },
            persistUniqueArtists = { persistedUniqueArtists.add(it) },
            clock = { 1_000L },
        )
        advanceUntilIdle()
        return Harness(this, requests, savedTitles, playedTracks, persistedUniqueArtists, controller, settings, saveGate, completed)
    }

    @Test
    fun logLinesAreCappedAt200() = runTest(StandardTestDispatcher()) {
        val harness = harness(
            script = { _, emit ->
                repeat(250) { emit(AiPlaylistEvent.Log("log-$it")) }
                emit(AiPlaylistEvent.Failed(AiPlaylistError(AiPlaylistError.Kind.Llm, "stopped")))
            },
        )
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()

        val phase = assertIs<AiPlaylistsPhase.Failed>(harness.controller.state.value.phase)
        assertEquals(200, phase.logLines.size)
        assertEquals("log-249", phase.logLines.last())
    }

    @Test
    fun completedMapsTracksDurationAndDroppedCount() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()

        val phase = assertIs<AiPlaylistsPhase.Ready>(harness.controller.state.value.phase)
        assertEquals(2, phase.tracks.size)
        assertEquals(360_000L, phase.totalDurationMs)
        assertEquals("test-model", phase.modelLabel)
        assertEquals(1, phase.droppedCount)
        assertEquals(1_500L, phase.elapsedMs)
        assertEquals("https://thumb/t1.jpg", phase.tracks.first().thumbUrl)
    }

    @Test
    fun engineFailureMapsToFailedPhase() = runTest(StandardTestDispatcher()) {
        val harness = harness(
            script = { _, emit ->
                emit(AiPlaylistEvent.Log("step"))
                emit(AiPlaylistEvent.Failed(AiPlaylistError(AiPlaylistError.Kind.Llm, "boom")))
            },
        )
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()

        val phase = assertIs<AiPlaylistsPhase.Failed>(harness.controller.state.value.phase)
        assertEquals("boom", phase.message)
        assertEquals(listOf("step"), phase.logLines)
    }

    @Test
    fun missingEndpointFailsWithSettingsMessage() = runTest(StandardTestDispatcher()) {
        val harness = harness(endpointOrNull = null)
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()

        val phase = assertIs<AiPlaylistsPhase.Failed>(harness.controller.state.value.phase)
        assertEquals("Set up the LLM endpoint in Settings", phase.message)
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun blankPromptIsIgnored() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.controller.onPromptChange("   ")
        harness.controller.generate()
        advanceUntilIdle()

        assertIs<AiPlaylistsPhase.Idle>(harness.controller.state.value.phase)
        assertTrue(harness.requests.isEmpty())
    }

    @Test
    fun cancelReturnsToIdleAndStopsCollection() = runTest(StandardTestDispatcher()) {
        var cancelled = false
        val harness = harness(
            script = { _, emit ->
                emit(AiPlaylistEvent.Log("start"))
                try {
                    awaitCancellation()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelled = true
                    throw e
                }
            },
        )
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()
        assertIs<AiPlaylistsPhase.Generating>(harness.controller.state.value.phase)

        harness.controller.cancel()
        advanceUntilIdle()

        assertIs<AiPlaylistsPhase.Idle>(harness.controller.state.value.phase)
        assertTrue(cancelled)
        assertTrue(harness.requests.size == 1)
    }

    @Test
    fun newGenerateCancelsPreviousRun() = runTest(StandardTestDispatcher()) {
        var cancelled = false
        var firstRun = true
        val harness = harness(
            script = { _, emit ->
                if (firstRun) {
                    firstRun = false
                    try {
                        awaitCancellation()
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        cancelled = true
                        throw e
                    }
                } else {
                    emit(AiPlaylistEvent.Completed(result("t2")))
                }
            },
        )
        harness.controller.onPromptChange("first")
        harness.controller.generate()
        advanceUntilIdle()
        harness.controller.onPromptChange("second")
        harness.controller.generate()
        advanceUntilIdle()

        assertTrue(cancelled)
        val phase = assertIs<AiPlaylistsPhase.Ready>(harness.controller.state.value.phase)
        assertEquals("Test Playlist", phase.title)
    }

    @Test
    fun regeneratePassesPreviousResultIntoRequest() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()
        val first = harness.requests.single()
        kotlin.test.assertNull(first.previous)

        harness.controller.regenerate()
        advanceUntilIdle()

        assertEquals(2, harness.requests.size)
        val second = harness.requests[1]
        assertEquals(harness.completedResult, second.previous)
    }

    @Test
    fun removeTrackUpdatesReadyListAndResult() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()

        harness.controller.removeTrack("t1")
        advanceUntilIdle()

        val phase = assertIs<AiPlaylistsPhase.Ready>(harness.controller.state.value.phase)
        assertEquals(listOf("t2"), phase.tracks.map { it.id })
        assertEquals(180_000L, phase.totalDurationMs)

        // Playing after removal uses the updated result.
        harness.controller.play()
        assertEquals(listOf("t2"), harness.playedTracks.single().map { it.id })
    }

    @Test
    fun saveToPlexSuccessAndFailureAndDoubleTapGuard() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()

        harness.controller.saveToPlex("")
        harness.saveGate.complete(Unit)
        advanceUntilIdle()

        val phase = assertIs<AiPlaylistsPhase.Ready>(harness.controller.state.value.phase)
        assertIs<com.phoebe.app.feature.aiplaylists.AiPlaylistSaveState.Saved>(phase.saveState)
        // Blank title falls back to the result title.
        assertEquals("Test Playlist", harness.savedTitles.single())
    }

    @Test
    fun doubleTapSavesOnce() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()

        // The save gate blocks completion, so the first save is still in-flight.
        harness.controller.saveToPlex("My Mix")
        harness.controller.saveToPlex("My Mix")
        advanceUntilIdle()

        val phase = assertIs<AiPlaylistsPhase.Ready>(harness.controller.state.value.phase)
        assertIs<com.phoebe.app.feature.aiplaylists.AiPlaylistSaveState.Saving>(phase.saveState)
        assertTrue(harness.savedTitles.isEmpty())

        // Release the gate; the save completes exactly once.
        harness.saveGate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("My Mix"), harness.savedTitles)
    }

    @Test
    fun saveFailureSurfacesMessage() = runTest(StandardTestDispatcher()) {
        val requests = mutableListOf<AiPlaylistRequest>()
        val settings = MutableStateFlow(AiPlaylistSettings.Default.copy(enabled = true))
        val controller = AiPlaylistsController(
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
            settings = settings,
            endpointProvider = { endpoint },
            generator = { request ->
                requests.add(request)
                flow { emit(AiPlaylistEvent.Completed(result("t1"))) }
            },
            trackCountProvider = { null },
            savePlaylist = { _, _ -> Result.failure(IllegalStateException("no local folders")) },
            playTracks = { },
            clock = { 1_000L },
        )
        advanceUntilIdle()
        controller.onPromptChange("chill")
        controller.generate()
        advanceUntilIdle()
        controller.saveToPlex("Mix")
        advanceUntilIdle()

        val phase = assertIs<AiPlaylistsPhase.Ready>(controller.state.value.phase)
        val saveState = assertIs<com.phoebe.app.feature.aiplaylists.AiPlaylistSaveState.Failed>(phase.saveState)
        assertEquals("no local folders", saveState.message)
    }

    @Test
    fun modeOverrideDoesNotTouchSettings() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.controller.onModeChange(AiPlaylistMode.Deep)
        advanceUntilIdle()

        assertEquals(AiPlaylistMode.Deep, harness.controller.state.value.mode)
        assertEquals(AiPlaylistMode.Curate, harness.settings.value.mode)

        // A settings emission no longer overrides the user's pick.
        harness.settings.value = harness.settings.value.copy(targetTrackCount = 25)
        advanceUntilIdle()
        assertEquals(AiPlaylistMode.Deep, harness.controller.state.value.mode)
    }

    @Test
    fun generateUsesOverriddenModeAndSettingsTargetCount() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.settings.value = harness.settings.value.copy(targetTrackCount = 25)
        advanceUntilIdle()
        harness.controller.onPromptChange("chill")
        harness.controller.onModeChange(AiPlaylistMode.Fast)
        harness.controller.generate()
        advanceUntilIdle()

        val request = harness.requests.single()
        assertEquals(AiPlaylistMode.Fast, request.mode)
        assertEquals(25, request.targetCount)
    }

    @Test
    fun uniqueArtistsTogglePersistsAndNextRequestCarriesFlag() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.controller.onUniqueArtistsChange(true)
        advanceUntilIdle()
        assertEquals(listOf(true), harness.persistedUniqueArtists)
        assertEquals(true, harness.controller.state.value.uniqueArtists)

        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()
        assertEquals(true, harness.requests.single().uniqueArtists)

        harness.controller.onUniqueArtistsChange(false)
        harness.controller.regenerate()
        advanceUntilIdle()
        assertEquals(listOf(true, false), harness.persistedUniqueArtists)
        assertEquals(false, harness.requests[1].uniqueArtists)
    }

    @Test
    fun uniqueArtistsFollowsSettingsFlow() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        assertEquals(false, harness.controller.state.value.uniqueArtists)

        harness.settings.value = harness.settings.value.copy(uniqueArtists = true)
        advanceUntilIdle()
        assertEquals(true, harness.controller.state.value.uniqueArtists)
    }

    @Test
    fun deepModeUnavailableWhenTrackCountAboveLimit() = runTest(StandardTestDispatcher()) {
        val harness = harness(trackCount = 10_001)
        assertEquals(false, harness.controller.state.value.deepModeAvailable)

        val ok = harness(trackCount = 10_000)
        assertEquals(true, ok.controller.state.value.deepModeAvailable)

        val unknown = harness(trackCount = null)
        assertEquals(true, unknown.controller.state.value.deepModeAvailable)
    }

    @Test
    fun configuredAndEnabledFollowSettings() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        assertEquals(true, harness.controller.state.value.configured)
        assertEquals(true, harness.controller.state.value.enabled)

        harness.settings.value = AiPlaylistSettings.Default
        advanceUntilIdle()
        val state = harness.controller.state.value
        assertEquals(false, state.configured)
        assertEquals(false, state.enabled)
    }

    @Test
    fun playUsesLastResultTracks() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()
        harness.controller.play()

        assertEquals(listOf("t1", "t2"), harness.playedTracks.single().map { it.id })
    }

    @Test
    fun startFromSeedResetsReadyToIdleAndSetsPrompt() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()
        assertIs<AiPlaylistsPhase.Ready>(harness.controller.state.value.phase)

        harness.controller.startFromSeed("more songs like 'Song' by Artist")
        advanceUntilIdle()

        val state = harness.controller.state.value
        assertEquals("more songs like 'Song' by Artist", state.prompt)
        assertIs<AiPlaylistsPhase.Idle>(state.phase)
        // The previous result is cleared: regenerate has nothing to build on.
        assertEquals(false, state.canRegenerate)
    }

    @Test
    fun startFromSeedCancelsRunningGenerationWithoutCallingEngine() = runTest(StandardTestDispatcher()) {
        var cancelled = false
        val harness = harness(
            script = { _, emit ->
                emit(AiPlaylistEvent.Log("start"))
                try {
                    awaitCancellation()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelled = true
                    throw e
                }
            },
        )
        harness.controller.onPromptChange("chill")
        harness.controller.generate()
        advanceUntilIdle()
        assertIs<AiPlaylistsPhase.Generating>(harness.controller.state.value.phase)

        harness.controller.startFromSeed("more songs like 'Song' by Artist")
        advanceUntilIdle()

        val state = harness.controller.state.value
        assertTrue(cancelled)
        assertIs<AiPlaylistsPhase.Idle>(state.phase)
        assertEquals("more songs like 'Song' by Artist", state.prompt)
        // Seeding must not start a new generation.
        assertEquals(1, harness.requests.size)
    }

    @Test
    fun startFromSeedKeepsModeAndUniqueArtists() = runTest(StandardTestDispatcher()) {
        val harness = harness()
        harness.controller.onPromptChange("chill")
        harness.controller.onModeChange(AiPlaylistMode.Deep)
        harness.controller.onUniqueArtistsChange(true)
        advanceUntilIdle()

        harness.controller.startFromSeed("more songs like 'Song' by Artist")

        val state = harness.controller.state.value
        assertEquals(AiPlaylistMode.Deep, state.mode)
        assertEquals(true, state.uniqueArtists)
    }
}

package com.phoebe.app.ai

import com.phoebe.app.data.PlaylistService
import com.phoebe.app.data.SessionRepository
import com.phoebe.app.domain.AiApiKeySaveResult
import com.phoebe.app.domain.isPlex
import com.phoebe.app.feature.aiplaylists.AiPlaylistSaveState
import com.phoebe.app.feature.aiplaylists.AiPlaylistsPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/**
 * Drives the real AI Playlists flow end to end against a real Plex server and LLM endpoint
 * (T5c). Runs as a coroutine alongside the normal app UI so the AI Playlists screen stays
 * visible for screenshots. Marker lines are prefixed `PHOEBE_AI_SMOKE` and never contain the
 * Plex token or the LLM API key.
 */
class AiSmokeDriver(
    private val config: AiSmokeConfig,
    private val sessionRepository: SessionRepository,
    private val configRepository: AiPlaylistConfigRepository,
    private val playlistService: PlaylistService,
    private val controller: AiPlaylistsController,
    private val openAiScreen: () -> Unit,
    /** The playlist object captured from the most recent AI-playlists save (for cleanup). */
    private val savedPlaylist: () -> com.phoebe.app.domain.Playlist?,
    /**
     * The same "Create AI playlist based on this song" action the track menu uses: seeds the
     * prompt via [com.phoebe.app.ai.AiPlaylistsController.startFromSeed] and opens the screen.
     */
    private val seedFromTrack: (com.phoebe.app.domain.Track) -> Unit = {},
    private val nowMs: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun run() {
        try {
            runSignedIn()
        } catch (failure: AiSmokeFailure) {
            aiSmokeEmit("PHOEBE_AI_SMOKE_FAILED reason=${singleLineSmokeValue(failure.message)}")
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            aiSmokeEmit("PHOEBE_AI_SMOKE_FAILED reason=${singleLineSmokeValue(error.message ?: error.toString())}")
        }
    }

    private suspend fun runSignedIn() {
        signInAndSelectLibrary()
        configureSettings()
        openAiScreen()
        sleep(ScreenSettleDelayMs)
        
        // If seedFromTrack is enabled, seed from a real track before generating. The seed
        // source track comes from a first normal generation, so the seed path runs against a
        // real library track exactly like the menu action does.
        var ready = if (config.wantsSeedFromTrack) {
            val sourceReady = generateAndWait()
            if (sourceReady == null) return
            if (!seedFromRealTrack(sourceReady.tracks.firstOrNull())) return
            // Short settle so the seeded prompt is visible on screen for the screenshot.
            sleep(SeedPromptSettleMs)
            generateAndWait(keepSeededPrompt = true)
        } else {
            generateAndWait()
        }
        if (ready == null) return
        if (config.shouldSaveToPlex && !saveAndCleanup(ready)) return
        aiSmokeEmit("PHOEBE_AI_SMOKE_OK tracks=${ready.tracks.size}")
    }

    // ---- Step a: Plex sign-in and library selection ------------------------------------------

    private suspend fun signInAndSelectLibrary() {
        val session = sessionRepository.session.value
        val sameToken = session != null && session.isPlex() && session.token == config.plexToken
        val sameServer = sameToken && session?.selectedServer?.id == config.plexServerMachineId
        val sameLibrary = sameServer && session?.selectedLibrary?.key == config.plexSectionId
        if (sameLibrary) {
            aiSmokeEmit(
                "PHOEBE_AI_SMOKE_SIGNIN skipped server=${singleLineSmokeValue(session?.selectedServer?.name.orEmpty())} " +
                    "library=${singleLineSmokeValue(session?.selectedLibrary?.title.orEmpty())}",
            )
            return
        }
        if (!sameToken) {
            val signedIn = sessionRepository.signInWithToken(config.plexToken)
            if (!signedIn) fail("plex sign-in with token failed")
        }
        val servers = sessionRepository.servers()
        val server = servers.firstOrNull { it.id == config.plexServerMachineId }
            ?: fail("server ${config.plexServerMachineId} not found (saw ${servers.size})")
        if (!sameServer) sessionRepository.selectServer(server)
        val activeServer = sessionRepository.session.value?.selectedServer ?: server
        val libraries = sessionRepository.libraries(activeServer)
        val library = libraries.firstOrNull { it.key == config.plexSectionId }
            ?: fail("library section ${config.plexSectionId} not found (saw ${libraries.size})")
        if (!sameLibrary) sessionRepository.selectLibrary(library)
        aiSmokeEmit(
            "PHOEBE_AI_SMOKE_SIGNIN server=${singleLineSmokeValue(server.name)} library=${singleLineSmokeValue(library.title)}",
        )
    }

    // ---- Step b: AI settings ------------------------------------------------------------------

    private suspend fun configureSettings() {
        configRepository.setEnabled(true)
        configRepository.setBaseUrl(config.llmBaseUrl)
        configRepository.setModel(config.llmModel)
        configRepository.setMode(config.aiMode)
        val keyResult = configRepository.saveApiKey(config.llmApiKey)
        val keyStorageMarker = when (keyResult) {
            is AiApiKeySaveResult.Stored -> "keyStorage=secure"
            is AiApiKeySaveResult.SessionOnly ->
                "keyStorage=session keyStorageReason=${singleLineSmokeValue(keyResult.reason)}"
            AiApiKeySaveResult.Rejected -> fail("llm api key was blank")
        }
        val deadline = nowMs() + SettingsTimeoutMs
        while (nowMs() < deadline && !controller.state.value.configured) {
            sleep(PollIntervalMs)
        }
        if (!controller.state.value.configured) fail("ai settings did not become configured in time")
        aiSmokeEmit(
            "PHOEBE_AI_SMOKE_CONFIG model=${singleLineSmokeValue(config.llmModel)} mode=${config.aiMode.name} " +
                "endpoint=${singleLineSmokeValue(config.llmBaseUrl)} $keyStorageMarker",
        )
    }

    // ---- Step c + d: generate and wait --------------------------------------------------------

    private suspend fun generateAndWait(keepSeededPrompt: Boolean = false): AiPlaylistsPhase.Ready? {
        if (!keepSeededPrompt) controller.onPromptChange(config.prompt)
        controller.onModeChange(config.aiMode)
        controller.onUniqueArtistsChange(config.wantsUniqueArtists)
        controller.generate()
        val deadline = nowMs() + GenerationTimeoutMs
        while (nowMs() < deadline) {
            when (val phase = controller.state.value.phase) {
                is AiPlaylistsPhase.Ready -> {
                    aiSmokeEmit(
                        "PHOEBE_AI_SMOKE_GENERATED tracks=${phase.tracks.size} elapsedMs=${phase.elapsedMs} " +
                            "model=${singleLineSmokeValue(phase.modelLabel)} mode=${phase.mode.name} " +
                            "title=${singleLineSmokeValue(phase.title)} " +
                            artistStatsMarker(phase),
                    )
                    return phase
                }
                is AiPlaylistsPhase.Failed -> {
                    aiSmokeEmit("PHOEBE_AI_SMOKE_FAILED reason=${singleLineSmokeValue(phase.message)}")
                    return null
                }
                else -> sleep(PollIntervalMs)
            }
        }
        aiSmokeEmit("PHOEBE_AI_SMOKE_FAILED reason=generation-timeout timeoutMs=$GenerationTimeoutMs")
        return null
    }

    // ---- Seed from real track (optional, for B smoke) --------------------------------------

    /**
     * Seeds the prompt from a real track: invokes the same seed path the track menu uses
     * ([seedFromTrack], wired to the root's createAiPlaylistFromTrack), then verifies the
     * controller picked the seed prompt up and sits in [AiPlaylistsPhase.Idle]. Returns true
     * on success, false on failure (which emits PHOEBE_AI_SMOKE_FAILED).
     */
    private suspend fun seedFromRealTrack(track: com.phoebe.app.feature.aiplaylists.AiPlaylistTrackUi?): Boolean {
        if (track == null) {
            aiSmokeEmit("PHOEBE_AI_SMOKE_FAILED reason=no-track-available-for-seed")
            return false
        }
        // The seed path (createAiPlaylistFromTrack) only reads title / artist / albumArtist from
        // the track; stream URLs are irrelevant for a generated result track, so map the UI track
        // onto a minimal domain Track.
        val seedTrack = com.phoebe.app.domain.Track(
            id = track.id,
            title = track.title,
            artist = track.artist,
            album = track.album,
            durationMs = track.durationMs,
            streamUrl = "",
            downloadUrl = "",
            thumbUrl = track.thumbUrl,
        )
        aiSmokeEmit(
            "PHOEBE_AI_SMOKE_SEED_SOURCE title=${singleLineSmokeValue(seedTrack.title)} " +
                "artist=${singleLineSmokeValue(seedTrack.artist)}",
        )

        val seedPrompt = aiSeedPrompt(seedTrack)
        seedFromTrack(seedTrack)

        val deadline = nowMs() + SeedStateTimeoutMs
        var state = controller.state.value
        while (nowMs() < deadline && (state.prompt != seedPrompt || state.phase !is AiPlaylistsPhase.Idle)) {
            sleep(PollIntervalMs)
            state = controller.state.value
        }
        if (state.prompt != seedPrompt) {
            aiSmokeEmit(
                "PHOEBE_AI_SMOKE_FAILED reason=seed-prompt-mismatch expected=${singleLineSmokeValue(seedPrompt)} " +
                    "actual=${singleLineSmokeValue(state.prompt)}",
            )
            return false
        }
        if (state.phase !is AiPlaylistsPhase.Idle) {
            aiSmokeEmit("PHOEBE_AI_SMOKE_FAILED reason=seed-phase-not-idle phase=${state.phase}")
            return false
        }

        aiSmokeEmit("PHOEBE_AI_SMOKE_SEEDED prompt=${singleLineSmokeValue(seedPrompt)}")
        return true
    }

    // ---- Step e: save to Plex and delete the test playlist again ------------------------------

    /** Returns true only when save and cleanup both succeeded; emits FAILED itself otherwise. */
    private suspend fun saveAndCleanup(ready: AiPlaylistsPhase.Ready): Boolean {
        val title = "phoebe-ai test smoke ${smokeTimestamp(nowMs())}"
        controller.saveToPlex(title)
        var saved = false
        val deadline = nowMs() + SaveTimeoutMs
        while (nowMs() < deadline) {
            val phase = controller.state.value.phase as? AiPlaylistsPhase.Ready ?: break
            when (val saveState = phase.saveState) {
                is AiPlaylistSaveState.Saved -> {
                    saved = true
                    break
                }
                is AiPlaylistSaveState.Failed -> {
                    aiSmokeEmit("PHOEBE_AI_SMOKE_FAILED reason=save-failed detail=${singleLineSmokeValue(saveState.message)}")
                    return false
                }
                else -> sleep(PollIntervalMs)
            }
        }
        if (!saved) {
            aiSmokeEmit("PHOEBE_AI_SMOKE_FAILED reason=save-timeout timeoutMs=$SaveTimeoutMs")
            return false
        }
        aiSmokeEmit("PHOEBE_AI_SMOKE_SAVED title=${singleLineSmokeValue(title)}")
        val playlist = savedPlaylist()
        var deleted = false
        if (playlist != null) {
            val message = playlistService.deletePlaylist(sessionRepository.session.value, playlist)
            deleted = message.startsWith("Deleted ")
        }
        aiSmokeEmit("PHOEBE_AI_SMOKE_CLEANUP deleted=$deleted")
        if (!deleted) {
            aiSmokeEmit("PHOEBE_AI_SMOKE_FAILED reason=cleanup-deleted-false")
            return false
        }
        return true
    }

    private fun fail(message: String): Nothing = throw AiSmokeFailure(message)

    /**
     * Artist-diversity stats over the primary artist of each track (artist split on ';',
     * first part, trimmed, lowercased): distinct count, max tracks per artist and the number
     * of adjacent track pairs sharing the same artist.
     */
    private fun artistStatsMarker(ready: AiPlaylistsPhase.Ready): String {
        val primaryArtists = ready.tracks.map { track ->
            track.artist.split(";").firstOrNull()?.trim()?.lowercase().orEmpty()
        }
        val perArtist = primaryArtists.groupingBy { it }.eachCount()
        val maxPerArtist = perArtist.values.maxOrNull() ?: 0
        val adjacentSameArtist = primaryArtists.zipWithNext().count { (a, b) -> a == b }
        return "uniqueArtists=${config.wantsUniqueArtists} distinctArtists=${perArtist.size} " +
            "maxPerArtist=$maxPerArtist adjacentSameArtist=$adjacentSameArtist"
    }

    private class AiSmokeFailure(override val message: String) : Exception(message)

    private companion object {
        const val PollIntervalMs = 250L
        const val ScreenSettleDelayMs = 1_000L
        const val SettingsTimeoutMs = 15_000L
        const val GenerationTimeoutMs = 300_000L
        const val SaveTimeoutMs = 60_000L
        const val SeedStateTimeoutMs = 10_000L
        const val SeedPromptSettleMs = 5_000L
    }
}

/** UTC wall-clock timestamp `yyyyMMdd-HHmm` for the throwaway smoke playlist title. */
internal fun smokeTimestamp(epochMs: Long): String {
    val totalMinutes = epochMs / 60_000L
    val minutesOfDay = (totalMinutes % MinutesPerDay).toInt()
    val days = totalMinutes / MinutesPerDay
    val (year, month, day) = civilFromDays(days)
    val hour = minutesOfDay / 60
    val minute = minutesOfDay % 60
    return year.toString().padStart(4, '0') +
        month.toString().padStart(2, '0') +
        day.toString().padStart(2, '0') +
        "-" +
        hour.toString().padStart(2, '0') +
        minute.toString().padStart(2, '0')
}

/** Days-from-epoch to civil date (Howard Hinnant's algorithm, UTC). */
private fun civilFromDays(days: Long): Triple<Int, Int, Int> {
    val z = days + 719_468L
    val era = (if (z >= 0) z else z - 146_096L) / 146_097L
    val doe = z - era * 146_097L
    val yoe = (doe - doe / 1_460L + doe / 36_524L - doe / 146_096L) / 365L
    val y = yoe + era * 400L
    val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
    val mp = (5L * doy + 2L) / 153L
    val d = doy - (153L * mp + 2L) / 5L + 1L
    val m = if (mp < 10L) mp + 3L else mp - 9L
    return Triple(((y + if (m <= 2L) 1L else 0L)).toInt(), m.toInt(), d.toInt())
}

private const val MinutesPerDay = 24L * 60L

package com.phoebe.app.ai.eval

import com.phoebe.app.ai.engine.AiPlaylistEvent
import com.phoebe.app.ai.engine.AiPlaylistRequest
import com.phoebe.app.domain.AiPlaylistMode
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking

/**
 * Real end-to-end engine run against the real Plex library and real LLM endpoint,
 * once per mode (Curate, Fast, Deep). Env-gated; skips cleanly without credentials.
 * Never saves playlists.
 */
class AiPlaylistEngineRealIntegrationTest {

    private fun requireFixtures() = RealServerFixtures.fromEnv()

    private suspend fun runMode(mode: AiPlaylistMode, prompt: String): List<AiPlaylistEvent> {
        val fixtures = requireFixtures() ?: return emptyList()
        val events = fixtures.engine.generate(
            AiPlaylistRequest(prompt = prompt, mode = mode, endpoint = fixtures.endpoint),
        ).toList()
        return events
    }

    @Test
    fun engineRunsEveryModeOnRealLibrary() {
        val fixtures = requireFixtures() ?: return
        runBlocking {
            val prompt = "slow groove songs like Sexual Healing, tempo 80-100 BPM"
            val libraryIds = fixtures.source.allTracks().map { it.id }.toSet()
            for (mode in listOf(AiPlaylistMode.Curate, AiPlaylistMode.Fast, AiPlaylistMode.Deep)) {
                val events = runMode(mode, prompt)
                val terminals = events.filter { it is AiPlaylistEvent.Completed || it is AiPlaylistEvent.Failed }
                println("MODE $mode events=${events.size} terminals=${terminals.size}")
                assertTrue(terminals.size == 1, "Expected exactly one terminal event for $mode, got ${terminals.size}")
                val completed = terminals.single() as? AiPlaylistEvent.Completed
                assertTrue(completed != null, "Expected Completed for $mode, got ${terminals.single()}")
                val result = completed!!.result
                println(
                    "MODE $mode elapsedMs=${result.elapsedMs} usage=${result.usage} tracks=${result.tracks.size} " +
                        "candidates=${result.candidateCount} dropped=${result.droppedIds.size}",
                )
                val distinctArtists = result.tracks.map { it.artist }.distinct()
                println("MODE $mode distinctArtists=${distinctArtists.size}")
                println(
                    "MODE $mode first10=${result.tracks.take(10).map { "${it.title} - ${it.artist}" }}",
                )
                println("MODE $mode planLog:")
                result.planLog.forEach { println("  | $it") }
                assertTrue(result.tracks.size >= 15, "Expected >= 15 tracks for $mode, got ${result.tracks.size}")
                val invalid = result.tracks.map { it.id }.filterNot { it in libraryIds }
                assertTrue(invalid.isEmpty(), "Track ids not in library for $mode: $invalid")
                val ids = result.tracks.map { it.id }
                assertTrue(ids.toSet().size == ids.size, "Duplicate track ids for $mode")
                assertTrue(result.rationale.isNotBlank(), "Rationale must be non-blank for $mode")
                assertTrue(result.title.isNotBlank(), "Title must be non-blank for $mode")
            }
        }
    }
}

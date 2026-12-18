package com.phoebe.app.ai.eval

import com.phoebe.app.ai.llm.LlmEndpoint
import com.phoebe.app.ai.engine.AiPlaylistEngine
import com.phoebe.app.ai.engine.AiPlaylistEvent
import com.phoebe.app.ai.engine.AiPlaylistRequest
import com.phoebe.app.domain.AiPlaylistMode
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.random.Random
import kotlin.test.Test

/**
 * Variety evaluation (post-T11 variety work). Runs ONLY when env PHOEBE_EVAL_VARIETY=1 so
 * normal test runs never touch the real server.
 *
 * For each mode the SAME prompt is generated several times, each run with a fresh random
 * seed and the accumulated recent-track list (mimicking what AiPlaylistsController does
 * between generations). The report contains full track lists plus overlap metrics so a
 * human (or the supervisor) can judge cross-generation variety and playlist quality.
 *
 * Env: PHOEBE_TEST_* (RealServerFixtures), PHOEBE_EVAL_VARIETY=1,
 * optional PHOEBE_EVAL_VARIETY_MODEL (default: the configured test model).
 */
class AiPlaylistVarietyEvaluation {

    data class RunRecord(
        val mode: AiPlaylistMode,
        val prompt: String,
        val runIndex: Int,
        val success: Boolean,
        val failureMessage: String?,
        val latencyMs: Long,
        val trackCount: Int,
        val distinctArtists: Int,
        val maxTracksPerArtist: Int,
        val tracks: List<String>,
        val overlapWithPrevious: Int,
    )

    @Test
    fun evaluateVariety() {
        if (System.getenv("PHOEBE_EVAL_VARIETY") != "1") {
            println("SKIPPED: PHOEBE_EVAL_VARIETY is not 1 (normal test runs never hit the real server)")
            return
        }
        val fixtures = RealServerFixtures.fromEnv() ?: return
        val model = System.getenv("PHOEBE_EVAL_VARIETY_MODEL")?.trim().takeUnless { it.isNullOrBlank() }
            ?: fixtures.endpoint.model
        val endpoint = fixtures.endpoint.copy(model = model)

        val promptRoadTrip = "upbeat indie rock for a road trip"
        val promptJazz = "relaxed jazz for a dinner party"

        // (mode, prompt, repeats): curate gets the deepest treatment, deep/fast two runs each.
        val jobs = listOf(
            Triple(AiPlaylistMode.Curate, promptRoadTrip, 3),
            Triple(AiPlaylistMode.Curate, promptJazz, 2),
            Triple(AiPlaylistMode.Deep, promptRoadTrip, 2),
            Triple(AiPlaylistMode.Fast, promptRoadTrip, 2),
        )

        val runs = mutableListOf<RunRecord>()
        val recentIds = LinkedHashSet<String>()
        for ((mode, prompt, repeats) in jobs) {
            var previousTracks: List<String> = emptyList()
            for (i in 1..repeats) {
                val record = runOne(fixtures, endpoint, mode, prompt, i, recentIds, previousTracks)
                runs.add(record)
                previousTracks = record.tracks
            }
        }

        val report = buildReport(runs, model)
        println(report)
        val outDir = java.io.File("build/eval").apply { mkdirs() }
        val stamp = java.time.LocalDateTime.now()
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
        val outFile = java.io.File(outDir, "ai-variety-$stamp.md")
        outFile.writeText(report)
        println("VARIETY_REPORT_WRITTEN ${outFile.path}")
    }

    private fun runOne(
        fixtures: RealServerFixtures.Fixtures,
        endpoint: LlmEndpoint,
        mode: AiPlaylistMode,
        prompt: String,
        runIndex: Int,
        recentIds: MutableSet<String>,
        previousTracks: List<String>,
    ): RunRecord {
        println("VARIETY_RUN start mode=$mode run=$runIndex prompt='${prompt.take(50)}' recentIds=${recentIds.size}")
        val started = System.currentTimeMillis()
        val request = AiPlaylistRequest(
            prompt = prompt,
            mode = mode,
            endpoint = endpoint,
            seed = Random.nextInt().let { if (it == 0) 1 else it },
            recentTrackIds = recentIds,
        )
        val event = runCatching {
            runBlocking { withTimeout(240_000L) { fixtures.engine.generate(request).last() } }
        }
        val latencyMs = System.currentTimeMillis() - started
        val terminal = event.getOrNull()
        if (terminal !is AiPlaylistEvent.Completed) {
            val message = (terminal as? AiPlaylistEvent.Failed)?.error?.message
                ?: event.exceptionOrNull()?.message ?: "unknown failure"
            println("VARIETY_RUN failed mode=$mode run=$runIndex: $message")
            return RunRecord(mode, prompt, runIndex, success = false, failureMessage = message,
                latencyMs = latencyMs, trackCount = 0, distinctArtists = 0, maxTracksPerArtist = 0,
                tracks = emptyList(), overlapWithPrevious = 0)
        }
        val result = terminal.result
        val tracks = result.tracks.map { "${it.title} - ${it.artist}" }
        val ids = result.tracks.map { it.id }
        recentIds.addAll(ids)
        while (recentIds.size > 400) recentIds.remove(recentIds.first())
        val distinct = result.tracks.mapTo(mutableSetOf()) { it.artist.lowercase() }.size
        val maxPerArtist = result.tracks.groupingBy { it.artist.lowercase() }.eachCount().maxOfOrNull { it.value } ?: 0
        val overlap = if (previousTracks.isEmpty()) 0 else tracks.intersect(previousTracks.toSet()).size
        println("VARIETY_RUN done mode=$mode run=$runIndex tracks=${tracks.size} overlapWithPrevious=$overlap")
        return RunRecord(mode, prompt, runIndex, success = true, failureMessage = null,
            latencyMs = latencyMs, trackCount = tracks.size, distinctArtists = distinct,
            maxTracksPerArtist = maxPerArtist, tracks = tracks, overlapWithPrevious = overlap)
    }

    private fun buildReport(runs: List<RunRecord>, model: String): String = buildString {
        appendLine("# AI playlist variety evaluation ($model)")
        appendLine()
        appendLine("Same prompt repeated per mode; each run uses a fresh random seed and the accumulated")
        appendLine("recent-track list, exactly like the app does between generations.")
        appendLine()
        appendLine("## Summary")
        appendLine()
        appendLine("| Mode | Run | Tracks | Distinct artists | Max/artist | Overlap w/ prev | Latency s |")
        appendLine("|---|---|---|---|---|---|---|")
        for (r in runs) {
            val label = if (r.success) "${r.trackCount}" else "FAILED: ${r.failureMessage?.take(60)}"
            appendLine("| ${r.mode.name} | ${r.runIndex} | $label | ${r.distinctArtists} | ${r.maxTracksPerArtist} | ${r.overlapWithPrevious} | ${r.latencyMs / 1000} |")
        }
        appendLine()
        appendLine("Overlap = number of tracks also present in the previous run of the same (mode, prompt).")
        appendLine()
        appendLine("## Full track lists")
        for (r in runs.filter { it.success }) {
            appendLine()
            appendLine("### ${r.mode.name} run ${r.runIndex} - '${r.prompt}'")
            r.tracks.forEachIndexed { index, track -> appendLine("${index + 1}. $track") }
        }
    }
}

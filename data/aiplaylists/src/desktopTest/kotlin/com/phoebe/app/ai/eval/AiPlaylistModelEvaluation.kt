package com.phoebe.app.ai.eval

import com.phoebe.app.ai.engine.AiPlaylistError
import com.phoebe.app.ai.engine.AiPlaylistEvent
import com.phoebe.app.ai.engine.AiPlaylistRequest
import com.phoebe.app.ai.llm.LlmUsage
import com.phoebe.app.domain.AiPlaylistMode
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Model evaluation harness (T8). Runs ONLY when env PHOEBE_EVAL=1 so normal test runs never
 * touch the real Plex server. Each successful playlist is saved to the real server under a
 * deterministic name ("AI eval - <model short> - <prompt short>"); a pre-existing playlist
 * with exactly that title is deleted first so re-runs replace it.
 *
 * Models come from PHOEBE_EVAL_MODELS (comma separated, default covers the pool's three
 * models). PHOEBE_EVAL_PROMPTS limits the prompt count (dry runs). PHOEBE_EVAL_DEEP=0
 * disables the extra Deep run on prompt 1. Runs are sequential; each run has a 240 s budget.
 */
class AiPlaylistModelEvaluation {

    private data class RunRecord(
        val model: String,
        val mode: AiPlaylistMode,
        val prompt: String,
        val success: Boolean,
        val failureKind: String?,
        val failureMessage: String?,
        val latencyMs: Long,
        val usage: LlmUsage?,
        val planTerminal: String,
        val droppedIds: Int,
        val invalidIds: Int,
        val duplicateIdCount: Int,
        val duplicateTitleArtistCount: Int,
        val trackCount: Int,
        val distinctArtists: Int,
        val maxTracksPerArtist: Int,
        val first5: List<String>,
        val rationale: String,
        val planLogLines: Int,
    )

    private companion object {
        /** Model ids are endpoint specific (they must match what the endpoint actually serves); override with PHOEBE_EVAL_MODELS. */
        val DefaultModels =
            "vllm/nvidia/GLM-5.3-Flash-NVFP4,vllm/qwen/qwen4-35b-a3b,vllm/zai/glm-5.3"
        val Prompts = listOf(
            "slow groove songs like Sexual Healing, tempo 80-100 BPM",
            "90s hip hop party",
            "ambient music for deep focus",
            "energetic workout rock",
            "relaxed jazz for a dinner party",
            "rustige nummers voor een zondagochtend",
        )
        const val RunTimeoutMs = 240_000L
        const val EvalFlag = "PHOEBE_EVAL"

        fun modelShort(model: String): String = model.substringAfterLast('/')

        fun promptShort(prompt: String): String = prompt.take(40)
    }

    @Test
    fun evaluateModels() {
        if (System.getenv(EvalFlag) != "1") {
            println("SKIPPED: $EvalFlag is not 1 (normal test runs never create playlists)")
            return
        }
        val fixtures = RealServerFixtures.fromEnv() ?: return
        val models = (System.getenv("PHOEBE_EVAL_MODELS")?.trim().takeUnless { it.isNullOrBlank() }
            ?: DefaultModels)
            .split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val promptCount = System.getenv("PHOEBE_EVAL_PROMPTS")?.trim()?.toIntOrNull() ?: Prompts.size
        val prompts = Prompts.take(promptCount.coerceIn(1, Prompts.size))
        val deepEnabled = System.getenv("PHOEBE_EVAL_DEEP") != "0"
        val libraryIds = runBlocking { fixtures.source.allTracks().map { it.id }.toSet() }

        val runs = mutableListOf<RunRecord>()
        for (model in models) {
            val endpoint = fixtures.endpoint.copy(model = model)
            val jobs = prompts.mapIndexed { index, prompt ->
                index to (AiPlaylistMode.Curate to prompt)
            } + (if (deepEnabled) listOf(0 to (AiPlaylistMode.Deep to prompts[0])) else emptyList())
            for ((_, job) in jobs) {
                val (mode, prompt) = job
                runs.add(runOne(fixtures, endpoint, model, mode, prompt, libraryIds))
            }
        }

        val report = buildReport(runs)
        println(report)
        val outDir = File("build/eval").apply { mkdirs() }
        val stamp = java.time.LocalDateTime.now()
            .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"))
        val outFile = File(outDir, "ai-eval-$stamp.md")
        outFile.writeText(report)
        println("EVAL_REPORT_WRITTEN ${outFile.path}")
    }

    private fun runOne(
        fixtures: RealServerFixtures.Fixtures,
        endpoint: com.phoebe.app.ai.llm.LlmEndpoint,
        model: String,
        mode: AiPlaylistMode,
        prompt: String,
        libraryIds: Set<String>,
    ): RunRecord {
        println("EVAL_RUN start model=${modelShort(model)} mode=$mode prompt='${prompt.take(50)}'")
        val started = System.currentTimeMillis()
        val outcome = runCatching {
            runBlocking {
                withTimeout(RunTimeoutMs) {
                    fixtures.engine.generate(
                        AiPlaylistRequest(prompt = prompt, mode = mode, endpoint = endpoint),
                    ).last()
                }
            }
        }
        val latencyMs = System.currentTimeMillis() - started
        val terminal = outcome.getOrNull()
        return when {
            outcome.exceptionOrNull() != null -> RunRecord(
                model = model, mode = mode, prompt = prompt, success = false,
                failureKind = "Exception", failureMessage = outcome.exceptionOrNull()?.message,
                latencyMs = latencyMs, usage = null, planTerminal = "Exception",
                droppedIds = 0, invalidIds = 0, duplicateIdCount = 0, duplicateTitleArtistCount = 0,
                trackCount = 0, distinctArtists = 0, maxTracksPerArtist = 0, first5 = emptyList(),
                rationale = "", planLogLines = 0,
            )
            terminal is AiPlaylistEvent.Failed -> RunRecord(
                model = model, mode = mode, prompt = prompt, success = false,
                failureKind = (terminal.error as AiPlaylistError).kind.name,
                failureMessage = (terminal.error as AiPlaylistError).message,
                latencyMs = latencyMs, usage = null, planTerminal = terminal.error.kind.name,
                droppedIds = 0, invalidIds = 0, duplicateIdCount = 0, duplicateTitleArtistCount = 0,
                trackCount = 0, distinctArtists = 0, maxTracksPerArtist = 0, first5 = emptyList(),
                rationale = "", planLogLines = 0,
            )
            terminal is AiPlaylistEvent.Completed -> {
                val result = terminal.result
                val ids = result.tracks.map { it.id }
                val invalidIds = ids.count { it !in libraryIds }
                val duplicateIds = ids.size - ids.toSet().size
                val normalized = result.tracks.map { it.title.trim().lowercase() + "|" + it.artist.trim().lowercase() }
                val duplicateTitleArtist = normalized.size - normalized.toSet().size
                val perArtist = result.tracks.groupingBy { it.artist }.eachCount().values.maxOrNull() ?: 0
                val saved = runCatching { runBlocking { savePlaylist(fixtures, model, prompt, result.tracks.map { it.id }) } }
                if (saved.isFailure) {
                    println("EVAL_SAVE_FAILED model=${modelShort(model)} err=${saved.exceptionOrNull()?.message}")
                }
                RunRecord(
                    model = model, mode = mode, prompt = prompt, success = true,
                    failureKind = null, failureMessage = null,
                    latencyMs = latencyMs, usage = result.usage, planTerminal = "Completed",
                    droppedIds = result.droppedIds.size, invalidIds = invalidIds,
                    duplicateIdCount = duplicateIds, duplicateTitleArtistCount = duplicateTitleArtist,
                    trackCount = result.tracks.size, distinctArtists = result.tracks.map { it.artist }.distinct().size,
                    maxTracksPerArtist = perArtist,
                    first5 = result.tracks.take(5).map { "${it.title} - ${it.artist}" },
                    rationale = result.rationale.take(200), planLogLines = result.planLog.size,
                )
            }
            else -> RunRecord(
                model = model, mode = mode, prompt = prompt, success = false,
                failureKind = "NoTerminal", failureMessage = "Flow ended without a terminal event",
                latencyMs = latencyMs, usage = null, planTerminal = "NoTerminal",
                droppedIds = 0, invalidIds = 0, duplicateIdCount = 0, duplicateTitleArtistCount = 0,
                trackCount = 0, distinctArtists = 0, maxTracksPerArtist = 0, first5 = emptyList(),
                rationale = "", planLogLines = 0,
            )
        }
    }

    /** Deletes any existing playlist with exactly [title], then creates a fresh one. */
    private suspend fun savePlaylist(
        fixtures: RealServerFixtures.Fixtures,
        model: String,
        prompt: String,
        ratingKeys: List<String>,
    ) {
        val title = "AI eval - ${modelShort(model)} - ${promptShort(prompt)}"
        val existing = fixtures.plexClient.playlists(fixtures.server, fixtures.token)
            .firstOrNull { it.title == title }
        if (existing != null) {
            val deleted = fixtures.plexClient.deletePlaylist(fixtures.server, fixtures.token, existing.id)
            println("EVAL_SAVE replaced existing '$title' deleted=$deleted")
        }
        val machineId = fixtures.plexClient.machineIdentifier(fixtures.server, fixtures.token)
        val created = fixtures.plexClient.createPlaylist(
            server = fixtures.server,
            token = fixtures.token,
            library = fixtures.library,
            machineIdentifier = machineId,
            title = title,
            ratingKeys = ratingKeys,
        )
        println("EVAL_SAVE created '$title' id=${created.id} tracks=${created.trackCount}")
    }

    private fun buildReport(runs: List<RunRecord>): String {
        val sb = StringBuilder()
        sb.appendLine("# AI playlist model evaluation")
        sb.appendLine()
        sb.appendLine("| model | mode | prompt | result | latency ms | tokens p/c/cached | tracks | distinct artists | max/artist | dropped | invalid ids | dup id | dup title+artist | plan log |")
        sb.appendLine("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|")
        for (r in runs) {
            val tokens = r.usage?.let { "${it.promptTokens}/${it.completionTokens}/${it.cachedPromptTokens}" } ?: "-"
            val outcome = if (r.success) "Completed" else "${r.failureKind}: ${r.failureMessage?.take(80)}"
            sb.appendLine(
                "| ${modelShort(r.model)} | ${r.mode} | ${r.prompt.take(40)} | $outcome | ${r.latencyMs} | $tokens | " +
                    "${r.trackCount} | ${r.distinctArtists} | ${r.maxTracksPerArtist} | ${r.droppedIds} | " +
                    "${r.invalidIds} | ${r.duplicateIdCount} | ${r.duplicateTitleArtistCount} | ${r.planLogLines} |",
            )
        }
        sb.appendLine()
        sb.appendLine("## Per-model summary")
        sb.appendLine()
        sb.appendLine("| model | runs | success | median latency ms | mean tokens | mean distinct-artist ratio | hallucinated ids total |")
        sb.appendLine("|---|---|---|---|---|---|---|")
        for ((model, group) in runs.groupBy { it.model }) {
            val successes = group.filter { it.success }
            val medianLatency = group.map { it.latencyMs }.sorted()
                .let { if (it.isEmpty()) 0L else it[it.size / 2] }
            val meanTokens = successes.mapNotNull { it.usage?.let { u -> (u.promptTokens ?: 0) + (u.completionTokens ?: 0) } }
                .takeIf { it.isNotEmpty() }?.average() ?: 0.0
            val meanArtistRatio = successes.map { if (it.trackCount == 0) 0.0 else it.distinctArtists.toDouble() / it.trackCount }
                .takeIf { it.isNotEmpty() }?.average() ?: 0.0
            val hallucinated = group.sumOf { it.droppedIds + it.invalidIds }
            sb.appendLine(
                "| ${modelShort(model)} | ${group.size} | ${successes.size}/${group.size} | $medianLatency | " +
                    "${"%.0f".format(meanTokens)} | ${"%.2f".format(meanArtistRatio)} | $hallucinated |",
            )
        }
        sb.appendLine()
        sb.appendLine("## First 5 tracks and rationale per successful run")
        sb.appendLine()
        for (r in runs.filter { it.success }) {
            sb.appendLine("### ${modelShort(r.model)} / ${r.mode} / ${r.prompt.take(40)}")
            r.first5.forEach { sb.appendLine("- $it") }
            sb.appendLine("- rationale: ${r.rationale.replace("\n", " ")}")
            sb.appendLine()
        }
        return sb.toString()
    }
}

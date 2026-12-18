package com.phoebe.app.ai.engine

import com.phoebe.app.ai.llm.LlmChatClient
import com.phoebe.app.ai.llm.LlmErrorKind
import com.phoebe.app.ai.llm.LlmException
import com.phoebe.app.ai.llm.LlmMessage
import com.phoebe.app.ai.llm.LlmStreamEvent
import com.phoebe.app.ai.llm.LlmUsage
import com.phoebe.app.domain.AiPlaylistMode
import com.phoebe.app.domain.AiPlaylistSettings
import com.phoebe.app.domain.Track
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

class AiPlaylistEngine(
    private val llm: LlmChatClient,
    private val source: AiLibrarySource,
    private val curateRetriever: CandidateRetriever,
    private val clock: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
) {

    fun generate(request: AiPlaylistRequest): Flow<AiPlaylistEvent> = flow {
        val startedAt = clock()
        val logs = mutableListOf<String>()

        fun record(message: String) {
            logs.add(message)
        }

        suspend fun emitLog(message: String) {
            record(message)
            emit(AiPlaylistEvent.Log(message))
        }

        suspend fun fail(error: AiPlaylistError) {
            emit(AiPlaylistEvent.Failed(error))
        }

        fun completed(result: AiPlaylistResult): AiPlaylistEvent.Completed =
            AiPlaylistEvent.Completed(result.copy(planLog = logs.toList()))

        if (request.prompt.isBlank()) {
            fail(AiPlaylistError(AiPlaylistError.Kind.NotConfigured, "The playlist prompt is empty."))
            return@flow
        }
        with(request.endpoint) {
            if (baseUrl.isBlank() || apiKey.isBlank() || model.isBlank()) {
                fail(AiPlaylistError(AiPlaylistError.Kind.NotConfigured, "The LLM endpoint is not configured."))
                return@flow
            }
        }

        try {
            val era = LibraryCandidateRetriever.parseEra(LibraryCandidateRetriever.normalize(request.prompt))
            val eraConstraint = era?.let {
                "Era constraint: only select tracks whose year is between ${it.min} and ${it.max}."
            }
            when (request.mode) {
                AiPlaylistMode.Deep -> {
                    val tracks = source.allTracks()
                    if (tracks.size > AiPlaylistSettings.DeepModeMaxTracks) {
                        fail(
                            AiPlaylistError(
                                AiPlaylistError.Kind.DeepModeUnavailable,
                                "Deep mode supports libraries up to ${AiPlaylistSettings.DeepModeMaxTracks} tracks " +
                                    "and your library has ${tracks.size}. Use curate mode instead.",
                            ),
                        )
                        return@flow
                    }
                    emitLog("Library: ${tracks.size} tracks")
                    val recentTracks = if (request.recentTrackIds.isEmpty()) {
                        emptyList()
                    } else {
                        val byId = tracks.associateBy { it.id }
                        request.recentTrackIds.mapNotNull(byId::get)
                    }
                    val messages = AiPrompts.deepMessages(
                        tracks, source.vocabulary(), request.prompt, request.targetCount,
                        request.previous, request.uniqueArtists, recentTracks, eraConstraint,
                    )
                    val parsed = streamSelection(request, messages) { emit(it) }
                    val validated = validateSelection(parsed.selection, tracks, request.targetCount, request.prompt, request.uniqueArtists, ::record)
                    val varied = if (request.recentTrackIds.isEmpty()) {
                        validated.tracks
                    } else {
                        replaceRecentPicks(validated.tracks, request.recentTrackIds, tracks, source, ::emitLog)
                    }
                    val eraEnforced = if (eraConstraint != null && era != null) {
                        enforceEra(varied, tracks, era, request.seed, request.recentTrackIds) { emitLog(it) }
                    } else {
                        varied
                    }
                    val spread = spreadAndLog(eraEnforced, ::emitLog)
                    emitLog("Selected ${validated.tracks.size} of ${tracks.size} library tracks")
                    emit(
                        completed(
                            AiPlaylistResult(
                                title = validated.title,
                                rationale = validated.rationale,
                                tracks = spread,
                                mode = AiPlaylistMode.Deep,
                                planLog = emptyList(),
                                usage = parsed.usage,
                                elapsedMs = clock() - startedAt,
                                candidateCount = tracks.size,
                                droppedIds = validated.droppedIds,
                                model = request.endpoint.model,
                            ),
                        ),
                    )
                }

                AiPlaylistMode.Curate -> {
                    val candidates = coroutineScope {
                        val logChannel = Channel<String>(Channel.UNLIMITED)
                        val retrieverJob = async {
                            val options = RetrievalOptions(
                                targetCount = request.targetCount,
                                uniqueArtists = request.uniqueArtists,
                                seed = request.seed,
                                recentTrackIds = request.recentTrackIds,
                            )
                            val set = curateRetriever.retrieve(request.prompt, options) { logChannel.trySend(it) }
                            logChannel.close()
                            set
                        }
                        for (line in logChannel) {
                            emitLog(line)
                        }
                        retrieverJob.await()
                    }
                    if (candidates.candidates.size < MinCandidates) {
                        fail(
                            AiPlaylistError(
                                AiPlaylistError.Kind.NoCandidates,
                                "Only ${candidates.candidates.size} candidate tracks found; need at least $MinCandidates.",
                            ),
                        )
                        return@flow
                    }
                    val capped = candidates.candidates.take(MaxCurateCandidates)
                    emitLog("Candidates: ${capped.size} tracks")
                    val messages = AiPrompts.curateMessages(
                        capped, request.prompt, request.targetCount, request.previous,
                        request.uniqueArtists, eraConstraint,
                    )
                    val parsed = streamSelection(request, messages) { emit(it) }
                    val validated = validateSelection(parsed.selection, capped, request.targetCount, request.prompt, request.uniqueArtists, ::record)
                    val filled = if (request.uniqueArtists) {
                        backfillUniqueArtists(validated.tracks, capped, request.targetCount, ::record)
                    } else {
                        validated.tracks
                    }
                    val spread = spreadAndLog(filled, ::emitLog)
                    emitLog("Selected ${validated.tracks.size} of ${capped.size} candidates")
                    emit(
                        completed(
                            AiPlaylistResult(
                                title = validated.title,
                                rationale = validated.rationale,
                                tracks = spread,
                                mode = AiPlaylistMode.Curate,
                                planLog = emptyList(),
                                usage = parsed.usage,
                                elapsedMs = clock() - startedAt,
                                candidateCount = capped.size,
                                droppedIds = validated.droppedIds,
                                model = request.endpoint.model,
                            ),
                        ),
                    )
                }

                AiPlaylistMode.Fast -> {
                    val vocabulary = source.vocabulary()
                    val planResponse = completePlan(request)
                    val rawPlan = LlmPlanParser.parseFastPlan(planResponse.content)
                        ?: run {
                            fail(AiPlaylistError(AiPlaylistError.Kind.InvalidPlan, "The LLM returned an unreadable playlist plan."))
                            return@flow
                        }
                    val plan = sanitizePlan(rawPlan, vocabulary)
                    emitLog(
                        "Plan: ${plan.seeds.size + plan.seedQueries.size} seeds, ${plan.genres.size} genres, " +
                            "${plan.moods.size} moods, ${plan.styles.size} styles",
                    )
                    val outcome = executeFastPlan(request, plan, ::emitLog)
                    if (outcome == null) {
                        fail(AiPlaylistError(AiPlaylistError.Kind.NoCandidates, "No matching tracks found in the library."))
                        return@flow
                    }
                    emit(
                        completed(
                            AiPlaylistResult(
                                title = rawPlan.title?.takeIf { it.isNotBlank() } ?: fallbackTitle(request.prompt),
                                rationale = rawPlan.rationale ?: "",
                                tracks = outcome.tracks,
                                mode = AiPlaylistMode.Fast,
                                planLog = emptyList(),
                                usage = planResponse.usage,
                                elapsedMs = clock() - startedAt,
                                candidateCount = outcome.candidateCount,
                                model = request.endpoint.model,
                            ),
                        ),
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: EngineFailure) {
            fail(AiPlaylistError(e.errorKind, e.message ?: "Playlist generation failed"))
        } catch (e: LlmException) {
            fail(AiPlaylistError(AiPlaylistError.Kind.Llm, humanMessage(e)))
        } catch (e: Exception) {
            fail(AiPlaylistError(AiPlaylistError.Kind.Library, e.message ?: "Library access failed"))
        }
    }.flowOn(Dispatchers.Default)

    /**
     * Deep-mode variety: the recent-track avoidance in the prompt is soft (the LLM still sees
     * the whole library), so any pick that was used in a recent playlist is swapped for a
     * sonically similar unused library track. Keeps the playlist size and vibe intact.
     */
    private suspend fun replaceRecentPicks(
        tracks: List<Track>,
        recentTrackIds: Set<String>,
        library: List<Track>,
        source: AiLibrarySource,
        emitLog: suspend (String) -> Unit,
    ): List<Track> {
        val recentPicks = tracks.filter { it.id in recentTrackIds }
        if (recentPicks.isEmpty()) return tracks
        val used = tracks.mapTo(mutableSetOf()) { it.id }
        val out = tracks.toMutableList()
        var replaced = 0
        for (recentPick in recentPicks) {
            val index = out.indexOfFirst { it.id == recentPick.id }
            if (index < 0) continue
            val replacement = source.nearest(recentPick.id, 50, 0.45)
                .map { it.track }
                .firstOrNull { candidate ->
                    candidate.id !in used && candidate.id !in recentTrackIds
                }
                ?: continue
            out[index] = replacement
            used.remove(recentPick.id)
            used.add(replacement.id)
            replaced++
        }
        if (replaced > 0) {
            emitLog("Variety: replaced $replaced recently-used picks with sonically similar library tracks")
        }
        return out
    }

    /**
     * Deep-mode era enforcement: the LLM sees the whole library and may still pick era
     * mismatches (Sade for "70s music"). Drop picks whose known year sits outside the era
     * and backfill deterministically from unused in-era library tracks.
     */
    private suspend fun enforceEra(
        tracks: List<Track>,
        library: List<Track>,
        era: LibraryCandidateRetriever.EraRange,
        seed: Int,
        recentTrackIds: Set<String>,
        emitLog: suspend (String) -> Unit,
    ): List<Track> {
        val inEra = tracks.filter { it.year != null && it.year in era.min..era.max }
        val dropped = tracks.size - inEra.size
        if (dropped == 0) return tracks
        val used = inEra.mapTo(mutableSetOf()) { it.id }
        val backfill = LibraryCandidateRetriever.seededShuffle(
            library.filter {
                it.id !in used && it.id !in recentTrackIds &&
                    it.year != null && it.year in era.min..era.max
            },
            seed.takeIf { it != 0 } ?: 1,
        ).take(dropped)
        emitLog("Era: dropped $dropped picks outside ${era.min}-${era.max}; backfilled ${backfill.size} in-era library tracks")
        return inEra + backfill
    }

    /** Streams a selection, forwarding deltas, and returns the parsed selection plus usage. */
    private suspend fun streamSelection(        request: AiPlaylistRequest,
        messages: List<LlmMessage>,
        emit: suspend (AiPlaylistEvent) -> Unit,
    ): ParsedSelection {
        var usage: LlmUsage? = null
        var text: String? = null
        llm.stream(request.endpoint, messages, temperature = SelectionTemperature).collect { event ->
            when (event) {
                is LlmStreamEvent.Delta -> emit(AiPlaylistEvent.LlmDelta(event.text))
                is LlmStreamEvent.Completed -> {
                    usage = event.completion.usage
                    text = event.completion.content
                }
            }
        }
        val selection = LlmPlanParser.parseSelection(text.orEmpty())
            ?: throw EngineFailure(AiPlaylistError.Kind.InvalidPlan, "The LLM returned an unreadable track selection.")
        return ParsedSelection(selection, usage)
    }

    private suspend fun completePlan(request: AiPlaylistRequest): LlmUsageAndText {
        val era = LibraryCandidateRetriever.parseEra(LibraryCandidateRetriever.normalize(request.prompt))
        val eraConstraint = era?.let {
            "Era constraint: only select tracks whose year is between ${it.min} and ${it.max}."
        }
        val messages = AiPrompts.fastPlanMessages(
            source.vocabulary(), request.prompt, request.targetCount,
            request.previous, request.uniqueArtists, eraConstraint,
        )
        return try {
            val completion = llm.complete(request.endpoint, messages, temperature = SelectionTemperature, jsonObjectResponse = true)
            LlmUsageAndText(completion.content, completion.usage)
        } catch (e: LlmException) {
            if (e.kind == LlmErrorKind.Http) {
                // Some servers reject response_format; retry once without it.
                val completion = llm.complete(request.endpoint, messages, temperature = SelectionTemperature, jsonObjectResponse = false)
                LlmUsageAndText(completion.content, completion.usage)
            } else {
                throw e
            }
        }
    }

    private fun sanitizePlan(plan: FastPlanDto, vocabulary: AiVocabulary): SanitizedFastPlan {
        val genreSet = vocabulary.genres.associateBy { it.normalize() }
        val moodSet = vocabulary.moods.associateBy { it.normalize() }
        val styleSet = vocabulary.styles.associateBy { it.normalize() }
        return SanitizedFastPlan(
            seedQueries = plan.seedQueries.map { it.trim() }.filter { it.isNotEmpty() }.take(8),
            seeds = plan.seeds.mapNotNull { seed ->
                val title = seed.title?.trim().orEmpty()
                if (title.isEmpty()) return@mapNotNull null
                val artist = seed.artist?.trim().orEmpty()
                FastPlanSeed(title, artist.ifEmpty { null })
            }.take(8),
            genres = plan.genres.mapNotNull { genreSet[it.normalize()] }.distinct(),
            moods = plan.moods.mapNotNull { moodSet[it.normalize()] }.distinct(),
            styles = plan.styles.mapNotNull { styleSet[it.normalize()] }.distinct(),
            yearMin = plan.yearMin,
            yearMax = plan.yearMax,
            nearestPerSeed = plan.nearestPerSeed.coerceIn(10, 50),
            maxDistance = plan.maxDistance.coerceIn(0.15, 0.6),
            avoidArtists = plan.avoidArtists.map { it.trim() }.filter { it.isNotEmpty() },
        )
    }

    private suspend fun executeFastPlan(
        request: AiPlaylistRequest,
        plan: SanitizedFastPlan,
        emitLog: suspend (String) -> Unit,
    ): FastOutcome? {
        val seeds = mutableListOf<Track>()
        val seenSeedIds = mutableSetOf<String>()

        suspend fun addSeed(track: Track) {
            if (!seenSeedIds.add(track.id)) return
            seeds += track
            emitLog("Seed: ${track.title} - ${track.artist}")
        }

        // Structured seeds: search by title only (Plex section search does not match
        // title+artist strings) and prefer the result whose artist matches the seed artist.
        for (seed in plan.seeds) {
            val results = source.searchTracks(seed.title, 10)
            val artistNorm = seed.artist?.normalize().orEmpty()
            val best = if (artistNorm.isEmpty()) {
                results.firstOrNull()
            } else {
                results.firstOrNull { result ->
                    val candidate = result.artist.normalize()
                    candidate == artistNorm || candidate.contains(artistNorm) || artistNorm.contains(candidate)
                } ?: results.firstOrNull()
            }
            if (best == null) {
                emitLog("Seed not found: ${seed.title}${seed.artist?.let { " - $it" }.orEmpty()}")
            } else {
                addSeed(best)
            }
        }

        // Legacy seedQueries ("song title + artist"): try the full string, the part before
        // " - " or " by ", then progressively shorter prefixes down to 2 words, since the
        // Plex section search only matches titles.
        for (query in plan.seedQueries) {
            val found = legacySeedCandidates(query)
                .firstNotNullOfOrNull { candidate -> source.searchTracks(candidate, 10).firstOrNull() }
            if (found == null) {
                emitLog("Seed not found: $query")
            } else {
                addSeed(found)
            }
        }

        val neighbourQueues = seeds.map { seed ->
            val neighbours = source.nearest(seed.id, plan.nearestPerSeed, plan.maxDistance)
                .sortedBy { it.distance ?: Double.MAX_VALUE }
                .map { it.track }
            emitLog("Neighbours for ${seed.title}: ${neighbours.size}")
            neighbours
        }

        val tagRequests = buildList {
            plan.genres.forEach { add(AiTagKind.Genre to it) }
            plan.moods.forEach { add(AiTagKind.Mood to it) }
            plan.styles.forEach { add(AiTagKind.Style to it) }
        }
        data class TagHit(val track: Track, var count: Int = 0)
        val tagHits = LinkedHashMap<String, TagHit>()
        for ((kind, value) in tagRequests) {
            val matches = source.tracksByTag(kind, value, 200)
            emitLog("Tag $kind '$value': ${matches.size} matches")
            matches.forEach { track ->
                tagHits.getOrPut(track.id) { TagHit(track) }.count++
            }
        }

        if (seeds.isEmpty() && tagHits.isEmpty()) {
            val fallback = source.searchTracks(request.prompt, 50)
            emitLog("Empty plan; fallback search '${request.prompt}': ${fallback.size} tracks")
            if (fallback.isEmpty()) return null
            val pool = dedupe(fallback).filter { passesFilters(it, isSeed = false, plan) }
            return FastOutcome(capAndSpread(pool, request, emitLog), pool.size)
        }

        // Tag candidates ranked by number of matched tags, ties broken by a prompt-seeded shuffle.
        val rng = Random(request.prompt.hashCode())
        val jitter = tagHits.keys.associateWith { rng.nextInt() }
        val tagCandidates = tagHits.values
            .sortedWith(compareByDescending<TagHit> { it.count }.thenBy { jitter[it.track.id] ?: 0 })
            .map { it.track }

        // Seeds first, then the seeds' neighbour lists interleaved round-robin, then tag matches.
        val ordered = ArrayList<Track>()
        ordered += seeds
        val longestNeighbours = neighbourQueues.maxOfOrNull { it.size } ?: 0
        for (index in 0 until longestNeighbours) {
            for (queue in neighbourQueues) {
                if (index < queue.size) ordered += queue[index]
            }
        }
        ordered += tagCandidates

        val seedIds = seeds.map { it.id }.toSet()
        val pool = dedupe(ordered).filter { passesFilters(it, it.id in seedIds, plan) }
        return FastOutcome(capAndSpread(pool, request, emitLog), pool.size)
    }

    /** Applies the per-artist cap (1 with uniqueArtists, else 3), then spreads artists. */
    private suspend fun capAndSpread(
        pool: List<Track>,
        request: AiPlaylistRequest,
        emitLog: suspend (String) -> Unit,
    ): List<Track> {
        // Variety: hard-exclude recently-used tracks when enough fresh ones remain.
        val recent = request.recentTrackIds
        val varietyPool = if (recent.isEmpty()) {
            pool
        } else {
            val (fresh, used) = pool.partition { it.id !in recent }
            when {
                used.isEmpty() -> pool
                fresh.size >= maxOf(request.targetCount, 30) -> {
                    emitLog("Variety: excluded ${used.size} recently-used tracks from the pool")
                    fresh
                }
                else -> pool
            }
        }
        val cap = if (request.uniqueArtists) 1 else 3
        val capped = applyArtistCap(varietyPool, request.targetCount, cap)
        if (request.uniqueArtists && capped.droppedByCap > 0) {
            emitLog("Unique artists: kept 1 track per artist (dropped ${capped.droppedByCap})")
        }
        return spreadAndLog(capped.tracks, emitLog)
    }

    private fun passesFilters(track: Track, isSeed: Boolean, plan: SanitizedFastPlan): Boolean {
        if (isSeed) return true
        track.year?.let { year ->
            plan.yearMin?.let { if (year < it) return false }
            plan.yearMax?.let { if (year > it) return false }
        }
        val artist = track.artist.normalize()
        return plan.avoidArtists.none { it.normalize() == artist }
    }

    private fun applyArtistCap(
        tracks: List<Track>,
        targetCount: Int,
        perArtistCap: Int,
    ): CappedTracks {
        val counts = mutableMapOf<String, Int>()
        val capped = ArrayList<Track>(tracks.size)
        var droppedByCap = 0
        for (track in tracks) {
            val artist = artistKey(track)
            if (artist.isEmpty()) {
                capped += track
                continue
            }
            val count = (counts[artist] ?: 0)
            if (count >= perArtistCap) {
                droppedByCap++
                continue
            }
            counts[artist] = count + 1
            capped += track
        }
        return CappedTracks(capped.take(targetCount), droppedByCap)
    }

    /** Applies the deterministic artist spread and logs the adjacency improvement. */
    private suspend fun spreadAndLog(
        tracks: List<Track>,
        emitLog: suspend (String) -> Unit,
    ): List<Track> {
        val before = ArtistSpread.adjacentSameArtistCount(tracks, ::artistKey)
        val spread = ArtistSpread.spreadArtists(tracks, ::artistKey)
        val after = ArtistSpread.adjacentSameArtistCount(spread, ::artistKey)
        emitLog("Artist spread: $before adjacent same-artist pairs before, $after after")
        return spread
    }

    private fun dedupe(tracks: List<Track>): List<Track> {
        val seenIds = mutableSetOf<String>()
        val seenSongs = mutableSetOf<String>()
        return tracks.filter { track ->
            seenIds.add(track.id) && seenSongs.add(songKey(track))
        }
    }

    /** Same song in another recording/album: normalized title plus normalized artist. */
    private fun songKey(track: Track): String = track.title.normalize() + "|" + track.artist.normalize()

    private fun validateSelection(
        selection: LlmSelection,
        candidates: List<Track>,
        targetCount: Int,
        prompt: String,
        uniqueArtists: Boolean,
        log: (String) -> Unit,
    ): ValidatedSelection {
        val byId = candidates.associateBy { it.id }
        val dropped = mutableListOf<String>()
        val picked = ArrayList<Track>(selection.items.size)
        val seen = mutableSetOf<String>()
        val seenSongs = mutableSetOf<String>()
        for (item in selection.items) {
            val id = item.id.trim().trim('"', '\'')
            val track = byId[id]
            if (track == null) {
                dropped += id
                continue
            }
            if (!seen.add(track.id)) continue
            // Same song in another recording/album: keep the first occurrence.
            if (!seenSongs.add(songKey(track))) continue
            picked += track
        }
        if (dropped.isEmpty()) {
            log("LLM returned ${selection.items.size} ids, ${picked.size} valid")
        } else {
            log("LLM returned ${selection.items.size} ids, ${picked.size} valid, ${dropped.size} unknown dropped")
        }
        // Hard per-artist cap: 1 with uniqueArtists, else 5. Blank artist keys count
        // as unique artists and are never capped together.
        val perArtistCap = if (uniqueArtists) 1 else 5
        val counts = mutableMapOf<String, Int>()
        val capped = ArrayList<Track>(picked.size)
        var droppedByCap = 0
        for (track in picked) {
            val artist = artistKey(track)
            if (artist.isEmpty()) {
                capped += track
                continue
            }
            val count = (counts[artist] ?: 0)
            if (count >= perArtistCap) {
                droppedByCap++
                continue
            }
            counts[artist] = count + 1
            capped += track
        }
        if (uniqueArtists && droppedByCap > 0) {
            log("Unique artists: kept 1 track per artist (dropped $droppedByCap)")
        }
        val finalTracks = capped.take(targetCount)
        if (finalTracks.size < MinValidTracks) {
            throw EngineFailure(
                AiPlaylistError.Kind.TooFewTracks,
                "Only ${finalTracks.size} valid tracks selected; need at least $MinValidTracks.",
            )
        }
        return ValidatedSelection(
            title = selection.title?.takeIf { it.isNotBlank() } ?: fallbackTitle(prompt),
            rationale = selection.rationale ?: "",
            tracks = finalTracks,
            droppedIds = dropped,
        )
    }

    /**
     * Unique-artists safety net: when the LLM selection plus validation left the playlist
     * short of the target, top it up deterministically from unused candidates in retrieval
     * rank order whose primary artist is not in the playlist yet. Returns the input list
     * unchanged when the target is already met.
     */
    private fun backfillUniqueArtists(
        tracks: List<Track>,
        candidates: List<Track>,
        targetCount: Int,
        log: (String) -> Unit,
    ): List<Track> {
        if (tracks.size >= targetCount) return tracks
        val result = tracks.toMutableList()
        val seenIds = tracks.mapTo(mutableSetOf()) { it.id }
        val seenSongs = tracks.mapTo(mutableSetOf()) { songKey(it) }
        val artists = tracks.mapTo(mutableSetOf()) { artistKey(it) }
        for (candidate in candidates) {
            if (result.size >= targetCount) break
            if (candidate.id in seenIds || songKey(candidate) in seenSongs) continue
            val artist = artistKey(candidate)
            if (artist.isNotEmpty() && artist in artists) continue
            if (artist.isNotEmpty()) artists.add(artist)
            seenIds.add(candidate.id)
            seenSongs.add(songKey(candidate))
            result.add(candidate)
        }
        if (result.size > tracks.size) {
            log("Unique artists: backfilled ${result.size - tracks.size} tracks from candidates")
        }
        return result
    }

    private fun humanMessage(e: LlmException): String = when (e.kind) {
        LlmErrorKind.Unauthorized -> "The LLM endpoint rejected the API key"
        LlmErrorKind.Timeout -> "The LLM did not answer within 180 s"
        LlmErrorKind.RateLimited -> "The LLM endpoint is rate limited. Try again in a moment."
        LlmErrorKind.Network -> "Could not reach the LLM endpoint: ${e.message}"
        LlmErrorKind.Http -> {
            val status = e.httpStatus?.let { " (HTTP $it)" } ?: ""
            "The LLM request failed$status: ${e.message}"
        }
        LlmErrorKind.InvalidResponse -> "The LLM returned an invalid response: ${e.message}"
        LlmErrorKind.NotConfigured -> e.message ?: "LLM endpoint is not configured"
    }

    private fun fallbackTitle(prompt: String): String = prompt.trim().take(60)

    private fun String.normalize(): String = trim().lowercase().map { char ->
        when (char) {
            'á', 'à', 'â', 'ä', 'ã', 'å' -> 'a'
            'é', 'è', 'ê', 'ë' -> 'e'
            'í', 'ì', 'î', 'ï' -> 'i'
            'ó', 'ò', 'ô', 'ö', 'õ' -> 'o'
            'ú', 'ù', 'û', 'ü' -> 'u'
            'ñ' -> 'n'
            'ç' -> 'c'
            else -> char
        }
    }.joinToString("")

    private class ParsedSelection(val selection: LlmSelection, val usage: LlmUsage?)

    private class LlmUsageAndText(val content: String, val usage: LlmUsage?)

    private class ValidatedSelection(
        val title: String,
        val rationale: String,
        val tracks: List<Track>,
        val droppedIds: List<String>,
    )

    private class FastOutcome(val tracks: List<Track>, val candidateCount: Int)

    private class CappedTracks(val tracks: List<Track>, val droppedByCap: Int)

    /** Internal control-flow exception for engine-level validation failures. */
    private class EngineFailure(
        val errorKind: AiPlaylistError.Kind,
        message: String,
    ) : Exception(message)

    internal companion object {
        const val MinCandidates = 5
        const val MinValidTracks = 5
        const val MaxCurateCandidates = 300

        /**
         * Sampling temperature for the selection/plan calls. Slightly stochastic on purpose:
         * identical prompts then still yield different picks across generations (research-backed
         * variety lever; deterministic retrieval alone does not stop popular-fallback repetition).
         */
        const val SelectionTemperature = 0.7

        /** Legacy seed query variants, tried in order: full string, " - " / " by " prefix, shorter word prefixes. */
        internal fun legacySeedCandidates(query: String): List<String> {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return emptyList()
            val words = trimmed.split(' ').filter { it.isNotEmpty() && it != "-" }
            return buildList {
                add(trimmed)
                if (trimmed.contains(" - ")) add(trimmed.substringBefore(" - ").trim())
                Regex("\\s+by\\s+", RegexOption.IGNORE_CASE).find(trimmed)?.let {
                    add(trimmed.substring(0, it.range.first).trim())
                }
                var size = words.size - 1
                while (size >= 2) {
                    add(words.take(size).joinToString(" "))
                    size--
                }
            }.filter { it.isNotBlank() }.distinct()
        }
    }
}

package com.phoebe.app.ai.engine

import com.phoebe.app.ai.llm.LlmChatClient
import com.phoebe.app.ai.llm.LlmEndpoint
import com.phoebe.app.domain.AiPlaylistMode
import com.phoebe.app.domain.Track
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AiPlaylistEngineTest {

    private val endpoint = LlmEndpoint(
        baseUrl = "https://llm.example.test/v1",
        apiKey = "test-key",
        model = "test-model",
    )

    private val json = Json { ignoreUnknownKeys = true }

    // ---------------------------------------------------------------- helpers

    private fun chatBody(content: String): String {
        val escaped = content
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
        return """{"choices":[{"message":{"role":"assistant","content":"$escaped"},"finish_reason":"stop"}],"usage":{"prompt_tokens":10,"completion_tokens":5}}"""
    }

    private fun respondJson(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData = {
        respond(
            content = body,
            status = status,
            headers = headersOf(HttpHeaders.ContentType, "application/json"),
        )
    }

    private fun engine(
        source: AiLibrarySource,
        retriever: CandidateRetriever = CandidateRetriever { _, _, _ -> CandidateSet(emptyList()) },
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData =
            respondJson(chatBody(selectionJson(listOf("1", "2", "3", "4", "5")))),
    ): Pair<AiPlaylistEngine, MockEngine> {
        val mockEngine = MockEngine(handler)
        val httpClient = HttpClient(mockEngine) { install(HttpTimeout) }
        return AiPlaylistEngine(LlmChatClient(httpClient), source, retriever) to mockEngine
    }

    private fun selectionJson(ids: List<String>, title: String = "Test Mix", rationale: String = "Because."): String =
        """{"title":"$title","rationale":"$rationale","tracks":[${ids.joinToString(",") { """{"id":"$it","reason":"fits"}""" }}]}"""

    private fun deepRequest(
        prompt: String = "slow groove songs",
        previous: AiPlaylistResult? = null,
    ) = AiPlaylistRequest(prompt = prompt, mode = AiPlaylistMode.Deep, endpoint = endpoint, previous = previous)

    private fun messagesFromBody(body: String): List<Pair<String, String>> =
        json.parseToJsonElement(body)
            .jsonObject["messages"]!!
            .jsonArray
            .map { m ->
                val o = m.jsonObject
                o["role"]!!.jsonPrimitive.content to o["content"]!!.jsonPrimitive.content
            }

    private fun HttpRequestData.bodyText(): String = when (val content = body) {
        is OutgoingContent.ByteArrayContent -> content.bytes().decodeToString()
        is OutgoingContent.NoContent -> ""
        else -> content.toString()
    }

    private fun AiPlaylistResult.trackIds(): List<String> = tracks.map { it.id }

    private suspend fun eventsOf(engine: AiPlaylistEngine, request: AiPlaylistRequest): List<AiPlaylistEvent> =
        engine.generate(request).toList()

    // ---------------------------------------------------------------- deep

    @Test
    fun deepSystemPromptIsStableAcrossPromptsAndContainsAllTracksInOrder() = runTest {
        val tracks = (1..6).map { testTrack("$it", year = 2000 + it) }
        val (engine, mockEngine) = engine(FakeAiLibrarySource(tracks))

        eventsOf(engine, deepRequest(prompt = "first prompt"))
        eventsOf(engine, deepRequest(prompt = "a completely different request"))

        assertTrue(mockEngine.requestHistory.size >= 2)
        val system1 = messagesFromBody(mockEngine.requestHistory[0].bodyText()).first { it.first == "system" }.second
        val system2 = messagesFromBody(mockEngine.requestHistory[1].bodyText()).first { it.first == "system" }.second
        assertEquals(system1, system2, "system message must be a stable prefix across prompts")
        val expectedOrder = tracks.joinToString("\n") { "${it.id}\t${it.title} - ${it.artist} (${it.year})" }
        assertTrue(system1.contains(expectedOrder), "library block must list every track line in order")
    }

    @Test
    fun deepCompletesWithTracksInLlmOrder() = runTest {
        val tracks = (1..6).map { testTrack("$it") }
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            handler = respondJson(chatBody(selectionJson(listOf("3", "1", "5", "2", "4")))),
        )

        val events = eventsOf(engine, deepRequest())
        val completed = events.filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("3", "1", "5", "2", "4"), completed.result.trackIds())
        assertEquals("Test Mix", completed.result.title)
        assertEquals("test-model", completed.result.model)
        assertEquals(6, completed.result.candidateCount)
        assertTrue(completed.result.elapsedMs >= 0)
        assertTrue(events.any { it is AiPlaylistEvent.Log && it.message.contains("Library: 6 tracks") })
    }

    @Test
    fun deepDropsUnknownIdsAndDuplicates() = runTest {
        val tracks = (1..6).map { testTrack("$it") }
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            handler = respondJson(chatBody(selectionJson(listOf("1", "99", "1", "2", "3", "4", "5")))),
        )

        val completed = eventsOf(engine, deepRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("1", "2", "3", "4", "5"), completed.result.trackIds())
        assertEquals(listOf("99"), completed.result.droppedIds)
        assertTrue(completed.result.planLog.any { it.contains("7 ids, 5 valid, 1 unknown dropped") })
    }

    @Test
    fun deepFailsWhenLibraryExceedsLimit() = runTest {
        val tracks = (1..10_001).map { testTrack("$it") }
        val (engine, mockEngine) = engine(FakeAiLibrarySource(tracks))

        val events = eventsOf(engine, deepRequest())
        val failed = events.filterIsInstance<AiPlaylistEvent.Failed>().single()
        assertEquals(AiPlaylistError.Kind.DeepModeUnavailable, failed.error.kind)
        assertTrue(failed.error.message.contains("curate"))
        assertTrue(mockEngine.requestHistory.isEmpty())
    }

    @Test
    fun deepParsesFencedProseJsonAndNumericIds() = runTest {
        val tracks = (1..6).map { testTrack("$it") }
        val content = "Sure, here is your playlist:\n```json\n" +
            """{"title":"Fenced","rationale":"r","tracks":[{"id":2},"3",1,"4","5"]}""" +
            "\n```\nEnjoy!"
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            handler = respondJson(chatBody(content)),
        )

        val completed = eventsOf(engine, deepRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("2", "3", "1", "4", "5"), completed.result.trackIds())
        assertEquals("Fenced", completed.result.title)
    }

    // ---------------------------------------------------------------- curate

    private fun curateRequest(prompt: String = "90s hip hop party") =
        AiPlaylistRequest(prompt = prompt, mode = AiPlaylistMode.Curate, endpoint = endpoint)

    @Test
    fun curateRestrictsSelectionToCandidates() = runTest {
        val tracks = (1..6).map { testTrack("$it") }
        val candidates = tracks.take(5)
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            retriever = CandidateRetriever { _, _, _ -> CandidateSet(candidates) },
            handler = respondJson(chatBody(selectionJson(listOf("1", "6", "2", "3", "4", "5")))),
        )

        val completed = eventsOf(engine, curateRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("1", "2", "3", "4", "5"), completed.result.trackIds())
        assertEquals(listOf("6"), completed.result.droppedIds)
        assertEquals(5, completed.result.candidateCount)
    }

    @Test
    fun curateFailsWithFewerThanFiveCandidates() = runTest {
        val tracks = (1..4).map { testTrack("$it") }
        val (engine, mockEngine) = engine(
            FakeAiLibrarySource(tracks),
            retriever = CandidateRetriever { _, _, _ -> CandidateSet(tracks) },
        )

        val failed = eventsOf(engine, curateRequest()).filterIsInstance<AiPlaylistEvent.Failed>().single()
        assertEquals(AiPlaylistError.Kind.NoCandidates, failed.error.kind)
        assertTrue(mockEngine.requestHistory.isEmpty())
    }

    @Test
    fun curateRetrieverLogsAppearAsLogEvents() = runTest {
        val tracks = (1..6).map { testTrack("$it") }
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            retriever = CandidateRetriever { _, _, log ->
                log("step A")
                log("step B")
                CandidateSet(tracks)
            },
        )

        val events = eventsOf(engine, curateRequest())
        val logMessages = events.filterIsInstance<AiPlaylistEvent.Log>().map { it.message }
        assertTrue(logMessages.contains("step A"))
        assertTrue(logMessages.contains("step B"))
    }

    // ---------------------------------------------------------------- fast

    private fun fastPlan(
        seedQueries: List<String> = emptyList(),
        seeds: List<Pair<String, String>> = emptyList(),
        genres: List<String> = emptyList(),
        moods: List<String> = emptyList(),
        styles: List<String> = emptyList(),
        yearMin: Int? = null,
        yearMax: Int? = null,
        nearestPerSeed: Int = 20,
        maxDistance: Double = 0.25,
        avoidArtists: List<String> = emptyList(),
        title: String = "Fast Mix",
    ): String = buildString {
        append("""{"title":"$title","rationale":"plan","seedQueries":[""")
        append(seedQueries.joinToString(",") { "\"$it\"" })
        append("""],"seeds":[""")
        append(seeds.joinToString(",") { (t, a) -> """{"title":"$t","artist":"$a"}""" })
        append("""],"genres":[""")
        append(genres.joinToString(",") { "\"$it\"" })
        append("""],"moods":[""")
        append(moods.joinToString(",") { "\"$it\"" })
        append("""],"styles":[""")
        append(styles.joinToString(",") { "\"$it\"" })
        append("]")
        append(""","yearMin":${yearMin ?: "null"},"yearMax":${yearMax ?: "null"}""")
        append(""","nearestPerSeed":$nearestPerSeed,"maxDistance":$maxDistance,"avoidArtists":[""")
        append(avoidArtists.joinToString(",") { "\"$it\"" })
        append("]}")
    }

    private fun fastRequest(prompt: String = "upbeat rock") =
        AiPlaylistRequest(prompt = prompt, mode = AiPlaylistMode.Fast, endpoint = endpoint)

    @Test
    fun fastClampsNearestPerSeedAndMaxDistance() = runTest {
        val seed = testTrack("1", title = "Seed Song", artist = "Seed Artist")
        val far = testTrack("far", title = "Far Song", artist = "Far Artist")
        val neighbours = (1..55).map { AiScoredTrack(testTrack("n$it"), 0.1) }
        val source = FakeAiLibrarySource(
            tracks = listOf(seed, far) + neighbours.map { it.track },
            nearest = mapOf("1" to listOf(AiScoredTrack(far, 0.7)) + neighbours),
            searchOverride = { query -> if (query.contains("Seed Song")) listOf(seed) else emptyList() },
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(seedQueries = listOf("Seed Song Seed Artist"), nearestPerSeed = 500, maxDistance = 5.0))),
        )

        val completed = eventsOf(engine, fastRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()

        // maxDistance clamped to 0.6 drops the 0.7 neighbour; nearestPerSeed clamped to 50.
        assertTrue(completed.result.planLog.any { it.contains("Neighbours for Seed Song: 50") })
        assertTrue(completed.result.trackIds().none { it == "far" })
        assertTrue(completed.result.trackIds().none { it == "n55" }, "55th neighbour must be beyond the clamped limit")
    }

    @Test
    fun fastDedupesSameTitleAndArtistAcrossAlbums() = runTest {
        val dup1 = testTrack("a1", title = "Same Song", artist = "Same Artist")
        val dup2 = testTrack("a2", title = "Same Song", artist = "Same Artist")
        val other = testTrack("b1", title = "Other Song", artist = "Other Artist")
        val source = FakeAiLibrarySource(
            tracks = listOf(dup1, dup2, other),
            vocab = AiVocabulary(genres = listOf("Rock")),
            tags = mapOf(AiTagKind.Genre to "Rock" to listOf(dup1, dup2, other)),
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(genres = listOf("Rock")))),
        )

        val completed = eventsOf(engine, fastRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("a1", "b1"), completed.result.trackIds())
    }

    @Test
    fun deepDedupesSameTitleAndArtistAcrossAlbums() = runTest {
        val twin1 = testTrack("2", title = "Twin Song", artist = "Twin Artist")
        val twin2 = testTrack("3", title = "Twin Song", artist = "Twin Artist")
        val tracks = listOf(testTrack("1"), twin1, twin2, testTrack("4"), testTrack("5"), testTrack("6"), testTrack("7"))
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            handler = respondJson(chatBody(selectionJson(listOf("1", "2", "3", "4", "5", "6")))),
        )

        val completed = eventsOf(engine, deepRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("1", "2", "4", "5", "6"), completed.result.trackIds())
        assertEquals(emptyList(), completed.result.droppedIds)
    }

    @Test
    fun fastResolvesStructuredSeedsByTitlePreferringArtistMatch() = runTest {
        val seed = testTrack("1", title = "Sexual Healing", artist = "Marvin Gaye", year = 1982)
        val decoy = testTrack("2", title = "Sexual Healing", artist = "Other Band")
        val neighbour = testTrack("3", year = 1983)
        val source = FakeAiLibrarySource(
            tracks = listOf(seed, decoy, neighbour),
            nearest = mapOf("1" to listOf(AiScoredTrack(neighbour, 0.1))),
            searchOverride = { query ->
                listOf(seed, decoy).filter { it.title.lowercase().contains(query.lowercase()) }
            },
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(seeds = listOf("Sexual Healing" to "Marvin Gaye")))),
        )

        val completed = eventsOf(engine, fastRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals("1", completed.result.trackIds().first(), "artist-matching result must win the seed slot")
        assertTrue(completed.result.trackIds().contains("3"))
        assertTrue(completed.result.planLog.any { it.contains("Seed: Sexual Healing - Marvin Gaye") })
    }

    @Test
    fun fastResolvesLegacySeedQueriesByShorteningPrefix() = runTest {
        val seed = testTrack("1", title = "Sexual Healing", artist = "Marvin Gaye", year = 1982)
        val neighbour = testTrack("2", year = 1983)
        val source = FakeAiLibrarySource(
            tracks = listOf(seed, neighbour),
            nearest = mapOf("1" to listOf(AiScoredTrack(neighbour, 0.1))),
            // Search only matches titles, like the Plex section search.
            searchOverride = { query -> if (query == "Sexual Healing") listOf(seed) else emptyList() },
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(seedQueries = listOf("Sexual Healing Marvin Gaye")))),
        )

        val completed = eventsOf(engine, fastRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertTrue(completed.result.trackIds().contains("1"))
        assertTrue(completed.result.planLog.any { it.contains("Seed: Sexual Healing - Marvin Gaye") })
        assertTrue(completed.result.planLog.none { it.contains("Seed not found") })
    }

    @Test
    fun legacySeedCandidatesTryFullStringSeparatorsThenPrefixes() {
        assertEquals(
            listOf("A - B", "A"),
            AiPlaylistEngine.legacySeedCandidates("A - B"),
        )
        assertEquals(
            listOf("Song by Artist", "Song", "Song by"),
            AiPlaylistEngine.legacySeedCandidates("Song by Artist"),
        )
        assertEquals(
            listOf("One Two Three Four", "One Two Three", "One Two"),
            AiPlaylistEngine.legacySeedCandidates("One Two Three Four"),
        )
    }

    @Test
    fun fastSanitizesUnknownTagsAgainstVocabulary() = runTest {        val rockTracks = listOf(testTrack("1", genre = "Rock"), testTrack("2", genre = "Rock"))
        val source = FakeAiLibrarySource(
            tracks = rockTracks,
            vocab = AiVocabulary(genres = listOf("Rock", "Jazz")),
            tags = mapOf(AiTagKind.Genre to "Rock" to rockTracks),
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(genres = listOf("Rock", "Bogus", "jazz")))),
        )

        val completed = eventsOf(engine, fastRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("1", "2"), completed.result.trackIds())
        assertTrue(completed.result.planLog.any { it.contains("Tag Genre 'Rock': 2 matches") })
    }

    @Test
    fun fastRanksSeedsThenNearestThenTags() = runTest {
        val seed = testTrack("1", title = "Sexual Healing", artist = "Marvin Gaye", year = 1982)
        val n1 = testTrack("2", year = 1983)
        val n2 = testTrack("3", year = 1984)
        val tag1 = testTrack("4")
        val tag2 = testTrack("5")
        val source = FakeAiLibrarySource(
            tracks = listOf(seed, n1, n2, tag1, tag2),
            vocab = AiVocabulary(genres = listOf("Soul")),
            nearest = mapOf("1" to listOf(AiScoredTrack(n2, 0.2), AiScoredTrack(n1, 0.1))),
            tags = mapOf(AiTagKind.Genre to "Soul" to listOf(tag1, tag2)),
            searchOverride = { query -> if (query.contains("Sexual")) listOf(seed) else emptyList() },
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(seedQueries = listOf("Sexual Healing Marvin Gaye"), genres = listOf("Soul")))),
        )

        val completed = eventsOf(engine, fastRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("1", "2", "3", "4", "5"), completed.result.trackIds())
    }

    @Test
    fun fastAppliesYearFilterToNonSeedTracks() = runTest {
        val seed = testTrack("1", title = "Old Seed", artist = "Seed Artist")
        val tooOld = testTrack("2", year = 1990)
        val inRange = testTrack("3", year = 2005)
        val unknownYear = testTrack("4")
        val source = FakeAiLibrarySource(
            tracks = listOf(seed, tooOld, inRange, unknownYear),
            nearest = mapOf("1" to listOf(AiScoredTrack(tooOld, 0.1), AiScoredTrack(inRange, 0.2), AiScoredTrack(unknownYear, 0.22))),
            searchOverride = { query -> if (query.contains("Old Seed")) listOf(seed) else emptyList() },
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(seedQueries = listOf("Old Seed Seed Artist"), yearMin = 2000))),
        )

        val completed = eventsOf(engine, fastRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("1", "3", "4"), completed.result.trackIds())
    }

    @Test
    fun fastDropsAvoidedArtists() = runTest {
        val seed = testTrack("1", title = "Seed Song", artist = "Seed Artist")
        val avoided = testTrack("2", artist = "Bad Artist")
        val kept = testTrack("3", artist = "Good Artist")
        val source = FakeAiLibrarySource(
            tracks = listOf(seed, avoided, kept),
            nearest = mapOf("1" to listOf(AiScoredTrack(avoided, 0.1), AiScoredTrack(kept, 0.2))),
            searchOverride = { query -> if (query.contains("Seed Song")) listOf(seed) else emptyList() },
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(seedQueries = listOf("Seed Song Seed Artist"), avoidArtists = listOf("bad artist")))),
        )

        val completed = eventsOf(engine, fastRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("1", "3"), completed.result.trackIds())
    }

    @Test
    fun fastAppliesPerArtistCapOfThree() = runTest {
        val sameArtistTracks = (1..5).map { testTrack("$it", artist = "Same Artist") }
        val source = FakeAiLibrarySource(
            tracks = sameArtistTracks,
            vocab = AiVocabulary(genres = listOf("Rock")),
            tags = mapOf(AiTagKind.Genre to "Rock" to sameArtistTracks),
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(genres = listOf("Rock")))),
        )

        val completed = eventsOf(engine, fastRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(3, completed.result.tracks.size)
    }

    @Test
    fun fastEmptyPlanFallsBackToSearch() = runTest {
        val searchResults = (1..6).map { testTrack("$it") }
        val source = FakeAiLibrarySource(
            tracks = searchResults,
            searchOverride = { query -> if (query == "upbeat rock") searchResults else emptyList() },
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan())),
        )

        val events = eventsOf(engine, fastRequest())
        val completed = events.filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("1", "2", "3", "4", "5", "6"), completed.result.trackIds())
        assertTrue(completed.result.planLog.any { it.contains("fallback search") })
    }

    @Test
    fun fastGarbagePlanFailsWithInvalidPlan() = runTest {
        val source = FakeAiLibrarySource(tracks = (1..5).map { testTrack("$it") })
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody("I cannot make a plan today, sorry!")),
        )

        val failed = eventsOf(engine, fastRequest()).filterIsInstance<AiPlaylistEvent.Failed>().single()
        assertEquals(AiPlaylistError.Kind.InvalidPlan, failed.error.kind)
    }

    @Test
    fun fastRetriesWithoutResponseFormatAfterHttpError() = runTest {
        val rockTracks = listOf(testTrack("1"), testTrack("2"), testTrack("3"), testTrack("4"), testTrack("5"))
        val source = FakeAiLibrarySource(
            tracks = rockTracks,
            vocab = AiVocabulary(genres = listOf("Rock")),
            tags = mapOf(AiTagKind.Genre to "Rock" to rockTracks),
        )
        var requests = 0
        val (engine, mockEngine) = engine(
            source,
            handler = { requestData ->
                requests++
                val body = requestData.bodyText()
                if (body.contains("response_format")) {
                    respondJson("""{"error":{"message":"response_format not supported"}}""", HttpStatusCode.BadRequest)(requestData)
                } else {
                    respondJson(chatBody(fastPlan(genres = listOf("Rock"))))(requestData)
                }
            },
        )

        val completed = eventsOf(engine, fastRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(5, completed.result.tracks.size)
        assertEquals(2, mockEngine.requestHistory.size)
        assertTrue(!mockEngine.requestHistory[1].bodyText().contains("response_format"))
    }

    // ---------------------------------------------------------------- errors

    @Test
    fun unauthorizedMapsToApiKeyMessage() = runTest {
        val source = FakeAiLibrarySource(tracks = (1..5).map { testTrack("$it") })
        val (engine, _) = engine(
            source,
            handler = respondJson("""{"error":{"message":"bad key"}}""", HttpStatusCode.Unauthorized),
        )

        val failed = eventsOf(engine, deepRequest()).filterIsInstance<AiPlaylistEvent.Failed>().single()
        assertEquals(AiPlaylistError.Kind.Llm, failed.error.kind)
        assertTrue(failed.error.message.contains("API key"))
    }

    @Test
    fun tooFewValidIdsFailsWithTooFewTracks() = runTest {
        val source = FakeAiLibrarySource(tracks = (1..6).map { testTrack("$it") })
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(selectionJson(listOf("1", "2", "98", "99")))),
        )

        val failed = eventsOf(engine, deepRequest()).filterIsInstance<AiPlaylistEvent.Failed>().single()
        assertEquals(AiPlaylistError.Kind.TooFewTracks, failed.error.kind)
    }

    @Test
    fun blankPromptFailsWithNotConfiguredWithoutCallingLlm() = runTest {
        val source = FakeAiLibrarySource(tracks = (1..5).map { testTrack("$it") })
        val (engine, mockEngine) = engine(source)

        val failed = eventsOf(engine, deepRequest(prompt = "   ")).filterIsInstance<AiPlaylistEvent.Failed>().single()
        assertEquals(AiPlaylistError.Kind.NotConfigured, failed.error.kind)
        assertTrue(mockEngine.requestHistory.isEmpty())
    }

    @Test
    fun everyFlowEndsWithExactlyOneTerminalEvent() = runTest {
        val tracks = (1..6).map { testTrack("$it") }

        val success = eventsOf(
            engine(
                FakeAiLibrarySource(tracks),
                handler = respondJson(chatBody(selectionJson(listOf("1", "2", "3")))),
            ).first,
            deepRequest(),
        )
        assertEquals(1, success.count { it is AiPlaylistEvent.Completed || it is AiPlaylistEvent.Failed })

        val failure = eventsOf(
            engine(
                FakeAiLibrarySource(tracks),
                retriever = CandidateRetriever { _, _, _ -> CandidateSet(tracks.take(2)) },
            ).first,
            curateRequest(),
        )
        assertEquals(1, failure.count { it is AiPlaylistEvent.Completed || it is AiPlaylistEvent.Failed })
    }

    // ---------------------------------------------------------------- unique artists and spread

    private fun deepRequestUnique(prompt: String = "slow groove songs") = AiPlaylistRequest(
        prompt = prompt,
        mode = AiPlaylistMode.Deep,
        endpoint = endpoint,
        uniqueArtists = true,
    )

    private fun curateRequestUnique(prompt: String = "90s hip hop party") = AiPlaylistRequest(
        prompt = prompt,
        mode = AiPlaylistMode.Curate,
        endpoint = endpoint,
        uniqueArtists = true,
    )

    private fun fastRequestUnique(prompt: String = "upbeat rock") = AiPlaylistRequest(
        prompt = prompt,
        mode = AiPlaylistMode.Fast,
        endpoint = endpoint,
        uniqueArtists = true,
    )

    @Test
    fun deepUniqueArtistsKeepsOneTrackPerArtistKey() = runTest {
        val tracks = listOf(
            testTrack("1", artist = "A"),
            testTrack("2", artist = "a; Other"), // same key as 1: case insensitive, split on ';'
            testTrack("3", artist = "  A  "), // same key as 1: whitespace collapsed
            testTrack("4", artist = "B"),
            testTrack("5", artist = "C"),
            testTrack("6", artist = "D"),
            testTrack("7", artist = "E"),
        )
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            handler = respondJson(chatBody(selectionJson(listOf("1", "2", "3", "4", "5", "6", "7")))),
        )

        val completed = eventsOf(engine, deepRequestUnique()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("1", "4", "5", "6", "7"), completed.result.trackIds())
        assertTrue(completed.result.planLog.any { it.contains("Unique artists: kept 1 track per artist (dropped 2)") })
    }

    @Test
    fun curateUniqueArtistsKeepsOneTrackPerArtist() = runTest {
        val tracks = listOf(
            testTrack("1", artist = "A"),
            testTrack("2", artist = "A"),
            testTrack("3", artist = "A"),
            testTrack("4", artist = "B"),
            testTrack("5", artist = "C"),
            testTrack("6", artist = "D"),
            testTrack("7", artist = "E"),
        )
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            retriever = CandidateRetriever { _, _, _ -> CandidateSet(tracks) },
            handler = respondJson(chatBody(selectionJson(listOf("1", "2", "3", "4", "5", "6", "7")))),
        )

        val completed = eventsOf(engine, curateRequestUnique()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("1", "4", "5", "6", "7"), completed.result.trackIds())
        assertTrue(completed.result.planLog.any { it.contains("Unique artists: kept 1 track per artist (dropped 2)") })
    }

    @Test
    fun fastUniqueArtistsKeepsOneTrackPerArtistIncludingSeeds() = runTest {
        val seed = testTrack("1", title = "Seed Song", artist = "Seed Artist")
        val dup = testTrack("2", artist = "Seed Artist")
        val others = listOf(
            testTrack("3", artist = "B"),
            testTrack("4", artist = "C"),
            testTrack("5", artist = "D"),
            testTrack("6", artist = "E"),
        )
        val source = FakeAiLibrarySource(
            tracks = listOf(seed, dup) + others,
            nearest = mapOf("1" to listOf(AiScoredTrack(dup, 0.1)) + others.map { AiScoredTrack(it, 0.2) }),
            searchOverride = { query -> if (query.contains("Seed Song")) listOf(seed) else emptyList() },
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(seedQueries = listOf("Seed Song Seed Artist")))),
        )

        val completed = eventsOf(engine, fastRequestUnique()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        val ids = completed.result.trackIds()
        assertEquals(listOf("1", "3", "4", "5", "6"), ids, "only one Seed Artist track may survive")
        assertTrue(completed.result.planLog.any { it.contains("Unique artists: kept 1 track per artist") })
    }

    @Test
    fun fastUniqueArtistsTreatsMultiArtistStringsAsFirstArtist() = runTest {
        val joint = testTrack("1", artist = "X; Y")
        val solo = testTrack("2", artist = "X")
        val others = (3..6).map { testTrack("$it", artist = "Artist $it") }
        val source = FakeAiLibrarySource(
            tracks = listOf(joint, solo) + others,
            vocab = AiVocabulary(genres = listOf("Rock")),
            tags = mapOf(AiTagKind.Genre to "Rock" to listOf(joint, solo) + others),
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(genres = listOf("Rock")))),
        )

        val completed = eventsOf(engine, fastRequestUnique()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        val ids = completed.result.trackIds()
        assertTrue(ids.contains("1") != ids.contains("2"), "X; Y and X share one artist key; only one may survive")
        assertEquals(5, ids.size)
    }

    @Test
    fun uniqueArtistsDoesNotCapBlankArtistTracksTogether() = runTest {
        val blanks = (1..3).map { testTrack("$it", artist = "") }
        val others = (4..7).map { testTrack("$it", artist = "Artist $it") }
        val source = FakeAiLibrarySource(
            tracks = blanks + others,
            vocab = AiVocabulary(genres = listOf("Rock")),
            tags = mapOf(AiTagKind.Genre to "Rock" to blanks + others),
        )
        val (engine, _) = engine(
            source,
            handler = respondJson(chatBody(fastPlan(genres = listOf("Rock")))),
        )

        val completed = eventsOf(engine, fastRequestUnique()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        val ids = completed.result.trackIds()
        assertEquals(setOf("1", "2", "3", "4", "5", "6", "7"), ids.toSet(), "blank-artist tracks are never capped together")
        assertTrue(completed.result.planLog.none { it.contains("Unique artists: kept 1 track per artist") })
    }

    @Test
    fun uniqueArtistsStillRequiresMinimumFiveTracks() = runTest {
        val tracks = listOf(
            testTrack("1", artist = "A"),
            testTrack("2", artist = "A"),
            testTrack("3", artist = "A"),
            testTrack("4", artist = "A"),
            testTrack("5", artist = "A"),
            testTrack("6", artist = "B"),
        )
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            handler = respondJson(chatBody(selectionJson(listOf("1", "2", "3", "4", "5", "6")))),
        )

        val failed = eventsOf(engine, deepRequestUnique()).filterIsInstance<AiPlaylistEvent.Failed>().single()
        assertEquals(AiPlaylistError.Kind.TooFewTracks, failed.error.kind)
    }

    @Test
    fun deepResultHasNoAdjacentSameArtistTracksWhenFeasible() = runTest {
        val tracks = listOf(
            testTrack("1", artist = "A"),
            testTrack("2", artist = "A"),
            testTrack("3", artist = "B"),
            testTrack("4", artist = "B"),
            testTrack("5", artist = "C"),
            testTrack("6", artist = "D"),
        )
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            handler = respondJson(chatBody(selectionJson(listOf("1", "2", "3", "4", "5", "6")))),
        )

        val completed = eventsOf(engine, deepRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        val ids = completed.result.trackIds()
        assertEquals(listOf("1", "3", "2", "4", "5", "6"), ids)
        val keys = completed.result.tracks.map { artistKey(it) }
        keys.zipWithNext().forEach { (a, b) -> assertTrue(a != b, "no adjacent same-artist tracks expected") }
        assertTrue(completed.result.planLog.any { it.contains("Artist spread: 2 adjacent same-artist pairs before, 0 after") })
    }

    @Test
    fun curateUniqueArtistsBackfillsToTargetFromCandidates() = runTest {
        val tracks = (1..40).map { testTrack("t$it", artist = "Unique Artist $it") }
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            retriever = CandidateRetriever { _, _, _ -> CandidateSet(tracks) },
            handler = respondJson(chatBody(selectionJson(listOf("t1", "t2", "t3", "t4", "t5", "t6", "t7", "t8")))),
        )

        val completed = eventsOf(engine, curateRequestUnique()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        val ids = completed.result.trackIds()
        assertEquals(40, ids.size, "playlist must be backfilled to the target count")
        assertEquals(40, ids.toSet().size)
        assertEquals(40, completed.result.tracks.map { artistKey(it) }.toSet().size, "every track must have a distinct artist")
        assertEquals(0, ArtistSpread.adjacentSameArtistCount(completed.result.tracks, ::artistKey))
        assertTrue(completed.result.planLog.any { it.contains("Unique artists: backfilled 32 tracks from candidates") })
    }

    @Test
    fun curateWithoutUniqueArtistsDoesNotBackfill() = runTest {
        val tracks = (1..40).map { testTrack("t$it", artist = "Unique Artist $it") }
        val (engine, _) = engine(
            FakeAiLibrarySource(tracks),
            retriever = CandidateRetriever { _, _, _ -> CandidateSet(tracks) },
            handler = respondJson(chatBody(selectionJson(listOf("t1", "t2", "t3", "t4", "t5", "t6", "t7", "t8")))),
        )

        val completed = eventsOf(engine, curateRequest()).filterIsInstance<AiPlaylistEvent.Completed>().single()
        assertEquals(listOf("t1", "t2", "t3", "t4", "t5", "t6", "t7", "t8"), completed.result.trackIds())
        assertTrue(completed.result.planLog.none { it.contains("backfilled") })
    }

    @Test
    fun curateUniqueArtistsPromptAsksForExactCountWithDistinctArtists() = runTest {
        val tracks = (1..6).map { testTrack("$it") }
        val (engine, mockEngine) = engine(
            FakeAiLibrarySource(tracks),
            retriever = CandidateRetriever { _, _, _ -> CandidateSet(tracks) },
            handler = respondJson(chatBody(selectionJson(listOf("1", "2", "3", "4", "5", "6")))),
        )

        eventsOf(engine, curateRequestUnique())

        val user = messagesFromBody(mockEngine.requestHistory[0].bodyText()).first { it.first == "user" }.second
        assertTrue(user.contains("return exactly 40 tracks, each by a different artist"))
    }

    // ---------------------------------------------------------------- regenerate

    @Test
    fun regenerateMentionsPreviousPlaylistInUserMessage() = runTest {
        val tracks = (1..6).map { testTrack("$it") }
        val previous = AiPlaylistResult(
            title = "Old Mix",
            rationale = "",
            tracks = tracks.take(2),
            mode = AiPlaylistMode.Deep,
            planLog = emptyList(),
            usage = null,
            elapsedMs = 0,
            candidateCount = 6,
        )
        val (engine, mockEngine) = engine(FakeAiLibrarySource(tracks))

        eventsOf(engine, deepRequest(prompt = "make it faster", previous = previous))

        val user = messagesFromBody(mockEngine.requestHistory[0].bodyText()).first { it.first == "user" }.second
        assertTrue(user.contains("previous playlist 'Old Mix'"))
        assertTrue(user.contains("Modification request: make it faster"))
        assertTrue(user.contains("Title 1 - Artist 1"))
    }
}

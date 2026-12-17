package com.phoebe.app.ai.plex

import com.phoebe.app.ai.engine.AiTagKind
import com.phoebe.app.data.PlexClient
import com.phoebe.app.domain.MediaProviderType
import com.phoebe.app.domain.MusicLibrary
import com.phoebe.app.domain.PlexServer
import com.phoebe.app.domain.PlexSession
import com.phoebe.app.testing.testHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * T2d: [PlexAiLibrarySource] against a mock PMS - session gating, cache behaviour,
 * title-to-key tag mapping and nearest-track mapping.
 */
class PlexAiLibrarySourceTest {
    private val server = PlexServer("srv-1", "Plex", "https://plex.example.test:32400", owned = true)
    private val library = MusicLibrary("1", "Music")

    private fun signedIn(
        server: PlexServer = this.server,
        library: MusicLibrary = this.library,
    ): PlexSession = PlexSession(
        token = "user-token",
        selectedServer = server,
        selectedLibrary = library,
        providerType = MediaProviderType.Plex,
    )

    private fun trackJson(ratingKey: String, title: String, distance: String? = null): String {
        val distanceAttr = distance?.let { ", \"distance\": $it" }.orEmpty()
        return """
            {
              "ratingKey": "$ratingKey",
              "type": "track",
              "title": "$title",
              "grandparentTitle": "Artist One",
              "parentTitle": "Album One",
              "duration": 1000,
              "Media": [
                { "Part": [ { "key": "/library/parts/$ratingKey/file.mp3", "file": "$ratingKey.mp3" } ] }
              ]$distanceAttr
            }
        """.trimIndent()
    }

    private fun trackJsonByArtist(ratingKey: String, title: String, artist: String): String = """
        {
          "ratingKey": "$ratingKey",
          "type": "track",
          "title": "$title",
          "grandparentTitle": "$artist",
          "parentTitle": "Album One",
          "duration": 1000,
          "Media": [
            { "Part": [ { "key": "/library/parts/$ratingKey/file.mp3", "file": "$ratingKey.mp3" } ] }
          ]
        }
    """.trimIndent()

    private fun tracksResponse(vararg metadata: String, totalSize: Int = metadata.size): String = """
        {
          "MediaContainer": {
            "totalSize": $totalSize,
            "Metadata": [
              ${metadata.joinToString(",\n")}
            ]
          }
        }
    """.trimIndent()

    /** Tag directory entries as [title, key] pairs (same wire shape as PlexClientSonicApiTest). */
    private fun tagDirectoryJson(vararg tags: Pair<String, String>): String {
        val directories = tags.joinToString(",\n") { (title, key) ->
            """{ "key": "$key", "title": "$title" }"""
        }
        return """
            {
              "MediaContainer": {
                "Directory": [
                  $directories
                ]
              }
            }
        """.trimIndent()
    }

    private suspend fun MockRequestHandleScope.jsonRespond(content: String) = respond(
        content = content,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, "application/json"),
    )

    private fun plexClient(engine: MockEngine): PlexClient =
        PlexClient.withoutResolver(testHttpClient(engine))

    /** Tag vocabulary engine: serves the three kind endpoints, optionally failing given paths. */
    private fun vocabularyEngine(
        genres: List<Pair<String, String>> = listOf("Rock" to "/library/sections/1/genre/filter/rock"),
        moods: List<Pair<String, String>> = listOf("Energetic" to "/library/sections/1/mood/filter/energetic"),
        styles: List<Pair<String, String>> = listOf("Pop" to "/library/sections/1/style/filter/pop"),
        failPaths: Set<String> = emptySet(),
    ): MockEngine = MockEngine { request ->
        val path = request.url.encodedPath
        when {
            path in failPaths -> respond("", HttpStatusCode.InternalServerError)
            path == "/library/sections/1/genre" -> jsonRespond(tagDirectoryJson(*genres.toTypedArray()))
            path == "/library/sections/1/mood" -> jsonRespond(tagDirectoryJson(*moods.toTypedArray()))
            path == "/library/sections/1/style" -> jsonRespond(tagDirectoryJson(*styles.toTypedArray()))
            else -> jsonRespond("""{ "MediaContainer": { "Directory": [] } }""")
        }
    }

    @Test
    fun missingSessionThrowsAiLibraryUnavailable() = runTest {
        var requests = 0
        val engine = MockEngine { _ ->
            requests++
            respond("", HttpStatusCode.NotFound)
        }
        var session: PlexSession? = null
        val source = PlexAiLibrarySource(plexClient(engine), { session })

        val error = assertFailsWith<AiLibraryUnavailableException> { source.allTracks() }
        assertEquals(
            "AI playlists need a signed-in Plex server with a music library selected.",
            error.message,
        )
        assertFailsWith<AiLibraryUnavailableException> { source.vocabulary() }
        assertFailsWith<AiLibraryUnavailableException> { source.searchTracks("query") }
        assertFailsWith<AiLibraryUnavailableException> { source.nearest("t1") }
        assertFailsWith<AiLibraryUnavailableException> { source.tracksByTag(AiTagKind.Genre, "Rock") }
        assertNull(source.cachedTrackCount())
        assertEquals(0, requests, "no session must never reach the network")
    }

    @Test
    fun jellyfinSessionThrowsAiLibraryUnavailable() = runTest {
        var requests = 0
        val engine = MockEngine { _ ->
            requests++
            respond("", HttpStatusCode.NotFound)
        }
        val session = signedIn().copy(providerType = MediaProviderType.Jellyfin)
        val source = PlexAiLibrarySource(plexClient(engine), { session })

        assertFailsWith<AiLibraryUnavailableException> { source.allTracks() }
        assertEquals(0, requests)
    }

    @Test
    fun plexSessionWithoutLibraryThrowsAiLibraryUnavailable() = runTest {
        val engine = MockEngine { respond("", HttpStatusCode.NotFound) }
        val source = PlexAiLibrarySource(plexClient(engine), { signedIn().copy(selectedLibrary = null) })

        assertFailsWith<AiLibraryUnavailableException> { source.allTracks() }
    }

    @Test
    fun allTracksLoadsOnceThenServesFromCacheWithinTtl() = runTest {
        var requests = 0
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/library/sections/1/all") {
                requests++
                jsonRespond(tracksResponse(trackJson("1", "One"), trackJson("2", "Two")))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        var currentTime = 1_000L
        val source = PlexAiLibrarySource(
            plexClient(engine),
            { signedIn() },
            now = { currentTime },
        )

        assertNull(source.cachedTrackCount())
        val first = source.allTracks()
        assertEquals(listOf("1", "2"), first.map { it.id })
        assertEquals(2, source.cachedTrackCount())
        assertEquals(2, source.trackCount())

        currentTime += PlexAiLibrarySource.CacheTtlMillis - 1
        val second = source.allTracks()
        assertEquals(first, second)
        assertEquals(1, requests, "second call within the TTL must not hit the network")

        currentTime += 2
        source.allTracks()
        assertEquals(2, requests, "call after the 30-minute TTL must refetch")
    }

    @Test
    fun differentServerOrLibraryInvalidatesTheCache() = runTest {
        var requests = 0
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/all")) {
                requests++
                jsonRespond(tracksResponse(trackJson("1", "One")))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        var session = signedIn()
        val source = PlexAiLibrarySource(plexClient(engine), { session })

        source.allTracks()
        assertEquals(1, requests)
        session = signedIn(library = MusicLibrary("2", "Other"))
        source.allTracks()
        assertEquals(2, requests, "a different library must refetch")
        session = signedIn(server = server.copy(id = "srv-2"))
        source.allTracks()
        assertEquals(3, requests, "a different server must refetch")
    }

    @Test
    fun concurrentCallersShareOneInFlightLoad() = runTest {
        var requests = 0
        val gate = CompletableDeferred<Unit>()
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/library/sections/1/all") {
                requests++
                gate.await()
                jsonRespond(tracksResponse(trackJson("1", "One")))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val source = PlexAiLibrarySource(plexClient(engine), { signedIn() })

        val first = async { source.allTracks() }
        val second = async { source.allTracks() }
        gate.complete(Unit)

        assertEquals(first.await(), second.await())
        assertEquals(1, requests, "concurrent callers must share a single load")
    }

    @Test
    fun invalidateForcesRefetch() = runTest {
        var requests = 0
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/library/sections/1/all") {
                requests++
                jsonRespond(tracksResponse(trackJson("1", "One")))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val source = PlexAiLibrarySource(plexClient(engine), { signedIn() })

        source.allTracks()
        source.invalidate()
        assertNull(source.cachedTrackCount())
        source.allTracks()
        assertEquals(2, requests)
    }

    @Test
    fun vocabularyReturnsSortedDeduplicatedTitles() = runTest {
        val engine = vocabularyEngine(
            genres = listOf("zebra" to "z", "alpha" to "a", "Alpha" to "dup-key"),
        )
        val source = PlexAiLibrarySource(plexClient(engine), { signedIn() })

        val vocab = source.vocabulary()

        assertEquals(listOf("alpha", "zebra"), vocab.genres)
        assertEquals(listOf("Energetic"), vocab.moods)
        assertEquals(listOf("Pop"), vocab.styles)
    }

    @Test
    fun tracksByTagMapsTitleToKeyCaseInsensitively() = runTest {
        var capturedGenre: String? = null
        var capturedLimit: String? = null
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/library/sections/1/genre" -> jsonRespond(
                    tagDirectoryJson("Rock" to "/library/sections/1/genre/filter/rock"),
                )
                "/library/sections/1/mood",
                "/library/sections/1/style" -> jsonRespond(
                    tagDirectoryJson(),
                )
                "/library/sections/1/all" -> {
                    capturedGenre = request.url.parameters["genre"]
                    capturedLimit = request.url.parameters["X-Plex-Container-Size"]
                    jsonRespond(tracksResponse(trackJson("t5", "Rock Song")))
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val source = PlexAiLibrarySource(plexClient(engine), { signedIn() })

        val tracks = source.tracksByTag(AiTagKind.Genre, "  rOcK ", limit = 10)

        assertEquals(listOf("t5"), tracks.map { it.id })
        assertEquals(
            "/library/sections/1/genre/filter/rock",
            capturedGenre,
            "request must carry the tag key, not the title",
        )
        assertEquals("10", capturedLimit)
    }

    @Test
    fun genreTracksByTagUnionsTrackLevelWithArtistExpandedTracks() = runTest {
        var artistRequests = 0
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath == "/library/sections/1/genre" -> jsonRespond(
                    tagDirectoryJson("Jazz" to "jazz-key"),
                )
                request.url.encodedPath == "/library/sections/1/mood" ||
                    request.url.encodedPath == "/library/sections/1/style" -> jsonRespond(tagDirectoryJson())
                request.url.encodedPath == "/library/sections/1/all" -> when (request.url.parameters["type"]) {
                    "8" -> {
                        artistRequests++
                        jsonRespond(
                            """
                                {
                                  "MediaContainer": {
                                    "Metadata": [
                                      { "ratingKey": "a1", "type": "artist", "title": "Miles Davis" },
                                      { "ratingKey": "a2", "type": "artist", "title": "   " }
                                    ]
                                  }
                                }
                            """.trimIndent(),
                        )
                    }
                    else -> when (request.url.parameters["genre"]) {
                        "jazz-key" -> jsonRespond(tracksResponse(trackJsonByArtist("t1", "So What", "Miles Davis")))
                        else -> jsonRespond(
                            tracksResponse(
                                trackJsonByArtist("t1", "So What", "Miles Davis"),
                                trackJsonByArtist("t2", "Take Five", "Dave Brubeck"),
                                trackJsonByArtist("t3", "Unsquare Dance", "Miles Davis"),
                            ),
                        )
                    }
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val source = PlexAiLibrarySource(plexClient(engine), { signedIn() })

        val tracks = source.tracksByTag(AiTagKind.Genre, "jazz", limit = 200)

        assertEquals(listOf("t1", "t3"), tracks.map { it.id })
        assertEquals(1, artistRequests)
    }

    @Test
    fun moodTracksByTagStaysTrackLevelWithoutArtistExpansion() = runTest {
        var artistRequests = 0
        val engine = MockEngine { request ->
            when {
                request.url.encodedPath == "/library/sections/1/mood" -> jsonRespond(
                    tagDirectoryJson("Relaxed" to "relaxed-key"),
                )
                request.url.encodedPath == "/library/sections/1/genre" ||
                    request.url.encodedPath == "/library/sections/1/style" -> jsonRespond(tagDirectoryJson())
                request.url.encodedPath == "/library/sections/1/all" -> {
                    if (request.url.parameters["type"] == "8") {
                        artistRequests++
                        jsonRespond("""{ "MediaContainer": { "Metadata": [] } }""")
                    } else {
                        jsonRespond(tracksResponse(trackJsonByArtist("t1", "Calm Song", "Artist One")))
                    }
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val source = PlexAiLibrarySource(plexClient(engine), { signedIn() })

        val tracks = source.tracksByTag(AiTagKind.Mood, "Relaxed", limit = 200)

        assertEquals(listOf("t1"), tracks.map { it.id })
        assertEquals(0, artistRequests, "mood tags must not trigger an artist expansion request")
    }

    @Test
    fun tracksByTagWithUnknownValueReturnsEmptyWithoutTrackRequest() = runTest {
        var trackRequests = 0
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/library/sections/1/all") {
                trackRequests++
                jsonRespond(tracksResponse(trackJson("t5", "Rock Song")))
            } else {
                jsonRespond(tagDirectoryJson("Rock" to "/library/sections/1/genre/filter/rock"))
            }
        }
        val source = PlexAiLibrarySource(plexClient(engine), { signedIn() })

        val tracks = source.tracksByTag(AiTagKind.Genre, "Jazz")

        assertEquals(emptyList(), tracks)
        assertEquals(0, trackRequests, "unknown tag values must not trigger a track request")
    }

    @Test
    fun oneFailingTagKindStillReturnsTheOthers() = runTest {
        val engine = vocabularyEngine(failPaths = setOf("/library/sections/1/mood"))
        val source = PlexAiLibrarySource(plexClient(engine), { signedIn() })

        val vocab = source.vocabulary()

        assertEquals(listOf("Rock"), vocab.genres)
        assertEquals(emptyList(), vocab.moods)
        assertEquals(listOf("Pop"), vocab.styles)
    }

    @Test
    fun vocabularyIsCachedPerServerAndLibrary() = runTest {
        var vocabRequests = 0
        val engine = MockEngine { request ->
            if (request.url.encodedPath.endsWith("/genre") ||
                request.url.encodedPath.endsWith("/mood") ||
                request.url.encodedPath.endsWith("/style")
            ) {
                vocabRequests++
                val kind = request.url.encodedPath.substringAfterLast('/')
                jsonRespond(
                    tagDirectoryJson(
                        "Rock" to "/library/sections/1/$kind/filter/rock",
                    ),
                )
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        var currentTime = 0L
        var session = signedIn()
        val source = PlexAiLibrarySource(plexClient(engine), { session }, now = { currentTime })

        assertEquals(listOf("Rock"), source.vocabulary().genres)
        assertEquals(3, vocabRequests)
        assertEquals(listOf("Rock"), source.vocabulary().genres)
        assertEquals(3, vocabRequests, "second vocabulary call within the TTL must not refetch")

        currentTime += PlexAiLibrarySource.CacheTtlMillis + 1
        source.vocabulary()
        assertEquals(6, vocabRequests, "vocabulary must expire after the TTL")

        session = signedIn(library = MusicLibrary("2", "Other"))
        source.vocabulary()
        assertEquals(9, vocabRequests, "a different library must refetch the vocabulary")
    }

    @Test
    fun nearestMapsScoresAndDistances() = runTest {
        var capturedLimit: String? = null
        var capturedMaxDistance: String? = null
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/library/metadata/t1/nearest") {
                capturedLimit = request.url.parameters["limit"]
                capturedMaxDistance = request.url.parameters["maxDistance"]
                jsonRespond(
                    tracksResponse(
                        trackJson("t2", "Close", distance = "0.05"),
                        trackJson("t3", "Far", distance = "0.19"),
                        trackJson("t4", "No Distance"),
                    ),
                )
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val source = PlexAiLibrarySource(plexClient(engine), { signedIn() })

        val nearest = source.nearest("t1", limit = 7, maxDistance = 0.25)

        assertEquals("7", capturedLimit)
        assertEquals("0.25", capturedMaxDistance)
        assertEquals(listOf("t2", "t3", "t4"), nearest.map { it.track.id })
        assertEquals(listOf(0.05, 0.19, null), nearest.map { it.distance })
    }

    @Test
    fun searchTracksPassesQueryAndLimit() = runTest {
        var capturedQuery: String? = null
        var capturedLimit: String? = null
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/library/sections/1/search") {
                capturedQuery = request.url.parameters["query"]
                capturedLimit = request.url.parameters["limit"]
                jsonRespond(tracksResponse(trackJson("t9", "Hey Jude")))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val source = PlexAiLibrarySource(plexClient(engine), { signedIn() })

        val tracks = source.searchTracks("hey jude", limit = 5)

        assertEquals("hey jude", capturedQuery)
        assertEquals("5", capturedLimit)
        assertEquals(listOf("t9"), tracks.map { it.id })
    }
}
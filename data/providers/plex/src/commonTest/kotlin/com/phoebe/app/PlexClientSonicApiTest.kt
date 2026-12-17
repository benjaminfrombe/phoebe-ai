package com.phoebe.app

import com.phoebe.app.data.PlexArtistRef
import com.phoebe.app.data.PlexClient
import com.phoebe.app.data.PlexTagKind
import com.phoebe.app.domain.MusicLibrary
import com.phoebe.app.domain.PlexServer
import com.phoebe.app.testing.testHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * T3: Plex API additions for the AI playlist engine - sonic similarity (`/nearest`),
 * full-library track listing, track search, tag vocabulary, tracks-by-tag and playlist
 * deletion - verified against a mock PMS.
 */
class PlexClientSonicApiTest {
    private val server = PlexServer("server", "Plex", "https://plex.example:32400", owned = true)
    private val library = MusicLibrary("1", "Music")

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

    private fun containerResponse(metadata: List<String>): String = """
        {
          "MediaContainer": {
            "Metadata": [
              ${metadata.joinToString(",\n")}
            ]
          }
        }
    """.trimIndent()

    private fun plexClient(engine: MockEngine): PlexClient =
        PlexClient.withoutResolver(testHttpClient(engine))

    @Test
    fun fetchNearestTracksSendsLimitAndMaxDistanceAndParsesDistances() = runTest {
        var capturedPath = ""
        var capturedLimit: String? = null
        var capturedMaxDistance: String? = null
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/library/metadata/t1/nearest") {
                capturedPath = request.url.encodedPath
                capturedLimit = request.url.parameters["limit"]
                capturedMaxDistance = request.url.parameters["maxDistance"]
                respond(
                    content = containerResponse(
                        listOf(
                            trackJson("t2", "Closer Match", distance = "0.05"),
                            trackJson("t3", "Farther Match", distance = "0.19"),
                        ),
                    ),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val client = plexClient(engine)

        val nearest = client.fetchNearestTracks(server, "token", "t1", limit = 5, maxDistance = 0.25)

        assertEquals("/library/metadata/t1/nearest", capturedPath)
        assertEquals("5", capturedLimit)
        assertEquals("0.25", capturedMaxDistance)
        assertEquals(listOf("t2", "t3"), nearest.map { it.track.id })
        assertEquals(listOf("Closer Match", "Farther Match"), nearest.map { it.track.title })
        assertEquals(listOf(0.05, 0.19), nearest.map { it.distance })
        assertEquals("/library/parts/t2/file.mp3", nearest.first().track.streamUrl)
    }

    @Test
    fun fetchNearestTracksKeepsDistanceNullWhenAbsent() = runTest {
        val engine = MockEngine { request ->
            respond(
                content = containerResponse(listOf(trackJson("t2", "No Distance"))),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val client = plexClient(engine)

        val nearest = client.fetchNearestTracks(server, "token", "t1")

        assertEquals(1, nearest.size)
        assertNull(nearest.single().distance)
        assertEquals("t2", nearest.single().track.id)
    }

    @Test
    fun fetchAllLibraryTracksPagesUntilTotalSizeAndSortsByNumericRatingKey() = runTest {
        val capturedParams = mutableListOf<Pair<String?, String?>>()
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/library/sections/1/all") {
                val start: String? = request.url.parameters["X-Plex-Container-Start"]
                val size: String? = request.url.parameters["X-Plex-Container-Size"]
                capturedParams += start to size
                val metadata = when (start) {
                    "0" -> listOf(
                        trackJson("10", "Song Ten"),
                        trackJson("2", "Song Two"),
                    )
                    "2" -> listOf(
                        trackJson("7", "Song Seven"),
                        trackJson("abc", "Alpha Song"),
                    )
                    else -> emptyList()
                }
                respond(
                    content = """
                        {
                          "MediaContainer": {
                            "totalSize": 4,
                            "Metadata": [
                              ${metadata.joinToString(",\n")}
                            ]
                          }
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val client = plexClient(engine)

        val tracks = client.fetchAllLibraryTracks(server, library, "token", pageSize = 2)

        assertEquals(4, tracks.size)
        assertEquals(listOf("2", "7", "10", "abc"), tracks.map { it.id })
        assertEquals(
            listOf(
                "0" to "2",
                "2" to "2",
            ),
            capturedParams.toList(),
        )
    }

    @Test
    fun searchLibraryTracksEncodesQueryAndFiltersTracks() = runTest {
        var capturedQuery: String? = null
        var capturedType: String? = null
        var capturedLimit: String? = null
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/library/sections/1/search") {
                capturedQuery = request.url.parameters["query"]
                capturedType = request.url.parameters["type"]
                capturedLimit = request.url.parameters["limit"]
                respond(
                    content = containerResponse(
                        listOf(
                            trackJson("t9", "Hey Jude"),
                            """
                            {
                              "ratingKey": "a9",
                              "type": "album",
                              "title": "Some Album"
                            }
                            """.trimIndent(),
                        ),
                    ),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val client = plexClient(engine)

        val tracks = client.searchLibraryTracks(server, library, "token", "hey jude & more", limit = 5)

        assertEquals("hey jude & more", capturedQuery)
        assertEquals("10", capturedType)
        assertEquals("5", capturedLimit)
        assertEquals(listOf("t9"), tracks.map { it.id })
        assertEquals("Hey Jude", tracks.single().title)
    }

    @Test
    fun fetchLibraryTagValuesMapsDirectoryKeyAndTitle() = runTest {
        var capturedPath = ""
        var capturedType: String? = null
        val engine = MockEngine { request ->
            when (request.url.encodedPath) {
                "/library/sections/1/genre",
                "/library/sections/1/mood",
                "/library/sections/1/style"
                -> {
                    capturedPath = request.url.encodedPath
                    capturedType = request.url.parameters["type"]
                    val kindPath = request.url.encodedPath.substringAfterLast('/')
                    val tagTitle = when (kindPath) {
                        "genre" -> "Rock"
                        "mood" -> "Energetic"
                        else -> "Pop"
                    }
                    respond(
                        content = """
                            {
                              "MediaContainer": {
                                "Directory": [
                                  { "key": "/library/sections/1/$kindPath/filter/tag/rock", "title": "$tagTitle" }
                                ]
                              }
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
                else -> respond("", HttpStatusCode.NotFound)
            }
        }
        val client = plexClient(engine)

        val genres = client.fetchLibraryTagValues(server, library, "token", PlexTagKind.Genre)
        assertEquals("/library/sections/1/genre", capturedPath)
        assertEquals("10", capturedType)
        assertEquals("Rock", genres.single().title)
        assertEquals("/library/sections/1/genre/filter/tag/rock", genres.single().key)

        val moods = client.fetchLibraryTagValues(server, library, "token", PlexTagKind.Mood)
        assertEquals("/library/sections/1/mood", capturedPath)
        assertEquals("Energetic", moods.single().title)

        val styles = client.fetchLibraryTagValues(server, library, "token", PlexTagKind.Style)
        assertEquals("/library/sections/1/style", capturedPath)
        assertEquals("Pop", styles.single().title)
    }

    @Test
    fun fetchTracksByTagFiltersTracksWithTypeAndTagKey() = runTest {
        var capturedGenre: String? = null
        var capturedType: String? = null
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/library/sections/1/all") {
                capturedGenre = request.url.parameters["genre"]
                capturedType = request.url.parameters["type"]
                respond(
                    content = containerResponse(listOf(trackJson("t5", "Rock Song"))),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val client = plexClient(engine)

        val tracks = client.fetchTracksByTag(server, library, "token", PlexTagKind.Genre, tagKey = "rock", limit = 10)

        assertEquals("rock", capturedGenre)
        assertEquals("10", capturedType)
        assertEquals(listOf("t5"), tracks.map { it.id })
    }

    @Test
    fun fetchArtistsByTagRequestsArtistTypeWithTagKeyAndContainerSize() = runTest {
        var capturedType: String? = null
        var capturedGenre: String? = null
        var capturedSize: String? = null
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/library/sections/1/all") {
                capturedType = request.url.parameters["type"]
                capturedGenre = request.url.parameters["genre"]
                capturedSize = request.url.parameters["X-Plex-Container-Size"]
                respond(
                    content = """
                        {
                          "MediaContainer": {
                            "Metadata": [
                              { "ratingKey": "a1", "type": "artist", "title": "Miles Davis" },
                              { "ratingKey": "a2", "type": "artist", "title": "Dave Brubeck" },
                              ${trackJson("t5", "Track Not An Artist")}
                            ]
                          }
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val client = plexClient(engine)

        val artists = client.fetchArtistsByTag(server, library, "token", PlexTagKind.Genre, tagKey = "jazz", limit = 50)

        assertEquals("8", capturedType)
        assertEquals("jazz", capturedGenre)
        assertEquals("50", capturedSize)
        assertEquals(
            listOf(PlexArtistRef("a1", "Miles Davis"), PlexArtistRef("a2", "Dave Brubeck")),
            artists,
        )
    }

    @Test
    fun fetchArtistsByTagReturnsEmptyForBlankKeyOrNonPositiveLimit() = runTest {
        var requests = 0
        val engine = MockEngine { _ ->
            requests++
            respond("", HttpStatusCode.NotFound)
        }
        val client = plexClient(engine)

        assertEquals(emptyList(), client.fetchArtistsByTag(server, library, "token", PlexTagKind.Genre, " "))
        assertEquals(emptyList(), client.fetchArtistsByTag(server, library, "token", PlexTagKind.Genre, "jazz", limit = 0))
        assertEquals(0, requests)
    }

    @Test
    fun deletePlaylistSendsDeleteAndMapsNotFoundToFalse() = runTest {
        var capturedMethod: String? = null
        var capturedPath = ""
        val engine = MockEngine { request ->
            if (request.url.encodedPath == "/playlists/p1" && request.method == HttpMethod.Delete) {
                capturedMethod = request.method.value
                capturedPath = request.url.encodedPath
                respond("", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))
            } else if (request.url.encodedPath == "/playlists/p2" && request.method == HttpMethod.Delete) {
                respond("", HttpStatusCode.NotFound, headersOf(HttpHeaders.ContentType, "text/html"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val client = plexClient(engine)

        val deleted = client.deletePlaylist(server, "token", "p1")
        val missing = client.deletePlaylist(server, "token", "p2")

        assertEquals(HttpMethod.Delete.value, capturedMethod)
        assertEquals("/playlists/p1", capturedPath)
        assertEquals(true, deleted)
        assertEquals(false, missing)
    }
}

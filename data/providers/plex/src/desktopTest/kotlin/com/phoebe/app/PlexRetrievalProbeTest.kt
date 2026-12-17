package com.phoebe.app

import com.phoebe.app.data.PlexClient
import com.phoebe.app.data.PlexTagKind
import com.phoebe.app.domain.MusicLibrary
import com.phoebe.app.domain.PlexServer
import com.phoebe.app.platform.createPlatformHttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders

import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive

/**
 * Measurement probe against the REAL Plex server (env-driven, skipped without credentials).
 * Prints retrieval-parameter measurements; asserts only that calls succeed.
 */
class PlexRetrievalProbeTest {

    private data class RealPlex(
        val client: PlexClient,
        val server: PlexServer,
        val token: String,
        val library: MusicLibrary,
        val http: io.ktor.client.HttpClient,
    )

    private companion object {
        val env: RealPlex? by lazy {
            val url = System.getenv("PHOEBE_TEST_PLEX_URL")?.trim().orEmpty()
            val token = System.getenv("PHOEBE_TEST_PLEX_TOKEN")?.trim().orEmpty()
            val section = System.getenv("PHOEBE_TEST_PLEX_SECTION")?.trim().orEmpty()
            val machineId = System.getenv("PHOEBE_TEST_PLEX_MACHINE_ID")?.trim().orEmpty()
            if (url.isBlank() || token.isBlank() || section.isBlank()) {
                println("SKIPPED: PHOEBE_TEST_PLEX_* env vars not set")
                null
            } else {
                val server = PlexServer(
                    id = machineId.ifBlank { "phoebe-test-server" },
                    name = "phoebe-test",
                    uri = url,
                    owned = true,
                    connectionUris = listOf(url),
                    accessToken = token,
                )
                RealPlex(
                    client = PlexClient.withoutResolver(createPlatformHttpClient()),
                    server = server,
                    token = token,
                    library = MusicLibrary(key = section, title = "phoebe-test-library"),
                    http = createPlatformHttpClient(),
                )
            }
        }
    }

    private fun requireEnv(): RealPlex? =
        env ?: run {
            println("SKIPPED: PHOEBE_TEST_PLEX_* env vars not set")
            null
        }

    /** Raw authenticated GET against the server base; returns parsed JSON root. */
    private suspend fun RealPlex.rawGet(
        path: String,
        containerSizeZero: Boolean = false,
    ): kotlinx.serialization.json.JsonObject {
        val base = server.uri.trimEnd('/')
        val response = http.get("$base$path") {
            header("X-Plex-Token", token)
            header(HttpHeaders.Accept, "application/json")
            if (containerSizeZero) header("X-Plex-Container-Size", "0")
        }
        val body = response.bodyAsText()
        check(response.status.value in 200..299) { "Raw GET $path failed (${response.status.value}): ${body.take(200)}" }
        return Json.parseToJsonElement(body).let { it as kotlinx.serialization.json.JsonObject }
    }

    private fun kotlinx.serialization.json.JsonObject.containerInt(key: String): Long? =
        (this["MediaContainer"] as? kotlinx.serialization.json.JsonObject)
            ?.get(key)?.jsonPrimitive?.content?.toLongOrNull()

    private fun stats(distances: List<Double>): String {
        if (distances.isEmpty()) return "n/a"
        val sorted = distances.sorted()
        val median = if (sorted.size % 2 == 1) sorted[sorted.size / 2]
        else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2.0
        return "min=%.4f median=%.4f max=%.4f".format(sorted.first(), median, sorted.last())
    }

    @Test
    fun probeNearestDistribution() {
        val plex = requireEnv() ?: return
        runBlocking {
            val seeds = listOf(
                "Sexual Healing",
                "Juicy",
                "Take Five",
                "Windowlicker",
                "Eye of the Tiger",
            )
            for (query in seeds) {
                val seed = plex.client.searchLibraryTracks(plex.server, plex.library, plex.token, query)
                    .firstOrNull { it.title.contains(query, ignoreCase = true) }
                if (seed == null) {
                    println("NEAREST seed='$query' NOT FOUND, skipping")
                    continue
                }
                for (maxDistance in listOf(0.25, 0.4, 0.6, 0.8, 1.0)) {
                    val nearest = plex.client.fetchNearestTracks(
                        plex.server, plex.token, seed.id, limit = 50, maxDistance = maxDistance,
                    )
                    val distances = nearest.mapNotNull { it.distance }
                    println(
                        "NEAREST seed='$query' id=${seed.id} maxDistance=$maxDistance " +
                            "count=${nearest.size} ${stats(distances)}",
                    )
                }
                // Does the raw endpoint honour `limit` without maxDistance?
                val raw = plex.rawGet("/library/metadata/${seed.id}/nearest?limit=50")
                println(
                    "NEAREST_RAW seed='$query' limit=50 no-maxDistance size=${raw.containerInt("size")} " +
                        "totalSize=${raw.containerInt("totalSize")}",
                )
            }
        }
    }

    @Test
    fun probeTagFilteringLevels() {
        val plex = requireEnv() ?: return
        runBlocking {
            val section = plex.library.key
            val genres = plex.client.fetchLibraryTagValues(plex.server, plex.library, plex.token, PlexTagKind.Genre)
            val moods = plex.client.fetchLibraryTagValues(plex.server, plex.library, plex.token, PlexTagKind.Mood)

            val wantedMoods = listOf("Relaxed", "Mellow", "Energetic")
            val moodPicks = wantedMoods.mapNotNull { w -> moods.firstOrNull { it.title.equals(w, ignoreCase = true) } }
                .ifEmpty { moods.take(3) }
                .ifEmpty { moods }
            val picks: List<Pair<String, List<com.phoebe.app.data.PlexTagValue>>> =
                listOf("Genre" to genres.take(3), "Mood" to moodPicks)

            // Per-genre raw track/album/artist counts for the WHOLE vocabulary (cheap: 1 call each).
            for (g in genres) {
                val encTitle = java.net.URLEncoder.encode(g.title, "UTF-8")
                val t = plex.rawGet("/library/sections/$section/all?type=10&genre=$encTitle", containerSizeZero = true)
                val a = plex.rawGet("/library/sections/$section/all?type=9&genre=$encTitle", containerSizeZero = true)
                val r = plex.rawGet("/library/sections/$section/all?type=8&genre=$encTitle", containerSizeZero = true)
                println(
                    "GENRECOUNT '${g.title}' tracks=${t.containerInt("size") ?: t.containerInt("totalSize")} " +
                        "albums=${a.containerInt("size") ?: a.containerInt("totalSize")} " +
                        "artists=${r.containerInt("size") ?: r.containerInt("totalSize")}",
                )
            }

            for ((label, values) in picks) {
                for (tag in values) {
                    val kind = PlexTagKind.valueOf(label)
                    val tracks = plex.client.fetchTracksByTag(
                        plex.server, plex.library, plex.token, kind, tag.key, limit = 500,
                    )
                    val encTitle = java.net.URLEncoder.encode(tag.title, "UTF-8")
                    val encKey = java.net.URLEncoder.encode(tag.key, "UTF-8")
                    val albumsTitle = plex.rawGet(
                        "/library/sections/$section/all?type=9&${kind.path}=$encTitle", containerSizeZero = true,
                    )
                    val artistsTitle = plex.rawGet(
                        "/library/sections/$section/all?type=8&${kind.path}=$encTitle", containerSizeZero = true,
                    )
                    val albumsKey = plex.rawGet(
                        "/library/sections/$section/all?type=9&${kind.path}=$encKey", containerSizeZero = true,
                    )
                    val artistsKey = plex.rawGet(
                        "/library/sections/$section/all?type=8&${kind.path}=$encKey", containerSizeZero = true,
                    )
                    val tracksTitle = plex.rawGet(
                        "/library/sections/$section/all?type=10&${kind.path}=$encTitle", containerSizeZero = true,
                    )
                    println(
                        "TAGFILTER $label '${tag.title}' (key=${tag.key}) " +
                            "clientTracks=${tracks.size} " +
                            "rawTracks(title)=${tracksTitle.containerInt("size") ?: tracksTitle.containerInt("totalSize")} " +
                            "albums(title)=${albumsTitle.containerInt("size") ?: albumsTitle.containerInt("totalSize")} " +
                            "artists(title)=${artistsTitle.containerInt("size") ?: artistsTitle.containerInt("totalSize")} " +
                            "albums(key)=${albumsKey.containerInt("size") ?: albumsKey.containerInt("totalSize")} " +
                            "artists(key)=${artistsKey.containerInt("size") ?: artistsKey.containerInt("totalSize")}",
                    )
                }
            }
        }
    }

    @Test
    fun probeTagVocabularyDump() {
        val plex = requireEnv() ?: return
        runBlocking {
            val genres = plex.client.fetchLibraryTagValues(plex.server, plex.library, plex.token, PlexTagKind.Genre)
            val moods = plex.client.fetchLibraryTagValues(plex.server, plex.library, plex.token, PlexTagKind.Mood)
            println("GENRE_LIST (${genres.size}): ${genres.map { it.title }}")
            val moodTitles = moods.map { it.title }.sorted().take(80)
            println("MOOD_LIST_FIRST80 (${moods.size} total): $moodTitles")
        }
    }

    @Test
    fun probeTrackFieldCoverage() {
        val plex = requireEnv() ?: return
        runBlocking {
            val tracks = plex.client.fetchAllLibraryTracks(plex.server, plex.library, plex.token)
            val random = java.util.Random(42)
            val samples = List(5) { tracks[random.nextInt(tracks.size)] }
            for (t in samples) {
                println(
                    "TRACK '${t.title}' | artist=${t.artist} | album=${t.album} | year=${t.year} | " +
                        "genre=${t.genre} | mood=${t.mood} | style=${t.style}",
                )
            }
            fun count(selector: (com.phoebe.app.domain.Track) -> Any?): Int = tracks.count { selector(it) != null }
            println(
                "FIELD_COVERAGE total=${tracks.size} year=${count { it.year }} genre=${count { it.genre }} " +
                    "mood=${count { it.mood }} style=${count { it.style }}",
            )
        }
    }
}

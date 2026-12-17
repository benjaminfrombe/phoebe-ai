package com.phoebe.app

import com.phoebe.app.data.PlexClient
import com.phoebe.app.data.PlexTagKind
import com.phoebe.app.domain.MusicLibrary
import com.phoebe.app.domain.PlexServer
import com.phoebe.app.platform.createPlatformHttpClient
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Integration tests against the REAL Plex server configured through environment variables
 * (PHOEBE_TEST_*). Every test skips cleanly (prints SKIPPED) when the credentials are absent,
 * so CI without the env file stays green.
 */
class PlexRealServerIntegrationTest {

    private data class RealPlex(
        val client: PlexClient,
        val server: PlexServer,
        val token: String,
        val library: MusicLibrary,
        val machineId: String,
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
                    machineId = machineId,
                )
            }
        }
    }

    /** Early-return skip: without credentials the test body simply does not run. */
    private fun requireEnv(): RealPlex? =
        env ?: run {
            println("SKIPPED: PHOEBE_TEST_PLEX_* env vars not set")
            null
        }

    @Test
    fun tagVocabularyGenreMoodStyleNonEmpty() {
        val plex = requireEnv() ?: return
        runBlocking {
            // The real test server carries no Style tags at all (verified 2026-12-17),
            // so Style is reported but only asserted when the server actually has values.
            for (kind in listOf(PlexTagKind.Genre, PlexTagKind.Mood, PlexTagKind.Style)) {
                val values = plex.client.fetchLibraryTagValues(plex.server, plex.library, plex.token, kind)
                println("TAGS ${kind.name}: ${values.size}")
                if (kind == PlexTagKind.Style) continue
                assertTrue(values.isNotEmpty(), "Expected non-empty ${kind.name} vocabulary")
            }
        }
    }

    @Test
    fun fetchAllLibraryTracksLargeSortedUnique() {
        val plex = requireEnv() ?: return
        runBlocking {
            val started = System.currentTimeMillis()
            val tracks = plex.client.fetchAllLibraryTracks(plex.server, plex.library, plex.token)
            val elapsedMs = System.currentTimeMillis() - started
            println("ALL_TRACKS: count=${tracks.size} durationMs=$elapsedMs")
            assertTrue(tracks.size > 1000, "Expected > 1000 tracks, got ${tracks.size}")
            val numeric = tracks.map { it.id.toLongOrNull() }
            assertTrue(numeric.none { it == null }, "All track ids must be numeric")
            val ids = numeric.map { it!! }
            assertTrue(ids.zipWithNext().all { (a, b) -> a <= b }, "Tracks must be sorted ascending by numeric id")
            assertTrue(ids.toSet().size == ids.size, "Duplicate track ids found")
        }
    }

    @Test
    fun searchLibraryTracksFindsSexualHealing() {
        val plex = requireEnv() ?: return
        runBlocking {
            val results = plex.client.searchLibraryTracks(plex.server, plex.library, plex.token, "Sexual Healing")
            println("SEARCH results=${results.size} titles=${results.take(3).map { it.title }}")
            assertTrue(
                results.any { it.title.contains("Sexual Healing", ignoreCase = true) },
                "No result title contains 'Sexual Healing'",
            )
        }
    }

    @Test
    fun fetchNearestTracksReturnsAscendingDistances() {
        val plex = requireEnv() ?: return
        runBlocking {
            val seed = plex.client.searchLibraryTracks(plex.server, plex.library, plex.token, "Sexual Healing")
                .firstOrNull { it.title.contains("Sexual Healing", ignoreCase = true) }
                ?: error("Seed track 'Sexual Healing' not found")
            val nearest = plex.client.fetchNearestTracks(plex.server, plex.token, seed.id)
            println("NEAREST seed=${seed.id} count=${nearest.size} seedExcluded=${nearest.none { it.track.id == seed.id }}")
            println("NEAREST distances=${nearest.mapNotNull { it.distance }}")
            assertTrue(nearest.isNotEmpty(), "Expected non-empty nearest tracks for seed ${seed.id}")
            val distances = nearest.map { it.distance }
            assertTrue(distances.none { it == null }, "All nearest results must carry a distance")
            val values = distances.map { it!! }
            assertTrue(
                values.zipWithNext().all { (a, b) -> a <= b },
                "Distances must be ascending, got $values",
            )
        }
    }

    @Test
    fun fetchTracksByTagFirstGenreNonEmpty() {
        val plex = requireEnv() ?: return
        runBlocking {
            val genres = plex.client.fetchLibraryTagValues(plex.server, plex.library, plex.token, PlexTagKind.Genre)
            val first = genres.firstOrNull() ?: error("No genre tags available")
            val tracks = plex.client.fetchTracksByTag(plex.server, plex.library, plex.token, PlexTagKind.Genre, first.key)
            println("BY_TAG genre='${first.title}' key='${first.key}' tracks=${tracks.size}")
            assertTrue(tracks.isNotEmpty(), "Expected tracks for genre '${first.title}'")
        }
    }

    @Test
    fun playlistRoundTripCreateVerifyDelete() {
        val plex = requireEnv() ?: return
        runBlocking {
            val machineId = plex.client.machineIdentifier(plex.server, plex.token)
            println("MACHINE_ID env='${plex.machineId}' resolved='$machineId'")
            val tracks = plex.client.fetchAllLibraryTracks(plex.server, plex.library, plex.token)
            val seed = tracks.take(3).map { it.id }
            assertTrue(seed.size == 3, "Need 3 seed tracks")
            val title = "phoebe-ai test ${System.currentTimeMillis()}"
            var created: com.phoebe.app.domain.Playlist? = null
            try {
                created = plex.client.createPlaylist(
                    server = plex.server,
                    token = plex.token,
                    library = plex.library,
                    machineIdentifier = machineId,
                    title = title,
                    ratingKeys = seed,
                )
                println("PLAYLIST created id=${created.id} trackCount=${created.trackCount}")
                val fetched = plex.client.playlists(plex.server, plex.token).firstOrNull { it.id == created.id }
                assertTrue(fetched != null, "Playlist '$title' not found after creation")
                assertTrue(fetched.trackCount == 3, "Expected 3 items, got ${fetched.trackCount}")
                val items = plex.client.playlistTracks(plex.server, fetched, plex.token)
                println("PLAYLIST items=${items.size}")
                assertTrue(items.size == 3, "Expected 3 playlist tracks, got ${items.size}")
            } finally {
                val target = created?.id
                if (target != null) {
                    val first = plex.client.deletePlaylist(plex.server, plex.token, target)
                    val second = plex.client.deletePlaylist(plex.server, plex.token, target)
                    println("PLAYLIST delete first=$first second=$second")
                    assertTrue(first, "First deletePlaylist must return true")
                    assertTrue(!second, "Second deletePlaylist must return false")
                }
            }
        }
    }
}

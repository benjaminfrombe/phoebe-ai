package com.phoebe.app.ai.engine

import com.phoebe.app.domain.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ArtistSpreadTest {

    private fun track(id: String, artist: String): Track = testTrack(id, artist = artist)

    private fun artists(tracks: List<Track>): List<String> = tracks.map { it.artist }

    @Test
    fun alreadySpreadOrderIsUnchanged() {
        val input = listOf(
            track("1", "A"), track("2", "B"), track("3", "A"), track("4", "C"), track("5", "B"),
        )
        val spread = ArtistSpread.spreadArtists(input, ::artistKey)
        assertEquals(listOf("A", "B", "A", "C", "B"), artists(spread))
        assertEquals(0, ArtistSpread.adjacentSameArtistCount(spread, ::artistKey))
    }

    @Test
    fun clusteredOrderIsSpreadWithoutAdjacency() {
        val input = listOf(
            track("1", "A"), track("2", "A"), track("3", "B"), track("4", "B"), track("5", "C"),
        )
        val spread = ArtistSpread.spreadArtists(input, ::artistKey)
        assertEquals(0, ArtistSpread.adjacentSameArtistCount(spread, ::artistKey))
        assertEquals(setOf("1", "2", "3", "4", "5"), spread.map { it.id }.toSet(), "no track dropped or duplicated")
    }

    @Test
    fun heavyArtistIsPlacedFeasiblyWithZeroAdjacency() {
        val input = listOf(
            track("1", "A"), track("2", "A"), track("3", "A"), track("4", "A"),
            track("5", "B"), track("6", "C"), track("7", "D"),
        )
        val spread = ArtistSpread.spreadArtists(input, ::artistKey)
        assertEquals(0, ArtistSpread.adjacentSameArtistCount(spread, ::artistKey))
        assertEquals(7, spread.size)
    }

    @Test
    fun infeasibleDistributionKeepsAllTracksAndMinimizesAdjacency() {
        val input = listOf(
            track("1", "A"), track("2", "A"), track("3", "A"), track("4", "A"), track("5", "A"),
            track("6", "B"),
        )
        val spread = ArtistSpread.spreadArtists(input, ::artistKey)
        assertEquals(6, spread.size)
        assertEquals(setOf("1", "2", "3", "4", "5", "6"), spread.map { it.id }.toSet())
        // 5 A and 1 B: minimum possible adjacency is 5 - 1 - 1 = 3.
        assertEquals(3, ArtistSpread.adjacentSameArtistCount(spread, ::artistKey))
    }

    @Test
    fun emptyAndSingleTrackListsPassThrough() {
        assertEquals(emptyList(), ArtistSpread.spreadArtists(emptyList(), ::artistKey))
        val single = listOf(track("1", "A"))
        assertEquals(single, ArtistSpread.spreadArtists(single, ::artistKey))
        assertEquals(0, ArtistSpread.adjacentSameArtistCount(emptyList(), ::artistKey))
    }

    @Test
    fun spreadingIsDeterministic() {
        val input = listOf(
            track("1", "A"), track("2", "A"), track("3", "B"), track("4", "B"),
            track("5", "C"), track("6", "A"),
        )
        val first = ArtistSpread.spreadArtists(input, ::artistKey)
        val second = ArtistSpread.spreadArtists(input, ::artistKey)
        assertEquals(first.map { it.id }, second.map { it.id })
    }

    @Test
    fun adjacentSameArtistCountCountsConsecutivePairs() {
        val input = listOf(
            track("1", "A"), track("2", "A"), track("3", "B"), track("4", "B"), track("5", "A"),
        )
        assertEquals(2, ArtistSpread.adjacentSameArtistCount(input, ::artistKey))
    }

    @Test
    fun nonForcedStartDoesNotStrandHeavyArtist() {
        // Regression: with the old bound (c * 2 > R + 1) this placed B first and ended
        // with an adjacent A, A pair even though a zero-adjacency arrangement exists.
        val input = listOf(
            track("1", "B"), track("2", "C"), track("3", "A"), track("4", "A"), track("5", "A"),
        )
        val spread = ArtistSpread.spreadArtists(input, ::artistKey)
        assertEquals(0, ArtistSpread.adjacentSameArtistCount(spread, ::artistKey))
    }

    @Test
    fun twoAndTwoSpreadsWithoutAdjacency() {
        val input = listOf(
            track("1", "A"), track("2", "A"), track("3", "B"), track("4", "B"),
        )
        val spread = ArtistSpread.spreadArtists(input, ::artistKey)
        assertEquals(0, ArtistSpread.adjacentSameArtistCount(spread, ::artistKey))
    }

    @Test
    fun threeAndTwoAndOneSpreadsWithoutAdjacency() {
        val input = listOf(
            track("1", "A"), track("2", "B"), track("3", "B"), track("4", "B"),
            track("5", "C"), track("6", "C"),
        )
        val spread = ArtistSpread.spreadArtists(input, ::artistKey)
        assertEquals(0, ArtistSpread.adjacentSameArtistCount(spread, ::artistKey))
        assertEquals(6, spread.size)
    }

    @Test
    fun bruteForcePropertyOverSmallAlphabets() {
        val letters = listOf("A", "B", "C")
        var checked = 0
        for (length in 1..7) {
            val total = powerOf3(length)
            for (code in 0 until total) {
                var rest = code
                val artists = ArrayList<String>(length)
                repeat(length) {
                    artists += letters[rest % 3]
                    rest /= 3
                }
                val input = artists.mapIndexed { index, artist -> track("$artist$index", artist) }
                val spread = ArtistSpread.spreadArtists(input, ::artistKey)
                // Always a permutation of the input.
                assertEquals(
                    input.map { it.id }.sorted(),
                    spread.map { it.id }.sorted(),
                    "not a permutation for $artists",
                )
                // If a zero-adjacency arrangement exists, the result must have none.
                val counts = HashMap<String, Int>()
                artists.forEach { counts[it] = (counts[it] ?: 0) + 1 }
                val maxCount = counts.values.max()
                val feasible = maxCount * 2 <= length + 1
                if (feasible) {
                    assertEquals(
                        0,
                        ArtistSpread.adjacentSameArtistCount(spread, ::artistKey),
                        "adjacency for feasible input $artists, got ${spread.map { it.artist }}",
                    )
                }
                checked++
            }
        }
        assertTrue(checked > 3000)
    }

    @Test
    fun blankArtistKeysAreUniqueAndNeverAdjacent() {
        val blank1 = track("1", "")
        val blank2 = track("2", "")
        val a = track("3", "A")
        assertEquals(0, ArtistSpread.adjacentSameArtistCount(listOf(blank1, blank2), ::artistKey))
        val spread = ArtistSpread.spreadArtists(listOf(blank1, blank2, a), ::artistKey)
        assertEquals(setOf("1", "2", "3"), spread.map { it.id }.toSet())
        assertEquals(0, ArtistSpread.adjacentSameArtistCount(spread, ::artistKey))
    }

    private fun powerOf3(exponent: Int): Int {
        var result = 1
        repeat(exponent) { result *= 3 }
        return result
    }

    @Test
    fun artistKeyUsesPrimaryArtistSplitOnSemicolonAndNormalizesCaseAndWhitespace() {
        assertEquals("x", artistKey(track("1", "X; Y")))
        assertEquals("x", artistKey(track("2", "  X   ")))
        assertEquals("x", artistKey(track("3", "x")))
        assertEquals("earth, wind & fire", artistKey(track("4", "Earth, Wind & Fire")))
        assertEquals("a b", artistKey(track("5", "A  B")))
    }

    @Test
    fun artistKeyFallsBackToOtherArtistFieldsWhenArtistIsBlank() {
        assertEquals("album artist", artistKey(track("1", "").copy(albumArtist = "Album Artist")))
        assertEquals("composer", artistKey(track("2", "").copy(composer = "Composer")))
        assertEquals("sort name", artistKey(track("3", "").copy(artistSort = "Sort Name")))
        assertEquals("", artistKey(track("4", "")))
    }
}

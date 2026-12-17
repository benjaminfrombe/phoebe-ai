package com.phoebe.app.ai.engine

import com.phoebe.app.domain.Track

/**
 * Deterministic artist-spread post-processing for AI playlists.
 *
 * [spreadArtists] reorders a final track list so the same artist key is never on
 * consecutive positions when that is possible. It never drops or duplicates tracks
 * and keeps the input order as much as possible.
 */
object ArtistSpread {

    /**
     * Greedy spread: at each step let R be the remaining tracks and prev the artist key
     * of the last placed track. If some artist has remaining count c with c * 2 > R
     * (after placing a non-X track, the remaining R - 1 positions hold at most
     * floor(R / 2) X's without adjacency, so X must be placed now), place the earliest
     * remaining track of that artist, unless that artist is prev. Otherwise place the
     * earliest remaining track whose key differs from prev (blank keys never conflict
     * with prev); if only prev's artist remains, place the earliest remaining track.
     * Blank artist keys ("") count as unique artists: they are never forced and never
     * create adjacency.
     */
    fun spreadArtists(tracks: List<Track>, key: (Track) -> String): List<Track> {
        if (tracks.size < 3) return tracks.toList()
        val remaining = tracks.toMutableList()
        val output = ArrayList<Track>(tracks.size)
        var prev: String? = null
        while (remaining.isNotEmpty()) {
            val total = remaining.size
            val counts = HashMap<String, Int>()
            for (track in remaining) {
                val k = key(track)
                if (k.isEmpty()) continue
                counts[k] = (counts[k] ?: 0) + 1
            }
            // Tie-break on the key string so the choice is deterministic.
            val maxEntry = counts.entries.maxWith(compareBy({ it.value }, { it.key }))
            var index: Int
            if (maxEntry != null && maxEntry.value * 2 > total && maxEntry.key != prev) {
                index = remaining.indexOfFirst { key(it) == maxEntry.key }
            } else {
                index = remaining.indexOfFirst { key(it) != prev || key(it).isEmpty() }
                if (index < 0) index = 0
            }
            val track = remaining.removeAt(index)
            output += track
            prev = key(track)
        }
        return output
    }

    /** Number of adjacent positions holding tracks with the same non-blank artist key. */
    fun adjacentSameArtistCount(tracks: List<Track>, key: (Track) -> String): Int =
        tracks.zipWithNext().count { (a, b) ->
            val keyA = key(a)
            keyA.isNotEmpty() && keyA == key(b)
        }
}

/**
 * Stable artist identity for per-artist caps and spread checks: the primary artist
 * (artist, falling back to albumArtist/composer/artistSort when blank), split on ';'
 * (Plex joins multiple artists with "; "), first part, trimmed, lowercased and with
 * whitespace collapsed. Commas and ampersands are NOT separators (band names such as
 * "Earth, Wind & Fire" stay one artist).
 */
internal fun artistKey(track: Track): String {
    val primary = sequenceOf(track.artist, track.albumArtist, track.composer, track.artistSort)
        .firstOrNull { !it.isNullOrBlank() } ?: return ""
    return primary
        .split(';')
        .first()
        .trim()
        .lowercase()
        .replace(Regex("\\s+"), " ")
}

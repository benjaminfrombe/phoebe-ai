package com.phoebe.app.ai

import com.phoebe.app.domain.MediaProviderType
import com.phoebe.app.domain.Track
import com.phoebe.app.domain.canAddToPlexPlaylist
import com.phoebe.app.domain.catalogPrefix
import com.phoebe.app.domain.toCatalogIdentity
import com.phoebe.app.sources.CatalogMerge
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The AI engine returns tracks with bare Plex ratingKeys, while the merged catalog and the
 * playlist mutation paths (canAddToPlexPlaylist, CatalogRepository.createPlaylist) work on the
 * prefixed identity form. AppState maps result tracks with [Track.toCatalogIdentity] at the
 * app boundary; these tests pin that mapping.
 */
class AiTrackCatalogIdentityTest {

    private fun track(id: String, parentAlbumId: String? = "album-1") = Track(
        id = id,
        title = "Title",
        artist = "Artist",
        album = "Album",
        durationMs = 180_000L,
        streamUrl = "https://stream.example/$id",
        downloadUrl = "",
        thumbUrl = "",
        parentAlbumId = parentAlbumId,
    )

    private val plexPrefix = MediaProviderType.Plex.catalogPrefix

    @Test
    fun bareIdsGetPrefixedIdAndParentAlbumId() {
        val mapped = track("46171", parentAlbumId = "12345").toCatalogIdentity(plexPrefix)

        assertEquals("plex:46171", mapped.id)
        assertEquals("plex:12345", mapped.parentAlbumId)
    }

    @Test
    fun alreadyPrefixedTrackPassesThroughUnchanged() {
        val original = track("plex:46171", parentAlbumId = "plex:12345")

        val mapped = original.toCatalogIdentity(plexPrefix)

        assertEquals(original, mapped)
    }

    @Test
    fun mixedPrefixesAreNormalizedPerField() {
        val mapped = track("plex:46171", parentAlbumId = "12345").toCatalogIdentity(plexPrefix)

        assertEquals("plex:46171", mapped.id)
        assertEquals("plex:12345", mapped.parentAlbumId)
    }

    @Test
    fun nullParentAlbumIdStaysNull() {
        val mapped = track("46171", parentAlbumId = null).toCatalogIdentity(plexPrefix)

        assertEquals("plex:46171", mapped.id)
        assertNull(mapped.parentAlbumId)
    }

    @Test
    fun mappedTrackIsPlexPlaylistEligibleAndStripsBackToBareRatingKey() {
        val aiResultTrack = track("46171", parentAlbumId = "12345")

        val catalogTrack = aiResultTrack.toCatalogIdentity(plexPrefix)

        // PlaylistService.createPlaylist gates on this; bare ids made the save fail with
        // "Sign in to your provider, or add a local music folder to use playlists."
        assertTrue(catalogTrack.canAddToPlexPlaylist())

        // CatalogRepository strips the prefix again before calling PlexClient.
        assertEquals("46171", CatalogMerge.stripPlexId(catalogTrack.id))
    }
}

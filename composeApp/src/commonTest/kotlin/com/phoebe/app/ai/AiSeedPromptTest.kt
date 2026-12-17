package com.phoebe.app.ai

import com.phoebe.app.domain.Track
import kotlin.test.Test
import kotlin.test.assertEquals

class AiSeedPromptTest {

    private fun track(
        title: String,
        artist: String,
        albumArtist: String? = null,
    ) = Track(
        id = "t1",
        title = title,
        artist = artist,
        album = "Album",
        durationMs = 180_000L,
        streamUrl = "https://stream/t1",
        downloadUrl = "https://download/t1",
        albumArtist = albumArtist,
    )

    @Test
    fun buildsPromptWithTitleAndArtist() {
        assertEquals("more songs like 'Nightcall' by Kavinsky", aiSeedPrompt("Nightcall", "Kavinsky"))
    }

    @Test
    fun blankArtistOmitsByClause() {
        assertEquals("more songs like 'Nightcall'", aiSeedPrompt("Nightcall", ""))
        assertEquals("more songs like 'Nightcall'", aiSeedPrompt("Nightcall", "   "))
    }

    @Test
    fun trimsTitleAndArtist() {
        assertEquals(
            "more songs like 'Nightcall' by Kavinsky",
            aiSeedPrompt("  Nightcall  ", "  Kavinsky  "),
        )
    }

    @Test
    fun trackUsesPrimaryArtist() {
        assertEquals(
            "more songs like 'Nightcall' by Kavinsky",
            aiSeedPrompt(track("Nightcall", "Kavinsky", albumArtist = "Other")),
        )
    }

    @Test
    fun trackFallsBackToAlbumArtistWhenArtistBlank() {
        assertEquals(
            "more songs like 'Nightcall' by Album Artist",
            aiSeedPrompt(track("Nightcall", "", albumArtist = "Album Artist")),
        )
        assertEquals(
            "more songs like 'Nightcall' by Album Artist",
            aiSeedPrompt(track("Nightcall", "   ", albumArtist = "Album Artist")),
        )
    }

    @Test
    fun trackWithoutAnyArtistOmitsByClause() {
        assertEquals("more songs like 'Nightcall'", aiSeedPrompt(track("Nightcall", "", albumArtist = null)))
    }
}

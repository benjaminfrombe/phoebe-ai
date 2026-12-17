package com.phoebe.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.phoebe.app.domain.Track
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The "Create AI playlist based on this song" item in TrackActionMenu: only rendered when
 * LocalAiPlaylistSeedActions carries a non-null onCreateFromTrack (the AI feature flag is on),
 * and clicking it hands the track to the callback.
 */
class TrackActionMenuAiSeedDesktopTest {

    private val track = Track(
        id = "track-1",
        title = "Nightcall",
        artist = "Kavinsky",
        album = "OutRun",
        durationMs = 258_000L,
        streamUrl = "https://stream/track-1",
        downloadUrl = "https://download/track-1",
    )

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun aiSeedItemAbsentWhenNoSeedActionProvided() = runDesktopComposeUiTest(width = 430, height = 600) {
        setContent {
            PhoebeTheme {
                Box(Modifier.size(430.dp, 600.dp)) {
                    TrackActionMenu(
                        expanded = true,
                        onDismiss = {},
                        onAddToUpNext = {},
                        onDownload = null,
                        track = track,
                    )
                }
            }
        }

        waitForIdle()
        assertTrue(
            onAllNodesWithText("Add to Up Next").fetchSemanticsNodes().isNotEmpty(),
            "Baseline menu items must still render.",
        )
        assertTrue(
            onAllNodesWithText("Create AI playlist based on this song").fetchSemanticsNodes().isEmpty(),
            "AI seed item must be absent when LocalAiPlaylistSeedActions has no action.",
        )
    }

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun aiSeedItemShownAndInvokesCallbackWithTrack() = runDesktopComposeUiTest(width = 430, height = 600) {
        var seededTrack: Track? = null
        var dismissed = false

        setContent {
            PhoebeTheme {
                CompositionLocalProvider(
                    LocalAiPlaylistSeedActions provides AiPlaylistSeedActions(
                        onCreateFromTrack = { seededTrack = it },
                    ),
                ) {
                    Box(Modifier.size(430.dp, 600.dp)) {
                        TrackActionMenu(
                            expanded = true,
                            onDismiss = { dismissed = true },
                            onAddToUpNext = {},
                            onDownload = null,
                            track = track,
                        )
                    }
                }
            }
        }

        waitForIdle()
        onNodeWithText("Create AI playlist based on this song").assertExists().performClick()
        waitForIdle()

        assertEquals(track.id, seededTrack?.id)
        assertEquals(true, dismissed)
    }

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun aiSeedItemNotShownForNullTrack() = runDesktopComposeUiTest(width = 430, height = 600) {
        var seededTrack: Track? = null

        setContent {
            PhoebeTheme {
                CompositionLocalProvider(
                    LocalAiPlaylistSeedActions provides AiPlaylistSeedActions(
                        onCreateFromTrack = { seededTrack = it },
                    ),
                ) {
                    Box(Modifier.size(430.dp, 600.dp)) {
                        TrackActionMenu(
                            expanded = true,
                            onDismiss = {},
                            onAddToUpNext = {},
                            onDownload = null,
                            track = null,
                        )
                    }
                }
            }
        }

        waitForIdle()
        assertTrue(
            onAllNodesWithText("Create AI playlist based on this song").fetchSemanticsNodes().isEmpty(),
        )
        assertNull(seededTrack)
    }
}

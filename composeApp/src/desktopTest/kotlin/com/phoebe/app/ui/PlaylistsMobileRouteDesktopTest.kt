package com.phoebe.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.phoebe.app.domain.CatalogSnapshot
import com.phoebe.app.feature.library.PlaylistsMobileRoute
import com.phoebe.app.feature.library.PlaylistsRouteActions
import com.phoebe.app.feature.library.PlaylistsRouteState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Playlists page create rows: "Create Playlist", the gated "Create AI Playlist"
 * row and "Create Smart Playlist", in that order. The AI row only renders when the
 * AI Playlists feature flag is on, so default screenshots keep the old UI.
 */
class PlaylistsMobileRouteDesktopTest {

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun aiPlaylistCreateRowAbsentWhenFeatureDisabled() = runDesktopComposeUiTest(width = 430, height = 932) {
        setContent {
            PhoebeTheme {
                CompositionLocalProvider(
                    LocalPlaylistActions provides PlaylistActions(
                        playlists = emptyList(),
                        playlistsEnabled = true,
                    ),
                ) {
                    Box(Modifier.size(430.dp, 932.dp)) {
                        PlaylistsMobileRoute(
                            state = PlaylistsRouteState(
                                catalog = CatalogSnapshot(),
                                catalogRefreshing = false,
                                searchQuery = "",
                            ),
                            actions = PlaylistsRouteActions(
                                onSearchQuery = {},
                                onPlaylist = {},
                            ),
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }

        waitForIdle()
        assertTrue(
            onAllNodesWithText("Create Playlist").fetchSemanticsNodes().isNotEmpty(),
            "Create Playlist row must render as before.",
        )
        assertTrue(
            onAllNodesWithText("Create Smart Playlist").fetchSemanticsNodes().isNotEmpty(),
            "Create Smart Playlist row must render as before.",
        )
        assertTrue(
            onAllNodesWithText("Create AI Playlist").fetchSemanticsNodes().isEmpty(),
            "Create AI Playlist row must be absent when aiPlaylistsEnabled is false.",
        )
    }

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun aiPlaylistCreateRowShownBetweenCreateRowsWhenEnabled() = runDesktopComposeUiTest(width = 430, height = 932) {
        setContent {
            PhoebeTheme {
                CompositionLocalProvider(
                    LocalPlaylistActions provides PlaylistActions(
                        playlists = emptyList(),
                        playlistsEnabled = true,
                    ),
                ) {
                    Box(Modifier.size(430.dp, 932.dp)) {
                        PlaylistsMobileRoute(
                            state = PlaylistsRouteState(
                                catalog = CatalogSnapshot(),
                                catalogRefreshing = false,
                                searchQuery = "",
                                aiPlaylistsEnabled = true,
                            ),
                            actions = PlaylistsRouteActions(
                                onSearchQuery = {},
                                onPlaylist = {},
                            ),
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }

        waitForIdle()
        assertTrue(
            onAllNodesWithText("Create Playlist").fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            onAllNodesWithText("Create AI Playlist").fetchSemanticsNodes().isNotEmpty(),
            "Create AI Playlist row must render when aiPlaylistsEnabled is true.",
        )
        assertTrue(
            onAllNodesWithText("Create Smart Playlist").fetchSemanticsNodes().isNotEmpty(),
        )

        val createTop = onNodeWithText("Create Playlist").getUnclippedBoundsInRoot().top
        val aiTop = onNodeWithText("Create AI Playlist").getUnclippedBoundsInRoot().top
        val smartTop = onNodeWithText("Create Smart Playlist").getUnclippedBoundsInRoot().top
        assertTrue(
            createTop < aiTop && aiTop < smartTop,
            "Create AI Playlist must sit between Create Playlist (top=$createTop) and " +
                "Create Smart Playlist (top=$smartTop), got top=$aiTop.",
        )
    }

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun aiPlaylistCreateRowClickInvokesCallback() = runDesktopComposeUiTest(width = 430, height = 932) {
        var createAiClicks = 0
        setContent {
            PhoebeTheme {
                CompositionLocalProvider(
                    LocalPlaylistActions provides PlaylistActions(
                        playlists = emptyList(),
                        playlistsEnabled = true,
                    ),
                ) {
                    Box(Modifier.size(430.dp, 932.dp)) {
                        PlaylistsMobileRoute(
                            state = PlaylistsRouteState(
                                catalog = CatalogSnapshot(),
                                catalogRefreshing = false,
                                searchQuery = "",
                                aiPlaylistsEnabled = true,
                            ),
                            actions = PlaylistsRouteActions(
                                onSearchQuery = {},
                                onPlaylist = {},
                                onCreateAiPlaylist = { createAiClicks += 1 },
                            ),
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }

        waitForIdle()
        onNodeWithText("Create AI Playlist").performClick()
        waitForIdle()
        assertEquals(
            1,
            createAiClicks,
            "Tapping Create AI Playlist must invoke onCreateAiPlaylist exactly once.",
        )
    }
}
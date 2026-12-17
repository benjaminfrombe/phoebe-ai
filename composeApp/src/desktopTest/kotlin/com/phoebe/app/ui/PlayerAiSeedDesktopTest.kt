package com.phoebe.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import com.phoebe.app.domain.RepeatMode
import com.phoebe.app.domain.Track
import com.phoebe.app.feature.playback.DesktopTransport
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The "Create AI playlist based on this song" button in the desktop player transport:
 * hidden unless the AI Playlists feature is enabled (non-null seed action) and a
 * non-radio track is playing, so default screenshots stay unchanged.
 */
class PlayerAiSeedDesktopTest {

    private var seeded: Track? = null

    private val track = Track(
        id = "track-1",
        title = "Nightcall",
        artist = "Kavinsky",
        album = "OutRun",
        durationMs = 258_000L,
        streamUrl = "https://stream/track-1",
        downloadUrl = "https://download/track-1",
    )

    private val radioTrack = track.copy(id = "radio:station-1")

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    private fun runTransportTest(
        track: Track?,
        provideSeedAction: Boolean,
        assertions: suspend androidx.compose.ui.test.DesktopComposeUiTest.() -> Unit = {},
    ) = runDesktopComposeUiTest(width = 1120, height = 160) {
        val seedAction: ((Track) -> Unit)? = if (provideSeedAction) {
            { seeded = it }
        } else {
            null
        }
        setContent {
            PhoebeTheme {
                CompositionLocalProvider(
                    LocalAiPlaylistSeedActions provides AiPlaylistSeedActions(
                        onCreateFromTrack = seedAction,
                    ),
                ) {
                    Box(Modifier.size(1120.dp, 160.dp)) {
                        DesktopTransport(
                            track = track,
                            isPlaying = true,
                            positionMs = 0L,
                            bufferedPositionMs = 0L,
                            shuffle = false,
                            repeat = RepeatMode.Off,
                            volume = 0.7f,
                            compact = false,
                            upNextVisible = false,
                            upNextToggleEnabled = true,
                            onToggle = {},
                            onPrevious = {},
                            onNext = {},
                            onShuffle = {},
                            onRepeat = {},
                            onVolume = {},
                            onSeek = {},
                            onLyrics = {},
                            onUltimateGuitar = {},
                            onToggleUpNext = {},
                            onCast = {},
                        )
                    }
                }
            }
        }
        assertions()
    }

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun aiSeedButtonAbsentWhenFeatureDisabled() = runTransportTest(
        track = track,
        provideSeedAction = false,
    ) {
        waitForIdle()
        onAllNodesWithContentDescription("Create AI playlist based on this song")
            .assertCountEquals(0)
    }

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun aiSeedButtonAbsentForRadioTrack() = runTransportTest(
        track = radioTrack,
        provideSeedAction = true,
    ) {
        waitForIdle()
        onAllNodesWithContentDescription("Create AI playlist based on this song")
            .assertCountEquals(0)
    }

    @OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun aiSeedButtonShownForNonRadioTrackAndInvokesCallback() = runTransportTest(
        track = track,
        provideSeedAction = true,
    ) {
        waitForIdle()
        onAllNodesWithContentDescription("Create AI playlist based on this song")
            .assertCountEquals(1)

        onNodeWithTag("player-ai-seed").performClick()
        waitForIdle()

        assertEquals(track.id, seeded?.id)
    }
}

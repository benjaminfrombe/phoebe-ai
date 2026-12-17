package com.phoebe.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.phoebe.app.AppState
import com.phoebe.app.feature.aiplaylists.AiPlaylistsActions
import com.phoebe.app.feature.aiplaylists.AiPlaylistsScreen

@Composable
fun AiPlaylistsRoute(
    appState: AppState,
    onBack: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    bottomContentPadding: Dp = 0.dp,
) {
    val state by appState.aiPlaylists.state.collectAsState()
    val controller = appState.aiPlaylists
    AiPlaylistsScreen(
        state = state,
        actions = AiPlaylistsActions(
            onPromptChange = controller::onPromptChange,
            onModeChange = controller::onModeChange,
            onUniqueArtistsChange = controller::onUniqueArtistsChange,
            onGenerate = controller::generate,
            onCancel = controller::cancel,
            onRegenerate = controller::regenerate,
            onRemoveTrack = controller::removeTrack,
            onPlay = controller::play,
            onSaveToPlex = controller::saveToPlex,
            onBack = onBack,
            onOpenSettings = onOpenSettings,
        ),
        modifier = modifier,
        bottomContentPadding = bottomContentPadding,
    )
}

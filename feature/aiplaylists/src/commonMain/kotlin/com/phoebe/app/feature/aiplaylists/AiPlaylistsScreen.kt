package com.phoebe.app.feature.aiplaylists

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoebe.app.domain.AiPlaylistMode
import com.phoebe.app.ui.PhoebeIcon
import com.phoebe.app.ui.PhoebeIconView
import com.phoebe.app.ui.PhoebeUi
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.time.Clock

private val MaxContentWidth = 900.dp

/** Mobile compact breakpoint, mirrors MixBuilderRoutes. */
private val MobileCompactBreakpoint = 820.dp

@Composable
fun AiPlaylistsScreen(
    state: AiPlaylistsUiState,
    actions: AiPlaylistsActions,
    modifier: Modifier = Modifier,
    bottomContentPadding: Dp = 0.dp,
) {
    val focusManager = LocalFocusManager.current
    BoxWithConstraints(modifier.fillMaxSize()) {
        val compact = maxWidth < MobileCompactBreakpoint
        val contentPadding = if (compact) {
            PaddingValues(
                top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 10.dp,
                bottom = bottomContentPadding + 18.dp,
            )
        } else {
            PaddingValues(0.dp)
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                // Tap anywhere outside the prompt field dismisses the keyboard (iOS keeps
                // the keyboard open otherwise; clickable children consume their own taps).
                .pointerInput(Unit) { detectTapGestures { focusManager.clearFocus() } },
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(contentPadding)
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center,
            ) {
            Column(
                Modifier
                    .widthIn(max = MaxContentWidth)
                    .fillMaxWidth(),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 18.dp, bottom = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(PhoebeUi.shapes.controlRadius))
                            .background(PhoebeUi.subtleFill)
                            .phoebeClick(onClick = actions.onBack),
                        contentAlignment = Alignment.Center,
                    ) {
                        PhoebeIconView(PhoebeIcon.Back, tint = PhoebeUi.secondaryText, modifier = Modifier.size(18.dp))
                    }
                    Text(
                        "AI Playlists",
                        color = PhoebeUi.primaryText,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.weight(1f),
                    )
                }
                val phaseTag = when (state.phase) {
                    is AiPlaylistsPhase.Failed -> "ai-phase-failed"
                    is AiPlaylistsPhase.Generating -> "ai-phase-generating"
                    AiPlaylistsPhase.Idle -> "ai-phase-idle"
                    is AiPlaylistsPhase.Ready -> "ai-phase-ready"
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .testTag(phaseTag),
                ) {
                    when (val phase = state.phase) {
                        AiPlaylistsPhase.Idle -> IdlePhase(state, actions)
                        is AiPlaylistsPhase.Generating -> GeneratingPhase(phase, actions)
                        is AiPlaylistsPhase.Ready -> ReadyPhase(state, phase, actions)
                        is AiPlaylistsPhase.Failed -> FailedPhase(state, phase, actions)
                    }
                }
                Spacer(Modifier.height(32.dp))
            }
        }
        }
    }
}

@Composable
private fun IdlePhase(state: AiPlaylistsUiState, actions: AiPlaylistsActions) {
    if (!state.enabled) {
        PhaseCard {
            Text(
                "AI playlists are turned off",
                color = PhoebeUi.primaryText,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "Generate playlists from a natural language prompt with an LLM and your library's sonic analysis. " +
                    "Enable AI playlists in Settings to get started.",
                color = PhoebeUi.secondaryText,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(14.dp))
            AccentButton("Open settings", onClick = actions.onOpenSettings)
        }
    } else if (!state.configured) {
        PhaseCard {
            Text(
                "Set up an LLM endpoint in Settings",
                color = PhoebeUi.primaryText,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "AI playlists need an OpenAI-compatible endpoint, a model and an API key before they can generate anything.",
                color = PhoebeUi.secondaryText,
                fontSize = 13.sp,
            )
            Spacer(Modifier.height(14.dp))
            AccentButton("Open settings", onClick = actions.onOpenSettings)
        }
    } else {
        PromptComposer(state, actions, generateLabel = "Generate", showHint = false)
    }
}

@Composable
private fun GeneratingPhase(phase: AiPlaylistsPhase.Generating, actions: AiPlaylistsActions) {
    var nowMs by remember { mutableStateOf(Clock.System.now().toEpochMilliseconds()) }
    LaunchedEffect(phase.startedAtMs) {
        while (isActive) {
            nowMs = Clock.System.now().toEpochMilliseconds()
            delay(1_000)
        }
    }
    val elapsedSeconds = ((nowMs - phase.startedAtMs).coerceAtLeast(0L)) / 1000
    PhaseCard {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CircularProgressIndicator(
                color = PhoebeUi.accentLight,
                strokeWidth = 3.dp,
                modifier = Modifier.size(22.dp),
            )
            Column {
                Text(
                    "Building your playlist...",
                    color = PhoebeUi.primaryText,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "${elapsedSeconds}s elapsed, this can take up to 3 minutes",
                    color = PhoebeUi.secondaryText,
                    fontSize = 12.sp,
                )
            }
        }
        Spacer(Modifier.height(14.dp))
        LogLines(phase.logLines, modifier = Modifier.heightIn(max = 220.dp))
        if (phase.streamedText.isNotBlank()) {
            StreamedTextPanel(phase.streamedText)
        }
        Spacer(Modifier.height(14.dp))
        TextButton(onClick = actions.onCancel) {
            Text("Cancel", color = PhoebeUi.accentLight, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun ReadyPhase(
    state: AiPlaylistsUiState,
    phase: AiPlaylistsPhase.Ready,
    actions: AiPlaylistsActions,
) {
    var titleDraft by remember(phase.title) { mutableStateOf(phase.title) }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        PromptComposer(
            state = state,
            actions = actions,
            generateLabel = "Regenerate",
            showHint = true,
        )
        PhaseCard {
            Text(
                "Playlist title",
                color = PhoebeUi.primaryText,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
            )
            Spacer(Modifier.height(6.dp))
            AiPlaylistTitleField(
                value = titleDraft,
                onValueChange = { titleDraft = it },
            )
            if (phase.rationale.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    phase.rationale,
                    color = PhoebeUi.secondaryText,
                    fontSize = 13.sp,
                )
            }
            Spacer(Modifier.height(10.dp))
            val info = buildString {
                append("${phase.tracks.size} tracks")
                append(" - ")
                append(formatTotalDuration(phase.totalDurationMs))
                append(" - ")
                append(phase.mode.name)
                append(" - ")
                append(phase.modelLabel)
                append(" - ")
                append("${phase.elapsedMs / 1000}s")
            }
            Text(info, color = PhoebeUi.mutedText, fontSize = 12.sp)
            if (phase.droppedCount > 0) {
                Text(
                    "${phase.droppedCount} invalid suggestions removed",
                    color = PhoebeUi.mutedText,
                    fontSize = 12.sp,
                )
            }
            Spacer(Modifier.height(12.dp))
            Column(
                Modifier
                    .fillMaxWidth()
                    .testTag("ai-tracks"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                phase.tracks.forEach { track ->
                    AiTrackRow(track = track, onRemove = { actions.onRemoveTrack(track.id) })
                }
            }
            if (phase.planLog.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                CollapsibleSection("Plan log") {
                    LogLines(phase.planLog, modifier = Modifier.heightIn(max = 260.dp))
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                AccentButton("Play", onClick = actions.onPlay)
                val saving = phase.saveState is AiPlaylistSaveState.Saving
                Button(
                    enabled = !saving && titleDraft.isNotBlank(),
                    onClick = { actions.onSaveToPlex(titleDraft.trim()) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PhoebeUi.accent.copy(alpha = 0.16f),
                        contentColor = PhoebeUi.accentLight,
                    ),
                    modifier = Modifier.testTag("ai-save"),
                ) {
                    if (saving) {
                        CircularProgressIndicator(
                            color = PhoebeUi.accentLight,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    Text("Save to Plex", fontWeight = FontWeight.SemiBold)
                }
            }
            when (val save = phase.saveState) {
                is AiPlaylistSaveState.Saved -> Text(
                    "Saved as \"${save.playlistTitle}\"",
                    color = PhoebeUi.secondaryText,
                    fontSize = 12.sp,
                )
                is AiPlaylistSaveState.Failed -> Text(
                    save.message,
                    color = PhoebeUi.accentLight,
                    fontSize = 12.sp,
                )
                AiPlaylistSaveState.Saving, AiPlaylistSaveState.Idle -> {}
            }
        }
    }
}

@Composable
private fun FailedPhase(
    state: AiPlaylistsUiState,
    phase: AiPlaylistsPhase.Failed,
    actions: AiPlaylistsActions,
) {
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (state.configured) {
            PromptComposer(state, actions, generateLabel = "Generate", showHint = false)
        }
        PhaseCard {
            Text(
                "Playlist generation failed",
                color = PhoebeUi.primaryText,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(6.dp))
            Text(phase.message, color = PhoebeUi.accentLight, fontSize = 13.sp)
            if (phase.logLines.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                LogLines(phase.logLines, modifier = Modifier.heightIn(max = 220.dp))
            }
            Spacer(Modifier.height(14.dp))
            AccentButton("Try again", onClick = actions.onGenerate)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PromptComposer(
    state: AiPlaylistsUiState,
    actions: AiPlaylistsActions,
    generateLabel: String,
    showHint: Boolean,
) {
    val generating = state.phase is AiPlaylistsPhase.Generating
    PhaseCard {
        Text(
            "Describe the playlist you want",
            color = PhoebeUi.primaryText,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
        )
        Spacer(Modifier.height(8.dp))
        BasicTextField(
            value = state.prompt,
            onValueChange = actions.onPromptChange,
            textStyle = TextStyle(color = PhoebeUi.primaryText, fontSize = 14.sp),
            cursorBrush = SolidColor(PhoebeUi.accentLight),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 88.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(PhoebeUi.panel.copy(alpha = 0.58f))
                .border(BorderStroke(1.dp, PhoebeUi.border), RoundedCornerShape(10.dp))
                .padding(12.dp)
                .testTag("ai-prompt"),
            decorationBox = { innerTextField ->
                Box(Modifier.fillMaxWidth()) {
                    if (state.prompt.isBlank()) {
                        Text(
                            "Describe the playlist you want...",
                            color = PhoebeUi.mutedText,
                            fontSize = 14.sp,
                        )
                    }
                    innerTextField()
                }
            },
        )
        Row(
            Modifier
                .fillMaxWidth()
                .testTag("ai-unique-artists")
                .clickable { actions.onUniqueArtistsChange(!state.uniqueArtists) }
                .padding(top = 8.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Checkbox(
                checked = state.uniqueArtists,
                onCheckedChange = null,
                colors = CheckboxDefaults.colors(
                    checkedColor = PhoebeUi.accentLight,
                    uncheckedColor = PhoebeUi.mutedText,
                ),
            )
            Column {
                Text(
                    "Unique artists",
                    color = PhoebeUi.primaryText,
                    fontSize = 13.sp,
                )
                Text(
                    "One track per artist",
                    color = PhoebeUi.mutedText,
                    fontSize = 11.sp,
                )
            }
        }
        if (state.examplePrompts.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                state.examplePrompts.forEach { example ->
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(PhoebeUi.subtleFill)
                            .border(BorderStroke(1.dp, PhoebeUi.border), RoundedCornerShape(999.dp))
                            .clickable { actions.onPromptChange(example) }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text(example, color = PhoebeUi.secondaryText, fontSize = 12.sp, maxLines = 1)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Text("Mode", color = PhoebeUi.primaryText, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(PhoebeUi.subtleFill)
                .border(BorderStroke(1.dp, PhoebeUi.border), RoundedCornerShape(10.dp))
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AiPlaylistMode.entries.forEach { mode ->
                val isSelected = mode == state.mode
                val enabled = mode != AiPlaylistMode.Deep || state.deepModeAvailable
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(8.dp))
                        .background(
                            if (isSelected) PhoebeUi.accent.copy(alpha = 0.16f) else Color.Transparent,
                        )
                        .border(
                            BorderStroke(
                                1.dp,
                                if (isSelected) PhoebeUi.accent.copy(alpha = 0.30f) else Color.Transparent,
                            ),
                            RoundedCornerShape(8.dp),
                        )
                        .clickable(enabled = enabled) { actions.onModeChange(mode) }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        mode.name,
                        color = when {
                            !enabled -> PhoebeUi.mutedText.copy(alpha = 0.45f)
                            isSelected -> PhoebeUi.accentLight
                            else -> PhoebeUi.secondaryText
                        },
                        fontSize = 12.sp,
                        fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    )
                }
            }
        }
        if (!state.deepModeAvailable) {
            Text(
                "Library too large for deep mode",
                color = PhoebeUi.mutedText,
                fontSize = 11.sp,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                enabled = !generating && state.prompt.isNotBlank(),
                onClick = if (state.canRegenerate) actions.onRegenerate else actions.onGenerate,
                colors = ButtonDefaults.buttonColors(containerColor = PhoebeUi.accent, contentColor = PhoebeUi.canvasBackground),
                modifier = Modifier.testTag("ai-generate"),
            ) {
                Text(generateLabel, fontWeight = FontWeight.SemiBold)
            }
            if (showHint) {
                Text(
                    "Edit the prompt above to refine",
                    color = PhoebeUi.mutedText,
                    fontSize = 12.sp,
                )
            }
        }
    }
}

@Composable
private fun AiTrackRow(track: AiPlaylistTrackUi, onRemove: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PhoebeUi.shapes.controlRadius))
            .background(PhoebeUi.subtleFill)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                track.title,
                color = PhoebeUi.primaryText,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                track.artist,
                color = PhoebeUi.secondaryText,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            formatTrackDuration(track.durationMs),
            color = PhoebeUi.mutedText,
            fontSize = 12.sp,
        )
        Box(
            Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(PhoebeUi.shapes.controlRadius))
                .phoebeClick(onClick = onRemove),
            contentAlignment = Alignment.Center,
        ) {
            PhoebeIconView(PhoebeIcon.Close, tint = PhoebeUi.mutedText, modifier = Modifier.size(14.dp))
        }
    }
}

@Composable
private fun LogLines(lines: List<String>, modifier: Modifier = Modifier) {
    if (lines.isEmpty()) return
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(PhoebeUi.panel.copy(alpha = 0.58f))
            .border(BorderStroke(1.dp, PhoebeUi.border), RoundedCornerShape(10.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        lines.takeLast(60).forEach { line ->
            Text(
                line,
                color = PhoebeUi.secondaryText,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun StreamedTextPanel(streamedText: String) {
    var expanded by remember { mutableStateOf(false) }
    Spacer(Modifier.height(10.dp))
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(PhoebeUi.panel.copy(alpha = 0.58f))
            .border(BorderStroke(1.dp, PhoebeUi.border), RoundedCornerShape(10.dp))
            .padding(10.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .phoebeClick { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PhoebeIconView(
                if (expanded) PhoebeIcon.ChevronUp else PhoebeIcon.ChevronDown,
                tint = PhoebeUi.mutedText,
                modifier = Modifier.size(14.dp),
            )
            Text("Model output", color = PhoebeUi.mutedText, fontSize = 11.sp, fontWeight = FontWeight.Medium)
        }
        if (expanded) {
            Spacer(Modifier.height(8.dp))
            Box(Modifier.heightIn(max = 240.dp)) {
                Text(
                    streamedText.takeLast(600),
                    color = PhoebeUi.secondaryText,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
private fun CollapsibleSection(label: String, content: @Composable () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column {
        Row(
            Modifier
                .phoebeClick { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            PhoebeIconView(
                if (expanded) PhoebeIcon.ChevronUp else PhoebeIcon.ChevronDown,
                tint = PhoebeUi.mutedText,
                modifier = Modifier.size(14.dp),
            )
            Text(label, color = PhoebeUi.secondaryText, fontSize = 12.sp, fontWeight = FontWeight.Medium)
        }
        if (expanded) {
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
private fun AiPlaylistTitleField(value: String, onValueChange: (String) -> Unit) {
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = TextStyle(color = PhoebeUi.primaryText, fontSize = 14.sp),
        cursorBrush = SolidColor(PhoebeUi.accentLight),
        modifier = Modifier
            .fillMaxWidth()
            .height(42.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(PhoebeUi.panel.copy(alpha = 0.58f))
            .border(BorderStroke(1.dp, PhoebeUi.border), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 12.dp),
        decorationBox = { innerTextField ->
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                if (value.isBlank()) {
                    Text("Playlist title", color = PhoebeUi.mutedText, fontSize = 13.sp)
                }
                innerTextField()
            }
        },
    )
}

@Composable
private fun PhaseCard(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(PhoebeUi.shapes.panelRadius)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(PhoebeUi.panel)
            .border(BorderStroke(1.dp, PhoebeUi.border), shape)
            .padding(20.dp),
        content = content,
    )
}

@Composable
private fun AccentButton(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = PhoebeUi.accent, contentColor = PhoebeUi.canvasBackground),
    ) {
        Text(label, fontWeight = FontWeight.SemiBold)
    }
}

private fun Modifier.phoebeClick(onClick: () -> Unit): Modifier =
    semantics { role = Role.Button }.clickable(onClick = onClick)

private fun formatTrackDuration(durationMs: Long): String {
    val totalSeconds = (durationMs / 1000).coerceAtLeast(0)
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "$minutes:${seconds.toString().padStart(2, '0')}"
}

private fun formatTotalDuration(totalMs: Long): String {
    val totalMinutes = totalMs / 60_000
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return if (hours > 0) "$hours:${minutes.toString().padStart(2, '0')} h" else "$minutes min"
}

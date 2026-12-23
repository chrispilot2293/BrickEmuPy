package com.brickemupy.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.CenterFocusWeak
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Gamepad
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.OpenWith
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.UnfoldLess
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.brickemupy.android.model.BrickGameEntry
import com.brickemupy.android.model.LcdColorPresets
import com.brickemupy.android.model.toComposeColor
import com.brickemupy.android.renderer.BrickHandheldView
import com.brickemupy.android.ui.AppDestination
import com.brickemupy.android.ui.EmulatorUiState
import com.brickemupy.android.ui.EmulatorViewModel
import com.brickemupy.android.ui.components.CustomizableOverlayControls
import kotlin.math.roundToInt

@Composable
fun PlayScreen(
    uiState: EmulatorUiState,
    viewModel: EmulatorViewModel,
    onPickRomForGame: (BrickGameEntry, Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val dynamicPixelArgb = colorScheme.onPrimaryContainer.toArgb()
    val dynamicReflectorArgb = colorScheme.primaryContainer.toArgb()
    val uiCollapsed = uiState.prefs.playUiCollapsed && !uiState.isEditingOverlay && uiState.missingRomPrompt == null

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        colorScheme.surfaceContainerLowest,
                        colorScheme.surfaceContainer,
                        colorScheme.surfaceContainerLow
                    )
                )
            )
    ) {
        // 1. Hardware-Accelerated 60 FPS Handheld SVG + LCD Canvas
        if (uiState.activeScene != null && uiState.missingRomPrompt == null) {
            AndroidView(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        top = if (uiCollapsed) 8.dp else 56.dp,
                        bottom = if (uiCollapsed) 10.dp else 78.dp
                    ),
                factory = { ctx ->
                    BrickHandheldView(ctx).apply {
                        onButtonPressed = { id -> viewModel.pressButton(id) }
                        onButtonReleased = { id -> viewModel.releaseButton(id) }
                        viewModel.attachHandheldView(this)
                    }
                },
                update = { view ->
                    view.resolvedDynamicPixelColor = dynamicPixelArgb
                    view.resolvedDynamicReflectorColor = dynamicReflectorArgb
                    view.lcdStyle = uiState.activeLcdStyle
                    view.fullScreenLcdMode = uiState.prefs.fullScreenLcdMode
                    view.controlSettings = uiState.prefs.globalControls
                    view.scene = uiState.activeScene
                    viewModel.attachHandheldView(view)
                }
            )
            DisposableEffect(Unit) {
                onDispose { viewModel.attachHandheldView(null) }
            }
        }

        // 2. Top Expressive Game Header Pill (hidden when UI is collapsed or while drag-editing overlay)
        AnimatedVisibility(
            visible = !uiState.isEditingOverlay && !uiCollapsed,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = colorScheme.surfaceContainerHigh.copy(alpha = 0.90f),
                tonalElevation = 4.dp,
                shadowElevation = 2.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = uiState.activeGame?.displayName ?: "Emugotchi",
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val coreText = uiState.activeGame?.let { g ->
                            val khz = if (g.clockHz >= 1_000_000) {
                                String.format("%.2f MHz", g.clockHz / 1_000_000.0)
                            } else {
                                "${g.clockHz / 1000} kHz"
                            }
                            val runState = when {
                                uiState.isStopped -> "Stopped"
                                uiState.isPaused -> "Paused"
                                else -> "${uiState.prefs.emulationSpeed}x"
                            }
                            "${g.core} • $khz • $runState"
                        } ?: "Select a handheld from Library"
                        Text(
                            text = coreText,
                            style = MaterialTheme.typography.labelMedium,
                            color = colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (uiState.pairedWatches.isNotEmpty()) {
                            IconButton(
                                onClick = { viewModel.syncActiveGameToWatch() },
                                enabled = !uiState.isSyncingToWatch
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Watch,
                                    contentDescription = "Sync device & state to Wear OS watch",
                                    tint = colorScheme.secondary
                                )
                            }
                        }
                        if (uiState.clockSyncSupported && !uiState.isStopped) {
                            IconButton(onClick = { viewModel.syncClockNow() }) {
                                Icon(
                                    imageVector = Icons.Rounded.Schedule,
                                    contentDescription = "Align device clock & date with Android",
                                    tint = colorScheme.primary
                                )
                            }
                        }
                        if (!uiState.isStopped) {
                            IconButton(onClick = { viewModel.resetViewport() }) {
                                Icon(
                                    imageVector = Icons.Rounded.CenterFocusWeak,
                                    contentDescription = "Reset zoom",
                                    tint = colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        IconButton(onClick = { viewModel.setPlayUiCollapsed(true) }) {
                            Icon(
                                imageVector = Icons.Rounded.UnfoldLess,
                                contentDescription = "Collapse UI into FABs",
                                tint = colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }

        // 3. Customizable Floating On-Screen Overlay Controls (Play Mode & Drag-to-Edit Mode)
        val profile = uiState.activeControlProfile
        if (profile != null &&
            (uiState.prefs.globalControls.showOverlayControls || uiState.isEditingOverlay) &&
            uiState.missingRomPrompt == null &&
            !uiState.isLoadingGame &&
            !uiState.isStopped
        ) {
            CustomizableOverlayControls(
                profile = profile,
                settings = uiState.prefs.globalControls,
                pressedButtonIds = uiState.pressedButtonIds,
                isEditMode = uiState.isEditingOverlay,
                selectedButtonId = uiState.selectedEditButtonId,
                onPress = { viewModel.pressButton(it) },
                onRelease = { viewModel.releaseButton(it) },
                onSelectEditButton = { viewModel.selectEditButton(it) },
                onUpdateButton = { id, fn -> viewModel.updateOverlayButton(id, fn) },
                onFinishEdit = { viewModel.toggleEditOverlayMode() },
                onResetLayout = { viewModel.resetActiveGameControls() }
            )
        }

        // 4. Expressive Morphing Loading Indicator
        AnimatedVisibility(
            visible = uiState.isLoadingGame,
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = colorScheme.surfaceContainerHighest,
                tonalElevation = 8.dp
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 26.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    LoadingIndicator(modifier = Modifier.size(56.dp))
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = "Powering up handheld…",
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }
        }

        // 4b. Handheld Stopped Card (shown when user taps Stop to kill the running ROM)
        if (uiState.isStopped && !uiState.isLoadingGame && uiState.missingRomPrompt == null && uiState.errorMessage == null) {
            Card(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainerHigh),
                elevation = CardDefaults.cardElevation(defaultElevation = 6.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Surface(
                        shape = CircleShape,
                        color = colorScheme.secondaryContainer,
                        modifier = Modifier.size(64.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.PowerSettingsNew,
                                contentDescription = null,
                                tint = colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = uiState.activeGame?.displayName ?: "Handheld Stopped",
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Emulation is stopped and the ROM process has been shut down. Your progress was saved.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(20.dp))
                    uiState.activeGame?.let { stoppedGame ->
                        Button(
                            onClick = { viewModel.loadGame(stoppedGame) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Power On")
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    FilledTonalButton(
                        onClick = { viewModel.navigateTo(AppDestination.LIBRARY) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Text("Choose Handheld in Library")
                    }
                }
            }
        }

        // 5. Missing ROM Interactive Card (for ROM-less bundled titles like Tamagotchi/Digimon/Zelda/Mario)
        uiState.missingRomPrompt?.let { prompt ->
            Card(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .fillMaxWidth(),
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = colorScheme.surfaceContainerHigh),
                elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Surface(
                        shape = CircleShape,
                        color = colorScheme.secondaryContainer,
                        modifier = Modifier.size(64.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.FolderOpen,
                                contentDescription = null,
                                tint = colorScheme.onSecondaryContainer,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = prompt.entry.displayName,
                        style = MaterialTheme.typography.headlineSmall,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "This handheld is distributed without a ROM dump. Select \"${prompt.expectedFileName}\" from your device storage to play.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(20.dp))
                    Button(
                        onClick = { onPickRomForGame(prompt.entry, false) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(8.dp))
                        Text("Select ROM File (.bin)")
                    }
                    if (prompt.entry.soundRomPathRaw != null) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { onPickRomForGame(prompt.entry, true) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Icon(Icons.Rounded.MusicNote, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Attach Sound ROM (.srom)")
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    FilledTonalButton(
                        onClick = { viewModel.navigateTo(AppDestination.LIBRARY) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Text("Back to Library")
                    }
                }
            }
        }

        // 6. Error Banner (if core reports an issue)
        uiState.errorMessage?.let { err ->
            Card(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(24.dp)
                    .fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(containerColor = colorScheme.errorContainer)
            ) {
                Column(modifier = Modifier.padding(20.dp)) {
                    Text(
                        text = "Emulation Notice",
                        style = MaterialTheme.typography.titleMedium,
                        color = colorScheme.onErrorContainer
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodyMedium,
                        color = colorScheme.onErrorContainer
                    )
                    Spacer(Modifier.height(12.dp))
                    FilledTonalButton(onClick = { viewModel.clearError() }) {
                        Text("Dismiss")
                    }
                }
            }
        }

        // 7. Material 3 Expressive HorizontalFloatingToolbar at Bottom (hidden when collapsed into FABs)
        AnimatedVisibility(
            visible = !uiState.isEditingOverlay && !uiCollapsed && uiState.missingRomPrompt == null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 12.dp)
        ) {
            HorizontalFloatingToolbar(
                expanded = true,
                colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors()
            ) {
                IconButton(onClick = { viewModel.togglePause() }) {
                    Icon(
                        imageVector = if (uiState.isPaused || uiState.isStopped) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        contentDescription = when {
                            uiState.isStopped -> "Power On"
                            uiState.isPaused -> "Resume"
                            else -> "Pause"
                        }
                    )
                }
                IconButton(
                    onClick = { viewModel.stopEmulation() },
                    enabled = !uiState.isStopped && uiState.activeGame != null
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Stop,
                        contentDescription = "Stop ROM"
                    )
                }
                IconButton(onClick = { viewModel.resetEmulation() }) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Reset")
                }
                IconButton(onClick = { viewModel.cycleSpeed() }) {
                    Icon(Icons.Rounded.Speed, contentDescription = "Speed ${uiState.prefs.emulationSpeed}x")
                }
                IconButton(onClick = { viewModel.toggleAudioMute() }) {
                    Icon(
                        imageVector = if (uiState.prefs.audioMuted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                        contentDescription = "Toggle audio"
                    )
                }
                IconButton(onClick = { viewModel.setShowQuickLcdSheet(true) }) {
                    Icon(Icons.Rounded.Palette, contentDescription = "LCD pixel colors")
                }
                FilledIconToggleButton(
                    checked = uiState.prefs.fullScreenLcdMode,
                    onCheckedChange = { checked -> viewModel.setFullScreenLcdMode(checked) }
                ) {
                    Icon(
                        imageVector = if (uiState.prefs.fullScreenLcdMode) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                        contentDescription = "Full-Screen LCD mode"
                    )
                }
                FilledIconToggleButton(
                    checked = uiState.prefs.globalControls.showOverlayControls,
                    onCheckedChange = { checked ->
                        viewModel.updateGlobalControls { it.copy(showOverlayControls = checked) }
                    }
                ) {
                    Icon(Icons.Rounded.Gamepad, contentDescription = "Toggle overlay controls")
                }
                IconButton(onClick = { viewModel.toggleEditOverlayMode() }) {
                    Icon(Icons.Rounded.OpenWith, contentDescription = "Edit overlay layout")
                }
            }
        }

        // 8. Collapsed Minimal-UI FABs for all 3 menu sections (Library, LCD Colors, Controls) + Expand UI
        AnimatedVisibility(
            visible = uiCollapsed,
            enter = fadeIn() + scaleIn(),
            exit = fadeOut() + scaleOut(),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 12.dp, end = 12.dp)
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.End
            ) {
                SmallFloatingActionButton(
                    onClick = { viewModel.setPlayUiCollapsed(false) },
                    containerColor = colorScheme.primaryContainer.copy(alpha = 0.92f),
                    contentColor = colorScheme.onPrimaryContainer
                ) {
                    Icon(Icons.Rounded.UnfoldMore, contentDescription = "Expand Play UI")
                }
                SmallFloatingActionButton(
                    onClick = { viewModel.navigateTo(AppDestination.LIBRARY) },
                    containerColor = colorScheme.surfaceContainerHigh.copy(alpha = 0.90f),
                    contentColor = colorScheme.onSurface
                ) {
                    Icon(Icons.Rounded.Apps, contentDescription = "Library")
                }
                SmallFloatingActionButton(
                    onClick = { viewModel.navigateTo(AppDestination.COLORS) },
                    containerColor = colorScheme.surfaceContainerHigh.copy(alpha = 0.90f),
                    contentColor = colorScheme.onSurface
                ) {
                    Icon(Icons.Rounded.Palette, contentDescription = "LCD Colors")
                }
                SmallFloatingActionButton(
                    onClick = { viewModel.navigateTo(AppDestination.CONTROLS) },
                    containerColor = colorScheme.surfaceContainerHigh.copy(alpha = 0.90f),
                    contentColor = colorScheme.onSurface
                ) {
                    Icon(Icons.Rounded.Tune, contentDescription = "Controls & Settings")
                }
            }
        }
    }

    // Quick Live LCD Pixel Color Bottom Sheet right over the running game!
    if (uiState.showQuickLcdSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { viewModel.setShowQuickLcdSheet(false) },
            sheetState = sheetState,
            shape = MaterialTheme.shapes.extraLarge
        ) {
            QuickLcdColorSheet(
                uiState = uiState,
                viewModel = viewModel,
                onOpenFullStudio = {
                    viewModel.setShowQuickLcdSheet(false)
                    viewModel.navigateTo(AppDestination.COLORS)
                }
            )
        }
    }
}

@Composable
private fun QuickLcdColorSheet(
    uiState: EmulatorUiState,
    viewModel: EmulatorViewModel,
    onOpenFullStudio: () -> Unit
) {
    val style = uiState.activeLcdStyle

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Quick LCD Pixel Colors", style = MaterialTheme.typography.titleLarge)
                uiState.activeGame?.let { g ->
                    Text(
                        text = "${g.displayName} (Per-Device)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            FilledTonalButton(onClick = onOpenFullStudio) {
                Text("Full Picker")
            }
        }

        Spacer(Modifier.height(14.dp))

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 4.dp)
        ) {
            items(LcdColorPresets.all, key = { it.id }) { preset ->
                val selected = style.presetId == preset.id
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                    modifier = Modifier
                        .width(126.dp)
                        .clickable {
                            viewModel.updateLcdStyle { cur -> preset.toConfig(cur) }
                        }
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(preset.reflectorColor.toComposeColor()),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                repeat(3) { idx ->
                                    Box(
                                        modifier = Modifier
                                            .size(16.dp)
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(
                                                preset.activePixelColor.toComposeColor()
                                                    .copy(alpha = if (idx == 2) 0.25f else 1f)
                                            )
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = preset.name,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Custom Backlight / Reflector", style = MaterialTheme.typography.titleSmall)
            Switch(
                checked = style.useCustomReflector,
                onCheckedChange = { checked ->
                    viewModel.updateLcdStyle { it.copy(useCustomReflector = checked) }
                }
            )
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = "Motion Blur ${(style.motionBlur * 100).roundToInt()}%",
            style = MaterialTheme.typography.labelLarge
        )
        Slider(
            value = style.motionBlur,
            onValueChange = { v -> viewModel.updateLcdStyle { it.copy(motionBlur = v) } },
            valueRange = 0f..0.90f
        )

        Text(
            text = "Ghost Segments ${(style.ghostOpacity * 100).roundToInt()}%",
            style = MaterialTheme.typography.labelLarge
        )
        Slider(
            value = style.ghostOpacity,
            onValueChange = { v -> viewModel.updateLcdStyle { it.copy(ghostOpacity = v) } },
            valueRange = 0f..0.30f
        )
    }
}

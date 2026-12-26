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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.CenterFocusWeak
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Gamepad
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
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
import androidx.compose.material.icons.rounded.Style
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.UnfoldLess
import androidx.compose.material.icons.rounded.UnfoldMore
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconToggleButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.brickemupy.android.data.DeviceShellOption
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
    onPickCustomShellSvg: () -> Unit,
    onPickVdpFile: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colorScheme = MaterialTheme.colorScheme
    val dynamicPixelArgb = colorScheme.onPrimaryContainer.toArgb()
    val dynamicReflectorArgb = colorScheme.primaryContainer.toArgb()
    val uiCollapsed = uiState.prefs.playUiCollapsed && !uiState.isEditingOverlay && uiState.missingRomPrompt == null
    var showShellSheet by remember { mutableStateOf(false) }
    var showLinkSheet by remember { mutableStateOf(false) }
    var showVdpSheet by remember { mutableStateOf(false) }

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
        // 1. Hardware-Accelerated 60 FPS Handheld SVG + LCD Canvas (Single or Dual Linked Split-Screen!)
        if (uiState.activeScene != null && uiState.missingRomPrompt == null) {
            val isDualActive = uiState.linkedPeerGame != null && uiState.linkedPeerScene != null
            if (isDualActive) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(
                            top = if (uiCollapsed) 8.dp else 60.dp,
                            bottom = if (uiCollapsed) 10.dp else 80.dp,
                            start = 6.dp,
                            end = 6.dp
                        ),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // Primary Handheld (Device 1)
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = colorScheme.surfaceContainerLow.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, colorScheme.primary.copy(alpha = 0.35f))
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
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
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = colorScheme.primaryContainer.copy(alpha = 0.88f),
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp)
                            ) {
                                Text(
                                    text = "1 • ${uiState.activeGame?.displayName ?: "Primary"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }

                    // Linked Peer Handheld (Device 2)
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = colorScheme.surfaceContainerLow.copy(alpha = 0.55f),
                        border = BorderStroke(1.dp, colorScheme.tertiary.copy(alpha = 0.45f))
                    ) {
                        Box(modifier = Modifier.fillMaxSize()) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { ctx ->
                                    BrickHandheldView(ctx).apply {
                                        onButtonPressed = { id -> viewModel.pressPeerButton(id) }
                                        onButtonReleased = { id -> viewModel.releasePeerButton(id) }
                                        viewModel.attachPeerHandheldView(this)
                                    }
                                },
                                update = { view ->
                                    view.resolvedDynamicPixelColor = dynamicPixelArgb
                                    view.resolvedDynamicReflectorColor = dynamicReflectorArgb
                                    view.lcdStyle = uiState.prefs.lcdStyleFor(uiState.linkedPeerGame?.id)
                                    view.fullScreenLcdMode = uiState.prefs.fullScreenLcdMode
                                    view.controlSettings = uiState.prefs.globalControls
                                    view.scene = uiState.linkedPeerScene
                                    viewModel.attachPeerHandheldView(view)
                                }
                            )
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = colorScheme.tertiaryContainer.copy(alpha = 0.88f),
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp)
                            ) {
                                Text(
                                    text = "2 • ${uiState.linkedPeerGame?.displayName ?: "Linked"} (LINKED)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                }
                DisposableEffect(Unit) {
                    onDispose {
                        viewModel.attachHandheldView(null)
                        viewModel.attachPeerHandheldView(null)
                    }
                }
            } else {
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
        }

        // 2. Top Expressive Game Header Pill (hidden when UI is collapsed or while drag-editing overlay)
        AnimatedVisibility(
            visible = !uiState.isEditingOverlay && !uiCollapsed,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
                tonalElevation = 4.dp,
                shadowElevation = 2.dp
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = uiState.activeGame?.displayName ?: "Emugotchi",
                            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val coreText = uiState.activeGame?.let { g ->
                            val khz = if (g.clockHz >= 1_000_000) {
                                String.format("%.1f MHz", g.clockHz / 1_000_000.0)
                            } else {
                                "${g.clockHz / 1000} kHz"
                            }
                            val runState = when {
                                uiState.isStopped -> "Stopped"
                                uiState.isPaused -> "Paused"
                                uiState.linkedPeerGame != null -> "Linked"
                                else -> "${uiState.prefs.emulationSpeed}x"
                            }
                            "${g.core} • $khz • $runState"
                        } ?: "Select a handheld from Library"
                        Text(
                            text = coreText,
                            style = MaterialTheme.typography.labelSmall,
                            color = colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Shell Switcher button right alongside Watch Sync & Time Sync!
                        if (uiState.activeGame != null) {
                            IconButton(
                                onClick = {
                                    viewModel.refreshShellOptionsForActiveGame()
                                    showShellSheet = true
                                },
                                modifier = Modifier.size(38.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Style,
                                    contentDescription = "Switch device shell",
                                    tint = if (uiState.activeShellSpec.isNotBlank()) colorScheme.tertiary else colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        // Tamagotchi P's Virtual Deco Pierce (VDP) button
                        if (uiState.activeGame?.isPsTama == true && !uiState.isStopped) {
                            IconButton(
                                onClick = { showVdpSheet = true },
                                modifier = Modifier.size(38.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Extension,
                                    contentDescription = "Virtual Deco Pierce (VDP)",
                                    tint = if (uiState.activeVdpName != null) colorScheme.primary else colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        // Dual-Device Virtual Link (IR / NFC / UART / 2-Pin)
                        if (uiState.activeGame != null && !uiState.isStopped) {
                            IconButton(
                                onClick = { showLinkSheet = true },
                                modifier = Modifier.size(38.dp)
                            ) {
                                Icon(
                                    imageVector = if (uiState.linkedPeerGame != null) Icons.Rounded.LinkOff else Icons.Rounded.Link,
                                    contentDescription = "Link second emulated device",
                                    tint = if (uiState.linkedPeerGame != null) colorScheme.tertiary else colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        if (uiState.pairedWatches.isNotEmpty()) {
                            IconButton(
                                onClick = { viewModel.syncActiveGameToWatch() },
                                enabled = !uiState.isSyncingToWatch,
                                modifier = Modifier.size(38.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Watch,
                                    contentDescription = "Sync device & state to Wear OS watch",
                                    tint = colorScheme.secondary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        if (uiState.clockSyncSupported && !uiState.isStopped) {
                            IconButton(
                                onClick = { viewModel.syncClockNow() },
                                modifier = Modifier.size(38.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Schedule,
                                    contentDescription = "Align device clock & date with Android",
                                    tint = colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                        IconButton(
                            onClick = { viewModel.setPlayUiCollapsed(true) },
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.UnfoldLess,
                                contentDescription = "Collapse UI into FABs",
                                tint = colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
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

    // Device Shell Switcher Sheet (built-in custom shells + Import Custom .svg)
    if (showShellSheet) {
        val shellSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showShellSheet = false },
            sheetState = shellSheetState
        ) {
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
                        Text("Device Shells", style = MaterialTheme.typography.titleLarge)
                        Text(
                            text = "${uiState.activeGame?.displayName ?: "Handheld"} • ${uiState.availableShells.size} options",
                            style = MaterialTheme.typography.labelMedium,
                            color = colorScheme.primary
                        )
                    }
                    FilledTonalButton(
                        onClick = {
                            showShellSheet = false
                            onPickCustomShellSvg()
                        }
                    ) {
                        Icon(Icons.Rounded.UploadFile, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Import SVG")
                    }
                }
                Spacer(Modifier.height(12.dp))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(320.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(uiState.availableShells, key = { it.spec.ifEmpty { "default" } }) { opt ->
                        val selected = uiState.activeShellSpec == opt.spec
                        Surface(
                            onClick = {
                                viewModel.selectShellForActiveGame(opt.spec)
                                showShellSheet = false
                            },
                            shape = MaterialTheme.shapes.large,
                            color = if (selected) colorScheme.primaryContainer else colorScheme.surfaceContainerHigh,
                            border = if (selected) BorderStroke(1.5.dp, colorScheme.primary) else null,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = opt.name,
                                        style = MaterialTheme.typography.titleSmall.copy(
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                        ),
                                        color = if (selected) colorScheme.onPrimaryContainer else colorScheme.onSurface
                                    )
                                    if (opt.isCustomImported) {
                                        Text(
                                            text = "Imported Custom Shell",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colorScheme.secondary
                                        )
                                    }
                                }
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircle,
                                        contentDescription = "Selected",
                                        tint = colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // Tamagotchi P's Virtual Deco Pierce (VDP) Sheet
    if (showVdpSheet) {
        val vdpSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showVdpSheet = false },
            sheetState = vdpSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Tamagotchi P's Virtual Deco Pierce (VDP)", style = MaterialTheme.typography.titleLarge)
                Text(
                    text = if (uiState.activeVdpName != null) {
                        "Attached Pierce: ${uiState.activeVdpName}"
                    } else {
                        "No Virtual Deco Pierce attached. Select a .vdp or Deco Pierce ROM dump to link with your Tamagotchi P's."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = {
                            showVdpSheet = false
                            onPickVdpFile()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Rounded.Extension, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (uiState.activeVdpName != null) "Change VDP" else "Attach VDP")
                    }
                    if (uiState.activeVdpName != null) {
                        OutlinedButton(
                            onClick = {
                                viewModel.ejectVdpForActiveGame()
                                showVdpSheet = false
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Eject Pierce")
                        }
                    }
                }
            }
        }
    }

    // Dual-Device Emulation & Virtual Link Sheet (IR / NFC / UART / 2-Pin)
    if (showLinkSheet) {
        val linkSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val active = uiState.activeGame
        val compatiblePeers = remember(uiState.catalog, active) {
            uiState.catalog.filter { candidate ->
                candidate.isPlayable && active != null && (
                    (active.core.equals("S1C33", true) && candidate.core.equals("S1C33", true)) ||
                        (active.core.equals("SPLB32", true) && candidate.core.equals("SPLB32", true)) ||
                        (active.core.equals("E0C6200", true) && candidate.core.equals("E0C6200", true)) ||
                        (active.core.equals("SONIX_CM3", true) && candidate.core.equals("SONIX_CM3", true))
                    )
            }
        }
        ModalBottomSheet(
            onDismissRequest = { showLinkSheet = false },
            sheetState = linkSheetState
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp)
            ) {
                Text("Dual-Device Virtual Link", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (uiState.linkedPeerGame != null) {
                        "Linked with ${uiState.linkedPeerGame.displayName} — both devices are running live with virtual IR / NFC / UART linking!"
                    } else {
                        "Run a second emulated handheld concurrently to connect & interact via virtual IR, NFC, UART, or 2-Pin link."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(12.dp))
                if (uiState.linkedPeerGame != null) {
                    Button(
                        onClick = {
                            viewModel.stopLinkedPeerDevice()
                            showLinkSheet = false
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Disconnect ${uiState.linkedPeerGame.displayName}")
                    }
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(10.dp))
                }
                if (compatiblePeers.isEmpty()) {
                    Text(
                        text = "No compatible playable handhelds found for ${active?.core ?: "this core"}. Attach ROMs in the Library tab first.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colorScheme.tertiary
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(260.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(compatiblePeers, key = { "peer_" + it.id + "_" + it.fileName }) { peer ->
                            Surface(
                                onClick = {
                                    viewModel.startLinkedPeerDevice(peer)
                                    showLinkSheet = false
                                },
                                shape = MaterialTheme.shapes.large,
                                color = colorScheme.surfaceContainerHigh,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(peer.displayName, style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            text = "${peer.core} • Virtual Link",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colorScheme.primary
                                        )
                                    }
                                    Icon(Icons.Rounded.Link, contentDescription = null, tint = colorScheme.primary)
                                }
                            }
                        }
                    }
                }
            }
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

package com.brickemupy.android.ui.screens

import android.view.KeyEvent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Gamepad
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.OpenWith
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material.icons.rounded.Wifi
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.brickemupy.android.model.ControlDefaults
import com.brickemupy.android.model.ControlShape
import com.brickemupy.android.model.HapticStrength
import com.brickemupy.android.ui.EmulatorUiState
import com.brickemupy.android.ui.EmulatorViewModel
import com.brickemupy.android.ui.components.WearAdbInstallDialog
import com.brickemupy.android.util.BackgroundRestrictionHelper
import com.brickemupy.android.widget.BrickWidgetProvider
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ControlsScreen(
    uiState: EmulatorUiState,
    viewModel: EmulatorViewModel,
    onShareWearApk: () -> Unit = {},
    onRequestNotificationPermission: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val global = uiState.prefs.globalControls
    val profile = uiState.activeControlProfile
    var renamingButtonId by remember { mutableStateOf<String?>(null) }
    var renameText by remember { mutableStateOf("") }
    var showWearAdbWizard by remember { mutableStateOf(false) }
    var isUnrestrictedBackground by remember {
        mutableStateOf(BackgroundRestrictionHelper.isUnrestricted(context))
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isUnrestrictedBackground = BackgroundRestrictionHelper.isUnrestricted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column {
                Text("Controls & Settings", style = MaterialTheme.typography.headlineMedium)
                Text(
                    text = "Configure direct faceplate touch, drag-and-drop overlay buttons, haptics, and hardware gamepad / keyboard bindings.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant
                )
            }
        }

        // Touch & Overlay Configuration Card
        item {
            Card(
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Touch & Overlay Input", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))

                    SettingToggleRow(
                        title = "Direct Faceplate Touch",
                        subtitle = "Tap buttons directly on the rendered handheld casing",
                        checked = global.directFaceplateTouch,
                        onCheckedChange = { v -> viewModel.updateGlobalControls { it.copy(directFaceplateTouch = v) } }
                    )

                    SettingToggleRow(
                        title = "On-Screen Arcade Overlay",
                        subtitle = "Floating customizable touch controls over the handheld",
                        checked = global.showOverlayControls,
                        onCheckedChange = { v -> viewModel.updateGlobalControls { it.copy(showOverlayControls = v) } }
                    )

                    Spacer(Modifier.height(6.dp))
                    Button(
                        onClick = { viewModel.startOverlayLayoutEditor() },
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Icon(Icons.Rounded.OpenWith, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Drag-and-Drop Overlay Layout Editor")
                    }

                    Spacer(Modifier.height(10.dp))
                    SettingToggleRow(
                        title = "Slide Across Directional Buttons",
                        subtitle = "Smoothly roll thumb between adjacent buttons",
                        checked = global.slideAcrossButtons,
                        onCheckedChange = { v -> viewModel.updateGlobalControls { it.copy(slideAcrossButtons = v) } }
                    )

                    SettingToggleRow(
                        title = "Show Faceplate Hitboxes",
                        subtitle = "Highlight touchable button regions on the SVG body",
                        checked = global.showFaceplateHitboxes,
                        onCheckedChange = { v -> viewModel.updateGlobalControls { it.copy(showFaceplateHitboxes = v) } }
                    )

                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Faceplate Hitbox Padding (${(global.faceplateHitboxPadding * 100).roundToInt()}%)",
                        style = MaterialTheme.typography.labelLarge
                    )
                    Slider(
                        value = global.faceplateHitboxPadding,
                        onValueChange = { v -> viewModel.updateGlobalControls { it.copy(faceplateHitboxPadding = v) } },
                        valueRange = 0f..0.45f
                    )

                    Text(
                        text = "Overlay Opacity (${(global.overlayOpacity * 100).roundToInt()}%)",
                        style = MaterialTheme.typography.labelLarge
                    )
                    Slider(
                        value = global.overlayOpacity,
                        onValueChange = { v -> viewModel.updateGlobalControls { it.copy(overlayOpacity = v) } },
                        valueRange = 0.25f..1.0f
                    )

                    Text(
                        text = "Overlay Global Scale (${(global.overlayScale * 100).roundToInt()}%)",
                        style = MaterialTheme.typography.labelLarge
                    )
                    Slider(
                        value = global.overlayScale,
                        onValueChange = { v -> viewModel.updateGlobalControls { it.copy(overlayScale = v) } },
                        valueRange = 0.70f..1.50f
                    )

                    Spacer(Modifier.height(6.dp))
                    Text("Haptic Feedback", style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        HapticStrength.entries.forEach { h ->
                            FilterChip(
                                selected = global.hapticStrength == h,
                                onClick = {
                                    viewModel.updateGlobalControls { it.copy(hapticStrength = h) }
                                    viewModel.triggerHaptic(h)
                                },
                                label = { Text(h.displayName) }
                            )
                        }
                    }
                }
            }
        }

        // Per-Game Button Studio & Hardware Gamepad/Keyboard Mapper
        if (profile != null && uiState.activeGame != null) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Buttons & Keymap",
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = uiState.activeGame.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.primary
                        )
                    }
                    OutlinedButton(
                        onClick = { viewModel.resetActiveGameControls() },
                        shape = MaterialTheme.shapes.large
                    ) {
                        Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Reset")
                    }
                }
            }

            items(profile.buttons, key = { it.buttonId }) { btn ->
                val boundCode = profile.keyBindings[btn.buttonId] ?: KeyEvent.KEYCODE_UNKNOWN
                ElevatedCard(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.elevatedCardColors(containerColor = cs.surfaceContainerLow)
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${btn.label}  (${btn.buttonId})",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = "Key/Gamepad: ${ControlDefaults.keyCodeDisplayName(boundCode)}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = cs.primary
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                IconButton(
                                    onClick = {
                                        renamingButtonId = btn.buttonId
                                        renameText = btn.label
                                    }
                                ) {
                                    Icon(Icons.Rounded.Edit, contentDescription = "Rename label")
                                }
                                FilledTonalIconButton(
                                    onClick = {
                                        viewModel.updateOverlayButton(btn.buttonId) { it.copy(visible = !it.visible) }
                                    }
                                ) {
                                    Icon(
                                        imageVector = if (btn.visible) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                                        contentDescription = "Toggle overlay visibility"
                                    )
                                }
                                FilledTonalButton(
                                    onClick = { viewModel.startKeyCapture(btn.buttonId) },
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Rounded.Keyboard, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Bind")
                                }
                            }
                        }

                        Spacer(Modifier.height(6.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ControlShape.entries.forEach { sh ->
                                FilterChip(
                                    selected = btn.shape == sh,
                                    onClick = {
                                        viewModel.updateOverlayButton(btn.buttonId) { it.copy(shape = sh) }
                                    },
                                    label = { Text(sh.displayName) }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Device Clock & Date Alignment Card
        item {
            val nowFormatted = remember(uiState.statusMessage, uiState.prefs.autoSyncClock) {
                SimpleDateFormat("EEE, MMM d • h:mm a", Locale.getDefault()).format(Date())
            }
            Card(
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.Schedule,
                            contentDescription = null,
                            tint = cs.primary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Device Clock & Date Sync", style = MaterialTheme.typography.titleMedium)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Android clock: $nowFormatted",
                        style = MaterialTheme.typography.labelLarge,
                        color = cs.primary
                    )
                    Spacer(Modifier.height(6.dp))

                    SettingToggleRow(
                        title = "Auto-Align with Android Clock",
                        subtitle = "Automatically keeps supported handheld clocks & dates (Tamagotchi Connection V3, P1/P2/Angel/Morino/Mothra, Digimon V1–V4) aligned on start, resume, and during play",
                        checked = uiState.prefs.autoSyncClock,
                        onCheckedChange = { viewModel.setAutoSyncClock(it) }
                    )

                    Spacer(Modifier.height(8.dp))
                    FilledTonalButton(
                        onClick = { viewModel.syncClockNow() },
                        enabled = uiState.activeGame != null,
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Icon(Icons.Rounded.Schedule, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (uiState.clockSyncSupported) {
                                "Sync Clock & Date Now"
                            } else {
                                "Sync Clock Now (Unsupported on Active Core)"
                            }
                        )
                    }
                }
            }
        }

        // Unrestricted Background Execution & Live Home Screen Widgets Card
        item {
            Card(
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = if (isUnrestrictedBackground) Icons.Rounded.CheckCircle else Icons.Rounded.BatteryChargingFull,
                            contentDescription = null,
                            tint = if (isUnrestrictedBackground) cs.primary else cs.tertiary
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Background & Live Widgets", style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = if (isUnrestrictedBackground) {
                                    "Unrestricted background execution is active"
                                } else {
                                    "Battery optimization is enabled — may throttle live widgets"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = if (isUnrestrictedBackground) cs.primary else cs.tertiary
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Allowing unrestricted background usage keeps Phone-to-Watch Live Mirroring running smoothly in the background without Android pausing the emulator.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant
                    )

                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))

                    SettingToggleRow(
                        title = "Keep Running with Screen Off",
                        subtitle = "Keep the active handheld CPU & audio running while your phone screen is locked",
                        checked = uiState.prefs.keepRunningScreenOff,
                        onCheckedChange = { enabled ->
                            viewModel.setKeepRunningScreenOff(enabled)
                            if (enabled) onRequestNotificationPermission()
                        }
                    )

                    SettingToggleRow(
                        title = "Keep Color Tama Display Awake",
                        subtitle = "Prevent Color Tamagotchi screens (Plus Color, iD, iD L, P's, 4U/4U+, ON / Meets, Paradise) from turning black after inactivity",
                        checked = uiState.prefs.keepColorDisplayAwake,
                        onCheckedChange = { enabled ->
                            viewModel.setKeepColorDisplayAwake(enabled)
                        }
                    )

                    SettingToggleRow(
                        title = "Attention Call Notifications",
                        subtitle = "Send a push notification only when the Tamagotchi Attention icon is illuminated",
                        checked = uiState.prefs.attentionCallNotifications,
                        onCheckedChange = { enabled ->
                            viewModel.setAttentionCallNotifications(enabled)
                            if (enabled) onRequestNotificationPermission()
                        }
                    )

                    SettingToggleRow(
                        title = "Collapse Play UI into FABs",
                        subtitle = "Hide top & bottom bars in the Play tab and show floating menu FABs for Library, LCD, and Controls",
                        checked = uiState.prefs.playUiCollapsed,
                        onCheckedChange = { viewModel.setPlayUiCollapsed(it) }
                    )

                    Spacer(Modifier.height(10.dp))
                    if (!isUnrestrictedBackground) {
                        Button(
                            onClick = { BackgroundRestrictionHelper.requestUnrestrictedBackground(context) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Icon(Icons.Rounded.BatteryChargingFull, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Allow Unrestricted Background")
                        }
                        Spacer(Modifier.height(8.dp))
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilledTonalButton(
                            onClick = { BrickWidgetProvider.refreshAllWidgets(context) },
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Icon(Icons.Rounded.Widgets, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Refresh Widgets")
                        }
                        OutlinedButton(
                            onClick = { BackgroundRestrictionHelper.openAppBatterySettings(context) },
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.large
                        ) {
                            Text("App Settings")
                        }
                    }
                }
            }
        }

        // Wear OS Companion & Watch Sync Card
        item {
            Card(
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.Watch,
                                contentDescription = null,
                                tint = cs.primary
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Wear OS Watch Companion", style = MaterialTheme.typography.titleMedium)
                        }
                        IconButton(onClick = { viewModel.refreshPairedWatches() }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Refresh paired watches")
                        }
                    }

                    if (uiState.pairedWatches.isEmpty()) {
                        Text(
                            text = "No paired Wear OS watch detected right now. Connect your watch via Bluetooth/Wear OS app, or install the embedded signed Watch APK directly.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant
                        )
                    } else {
                        uiState.pairedWatches.forEach { watch ->
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = cs.surfaceContainerHigh,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(watch.displayName, style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            text = if (watch.isCompanionInstalled) {
                                                "Companion installed • Ready to sync"
                                            } else {
                                                "Connected • Watch app not yet installed"
                                            },
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (watch.isCompanionInstalled) cs.primary else cs.secondary
                                        )
                                    }
                                    if (!watch.isCompanionInstalled) {
                                        FilledTonalButton(
                                            onClick = { showWearAdbWizard = true },
                                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                        ) {
                                            Text("Direct Install")
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                    val localIp = remember(uiState.pairedWatches) {
                        com.brickemupy.android.wearsync.NetworkMirrorServer.getLocalIpAddresses().firstOrNull()
                    }
                    val mirrorPort = com.brickemupy.android.wearsync.NetworkMirrorServer.currentPort()
                    val wifiClients = com.brickemupy.android.wearsync.NetworkMirrorServer.connectedClientCount()
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = cs.surfaceContainerHigh,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Rounded.Wifi,
                                    contentDescription = null,
                                    tint = cs.primary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = if (wifiClients > 0) {
                                        "Wi-Fi / Mobile Mirror Active ($wifiClients watch)"
                                    } else {
                                        "Wi-Fi & Mobile Data Fallback Ready"
                                    },
                                    style = MaterialTheme.typography.titleSmall
                                )
                            }
                            Text(
                                text = if (localIp != null) {
                                    "When watch Bluetooth is off, the watch auto-connects over Wi-Fi ($localIp:$mirrorPort) or Wear Cloud Sync (Wi-Fi / Mobile Data)."
                                } else {
                                    "When watch Bluetooth is off, the watch auto-connects over Wear Cloud Sync (Wi-Fi / Mobile Data) or local Wi-Fi."
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = cs.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                    SettingToggleRow(
                        title = "Auto-Push ROM & State to Watch Storage",
                        subtitle = "Automatically copies active ROM, SVG, EEPROM, LCD colors, and state directly to watch internal storage on pause",
                        checked = uiState.prefs.autoSyncWearOs,
                        onCheckedChange = { viewModel.setAutoSyncWearOs(it) }
                    )

                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { showWearAdbWizard = true },
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Icon(Icons.Rounded.Wifi, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Direct Install to Watch (Wireless ADB)")
                    }

                    Spacer(Modifier.height(8.dp))
                    FilledTonalButton(
                        onClick = { viewModel.syncActiveGameToWatch() },
                        enabled = uiState.activeGame != null && !uiState.isSyncingToWatch,
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Icon(Icons.Rounded.Sync, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (uiState.isSyncingToWatch) "Pushing ROM to Watch Storage…" else "Push ROM & State to Watch Storage"
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onShareWearApk,
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large
                    ) {
                        Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Export / Share Embedded Watch APK")
                    }
                }
            }
        }

        // Audio & Material 3 Expressive Appearance Card
        item {
            Card(
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Audio & Appearance", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))

                    SettingToggleRow(
                        title = "Mute Piezo Audio",
                        subtitle = "Silence handheld buzzer and sound ROM output",
                        checked = uiState.prefs.audioMuted,
                        onCheckedChange = { viewModel.toggleAudioMute() }
                    )

                    Text(
                        text = "Audio Volume (${(uiState.prefs.audioVolume * 100).roundToInt()}%)",
                        style = MaterialTheme.typography.labelLarge
                    )
                    Slider(
                        value = uiState.prefs.audioVolume,
                        onValueChange = { viewModel.setAudioVolume(it) },
                        valueRange = 0f..1f
                    )

                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))

                    SettingToggleRow(
                        title = "Material You Dynamic Colors",
                        subtitle = "Adapt Material 3 Expressive palette to your Android wallpaper",
                        checked = uiState.prefs.useDynamicColor,
                        onCheckedChange = { viewModel.setUseDynamicColor(it) }
                    )

                    Spacer(Modifier.height(6.dp))
                    Text("Theme Mode", style = MaterialTheme.typography.labelLarge)
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("system" to "System", "light" to "Light", "dark" to "Dark").forEach { (id, label) ->
                            FilterChip(
                                selected = uiState.prefs.themeMode == id,
                                onClick = { viewModel.setThemeMode(id) },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }

    // Interactive Hardware Key / Gamepad Capture Dialog
    uiState.capturingKeyForButtonId?.let { targetBtn ->
        AlertDialog(
            onDismissRequest = { viewModel.cancelKeyCapture() },
            shape = MaterialTheme.shapes.extraLarge,
            icon = { Icon(Icons.Rounded.Gamepad, contentDescription = null) },
            title = { Text("Bind Hardware Input") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Press any key on a hardware keyboard or button on a Bluetooth / USB gamepad to bind it to:")
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = targetBtn,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.cancelKeyCapture() }) {
                    Text("Cancel")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        viewModel.bindKeyToButton(targetBtn, KeyEvent.KEYCODE_UNKNOWN)
                        viewModel.cancelKeyCapture()
                    }
                ) {
                    Text("Clear Binding")
                }
            }
        )
    }

    // Rename Overlay Button Label Dialog
    renamingButtonId?.let { targetBtn ->
        AlertDialog(
            onDismissRequest = { renamingButtonId = null },
            shape = MaterialTheme.shapes.extraLarge,
            title = { Text("Button Label") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { if (it.length <= 8) renameText = it },
                    singleLine = true,
                    label = { Text("Short label (up to 8 chars)") }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val trimmed = renameText.trim()
                        if (trimmed.isNotEmpty()) {
                            viewModel.updateOverlayButton(targetBtn) { it.copy(label = trimmed) }
                        }
                        renamingButtonId = null
                    }
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { renamingButtonId = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showWearAdbWizard) {
        WearAdbInstallDialog(
            onDismiss = { showWearAdbWizard = false },
            onInstallSucceeded = {
                viewModel.refreshPairedWatches()
                if (uiState.activeGame != null) {
                    viewModel.syncActiveGameToWatch()
                }
            }
        )
    }
}

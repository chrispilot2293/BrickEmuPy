package com.brickemupy.android

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.brickemupy.android.model.BrickGameEntry
import com.brickemupy.android.ui.AppDestination
import com.brickemupy.android.ui.EmulatorViewModel
import com.brickemupy.android.ui.screens.ControlsScreen
import com.brickemupy.android.ui.screens.LcdColorsScreen
import com.brickemupy.android.ui.screens.LibraryScreen
import com.brickemupy.android.ui.screens.PlayScreen
import com.brickemupy.android.ui.theme.BrickEmuExpressiveTheme
import com.brickemupy.android.widget.BrickWidgetProvider

class MainActivity : ComponentActivity() {

    private val viewModel: EmulatorViewModel by viewModels()

    private var pendingRomTarget: Pair<BrickGameEntry, Boolean>? = null

    // SAF: Import individual .brick / .svg / .bin / .srom document
    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            viewModel.onImportSystemDocument(uri)
        }
    }

    // SAF: Link an entire system storage folder containing .brick / .svg / .bin / .srom files
    private val openFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            viewModel.onSystemFolderSelected(uri)
        }
    }

    // SAF: Attach a ROM (.bin / .srom) to a specific handheld entry
    private val pickRomLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val target = pendingRomTarget
        pendingRomTarget = null
        if (uri != null && target != null) {
            viewModel.onAttachRomFile(target.first, uri, target.second)
        }
    }

    // SAF: Import a custom SVG shell for the active handheld
    private val pickShellSvgLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.onImportCustomShellForActiveGame(uri)
        }
    }

    // SAF: Attach one or more Virtual Deco Pierce files (.png / .jpg / .bin / .vdp / .zip) to Tamagotchi P's
    private val pickVdpLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (!uris.isNullOrEmpty()) {
            viewModel.onAttachVdpFilesForActiveGame(uris)
        }
    }

    // Notification permission launcher (Android 13+ for Attention Call alerts)
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            viewModel.setStatusMessage("Notification permission denied — enable in Android Settings for attention alerts")
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            val granted = androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.POST_NOTIFICATIONS
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.brickemupy.android.widget.BrickWidgetLiveService.pauseForMainApp(applicationContext)
        enableEdgeToEdge()

        handleViewIntent(intent)

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()

            BrickEmuExpressiveTheme(
                themeMode = uiState.prefs.themeMode,
                useDynamicColor = uiState.prefs.useDynamicColor
            ) {
                BrickEmuRootScaffold(
                    viewModel = viewModel,
                    onOpenDocumentPicker = { openDocumentLauncher.launch(arrayOf("*/*")) },
                    onOpenFolderPicker = { openFolderLauncher.launch(null) },
                    onPickRomForGame = { entry, isSound ->
                        pendingRomTarget = entry to isSound
                        pickRomLauncher.launch(arrayOf("*/*"))
                    },
                    onPickCustomShellSvg = { pickShellSvgLauncher.launch(arrayOf("image/svg+xml", "*/*")) },
                    onPickVdpFile = { pickVdpLauncher.launch(arrayOf("*/*")) },
                    onShareWearApk = {
                        val shareIntent = viewModel.createShareWearApkIntent()
                        if (shareIntent != null) {
                            startActivity(Intent.createChooser(shareIntent, "Install / Send Wear OS Companion APK"))
                        }
                    },
                    onRequestNotificationPermission = { requestNotificationPermissionIfNeeded() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleViewIntent(intent)
    }

    private fun handleViewIntent(intent: Intent?) {
        val widgetGameId = intent?.getStringExtra(BrickWidgetProvider.EXTRA_LAUNCH_GAME_ID)
        if (!widgetGameId.isNullOrBlank()) {
            viewModel.openGameById(widgetGameId)
        }
        if (intent?.action == Intent.ACTION_VIEW) {
            intent.data?.let { uri ->
                viewModel.onImportSystemDocument(uri)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        com.brickemupy.android.widget.BrickWidgetLiveService.setMainAppForeground(false)
        viewModel.onActivityPaused()
    }

    override fun onResume() {
        super.onResume()
        com.brickemupy.android.widget.BrickWidgetLiveService.pauseForMainApp(applicationContext)
        viewModel.onActivityResumed()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (viewModel.handleKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}

@Composable
private fun BrickEmuRootScaffold(
    viewModel: EmulatorViewModel,
    onOpenDocumentPicker: () -> Unit,
    onOpenFolderPicker: () -> Unit,
    onPickRomForGame: (BrickGameEntry, Boolean) -> Unit,
    onPickCustomShellSvg: () -> Unit,
    onPickVdpFile: () -> Unit,
    onShareWearApk: () -> Unit,
    onRequestNotificationPermission: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.statusMessage) {
        val msg = uiState.statusMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearStatusMessage()
        }
    }

    val hideBottomNav = uiState.isEditingOverlay ||
        (uiState.destination == AppDestination.PLAY && uiState.prefs.playUiCollapsed)

    androidx.compose.foundation.layout.Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            bottomBar = {
                if (!hideBottomNav) {
                    NavigationBar {
                        NavigationBarItem(
                            selected = uiState.destination == AppDestination.PLAY,
                            onClick = { viewModel.navigateTo(AppDestination.PLAY) },
                            icon = { Icon(Icons.Rounded.SportsEsports, contentDescription = null) },
                            label = { Text(AppDestination.PLAY.label) }
                        )
                        NavigationBarItem(
                            selected = uiState.destination == AppDestination.LIBRARY,
                            onClick = { viewModel.navigateTo(AppDestination.LIBRARY) },
                            icon = { Icon(Icons.Rounded.Apps, contentDescription = null) },
                            label = { Text(AppDestination.LIBRARY.label) }
                        )
                        NavigationBarItem(
                            selected = uiState.destination == AppDestination.COLORS,
                            onClick = { viewModel.navigateTo(AppDestination.COLORS) },
                            icon = { Icon(Icons.Rounded.Palette, contentDescription = null) },
                            label = { Text(AppDestination.COLORS.label) }
                        )
                        NavigationBarItem(
                            selected = uiState.destination == AppDestination.CONTROLS,
                            onClick = { viewModel.navigateTo(AppDestination.CONTROLS) },
                            icon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                            label = { Text(AppDestination.CONTROLS.label) }
                        )
                    }
                }
            }
        ) { innerPadding ->
            Crossfade(
                targetState = uiState.destination,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                label = "navCrossfade"
            ) { dest ->
                when (dest) {
                    AppDestination.PLAY -> PlayScreen(
                        uiState = uiState,
                        viewModel = viewModel,
                        onPickRomForGame = onPickRomForGame,
                        onPickCustomShellSvg = onPickCustomShellSvg,
                        onPickVdpFile = onPickVdpFile
                    )
                    AppDestination.LIBRARY -> LibraryScreen(
                        uiState = uiState,
                        viewModel = viewModel,
                        onOpenDocumentPicker = onOpenDocumentPicker,
                        onOpenFolderPicker = onOpenFolderPicker,
                        onPickRomForGame = onPickRomForGame
                    )
                    AppDestination.COLORS -> LcdColorsScreen(
                        uiState = uiState,
                        viewModel = viewModel
                    )
                    AppDestination.CONTROLS -> ControlsScreen(
                        uiState = uiState,
                        viewModel = viewModel,
                        onShareWearApk = onShareWearApk,
                        onRequestNotificationPermission = onRequestNotificationPermission
                    )
                }
            }
        }

        // Top-anchored SnackbarHost so Clock Sync & status toasts never cover bottom emulator controls!
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(androidx.compose.ui.Alignment.TopCenter)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 6.dp)
        )
    }
}

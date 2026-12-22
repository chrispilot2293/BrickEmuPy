package com.brickemupy.android.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Widgets
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.data.SettingsStore
import com.brickemupy.android.model.BrickGameEntry
import com.brickemupy.android.ui.theme.BrickEmuExpressiveTheme
import kotlinx.coroutines.flow.first

/**
 * Material 3 Expressive Widget Selector Activity (reverted to clean v1.2.0 widget configuration).
 * Lists all currently loaded / playable ROMs (highlighting the currently active handheld)
 * and places the chosen device on the Android home screen with its full SVG UI and quick buttons.
 */
class BrickWidgetConfigActivity : ComponentActivity() {

    private var appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setResult(RESULT_CANCELED)
        appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        val existingCfg = WidgetPreferences.load(this, appWidgetId)

        setContent {
            var themeMode by remember { mutableStateOf("system") }
            var dynamicColor by remember { mutableStateOf(true) }
            var loadedGames by remember { mutableStateOf<List<BrickGameEntry>>(emptyList()) }
            var activeGameId by remember { mutableStateOf("") }
            var selectedGameId by remember { mutableStateOf(existingCfg?.gameId ?: "") }
            var framelessSvgButtons by remember { mutableStateOf(existingCfg?.framelessSvgButtons ?: false) }
            var fullScreenLcd by remember { mutableStateOf(existingCfg?.fullScreenLcd ?: false) }
            var showQuickButtons by remember { mutableStateOf(existingCfg?.showQuickButtons ?: true) }
            var soundEnabled by remember { mutableStateOf(existingCfg?.soundEnabled ?: true) }
            var loading by remember { mutableStateOf(true) }

            LaunchedEffect(Unit) {
                val prefs = SettingsStore(applicationContext).stateFlow.first()
                themeMode = prefs.themeMode
                dynamicColor = prefs.useDynamicColor
                activeGameId = prefs.lastGameId
                val catalog = GameRepository(applicationContext).loadCatalog(prefs)
                val playable = catalog
                    .filter { it.isPlayable }
                    .sortedWith(
                        compareByDescending<BrickGameEntry> { it.id == prefs.lastGameId }
                            .thenByDescending { it.hasExternalRom || it.isImported }
                            .thenBy { it.displayName.lowercase() }
                    )
                loadedGames = playable
                if (selectedGameId.isBlank() || playable.none { it.id == selectedGameId }) {
                    selectedGameId = playable.firstOrNull()?.id ?: ""
                }
                loading = false
            }

            BrickEmuExpressiveTheme(themeMode = themeMode, useDynamicColor = dynamicColor) {
                WidgetSelectorScreen(
                    loading = loading,
                    games = loadedGames,
                    activeGameId = activeGameId,
                    selectedGameId = selectedGameId,
                    framelessSvgButtons = framelessSvgButtons,
                    fullScreenLcd = fullScreenLcd,
                    showQuickButtons = showQuickButtons,
                    soundEnabled = soundEnabled,
                    onSelectGame = { selectedGameId = it },
                    onToggleFrameless = {
                        framelessSvgButtons = it
                        if (it) fullScreenLcd = false
                    },
                    onToggleFullScreenLcd = { fullScreenLcd = it },
                    onToggleQuickButtons = { showQuickButtons = it },
                    onToggleSound = { soundEnabled = it },
                    onConfirm = {
                        val chosen = loadedGames.firstOrNull { it.id == selectedGameId } ?: return@WidgetSelectorScreen
                        WidgetPreferences.save(
                            applicationContext,
                            BrickWidgetConfig(
                                appWidgetId = appWidgetId,
                                gameId = chosen.id,
                                gameTitle = chosen.displayName,
                                fullScreenLcd = fullScreenLcd && !framelessSvgButtons,
                                showQuickButtons = showQuickButtons,
                                framelessSvgButtons = framelessSvgButtons,
                                soundEnabled = soundEnabled
                            )
                        )
                        BrickWidgetProvider.updateWidgetNow(applicationContext, appWidgetId)
                        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                        setResult(RESULT_OK, result)
                        finish()
                    }
                )
            }
        }
    }
}

@Composable
private fun WidgetSelectorScreen(
    loading: Boolean,
    games: List<BrickGameEntry>,
    activeGameId: String,
    selectedGameId: String,
    framelessSvgButtons: Boolean,
    fullScreenLcd: Boolean,
    showQuickButtons: Boolean,
    soundEnabled: Boolean,
    onSelectGame: (String) -> Unit,
    onToggleFrameless: (Boolean) -> Unit,
    onToggleFullScreenLcd: (Boolean) -> Unit,
    onToggleQuickButtons: (Boolean) -> Unit,
    onToggleSound: (Boolean) -> Unit,
    onConfirm: () -> Unit
) {
    val cs = MaterialTheme.colorScheme

    Scaffold(
        bottomBar = {
            Surface(tonalElevation = 6.dp) {
                Button(
                    onClick = onConfirm,
                    enabled = !loading && selectedGameId.isNotBlank(),
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Icon(Icons.Rounded.Widgets, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Place Live Device on Home Screen")
                }
            }
        }
    ) { innerPadding ->
        if (loading) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                LoadingIndicator(modifier = Modifier.size(52.dp))
                Spacer(Modifier.height(12.dp))
                Text("Loading installed ROMs…", style = MaterialTheme.typography.titleMedium)
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item {
                    Column {
                        Text("Home Screen Handheld", style = MaterialTheme.typography.headlineMedium)
                        Text(
                            text = "Select any loaded ROM (${games.size} available) to run live on your home screen with its full SVG UI or frameless on-shell controls.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant
                        )
                    }
                }

                item {
                    Card(
                        shape = MaterialTheme.shapes.extraLarge,
                        colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow)
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                    Text("Frameless On-Shell Widget", style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        text = "Transparent handheld shell with taps mapped directly onto the SVG buttons (tap LCD to open app)",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                                Switch(checked = framelessSvgButtons, onCheckedChange = onToggleFrameless)
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                    Text("Full-Screen LCD Mode", style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        text = if (fullScreenLcd && !framelessSvgButtons) "Expands LCD to fill widget width" else "Shows full device SVG casing + LCD",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = fullScreenLcd && !framelessSvgButtons,
                                    enabled = !framelessSvgButtons,
                                    onCheckedChange = onToggleFullScreenLcd
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                    Text("Interactive Quick Buttons", style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        text = "Place playable handheld buttons along the bottom of the framed widget",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = showQuickButtons && !framelessSvgButtons,
                                    enabled = !framelessSvgButtons,
                                    onCheckedChange = onToggleQuickButtons
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                    Text("Live Widget Sound", style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        text = "Play real-time handheld audio directly from the home screen widget",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                                Switch(checked = soundEnabled, onCheckedChange = onToggleSound)
                            }
                        }
                    }
                }

                items(games, key = { it.id + "_" + it.fileName }) { game ->
                    val isSelected = game.id == selectedGameId
                    val isActive = game.id == activeGameId
                    Card(
                        onClick = { onSelectGame(game.id) },
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) cs.primaryContainer else cs.surfaceContainerLow
                        ),
                        border = if (isSelected) BorderStroke(2.dp, cs.primary) else null
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = game.displayName,
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (isActive) {
                                        Surface(
                                            shape = RoundedCornerShape(50),
                                            color = cs.primary
                                        ) {
                                            Text(
                                                text = "ACTIVE",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = cs.onPrimary,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                    if (game.hasExternalRom || game.isImported) {
                                        Surface(
                                            shape = RoundedCornerShape(50),
                                            color = cs.tertiaryContainer
                                        ) {
                                            Text(
                                                text = "USER ROM",
                                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                                color = cs.onTertiaryContainer,
                                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                }
                                Spacer(Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Rounded.Memory,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                        tint = cs.primary
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = "${game.core} • ${game.buttons.size} buttons",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = cs.onSurfaceVariant
                                    )
                                }
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = "Selected",
                                    tint = cs.primary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

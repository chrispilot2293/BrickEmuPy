package com.brickemupy.wear

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.brickemupy.android.emulation.AudioEngine
import com.brickemupy.android.emulation.EmulatorBridge
import com.brickemupy.android.emulation.EmulatorCallbacks
import com.brickemupy.android.model.ControlDefaults
import com.brickemupy.android.model.GlobalControlSettings
import com.brickemupy.android.renderer.BrickHandheldView
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

/**
 * Wear OS Companion Activity running BrickEmuPy natively on the watch with Full-Screen LCD Mode,
 * Full Device SVG Shell Mode, tactile controls, audio, clock sync, and live Phone <-> Watch sync.
 */
class WearMainActivity : ComponentActivity() {

    private lateinit var store: WearSyncedStore
    private lateinit var bridge: EmulatorBridge
    private lateinit var audioEngine: AudioEngine
    private var viewRef: WeakReference<BrickHandheldView>? = null
    private var currentItem: WearGameItem? = null

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        store = WearSyncedStore(applicationContext)
        bridge = EmulatorBridge(applicationContext)
        audioEngine = AudioEngine().apply {
            setMuted(store.audioMuted)
            start()
        }

        setContent {
            MaterialTheme {
                WearEmulatorApp()
            }
        }
    }

    private fun pulseHaptic() {
        val vib = vibrator ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(14L, 140))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(14L)
            }
        }
    }

    private suspend fun syncStateBackToPhone(item: WearGameItem): String = withContext(Dispatchers.IO) {
        val stateBytes = bridge.exportStateBytes()
        if (stateBytes != null) {
            store.saveLocalState(item, stateBytes)
        }
        val nodes = runCatching { Wearable.getNodeClient(applicationContext).connectedNodes.await() }
            .getOrDefault(emptyList())
        if (nodes.isEmpty()) return@withContext "No phone connected"

        val zipBytes = store.buildStateBackZip(item, stateBytes)
        val channelClient = Wearable.getChannelClient(applicationContext)
        var sent = 0
        for (node in nodes) {
            runCatching {
                val ch = channelClient.openChannel(node.id, WearSyncListenerService.PATH_STATE_BACK).await()
                val out = channelClient.getOutputStream(ch).await()
                out.use { it.write(zipBytes) }
                channelClient.close(ch).await()
                sent++
            }
        }
        if (sent > 0) "Synced state to phone" else "Phone sync failed"
    }

    private suspend fun requestSyncFromPhone(): String = withContext(Dispatchers.IO) {
        val nodes = runCatching { Wearable.getNodeClient(applicationContext).connectedNodes.await() }
            .getOrDefault(emptyList())
        if (nodes.isEmpty()) return@withContext "No phone connected"
        val msgClient = Wearable.getMessageClient(applicationContext)
        var sent = 0
        for (node in nodes) {
            runCatching {
                msgClient.sendMessage(node.id, WearSyncListenerService.PATH_REQUEST_SYNC, ByteArray(0)).await()
                sent++
            }
        }
        if (sent > 0) "Requested ROM from phone…" else "Could not reach phone"
    }

    @Composable
    private fun WearEmulatorApp() {
        val scope = rememberCoroutineScope()
        var games by remember { mutableStateOf<List<WearGameItem>>(emptyList()) }
        var activePrepared by remember { mutableStateOf<WearPreparedGame?>(null) }
        var fullScreenLcd by remember { mutableStateOf(store.fullScreenLcdMode) }
        var muted by remember { mutableStateOf(store.audioMuted) }
        var showMenu by remember { mutableStateOf(false) }
        var statusBanner by remember { mutableStateOf<String?>(null) }
        var loading by remember { mutableStateOf(true) }

        fun loadWearGame(item: WearGameItem) {
            scope.launch {
                loading = true
                showMenu = false
                // Persist current game state before switching
                currentItem?.let { prev ->
                    withContext(Dispatchers.IO) {
                        bridge.exportStateBytes()?.let { store.saveLocalState(prev, it) }
                        bridge.stopSession()
                        audioEngine.reset()
                    }
                }
                val prepared = runCatching { store.prepareGame(item) }.getOrNull()
                if (prepared == null) {
                    statusBanner = "Could not load ${item.displayName}"
                    loading = false
                    return@launch
                }
                val oldScene = activePrepared?.svgScene
                currentItem = item
                store.activeGameId = item.id
                activePrepared = prepared
                loading = false

                withContext(Dispatchers.IO) {
                    bridge.startSession(
                        configJson = prepared.resolvedConfigJson,
                        callbacks = object : EmulatorCallbacks {
                            override fun onReady() {}
                            override fun onVram(vram: ByteArray) {
                                viewRef?.get()?.updateVram(vram)
                            }
                            override fun onAudioBatch(packedEvents: ByteArray) {
                                audioEngine.submitBatch(packedEvents)
                            }
                            override fun onAudioReset() {
                                audioEngine.reset()
                            }
                            override fun onSvgElement(elementId: String, visible: Boolean) {
                                viewRef?.get()?.updateSvgOutput(elementId, visible)
                            }
                            override fun onClockSyncResult(success: Boolean, message: String) {
                                statusBanner = message
                            }
                            override fun onError(message: String) {
                                statusBanner = message
                            }
                        },
                        autoSyncClock = true,
                        initialStateBytes = prepared.initialStateBytes,
                        targetFps = 24
                    )
                }
                if (oldScene != null && oldScene !== prepared.svgScene) {
                    oldScene.recycle()
                }
            }
        }

        // Initial load
        LaunchedEffect(Unit) {
            val list = store.listGames()
            games = list
            val first = list.firstOrNull { it.id == store.activeGameId } ?: list.firstOrNull()
            if (first != null) loadWearGame(first) else loading = false
        }

        // Auto-reload whenever phone pushes a new ROM or live state bundle!
        LaunchedEffect(Unit) {
            WearSyncBus.bundleReceived.collect { syncedId ->
                val list = store.listGames()
                games = list
                fullScreenLcd = store.fullScreenLcdMode
                val target = list.firstOrNull { it.id == syncedId }
                if (target != null) {
                    statusBanner = "Saved to watch: ${target.displayName}"
                    loadWearGame(target)
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            if (showMenu) {
                WearQuickMenu(
                    games = games,
                    activeId = activePrepared?.item?.id,
                    fullScreenLcd = fullScreenLcd,
                    muted = muted,
                    onToggleFullScreen = {
                        fullScreenLcd = !fullScreenLcd
                        store.fullScreenLcdMode = fullScreenLcd
                        showMenu = false
                    },
                    onToggleMute = {
                        muted = !muted
                        store.audioMuted = muted
                        audioEngine.setMuted(muted)
                    },
                    onSyncToPhone = {
                        val item = activePrepared?.item ?: return@WearQuickMenu
                        showMenu = false
                        scope.launch { statusBanner = syncStateBackToPhone(item) }
                    },
                    onPullFromPhone = {
                        showMenu = false
                        scope.launch { statusBanner = requestSyncFromPhone() }
                    },
                    onSyncClock = {
                        bridge.syncClockToAndroidNow(force = true)
                        showMenu = false
                    },
                    onReset = {
                        bridge.reset()
                        audioEngine.reset()
                        showMenu = false
                    },
                    onSelectGame = { loadWearGame(it) },
                    onClose = { showMenu = false }
                )
            } else {
                val prepared = activePrepared
                if (prepared != null && !loading) {
                    // Edge-to-edge low-latency LCD / Handheld View running from local watch flash
                    AndroidView(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(
                                top = if (fullScreenLcd) 18.dp else 6.dp,
                                bottom = if (fullScreenLcd) 38.dp else 34.dp,
                                start = if (fullScreenLcd) 0.dp else 4.dp,
                                end = if (fullScreenLcd) 0.dp else 4.dp
                            ),
                        factory = { ctx ->
                            BrickHandheldView(ctx).apply {
                                lowPowerWatchMode = true
                                onButtonPressed = { id ->
                                    pulseHaptic()
                                    bridge.pressButton(id)
                                }
                                onButtonReleased = { id -> bridge.releaseButton(id) }
                                viewRef = WeakReference(this)
                            }
                        },
                        update = { view ->
                            view.lowPowerWatchMode = true
                            view.lcdStyle = store.lcdStyle
                            view.fullScreenLcdMode = fullScreenLcd
                            view.controlSettings = GlobalControlSettings(directFaceplateTouch = !fullScreenLcd)
                            view.scene = prepared.svgScene
                            viewRef = WeakReference(view)
                        }
                    )
                    DisposableEffect(Unit) {
                        onDispose { viewRef = null }
                    }

                    // Compact Top Menu Pill
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 4.dp)
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xAA161D1B))
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    awaitFirstDown()
                                    waitForUpOrCancellation()?.let { showMenu = true }
                                }
                            }
                            .padding(horizontal = 10.dp, vertical = 3.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = WearIcons.Menu,
                                contentDescription = "Menu",
                                tint = Color(0xFF8FF7E4),
                                modifier = Modifier.size(13.dp)
                            )
                            Text(
                                text = prepared.item.displayName,
                                fontSize = 10.sp,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    // Tactile Bottom Controls Row for Watch Play
                    val quickBtns = remember(prepared.buttonIds) { pickWatchButtons(prepared.buttonIds) }
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        quickBtns.forEach { btnId ->
                            var pressed by remember(btnId) { mutableStateOf(false) }
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(width = 38.dp, height = 30.dp)
                                    .clip(CircleShape)
                                    .background(if (pressed) Color(0xFF00A896) else Color(0xCC1E2B28))
                                    .pointerInput(btnId) {
                                        awaitEachGesture {
                                            awaitFirstDown(requireUnconsumed = false)
                                            pressed = true
                                            pulseHaptic()
                                            bridge.pressButton(btnId)
                                            try {
                                                waitForUpOrCancellation()
                                            } finally {
                                                pressed = false
                                                bridge.releaseButton(btnId)
                                            }
                                        }
                                    }
                            ) {
                                Text(
                                    text = ControlDefaults.friendlyLabel(btnId),
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            text = if (loading) "Loading…" else "Sync a ROM from Phone",
                            color = Color.White,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }

                // Transient Status Pill
                statusBanner?.let { msg ->
                    LaunchedEffect(msg) {
                        kotlinx.coroutines.delay(2400)
                        statusBanner = null
                    }
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(horizontal = 16.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xDD005047))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(msg, color = Color.White, fontSize = 11.sp, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }

    private fun pickWatchButtons(all: List<String>): List<String> {
        if (all.size <= 4) return all
        val out = mutableListOf<String>()
        val find: (List<String>) -> String? = { ks ->
            all.firstOrNull { b -> ks.any { b.lowercase().contains(it) } && b !in out }
        }
        find(listOf("btna", "left"))?.let { out.add(it) }
        find(listOf("btnb", "down", "select"))?.let { out.add(it) }
        find(listOf("rotate", "action", "fire", "start"))?.let { out.add(it) }
        find(listOf("btnc", "right"))?.let { out.add(it) }
        for (b in all) {
            if (out.size >= 4) break
            if (b !in out) out.add(b)
        }
        return out.take(4)
    }

    override fun onPause() {
        super.onPause()
        bridge.pause()
        audioEngine.reset()
        currentItem?.let { item ->
            Thread {
                bridge.exportStateBytes()?.let { store.saveLocalState(item, it) }
            }.start()
        }
    }

    override fun onResume() {
        super.onResume()
        bridge.resume()
    }

    override fun onDestroy() {
        super.onDestroy()
        bridge.stopSession()
        audioEngine.stop()
    }
}

@Composable
private fun WearQuickMenu(
    games: List<WearGameItem>,
    activeId: String?,
    fullScreenLcd: Boolean,
    muted: Boolean,
    onToggleFullScreen: () -> Unit,
    onToggleMute: () -> Unit,
    onSyncToPhone: () -> Unit,
    onPullFromPhone: () -> Unit,
    onSyncClock: () -> Unit,
    onReset: () -> Unit,
    onSelectGame: (WearGameItem) -> Unit,
    onClose: () -> Unit
) {
    ScalingLazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 22.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        item {
            Text(
                text = "BrickEmuPy Watch",
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF8FF7E4),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
        item {
            Button(onClick = onToggleFullScreen, modifier = Modifier.fillMaxWidth()) {
                Icon(
                    imageVector = if (fullScreenLcd) WearIcons.FullscreenExit else WearIcons.Fullscreen,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.size(6.dp))
                Text(if (fullScreenLcd) "Show Device Shell" else "Full-Screen LCD", fontSize = 11.sp)
            }
        }
        item {
            FilledTonalButton(onClick = onSyncToPhone, modifier = Modifier.fillMaxWidth()) {
                Icon(WearIcons.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(6.dp))
                Text("Push State to Phone", fontSize = 11.sp)
            }
        }
        item {
            FilledTonalButton(onClick = onPullFromPhone, modifier = Modifier.fillMaxWidth()) {
                Icon(WearIcons.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(6.dp))
                Text("Pull ROM from Phone", fontSize = 11.sp)
            }
        }
        item {
            FilledTonalButton(onClick = onSyncClock, modifier = Modifier.fillMaxWidth()) {
                Icon(WearIcons.Schedule, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(6.dp))
                Text("Align Watch Clock", fontSize = 11.sp)
            }
        }
        item {
            FilledTonalButton(onClick = onToggleMute, modifier = Modifier.fillMaxWidth()) {
                Icon(
                    imageVector = if (muted) WearIcons.VolumeOff else WearIcons.VolumeUp,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.size(6.dp))
                Text(if (muted) "Unmute Audio" else "Mute Audio", fontSize = 11.sp)
            }
        }
        item {
            FilledTonalButton(onClick = onReset, modifier = Modifier.fillMaxWidth()) {
                Icon(WearIcons.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(6.dp))
                Text("Reset Handheld", fontSize = 11.sp)
            }
        }
        if (games.isNotEmpty()) {
            item {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Synced & Local ROMs",
                    fontSize = 11.sp,
                    color = Color(0xFF9EC4BC),
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }
            items(games, key = { it.id }) { g ->
                FilledTonalButton(
                    onClick = { onSelectGame(g) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (g.id == activeId) "● ${g.displayName}" else g.displayName,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        item {
            Button(onClick = onClose, modifier = Modifier.fillMaxWidth()) {
                Text("Back to Game", fontSize = 11.sp)
            }
        }
    }
}

package com.brickemupy.wear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.format.DateFormat
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.compose.foundation.Canvas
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.wear.ambient.AmbientLifecycleObserver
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
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Wear OS Companion Activity supporting TWO seamless modes + Swipe/Multi-Finger Controls + Inverted AMOLED AOD:
 *  1. Real-Time Live Phone Mirror (default when paired phone is connected):
 *     - Phone runs the emulator at 100% full speed (including 4.00 MHz SPLB32 Uratama / V3!)
 *     - Streams tiny 256–512 byte raw VRAM frames + compressed Watch Speaker audio over MessageClient
 *     - Watch renders razor-sharp native vector SVG LCD locally (0% watch Python CPU!)
 *     - Swipe Right = A, Single Tap = B, Swipe Left = C, 2-Finger Tap = A+C, 2-Finger Double Tap = A+B
 *     - Angel / Umino / Morino Shell-Tap Sensor: Double Finger+Thumb Pinch Gesture, Fast Center Display Taps, or Mic Audio!
 *  2. Standalone Local Watch Mode (when away from phone or toggled in menu):
 *     - Runs directly from local watch internal storage with optimized rendering + state sync.
 *  3. Always-On Display (AOD) Ambient Mode:
 *     - Automatically renders pure #000000 AMOLED black with inverted active pixels (Pure White or selected color).
 */
class WearMainActivity : ComponentActivity(), MessageClient.OnMessageReceivedListener {

    private enum class WatchTransportMode(val shortBadge: String) {
        BLUETOOTH("BT • "),
        WIFI_DIRECT("WIFI • "),
        CLOUD_SYNC("CLOUD • "),
        LOCAL("")
    }

    private lateinit var store: WearSyncedStore
    private lateinit var bridge: EmulatorBridge
    private lateinit var audioEngine: AudioEngine
    private lateinit var networkClient: WatchNetworkMirrorClient
    private lateinit var shellTapDetector: WatchShellTapDetector
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var viewRef: WeakReference<BrickHandheldView>? = null
    private var currentItem: WearGameItem? = null
    @Volatile
    private var latestVram: ByteArray? = null
    @Volatile
    private var isLiveMirrorActive: Boolean = false
    @Volatile
    private var connectedPhoneNodeId: String? = null
    @Volatile
    private var lastVramSaveMs: Long = 0L
    @Volatile
    private var lastAmbientRedrawMs: Long = 0L
    @Volatile
    private var activeShellSensorBtn: String? = null
    @Volatile
    private var shellTapTriggerCallback: ((String, String) -> Unit)? = null

    private var transportModeState by mutableStateOf(WatchTransportMode.LOCAL)
    private var isAmbientState by mutableStateOf(false)
    private var burnInProtection by mutableStateOf(false)
    private var ambientTick by mutableIntStateOf(0)
    private var ambientVramTick by mutableIntStateOf(0)
    private var micPermissionTick by mutableIntStateOf(0)

    @Deprecated("Handled via ActivityCompat.requestPermissions for Wear OS compatibility")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 4091 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            micPermissionTick++
        }
    }

    private val ambientCallback = object : AmbientLifecycleObserver.AmbientLifecycleCallback {
        override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
            isAmbientState = true
            burnInProtection = ambientDetails.burnInProtectionRequired
            ambientTick++
            shellTapDetector.stop()
            // Mute speaker while wrist is down, but keep live VRAM updating in real time if enabled!
            audioEngine.setMuted(true)
            audioEngine.reset()
            if (!store.liveAodRefresh) {
                if (isLiveMirrorActive) {
                    stopPhoneMirrorSessionAsync()
                } else {
                    bridge.pause()
                }
            }
            val id = currentItem?.id
            val vram = latestVram
            if (id != null && vram != null) {
                ioScope.launch {
                    store.saveLastVram(id, vram)
                    BrickComplicationRefresher.requestLcdRefresh(applicationContext)
                }
            }
        }

        override fun onUpdateAmbient() {
            ambientTick++
            ambientVramTick++
        }

        override fun onExitAmbient() {
            isAmbientState = false
            audioEngine.setMuted(store.audioMuted)
            if (isLiveMirrorActive) {
                if (!store.liveAodRefresh || (!networkClient.isConnected() && connectedPhoneNodeId == null)) {
                    ioScope.launch { startPhoneMirrorSession() }
                }
            } else {
                bridge.resume()
            }
        }
    }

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
        lifecycle.addObserver(AmbientLifecycleObserver(this, ambientCallback))

        store = WearSyncedStore(applicationContext)
        bridge = EmulatorBridge(applicationContext)
        audioEngine = AudioEngine().apply {
            setMuted(store.audioMuted)
            start()
        }
        shellTapDetector = WatchShellTapDetector(applicationContext) { sourceLabel ->
            val sensorBtn = activeShellSensorBtn ?: return@WatchShellTapDetector
            runOnUiThread {
                shellTapTriggerCallback?.invoke(sensorBtn, sourceLabel)
            }
        }
        networkClient = WatchNetworkMirrorClient(
            context = applicationContext,
            onVram = { data -> handleIncomingLiveVram(data) },
            onAudio = { data -> handleIncomingLiveAudio(data) },
            onAudioReset = { audioEngine.reset() },
            onBundle = { zipBytes ->
                val syncedId = runCatching { store.unpackSyncedBundle(zipBytes) }.getOrNull()
                if (syncedId != null) {
                    WearSyncBus.notifyBundleReceived(syncedId)
                    BrickComplicationRefresher.requestLcdRefresh(applicationContext)
                }
            },
            onDisconnected = {
                if (transportModeState == WatchTransportMode.WIFI_DIRECT) {
                    transportModeState = WatchTransportMode.LOCAL
                }
            }
        )

        setContent {
            MaterialTheme {
                WearEmulatorApp()
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val sensorBtn = activeShellSensorBtn
        val mode = if (::store.isInitialized) store.shellTapSensorMode else "off"
        if (sensorBtn != null && (mode == "both" || mode == "pinch") &&
            (keyCode == KeyEvent.KEYCODE_STEM_PRIMARY || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
        ) {
            shellTapTriggerCallback?.invoke(sensorBtn, "GESTURE TAP!")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun notifyAmbientFrameIfNeeded(nowMs: Long) {
        if (isAmbientState && store.liveAodRefresh && (nowMs - lastAmbientRedrawMs >= 300L)) {
            lastAmbientRedrawMs = nowMs
            runOnUiThread { ambientVramTick++ }
        }
    }

    private fun handleIncomingLiveVram(data: ByteArray) {
        if (!isLiveMirrorActive || data.isEmpty()) return
        latestVram = data
        val now = SystemClock.uptimeMillis()
        if (isAmbientState) {
            notifyAmbientFrameIfNeeded(now)
        } else {
            viewRef?.get()?.updateVram(data)
        }
        val gameId = currentItem?.id
        if (gameId != null && now - lastVramSaveMs > 2500L) {
            lastVramSaveMs = now
            val copy = data.copyOf()
            ioScope.launch {
                store.saveLastVram(gameId, copy)
                BrickComplicationRefresher.requestLcdRefresh(applicationContext)
            }
        }
    }

    private fun handleIncomingLiveAudio(data: ByteArray) {
        if (!isLiveMirrorActive || isAmbientState || store.audioMuted || data.isEmpty()) return
        val decoded = AudioEngine.WireCodec.decode(data)
        if (decoded.isNotEmpty()) {
            audioEngine.submitBatch(decoded)
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (!isLiveMirrorActive) return
        when (messageEvent.path) {
            WearSyncListenerService.PATH_LIVE_VRAM -> handleIncomingLiveVram(messageEvent.data)
            WearSyncListenerService.PATH_LIVE_AUDIO -> handleIncomingLiveAudio(messageEvent.data)
            WearSyncListenerService.PATH_LIVE_AUDIO_RESET -> audioEngine.reset()
        }
    }

    private fun pulseHaptic(doublePulse: Boolean = false) {
        val vib = vibrator ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (doublePulse) {
                    vib.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 14L, 38L, 16L), -1))
                } else {
                    vib.vibrate(VibrationEffect.createOneShot(14L, 145))
                }
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(if (doublePulse) 28L else 14L)
            }
        }
    }

    private fun sendRemoteCommand(cmd: String) {
        if (networkClient.isConnected() && networkClient.sendInput(cmd)) {
            return
        }
        val nodeId = connectedPhoneNodeId
        val payload = cmd.toByteArray(Charsets.UTF_8)
        val client = Wearable.getMessageClient(applicationContext)
        if (nodeId != null) {
            client.sendMessage(nodeId, WearSyncListenerService.PATH_REMOTE_INPUT, payload)
        } else {
            ioScope.launch {
                val phone = findReachablePhoneNode()
                if (phone != null) {
                    connectedPhoneNodeId = phone.id
                    client.sendMessage(phone.id, WearSyncListenerService.PATH_REMOTE_INPUT, payload)
                }
            }
        }
    }

    private suspend fun findReachablePhoneNode(): com.google.android.gms.wearable.Node? {
        val connected = runCatching { Wearable.getNodeClient(applicationContext).connectedNodes.await() }
            .getOrDefault(emptyList())
        val capNodes = runCatching {
            Wearable.getCapabilityClient(applicationContext)
                .getCapability("brickemupy_phone_companion", com.google.android.gms.wearable.CapabilityClient.FILTER_REACHABLE)
                .await()
                .nodes
        }.getOrDefault(emptySet())
        val all = (connected + capNodes).distinctBy { it.id }
        return all.firstOrNull { it.isNearby } ?: all.firstOrNull()
    }

    /**
     * 3-Tier Automatic Live Mirror Connect:
     *  1. Bluetooth Nearby Wearable node (BT • ~18 FPS)
     *  2. Direct Wi-Fi / Hotspot / VPN TCP via mDNS or cached Phone IP (WIFI • ~20 FPS, works with BT OFF!)
     *  3. Wear OS Cloud Sync over Wi-Fi or LTE/5G Mobile Data (CLOUD • ~7 FPS, works across networks with BT OFF!)
     */
    private suspend fun startPhoneMirrorSession(): Boolean = withContext(Dispatchers.IO) {
        networkClient.disconnect(notify = false)
        val phone = findReachablePhoneNode()

        // Tier 1: Direct Bluetooth connected nearby phone
        if (phone != null && phone.isNearby) {
            connectedPhoneNodeId = phone.id
            val ok = runCatching {
                Wearable.getMessageClient(applicationContext)
                    .sendMessage(phone.id, WearSyncListenerService.PATH_MIRROR_START, "BT".toByteArray(Charsets.UTF_8))
                    .await()
                true
            }.getOrDefault(false)
            if (ok) {
                transportModeState = WatchTransportMode.BLUETOOTH
                return@withContext true
            }
        }

        // Tier 2: Bluetooth disconnected -> try Direct Wi-Fi / Hotspot / VPN TCP (auto-discovered via mDNS or cached IP)
        val candidates = listOfNotNull(store.lastPhoneNetworkHost)
        if (networkClient.connectAuto(candidates)) {
            connectedPhoneNodeId = null
            transportModeState = WatchTransportMode.WIFI_DIRECT
            return@withContext true
        }

        // Tier 3: Watch on Mobile Data (LTE/5G) or separate Wi-Fi -> use Wear Cloud Sync reachable phone node!
        if (phone != null) {
            connectedPhoneNodeId = phone.id
            val ok = runCatching {
                Wearable.getMessageClient(applicationContext)
                    .sendMessage(phone.id, WearSyncListenerService.PATH_MIRROR_START, "CLOUD".toByteArray(Charsets.UTF_8))
                    .await()
                true
            }.getOrDefault(false)
            if (ok) {
                transportModeState = WatchTransportMode.CLOUD_SYNC
                return@withContext true
            }
        }

        transportModeState = WatchTransportMode.LOCAL
        false
    }

    private fun stopPhoneMirrorSessionAsync() {
        networkClient.disconnect(notify = false)
        val nodeId = connectedPhoneNodeId
        if (nodeId != null) {
            runCatching {
                Wearable.getMessageClient(applicationContext)
                    .sendMessage(nodeId, WearSyncListenerService.PATH_MIRROR_STOP, ByteArray(0))
            }
        }
        transportModeState = WatchTransportMode.LOCAL
    }

    private suspend fun syncStateBackToPhone(item: WearGameItem): String = withContext(Dispatchers.IO) {
        if (isLiveMirrorActive) return@withContext "Already live-synced with phone!"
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
        if (networkClient.isConnected() && networkClient.sendInput("SYNC_REQ")) {
            return@withContext "Pulling active ROM over Wi-Fi…"
        }
        val phone = findReachablePhoneNode() ?: return@withContext "No phone reachable (BT/Wi-Fi/Cloud)"
        val ok = runCatching {
            Wearable.getMessageClient(applicationContext)
                .sendMessage(phone.id, WearSyncListenerService.PATH_REQUEST_SYNC, ByteArray(0))
                .await()
            true
        }.getOrDefault(false)
        if (ok) "Pulling active ROM from phone…" else "Could not reach phone"
    }

    @Composable
    private fun WearEmulatorApp() {
        val scope = rememberCoroutineScope()
        var games by remember { mutableStateOf<List<WearGameItem>>(emptyList()) }
        var activePrepared by remember { mutableStateOf<WearPreparedGame?>(null) }
        var fullScreenLcd by remember { mutableStateOf(store.fullScreenLcdMode) }
        var liveMirror by remember { mutableStateOf(store.liveMirrorMode) }
        var swipeControls by remember { mutableStateOf(store.swipeControlsEnabled) }
        var wfFullScreen by remember { mutableStateOf(store.watchFaceFullScreenLcd) }
        var wfArcIcons by remember { mutableStateOf(store.watchFaceArcIcons) }
        var liveAodRefresh by remember { mutableStateOf(store.liveAodRefresh) }
        var wfAodColorId by remember { mutableStateOf(store.watchFaceAodColorId) }
        var shellTapMode by remember { mutableStateOf(store.shellTapSensorMode) }
        var muted by remember { mutableStateOf(store.audioMuted) }
        var showMenu by remember { mutableStateOf(false) }
        var statusBanner by remember { mutableStateOf<String?>(null) }
        var gestureHud by remember { mutableStateOf<String?>(null) }
        var gestureHudJob by remember { mutableStateOf<Job?>(null) }
        var loading by remember { mutableStateOf(true) }

        fun flashGestureHud(label: String) {
            gestureHudJob?.cancel()
            gestureHud = label
            gestureHudJob = scope.launch {
                delay(480L)
                gestureHud = null
            }
        }

        fun loadWearGame(item: WearGameItem, useLiveMirror: Boolean) {
            scope.launch {
                loading = true
                showMenu = false

                // Stop any previous local Python session cleanly
                currentItem?.let { prev ->
                    if (!isLiveMirrorActive) {
                        withContext(Dispatchers.IO) {
                            bridge.exportStateBytes()?.let { store.saveLocalState(prev, it) }
                            bridge.stopSession()
                            audioEngine.reset()
                        }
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

                // Pre-fill cached VRAM immediately so display is never blank while connecting
                store.loadLastVram(item.id)?.let { cached ->
                    viewRef?.get()?.updateVram(cached)
                }

                if (useLiveMirror) {
                    // Phone-powered Real-Time Mirror: 0% watch Python CPU, full 4 MHz SPLB32 speed!
                    withContext(Dispatchers.IO) {
                        bridge.stopSession()
                        audioEngine.reset()
                    }
                    isLiveMirrorActive = true
                    val ok = startPhoneMirrorSession()
                    if (ok) {
                        when (transportModeState) {
                            WatchTransportMode.WIFI_DIRECT -> statusBanner = "Connected via Wi-Fi Direct"
                            WatchTransportMode.CLOUD_SYNC -> statusBanner = "Connected via Wi-Fi / Mobile Cloud"
                            else -> {}
                        }
                    } else {
                        // Phone unreachable on BT, Wi-Fi, and Cloud -> fall back seamlessly to Standalone Local Watch Mode!
                        isLiveMirrorActive = false
                        liveMirror = false
                        statusBanner = "Phone offline — running locally"
                        startLocalEmulation(prepared) { msg -> statusBanner = msg }
                    }
                } else {
                    isLiveMirrorActive = false
                    stopPhoneMirrorSessionAsync()
                    startLocalEmulation(prepared) { msg -> statusBanner = msg }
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
            if (first != null) {
                loadWearGame(first, useLiveMirror = liveMirror)
            } else {
                loading = false
            }
        }

        // Auto-reload whenever phone pushes a new ROM / SVG bundle
        LaunchedEffect(Unit) {
            WearSyncBus.bundleReceived.collect { syncedId ->
                val list = store.listGames()
                games = list
                fullScreenLcd = store.fullScreenLcdMode
                val target = list.firstOrNull { it.id == syncedId }
                if (target != null && (currentItem?.id != target.id || !isLiveMirrorActive)) {
                    statusBanner = if (liveMirror) "Live Mirror: ${target.displayName}" else "Saved to watch: ${target.displayName}"
                    loadWearGame(target, useLiveMirror = liveMirror)
                }
            }
        }

        // Also forward background-service live VRAM events if any arrive via WearSyncBus
        LaunchedEffect(Unit) {
            WearSyncBus.liveVramReceived.collect { vram ->
                if (isLiveMirrorActive) {
                    viewRef?.get()?.updateVram(vram)
                }
            }
        }

        fun pressActiveButton(id: String) {
            pulseHaptic()
            if (isLiveMirrorActive) {
                sendRemoteCommand("P:$id")
            } else {
                bridge.pressButton(id)
            }
        }

        fun releaseActiveButton(id: String) {
            if (isLiveMirrorActive) {
                sendRemoteCommand("R:$id")
            } else {
                bridge.releaseButton(id)
            }
        }

        fun pulseActiveButton(id: String?, hudLabel: String) {
            if (id == null) return
            pulseHaptic(doublePulse = false)
            flashGestureHud(hudLabel)
            if (isLiveMirrorActive) {
                sendRemoteCommand("PULSE:$id")
            } else {
                scope.launch {
                    bridge.pressButton(id)
                    delay(130L)
                    bridge.releaseButton(id)
                }
            }
        }

        fun comboActiveButtons(id1: String?, id2: String?, hudLabel: String) {
            val btns = listOfNotNull(id1, id2).distinct()
            if (btns.isEmpty()) return
            pulseHaptic(doublePulse = true)
            flashGestureHud(hudLabel)
            if (isLiveMirrorActive) {
                sendRemoteCommand("COMBO:${btns.joinToString(",")}")
            } else {
                scope.launch {
                    btns.forEach { bridge.pressButton(it) }
                    delay(165L)
                    btns.forEach { bridge.releaseButton(it) }
                }
            }
        }

        fun triggerShellTapBurst(sensorBtn: String, hudLabel: String) {
            pulseHaptic(doublePulse = true)
            flashGestureHud("⚡ $hudLabel")
            if (isLiveMirrorActive) {
                sendRemoteCommand("BURST:$sensorBtn")
            } else {
                scope.launch {
                    repeat(3) {
                        bridge.pressButton(sensorBtn)
                        delay(65L)
                        bridge.releaseButton(sensorBtn)
                        delay(65L)
                    }
                }
            }
        }

        val currentShellSensorBtn = remember(activePrepared) {
            activePrepared?.buttonIds?.let { ControlDefaults.resolveShellTapSensor(it) }
        }
        LaunchedEffect(currentShellSensorBtn, shellTapMode, isAmbientState, showMenu, micPermissionTick) {
            activeShellSensorBtn = currentShellSensorBtn
            shellTapTriggerCallback = { btn, label -> triggerShellTapBurst(btn, label) }
            val armed = currentShellSensorBtn != null && !isAmbientState && !showMenu && shellTapMode != "off"
            if (armed) {
                val enablePinch = shellTapMode == "both" || shellTapMode == "pinch"
                val enableAudio = shellTapMode == "audio"
                shellTapDetector.start(enablePinchImu = enablePinch, enableMicAudio = enableAudio)
            } else {
                shellTapDetector.stop()
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            if (isAmbientState) {
                val prepared = activePrepared
                val tick = ambientTick
                val liveFrameTick = ambientVramTick
                val is24h = DateFormat.is24HourFormat(this@WearMainActivity)
                val nowStr = remember(tick, is24h) {
                    LocalTime.now().format(DateTimeFormatter.ofPattern(if (is24h) "HH:mm" else "h:mm"))
                }
                val aodPixelColor = store.resolveWatchFaceAodPixelColor()
                val shiftX = if (burnInProtection) ((tick % 5) - 2) * 1.4f else 0f
                val shiftY = if (burnInProtection) (((tick / 5) % 5) - 2) * 1.4f else 0f

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                ) {
                    if (prepared != null) {
                        Canvas(
                            modifier = Modifier.fillMaxSize()
                        ) {
                            // Subscribe to liveFrameTick so AMOLED AOD animates in real time!
                            @Suppress("UNUSED_VARIABLE")
                            val triggerRedraw = liveFrameTick
                            drawIntoCanvas { c ->
                                prepared.svgScene.drawWatchFaceScene(
                                    canvas = c.nativeCanvas,
                                    drawBounds = RectF(0f, 0f, size.width, size.height),
                                    vram = latestVram,
                                    style = store.lcdStyle,
                                    fullScreenLcd = true,
                                    isAmbient = true,
                                    ambientPixelColor = aodPixelColor,
                                    burnInShiftX = shiftX,
                                    burnInShiftY = shiftY,
                                    wrapIconsInArc = wfArcIcons,
                                    fillCircularBackground = false,
                                    topInsetFrac = 0.095f,
                                    bottomInsetFrac = 0f
                                )
                            }
                        }
                    }
                    Text(
                        text = nowStr,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(aodPixelColor),
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 6.dp)
                    )
                }
            } else if (showMenu) {
                WearQuickMenu(
                    games = games,
                    activeId = activePrepared?.item?.id,
                    fullScreenLcd = fullScreenLcd,
                    liveMirror = liveMirror,
                    swipeControls = swipeControls,
                    wfFullScreen = wfFullScreen,
                    wfArcIcons = wfArcIcons,
                    liveAodRefresh = liveAodRefresh,
                    wfAodColorLabel = store.aodColorDisplayName(wfAodColorId),
                    shellTapLabel = store.shellTapModeDisplayName(shellTapMode),
                    hasShellTapSensor = currentShellSensorBtn != null,
                    muted = muted,
                    onToggleLiveMirror = {
                        val next = !liveMirror
                        liveMirror = next
                        store.liveMirrorMode = next
                        val item = activePrepared?.item ?: games.firstOrNull()
                        if (item != null) {
                            loadWearGame(item, useLiveMirror = next)
                        } else {
                            showMenu = false
                        }
                    },
                    onToggleSwipeControls = {
                        val next = !swipeControls
                        swipeControls = next
                        store.swipeControlsEnabled = next
                    },
                    onToggleFullScreen = {
                        fullScreenLcd = !fullScreenLcd
                        store.fullScreenLcdMode = fullScreenLcd
                        showMenu = false
                    },
                    onToggleWatchFaceShell = {
                        val next = !wfFullScreen
                        wfFullScreen = next
                        store.watchFaceFullScreenLcd = next
                        BrickComplicationRefresher.requestLcdRefresh(applicationContext)
                    },
                    onToggleArcIcons = {
                        val next = !wfArcIcons
                        wfArcIcons = next
                        store.watchFaceArcIcons = next
                        BrickComplicationRefresher.requestLcdRefresh(applicationContext)
                    },
                    onToggleLiveAod = {
                        val next = !liveAodRefresh
                        liveAodRefresh = next
                        store.liveAodRefresh = next
                    },
                    onCycleWatchFaceAodColor = {
                        wfAodColorId = store.cycleWatchFaceAodColor()
                        BrickComplicationRefresher.requestLcdRefresh(applicationContext)
                    },
                    onCycleShellTapMode = {
                        val next = store.cycleShellTapMode()
                        shellTapMode = next
                        if (next == "audio" &&
                            ContextCompat.checkSelfPermission(this@WearMainActivity, Manifest.permission.RECORD_AUDIO)
                            != PackageManager.PERMISSION_GRANTED
                        ) {
                            ActivityCompat.requestPermissions(
                                this@WearMainActivity,
                                arrayOf(Manifest.permission.RECORD_AUDIO),
                                4091
                            )
                        }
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
                        if (isLiveMirrorActive) sendRemoteCommand("CLOCK")
                        else bridge.syncClockToAndroidNow(force = true)
                        showMenu = false
                    },
                    onReset = {
                        if (isLiveMirrorActive) sendRemoteCommand("RESET")
                        else {
                            bridge.reset()
                            audioEngine.reset()
                        }
                        showMenu = false
                    },
                    onSelectGame = { selected ->
                        // Selecting a specific local watch ROM switches cleanly to Standalone Local Mode
                        liveMirror = false
                        store.liveMirrorMode = false
                        loadWearGame(selected, useLiveMirror = false)
                    },
                    onExitApp = { finish() },
                    onClose = { showMenu = false }
                )
            } else {
                val prepared = activePrepared
                if (prepared != null && !loading) {
                    val (btnA, btnB, btnC) = remember(prepared.buttonIds) {
                        ControlDefaults.resolveAbcButtons(prepared.buttonIds)
                    }
                    val shellSensorBtn = remember(prepared.buttonIds) {
                        ControlDefaults.resolveShellTapSensor(prepared.buttonIds)
                    }
                    val rapidCenterTracker = remember { RapidCenterTapTracker() }
                    val useCircularFill = fullScreenLcd && wfArcIcons && prepared.svgScene.circularLayout != null

                    // Edge-to-edge crisp LCD / Handheld View
                    AndroidView(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(
                                top = if (useCircularFill) 0.dp else if (fullScreenLcd) 18.dp else 6.dp,
                                bottom = if (useCircularFill) 0.dp else if (fullScreenLcd) 38.dp else 34.dp,
                                start = if (fullScreenLcd) 0.dp else 4.dp,
                                end = if (fullScreenLcd) 0.dp else 4.dp
                            ),
                        factory = { ctx ->
                            BrickHandheldView(ctx).apply {
                                lowPowerWatchMode = true
                                circularArcIconsMode = wfArcIcons
                                onButtonPressed = { id -> pressActiveButton(id) }
                                onButtonReleased = { id -> releaseActiveButton(id) }
                                viewRef = WeakReference(this)
                            }
                        },
                        update = { view ->
                            val sceneChanged = view.scene !== prepared.svgScene
                            view.lowPowerWatchMode = true
                            view.lcdStyle = store.lcdStyle
                            view.fullScreenLcdMode = fullScreenLcd
                            view.circularArcIconsMode = wfArcIcons
                            view.controlSettings = GlobalControlSettings(
                                directFaceplateTouch = !fullScreenLcd && !swipeControls
                            )
                            view.scene = prepared.svgScene
                            if (sceneChanged) {
                                (latestVram ?: store.loadLastVram(prepared.item.id))?.let { view.updateVram(it) }
                            }
                            viewRef = WeakReference(view)
                        }
                    )
                    DisposableEffect(Unit) {
                        onDispose { viewRef = null }
                    }

                    // Transparent Display Gesture Surface (always active in pure Arc Icon mode or when Swipe Controls are ON):
                    //   Swipe Right       -> A (move icon select forward)
                    //   Single Tap        -> B (select / confirm)
                    //   Fast Center Taps  -> Shell Tap Sensor (fend off Angel/Umino/Morino predators!)
                    //   Swipe Left        -> C (cancel / exit menu)
                    //   Two-Finger Tap    -> A + C (sound / combo)
                    //   2-Finger 2x Tap   -> A + B (pause / clock set)
                    //   Long Press (550ms)-> Open Watch Quick Menu
                    if (swipeControls || useCircularFill) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(
                                    top = if (useCircularFill) 0.dp else 24.dp,
                                    bottom = if (useCircularFill) 0.dp else 38.dp
                                )
                                .pointerInput(btnA, btnB, btnC, shellSensorBtn, shellTapMode, liveMirror, useCircularFill) {
                                    val swipeMinPx = 34.dp.toPx()
                                    val tapMaxMovePx = 22.dp.toPx()
                                    val doubleTwoFingerWindowMs = 320L
                                    val longPressMs = 550L
                                    var lastTwoFingerUpMs = 0L
                                    var pendingTwoFingerJob: Job? = null

                                    awaitEachGesture {
                                        val firstDown = awaitFirstDown(requireUnconsumed = false)
                                        val startPos = firstDown.position
                                        val downMs = SystemClock.uptimeMillis()
                                        var lastPos = startPos
                                        var maxPointers = 1
                                        var maxMove = 0f
                                        var longPressTriggered = false

                                        val longPressJob = scope.launch {
                                            delay(longPressMs)
                                            if (maxPointers == 1 && maxMove <= tapMaxMovePx) {
                                                longPressTriggered = true
                                                pulseHaptic(doublePulse = true)
                                                showMenu = true
                                            }
                                        }

                                        while (true) {
                                            val event = awaitPointerEvent()
                                            val pressedCount = event.changes.count { it.pressed }
                                            if (pressedCount > maxPointers) {
                                                maxPointers = pressedCount
                                                if (maxPointers >= 2) longPressJob.cancel()
                                            }
                                            event.changes.firstOrNull { it.id == firstDown.id }?.let { ch ->
                                                lastPos = ch.position
                                                val dist = (lastPos - startPos).getDistance()
                                                if (dist > maxMove) {
                                                    maxMove = dist
                                                    if (maxMove > tapMaxMovePx) longPressJob.cancel()
                                                }
                                            }
                                            if (maxPointers >= 2 || maxMove > viewConfiguration.touchSlop) {
                                                event.changes.forEach { it.consume() }
                                            }
                                            if (pressedCount == 0) break
                                        }
                                        longPressJob.cancel()
                                        if (longPressTriggered) return@awaitEachGesture

                                        val upMs = SystemClock.uptimeMillis()
                                        if (maxPointers >= 2) {
                                            if (lastTwoFingerUpMs > 0L && (upMs - lastTwoFingerUpMs) <= doubleTwoFingerWindowMs) {
                                                pendingTwoFingerJob?.cancel()
                                                pendingTwoFingerJob = null
                                                lastTwoFingerUpMs = 0L
                                                comboActiveButtons(btnA, btnB, "A + B")
                                            } else {
                                                lastTwoFingerUpMs = upMs
                                                pendingTwoFingerJob?.cancel()
                                                pendingTwoFingerJob = scope.launch {
                                                    delay(doubleTwoFingerWindowMs)
                                                    lastTwoFingerUpMs = 0L
                                                    comboActiveButtons(btnA, btnC, "A + C")
                                                }
                                            }
                                        } else if (upMs - downMs < longPressMs) {
                                            val dx = lastPos.x - startPos.x
                                            val dy = lastPos.y - startPos.y
                                            when {
                                                dx >= swipeMinPx && abs(dx) > abs(dy) * 1.15f -> {
                                                    rapidCenterTracker.reset()
                                                    pulseActiveButton(btnA, "→ A")
                                                }
                                                dx <= -swipeMinPx && abs(dx) > abs(dy) * 1.15f -> {
                                                    rapidCenterTracker.reset()
                                                    pulseActiveButton(btnC, "← C")
                                                }
                                                maxMove <= tapMaxMovePx -> {
                                                    val centerDist = hypot(
                                                        (lastPos.x - size.width * 0.5f).toDouble(),
                                                        (lastPos.y - size.height * 0.5f).toDouble()
                                                    ).toFloat()
                                                    val centerRadius = kotlin.math.min(size.width, size.height) * 0.34f
                                                    val rapidEnabled = shellSensorBtn != null &&
                                                        (shellTapMode == "both" || shellTapMode == "rapid_tap")
                                                    if (rapidEnabled && centerDist <= centerRadius &&
                                                        rapidCenterTracker.recordCenterTap(upMs)
                                                    ) {
                                                        triggerShellTapBurst(shellSensorBtn!!, "SHELL TAP!")
                                                    } else {
                                                        pulseActiveButton(btnB, "• B")
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                        )
                    }

                    // Top Menu Pill & Bottom Overlay Buttons are HIDDEN when Arc Edge Icons are enabled
                    // so the LCD & curved edge icons fill 100% of the round display (long-press opens Menu!)
                    if (!useCircularFill) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 4.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xBB161D1B))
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
                                    tint = if (liveMirror) Color(0xFF7CFFB2) else Color(0xFF8FF7E4),
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = (if (liveMirror) transportModeState.shortBadge.ifEmpty { "LIVE • " } else "") + prepared.item.displayName,
                                    fontSize = 10.sp,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        // Tactile Bottom Controls Row for Watch Play
                        val quickBtns = remember(prepared.buttonIds) {
                            selectWatchButtons(prepared.buttonIds)
                        }
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            quickBtns.forEach { btnId ->
                                var pressed by remember(btnId) { mutableStateOf(false) }
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .size(width = 40.dp, height = 30.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (pressed) Color(0xFF4ED8C0) else Color(0xCC263330)
                                        )
                                        .pointerInput(btnId, liveMirror) {
                                            awaitEachGesture {
                                                awaitFirstDown(requireUnconsumed = false)
                                                pressed = true
                                                pressActiveButton(btnId)
                                                waitForUpOrCancellation()
                                                pressed = false
                                                releaseActiveButton(btnId)
                                            }
                                        }
                                ) {
                                    Text(
                                        text = ControlDefaults.friendlyLabel(btnId).take(4),
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (pressed) Color.Black else Color.White,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }

                    // Brief Gesture Feedback HUD Pill
                    gestureHud?.let { hud ->
                        Box(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xAA0D201B))
                                .padding(horizontal = 10.dp, vertical = 3.dp)
                        ) {
                            Text(
                                text = hud,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF7CFFB2)
                            )
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = if (loading) "Loading…" else "Sync a ROM from Phone",
                            color = Color.White,
                            fontSize = 12.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = { showMenu = true }) {
                            Text("Menu", fontSize = 11.sp)
                        }
                    }
                }

                statusBanner?.let { msg ->
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xDD101614))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .pointerInput(msg) {
                                awaitEachGesture {
                                    awaitFirstDown()
                                    statusBanner = null
                                }
                            }
                    ) {
                        Text(
                            text = msg,
                            color = Color(0xFF8FF7E4),
                            fontSize = 10.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }

    private suspend fun startLocalEmulation(prepared: WearPreparedGame, onStatus: (String) -> Unit) {
        withContext(Dispatchers.IO) {
            bridge.startSession(
                configJson = prepared.resolvedConfigJson,
                callbacks = object : EmulatorCallbacks {
                    override fun onReady() {}
                    override fun onVram(vram: ByteArray) {
                        if (!isLiveMirrorActive) {
                            latestVram = vram
                            if (isAmbientState) {
                                notifyAmbientFrameIfNeeded(SystemClock.uptimeMillis())
                            } else {
                                viewRef?.get()?.updateVram(vram)
                            }
                        }
                    }
                    override fun onAudioBatch(packedEvents: ByteArray) {
                        if (!isLiveMirrorActive && !isAmbientState) audioEngine.submitBatch(packedEvents)
                    }
                    override fun onAudioReset() {
                        audioEngine.reset()
                    }
                    override fun onSvgElement(elementId: String, visible: Boolean) {
                        viewRef?.get()?.updateSvgOutput(elementId, visible)
                    }
                    override fun onClockSyncResult(success: Boolean, message: String) {
                        onStatus(message)
                    }
                    override fun onError(message: String) {
                        onStatus(message)
                    }
                },
                autoSyncClock = true,
                initialStateBytes = prepared.initialStateBytes,
                targetFps = if (prepared.item.core.equals("SPLB32", ignoreCase = true)) 15 else 24
            )
        }
    }

    private fun selectWatchButtons(all: List<String>): List<String> {
        if (all.size <= 4) return all
        val out = mutableListOf<String>()
        val pick: (List<String>) -> String? = { keys ->
            all.firstOrNull { b -> keys.any { b.lowercase().contains(it) } && b !in out }
        }
        pick(listOf("left", "btna"))?.let { out.add(it) }
        pick(listOf("center", "rotate", "btnb", "action", "down"))?.let { out.add(it) }
        pick(listOf("right", "btnc"))?.let { out.add(it) }
        pick(listOf("start", "onoff", "select"))?.let { out.add(it) }
        for (b in all) {
            if (out.size >= 4) break
            if (b !in out) out.add(b)
        }
        return out.take(4)
    }

    override fun onPause() {
        super.onPause()
        WatchFaceLiveUpdater.setWearActivityForeground(false)
        shellTapDetector.stop()
        Wearable.getMessageClient(this).removeListener(this)
        audioEngine.reset()
        val id = currentItem?.id
        val vram = latestVram
        if (id != null && vram != null) {
            ioScope.launch {
                store.saveLastVram(id, vram)
                BrickComplicationRefresher.requestLcdRefresh(applicationContext)
            }
        }
        if (isLiveMirrorActive) {
            stopPhoneMirrorSessionAsync()
        } else {
            bridge.pause()
            currentItem?.let { item ->
                Thread {
                    bridge.exportStateBytes()?.let { store.saveLocalState(item, it) }
                }.start()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        WatchFaceLiveUpdater.setWearActivityForeground(true)
        Wearable.getMessageClient(this).addListener(this)
        if (isLiveMirrorActive) {
            ioScope.launch { startPhoneMirrorSession() }
        } else {
            bridge.resume()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        WatchFaceLiveUpdater.setWearActivityForeground(false)
        shellTapDetector.stop()
        Wearable.getMessageClient(this).removeListener(this)
        networkClient.disconnect(notify = false)
        if (isLiveMirrorActive) stopPhoneMirrorSessionAsync()
        bridge.stopSession()
        audioEngine.stop()
    }
}

@Composable
private fun WearQuickMenu(
    games: List<WearGameItem>,
    activeId: String?,
    fullScreenLcd: Boolean,
    liveMirror: Boolean,
    swipeControls: Boolean,
    wfFullScreen: Boolean,
    wfArcIcons: Boolean,
    liveAodRefresh: Boolean,
    wfAodColorLabel: String,
    shellTapLabel: String,
    hasShellTapSensor: Boolean,
    muted: Boolean,
    onToggleLiveMirror: () -> Unit,
    onToggleSwipeControls: () -> Unit,
    onToggleFullScreen: () -> Unit,
    onToggleWatchFaceShell: () -> Unit,
    onToggleArcIcons: () -> Unit,
    onToggleLiveAod: () -> Unit,
    onCycleWatchFaceAodColor: () -> Unit,
    onCycleShellTapMode: () -> Unit,
    onToggleMute: () -> Unit,
    onSyncToPhone: () -> Unit,
    onPullFromPhone: () -> Unit,
    onSyncClock: () -> Unit,
    onReset: () -> Unit,
    onSelectGame: (WearGameItem) -> Unit,
    onExitApp: () -> Unit,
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
            Button(onClick = onToggleLiveMirror, modifier = Modifier.fillMaxWidth()) {
                Icon(WearIcons.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(6.dp))
                Text(
                    text = if (liveMirror) "Mode: Live Phone Mirror" else "Mode: Standalone Watch",
                    fontSize = 11.sp
                )
            }
        }
        item {
            FilledTonalButton(onClick = onToggleSwipeControls, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = if (swipeControls) "Swipe Controls: ON" else "Swipe Controls: OFF",
                    fontSize = 11.sp
                )
            }
        }
        if (swipeControls || wfArcIcons) {
            item {
                Text(
                    text = "→ A • Tap B • ← C • Hold = Menu\n2-Tap A+C • 2×2-Tap A+B",
                    fontSize = 9.sp,
                    color = Color(0xFF9EC4BC),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        item {
            FilledTonalButton(onClick = onCycleShellTapMode, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Shell Tap: $shellTapLabel",
                    fontSize = 11.sp
                )
            }
        }
        item {
            Text(
                text = if (hasShellTapSensor) {
                    "Angel/Umino/Morino active: double pinch finger+thumb or tap center fast to fend off predators"
                } else {
                    "For Angel/Umino/Morino predators: pinch gesture, fast center taps, or mic tap"
                },
                fontSize = 9.sp,
                color = Color(0xFF9EC4BC),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
        item {
            FilledTonalButton(onClick = onToggleFullScreen, modifier = Modifier.fillMaxWidth()) {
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
            FilledTonalButton(onClick = onToggleArcIcons, modifier = Modifier.fillMaxWidth()) {
                Text(if (wfArcIcons) "Arc Edge Icons: ON" else "Arc Edge Icons: OFF", fontSize = 11.sp)
            }
        }
        item {
            FilledTonalButton(onClick = onToggleLiveAod, modifier = Modifier.fillMaxWidth()) {
                Text(if (liveAodRefresh) "Live AOD Refresh: ON" else "Live AOD Refresh: OFF", fontSize = 11.sp)
            }
        }
        item {
            FilledTonalButton(onClick = onCycleWatchFaceAodColor, modifier = Modifier.fillMaxWidth()) {
                Text("AOD Pixels: $wfAodColorLabel", fontSize = 11.sp)
            }
        }
        item {
            FilledTonalButton(onClick = onToggleWatchFaceShell, modifier = Modifier.fillMaxWidth()) {
                Text(if (wfFullScreen) "Watch Face: Fill LCD" else "Watch Face: Shell", fontSize = 11.sp)
            }
        }
        if (!liveMirror) {
            item {
                FilledTonalButton(onClick = onSyncToPhone, modifier = Modifier.fillMaxWidth()) {
                    Icon(WearIcons.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("Push State to Phone", fontSize = 11.sp)
                }
            }
        }
        item {
            FilledTonalButton(onClick = onPullFromPhone, modifier = Modifier.fillMaxWidth()) {
                Icon(WearIcons.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(6.dp))
                Text("Pull Active ROM", fontSize = 11.sp)
            }
        }
        item {
            FilledTonalButton(onClick = onSyncClock, modifier = Modifier.fillMaxWidth()) {
                Icon(WearIcons.Schedule, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(6.dp))
                Text("Align Clock", fontSize = 11.sp)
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
                Text(if (muted) "Unmute Watch Audio" else "Mute Watch Audio", fontSize = 11.sp)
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
                    text = "Offline Local ROMs",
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
        item {
            FilledTonalButton(onClick = onExitApp, modifier = Modifier.fillMaxWidth()) {
                Text("Exit App", fontSize = 11.sp)
            }
        }
    }
}

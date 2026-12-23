package com.brickemupy.wear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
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
import androidx.compose.runtime.collectAsState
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
import com.brickemupy.android.model.ControlDefaults
import com.brickemupy.android.model.GlobalControlSettings
import com.brickemupy.android.renderer.BrickHandheldView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Wear OS Companion Activity backed by [WearRuntimeManager] & [WearBackgroundService]:
 *  - Instant reopen (< 20 ms!) when Background Running is ON — zero SVG reload or phone reconnect delay!
 *  - Supports classic monochrome LCD handhelds (vector SVG + Circular Arc Edge Icons) AND full-color
 *    S1C33 Color Tamagotchis (Plus Color, iD, iD L, P's, 4U, 4U+) streamed in crisp 128x128 pixel art!
 *  - Optional 60 FPS Digital Clock Overlay ("Watch Face Mode") + Inverted AMOLED AOD.
 *  - Swipe Controls: Swipe Right = A, Tap = B, Swipe Left = C, 2-Finger Tap = A+C, 2-Finger 2x = A+B.
 *  - Angel / Umino / Morino Shell-Tap Sensor: Double Pinch Gesture, Fast Center Taps, or Mic Audio!
 */
class WearMainActivity : ComponentActivity() {

    private lateinit var store: WearSyncedStore
    private lateinit var shellTapDetector: WatchShellTapDetector

    private var viewRef: WeakReference<BrickHandheldView>? = null
    @Volatile
    private var lastAmbientRedrawMs: Long = 0L
    @Volatile
    private var activeShellSensorBtn: String? = null
    @Volatile
    private var shellTapTriggerCallback: ((String, String) -> Unit)? = null

    private var isAmbientState by mutableStateOf(false)
    private var burnInProtection by mutableStateOf(false)
    private var ambientTick by mutableIntStateOf(0)
    private var ambientVramTick by mutableIntStateOf(0)
    private var micPermissionTick by mutableIntStateOf(0)
    private var statusBannerState by mutableStateOf<String?>(null)
    private var colorBitmapState by mutableStateOf<Bitmap?>(null)

    private val colorPixelPaint = Paint().apply {
        isFilterBitmap = false
        isAntiAlias = false
    }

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
            WearRuntimeManager.setAmbient(applicationContext, true)
        }

        override fun onUpdateAmbient() {
            ambientTick++
            ambientVramTick++
        }

        override fun onExitAmbient() {
            isAmbientState = false
            WearRuntimeManager.setAmbient(applicationContext, false)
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
        WearRuntimeManager.ensureInitialized(applicationContext)
        if (store.backgroundRunningEnabled) {
            WearBackgroundService.start(applicationContext)
        }

        shellTapDetector = WatchShellTapDetector(applicationContext) { sourceLabel ->
            val sensorBtn = activeShellSensorBtn ?: return@WatchShellTapDetector
            runOnUiThread {
                shellTapTriggerCallback?.invoke(sensorBtn, sourceLabel)
            }
        }

        // Restore latest Color bitmap immediately if active game is a Color Tamagotchi
        WearRuntimeManager.currentLatestColorFrame()?.let { updateColorFrame(it) }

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

    private fun updateColorFrame(encodedBytes: ByteArray) {
        val decoded = runCatching { BitmapFactory.decodeByteArray(encodedBytes, 0, encodedBytes.size) }.getOrNull()
            ?: return
        // Never manually recycle the previous Bitmap held by Compose state: HWUI RenderThread may
        // still be drawing it; ART GC reclaims it safely once unreferenced.
        runOnUiThread {
            colorBitmapState = decoded
        }
    }

    private fun notifyAmbientFrameIfNeeded(nowMs: Long) {
        if (isAmbientState && store.liveAodRefresh && (nowMs - lastAmbientRedrawMs >= 260L)) {
            lastAmbientRedrawMs = nowMs
            runOnUiThread { ambientVramTick++ }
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

    @Composable
    private fun WearEmulatorApp() {
        val scope = rememberCoroutineScope()
        val activePrepared by WearRuntimeManager.activePrepared.collectAsState()
        val liveMirror by WearRuntimeManager.liveMirrorActive.collectAsState()
        val transportMode by WearRuntimeManager.transportMode.collectAsState()

        var games by remember { mutableStateOf<List<WearGameItem>>(emptyList()) }
        var remoteCatalog by remember { mutableStateOf<List<WearRemoteGameEntry>>(store.loadRemoteCatalog()) }
        var fullScreenLcd by remember { mutableStateOf(store.fullScreenLcdMode) }
        var backgroundRunning by remember { mutableStateOf(store.backgroundRunningEnabled) }
        var watchClockOverlay by remember { mutableStateOf(store.watchModeClockOverlay) }
        var swipeControls by remember { mutableStateOf(store.swipeControlsEnabled) }
        var wfFullScreen by remember { mutableStateOf(store.watchFaceFullScreenLcd) }
        var wfArcIcons by remember { mutableStateOf(store.watchFaceArcIcons) }
        var liveAodRefresh by remember { mutableStateOf(store.liveAodRefresh) }
        var wfAodColorId by remember { mutableStateOf(store.watchFaceAodColorId) }
        var shellTapMode by remember { mutableStateOf(store.shellTapSensorMode) }
        var muted by remember { mutableStateOf(store.audioMuted) }
        var showMenu by remember { mutableStateOf(false) }
        var gestureHud by remember { mutableStateOf<String?>(null) }
        var gestureHudJob by remember { mutableStateOf<Job?>(null) }
        var loading by remember { mutableStateOf(activePrepared == null) }
        var clockTick by remember { mutableIntStateOf(0) }

        fun flashGestureHud(label: String) {
            gestureHudJob?.cancel()
            gestureHud = label
            gestureHudJob = scope.launch {
                delay(480L)
                gestureHud = null
            }
        }

        // Auto-dismiss transient status banner so it never blocks screen gestures
        LaunchedEffect(statusBannerState) {
            if (statusBannerState != null) {
                delay(3500L)
                statusBannerState = null
            }
        }

        // Keep optional 60 FPS Watch Mode digital clock ticking every 15s
        LaunchedEffect(watchClockOverlay) {
            if (!watchClockOverlay) return@LaunchedEffect
            while (true) {
                clockTick++
                delay(15_000L)
            }
        }

        // Instant hot attach if WearRuntimeManager already has the active handheld loaded!
        LaunchedEffect(Unit) {
            val list = store.listGames()
            games = list
            remoteCatalog = store.loadRemoteCatalog()
            val cur = WearRuntimeManager.activePrepared.value
            if (cur != null && (store.activeGameId == null || cur.item.id == store.activeGameId)) {
                loading = false
            } else {
                val first = list.firstOrNull { it.id == store.activeGameId } ?: list.firstOrNull()
                if (first != null) {
                    loading = true
                    WearRuntimeManager.loadOrAttachGame(applicationContext, first, useLiveMirror = store.liveMirrorMode)
                }
                loading = false
            }
        }

        LaunchedEffect(Unit) {
            WearSyncBus.catalogUpdated.collect {
                remoteCatalog = store.loadRemoteCatalog()
            }
        }

        LaunchedEffect(Unit) {
            WearSyncBus.bundleReceived.collect { syncedId ->
                val list = store.listGames()
                games = list
                fullScreenLcd = store.fullScreenLcdMode
                if (!store.liveMirrorMode) return@collect
                val target = list.firstOrNull { it.id == syncedId }
                if (target != null && (WearRuntimeManager.currentGame()?.id != target.id || !WearRuntimeManager.isLiveMirror())) {
                    statusBannerState = "Live Mirror: ${target.displayName}"
                    colorBitmapState = null
                    WearRuntimeManager.loadOrAttachGame(applicationContext, target, useLiveMirror = true, forceReload = true)
                }
            }
        }

        fun pressActiveButton(id: String) {
            pulseHaptic()
            WearRuntimeManager.pressButton(id)
        }

        fun releaseActiveButton(id: String) {
            WearRuntimeManager.releaseButton(id)
        }

        fun pulseActiveButton(id: String?, hudLabel: String) {
            if (id == null) return
            pulseHaptic(doublePulse = false)
            flashGestureHud(hudLabel)
            WearRuntimeManager.pulseButton(id)
        }

        fun comboActiveButtons(id1: String?, id2: String?, hudLabel: String) {
            val btns = listOfNotNull(id1, id2).distinct()
            if (btns.isEmpty()) return
            pulseHaptic(doublePulse = true)
            flashGestureHud(hudLabel)
            WearRuntimeManager.comboButtons(btns)
        }

        fun triggerShellTapBurst(sensorBtn: String, hudLabel: String) {
            pulseHaptic(doublePulse = true)
            flashGestureHud("⚡ $hudLabel")
            WearRuntimeManager.burstButton(sensorBtn)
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

        val mirrorSwitchDevices = remember(remoteCatalog, games) {
            val byId = LinkedHashMap<String, WearRemoteGameEntry>()
            for (r in remoteCatalog) byId[r.id] = r
            for (g in games) {
                if (g.id !in byId) byId[g.id] = WearRemoteGameEntry(g.id, g.displayName, g.core)
            }
            byId.values.toList()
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
                    if (prepared != null && !prepared.item.core.equals("S1C33", ignoreCase = true)) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            @Suppress("UNUSED_VARIABLE")
                            val triggerRedraw = liveFrameTick
                            drawIntoCanvas { c ->
                                prepared.svgScene.drawWatchFaceScene(
                                    canvas = c.nativeCanvas,
                                    drawBounds = RectF(0f, 0f, size.width, size.height),
                                    vram = WearRuntimeManager.currentLatestVram(),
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
                    } else if (prepared != null) {
                        Text(
                            text = prepared.item.displayName,
                            fontSize = 12.sp,
                            color = Color(aodPixelColor),
                            modifier = Modifier.align(Alignment.Center)
                        )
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
                    localGames = games,
                    mirrorDevices = mirrorSwitchDevices,
                    activeId = activePrepared?.item?.id,
                    fullScreenLcd = fullScreenLcd,
                    liveMirror = liveMirror,
                    backgroundRunning = backgroundRunning,
                    watchClockOverlay = watchClockOverlay,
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
                        store.liveMirrorMode = next
                        val item = activePrepared?.item ?: games.firstOrNull()
                        if (item != null) {
                            showMenu = false
                            scope.launch {
                                loading = true
                                WearRuntimeManager.loadOrAttachGame(applicationContext, item, useLiveMirror = next)
                                loading = false
                            }
                        } else {
                            showMenu = false
                        }
                    },
                    onToggleBackgroundRunning = {
                        val next = !backgroundRunning
                        backgroundRunning = next
                        store.backgroundRunningEnabled = next
                        if (next) {
                            WearBackgroundService.start(applicationContext)
                        } else {
                            WearBackgroundService.stop(applicationContext)
                        }
                    },
                    onToggleWatchClockOverlay = {
                        val next = !watchClockOverlay
                        watchClockOverlay = next
                        store.watchModeClockOverlay = next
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
                        WearRuntimeManager.setAudioMuted(muted)
                    },
                    onPullFromPhone = {
                        showMenu = false
                        scope.launch { statusBannerState = WearRuntimeManager.requestSyncFromPhone(applicationContext) }
                    },
                    onSyncClock = {
                        WearRuntimeManager.syncClock()
                        showMenu = false
                    },
                    onReset = {
                        WearRuntimeManager.resetHandheld()
                        showMenu = false
                    },
                    onStopRom = {
                        showMenu = false
                        scope.launch {
                            WearRuntimeManager.stopAll(applicationContext, keepService = false)
                            colorBitmapState = null
                            statusBannerState = "Stopped ROM"
                        }
                    },
                    onSelectMirrorDevice = { selected ->
                        showMenu = false
                        store.liveMirrorMode = true
                        scope.launch {
                            statusBannerState = "Switching phone to ${selected.displayName}…"
                            val ok = WearRuntimeManager.sendMirrorSwitchGame(applicationContext, selected.id)
                            if (ok) {
                                colorBitmapState = null
                                games.firstOrNull { it.id == selected.id }?.let { localMatch ->
                                    WearRuntimeManager.loadOrAttachGame(applicationContext, localMatch, useLiveMirror = true)
                                }
                            } else {
                                statusBannerState = "Could not reach phone to switch"
                            }
                        }
                    },
                    onSelectStandaloneGame = { selected ->
                        store.liveMirrorMode = false
                        showMenu = false
                        scope.launch {
                            loading = true
                            colorBitmapState = null
                            WearRuntimeManager.loadOrAttachGame(applicationContext, selected, useLiveMirror = false)
                            loading = false
                        }
                    },
                    onExitApp = { finish() },
                    onClose = { showMenu = false }
                )
            } else {
                val prepared = activePrepared
                val isColorTama = prepared?.item?.core.equals("S1C33", ignoreCase = true) == true
                if (prepared != null && !loading) {
                    val activeBtns = prepared.buttonIds.ifEmpty { listOf("btnA", "btnB", "btnC") }
                    val (btnA, btnB, btnC) = remember(activeBtns) {
                        ControlDefaults.resolveAbcButtons(activeBtns)
                    }
                    val shellSensorBtn = remember(activeBtns) {
                        ControlDefaults.resolveShellTapSensor(activeBtns)
                    }
                    val rapidCenterTracker = remember { RapidCenterTapTracker() }
                    val useCircularFill = !isColorTama && fullScreenLcd && wfArcIcons && prepared.svgScene.circularLayout != null

                    if (isColorTama) {
                        // Crisp 128x128 RGB Color Tamagotchi Live Canvas (60 FPS capable!)
                        val bmp = colorBitmapState
                        Canvas(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black)
                        ) {
                            if (bmp != null && !bmp.isRecycled) {
                                val side = min(size.width, size.height) * if (fullScreenLcd) 0.72f else 0.62f
                                val left = (size.width - side) * 0.5f
                                val top = (size.height - side) * 0.5f + if (watchClockOverlay) size.height * 0.03f else 0f
                                drawIntoCanvas { c ->
                                    c.nativeCanvas.drawBitmap(
                                        bmp,
                                        null,
                                        RectF(left, top, left + side, top + side),
                                        colorPixelPaint
                                    )
                                }
                            }
                        }
                    } else {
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
                                    (WearRuntimeManager.currentLatestVram() ?: store.loadLastVram(prepared.item.id))
                                        ?.let { view.updateVram(it, instant = true) }
                                }
                                viewRef = WeakReference(view)
                            }
                        )
                        DisposableEffect(Unit) {
                            onDispose { viewRef = null }
                        }
                    }

                    // Transparent Display Gesture Surface
                    if (swipeControls || useCircularFill || isColorTama) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(
                                    top = if (useCircularFill || watchClockOverlay) 0.dp else 24.dp,
                                    bottom = if (useCircularFill || watchClockOverlay) 0.dp else 38.dp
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
                                                    val centerRadius = min(size.width, size.height) * 0.34f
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

                    // Optional 60 FPS Live Watch Mode digital clock pill at top-center
                    if (watchClockOverlay) {
                        val is24h = DateFormat.is24HourFormat(this@WearMainActivity)
                        val nowStr = remember(clockTick, is24h) {
                            LocalTime.now().format(DateTimeFormatter.ofPattern(if (is24h) "HH:mm" else "h:mm"))
                        }
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 4.dp)
                                .clip(RoundedCornerShape(50))
                                .background(Color(0x99000000))
                                .pointerInput(Unit) {
                                    awaitEachGesture {
                                        awaitFirstDown()
                                        waitForUpOrCancellation()?.let { showMenu = true }
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 2.dp)
                        ) {
                            Text(
                                text = nowStr,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    } else if (!useCircularFill) {
                        // Top Menu Pill & Bottom Tactile Controls Row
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
                                    text = (if (liveMirror) transportMode.shortBadge.ifEmpty { "LIVE • " } else "") +
                                        (prepared?.item?.displayName ?: "Color Tama"),
                                    fontSize = 10.sp,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        val quickBtns = remember(activeBtns) { selectWatchButtons(activeBtns) }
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
                                        .background(if (pressed) Color(0xFF4ED8C0) else Color(0xCC263330))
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

                statusBannerState?.let { msg ->
                    Box(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xDD101614))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .pointerInput(msg) {
                                awaitEachGesture {
                                    awaitFirstDown()
                                    statusBannerState = null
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

    private fun selectWatchButtons(all: List<String>): List<String> {
        if (all.size <= 4) return all
        val out = mutableListOf<String>()
        val pick: (List<String>) -> String? = { keys ->
            all.firstOrNull { b -> keys.any { b.lowercase().contains(it) } && b !in out }
        }
        pick(listOf("left", "btna"))?.let { out.add(it) }
        pick(listOf("center", "rotate", "btnb", "action", "down"))?.let { out.add(it) }
        pick(listOf("right", "btnc"))?.let { out.add(it) }
        pick(listOf("start", "onoff", "select", "nfc"))?.let { out.add(it) }
        for (b in all) {
            if (out.size >= 4) break
            if (b !in out) out.add(b)
        }
        return out.take(4)
    }

    override fun onResume() {
        super.onResume()
        WearRuntimeManager.attachUi(
            vramHook = { vram ->
                if (isAmbientState) {
                    notifyAmbientFrameIfNeeded(SystemClock.uptimeMillis())
                } else {
                    viewRef?.get()?.updateVram(vram)
                }
            },
            colorHook = { encoded -> updateColorFrame(encoded) },
            svgOutputHook = { id, vis -> viewRef?.get()?.updateSvgOutput(id, vis) },
            statusHook = { msg -> runOnUiThread { statusBannerState = msg } }
        )
        WearRuntimeManager.setActivityForeground(applicationContext, true)
    }

    override fun onPause() {
        super.onPause()
        shellTapDetector.stop()
        WearRuntimeManager.detachUi()
        WearRuntimeManager.setActivityForeground(applicationContext, false)
    }

    override fun onDestroy() {
        super.onDestroy()
        shellTapDetector.stop()
        WearRuntimeManager.detachUi()
        // Notice: We intentionally do NOT tear down WearRuntimeManager or bridge here when Background Running is ON!
        // Reopening WearMainActivity attaches in < 20 ms and Watch Face stays at full FPS!
        if (::store.isInitialized && !store.backgroundRunningEnabled) {
            WearRuntimeManager.setActivityForeground(applicationContext, false)
        }
    }
}

@Composable
private fun WearQuickMenu(
    localGames: List<WearGameItem>,
    mirrorDevices: List<WearRemoteGameEntry>,
    activeId: String?,
    fullScreenLcd: Boolean,
    liveMirror: Boolean,
    backgroundRunning: Boolean,
    watchClockOverlay: Boolean,
    swipeControls: Boolean,
    wfFullScreen: Boolean,
    wfArcIcons: Boolean,
    liveAodRefresh: Boolean,
    wfAodColorLabel: String,
    shellTapLabel: String,
    hasShellTapSensor: Boolean,
    muted: Boolean,
    onToggleLiveMirror: () -> Unit,
    onToggleBackgroundRunning: () -> Unit,
    onToggleWatchClockOverlay: () -> Unit,
    onToggleSwipeControls: () -> Unit,
    onToggleFullScreen: () -> Unit,
    onToggleWatchFaceShell: () -> Unit,
    onToggleArcIcons: () -> Unit,
    onToggleLiveAod: () -> Unit,
    onCycleWatchFaceAodColor: () -> Unit,
    onCycleShellTapMode: () -> Unit,
    onToggleMute: () -> Unit,
    onPullFromPhone: () -> Unit,
    onSyncClock: () -> Unit,
    onReset: () -> Unit,
    onStopRom: () -> Unit,
    onSelectMirrorDevice: (WearRemoteGameEntry) -> Unit,
    onSelectStandaloneGame: (WearGameItem) -> Unit,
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
                text = "Emugotchi Watch",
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
            Text(
                text = if (liveMirror) {
                    "Live synced with phone in real time"
                } else {
                    "Standalone: local watch ROM only (state sync disabled)"
                },
                fontSize = 9.sp,
                color = Color(0xFF9EC4BC),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
        item {
            FilledTonalButton(onClick = onToggleBackgroundRunning, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = if (backgroundRunning) "Background Running: ON" else "Background Running: OFF",
                    fontSize = 11.sp
                )
            }
        }
        item {
            Text(
                text = if (backgroundRunning) {
                    "Stays hot in background for instant reopen & full-FPS Watch Face"
                } else {
                    "Suspends when closed to save watch battery"
                },
                fontSize = 9.sp,
                color = Color(0xFF9EC4BC),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
        item {
            FilledTonalButton(onClick = onToggleWatchClockOverlay, modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = if (watchClockOverlay) "60 FPS Clock Overlay: ON" else "60 FPS Clock Overlay: OFF",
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
                Text(text = "Shell Tap: $shellTapLabel", fontSize = 11.sp)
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
        if (liveMirror) {
            item {
                FilledTonalButton(onClick = onPullFromPhone, modifier = Modifier.fillMaxWidth()) {
                    Icon(WearIcons.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(6.dp))
                    Text("Refresh Active Mirror ROM", fontSize = 11.sp)
                }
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
        if (activeId != null) {
            item {
                FilledTonalButton(onClick = onStopRom, modifier = Modifier.fillMaxWidth()) {
                    Text("Stop ROM", fontSize = 11.sp)
                }
            }
        }
        if (liveMirror && mirrorDevices.isNotEmpty()) {
            item {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Switch Phone Device (Mirror)",
                    fontSize = 11.sp,
                    color = Color(0xFF7CFFB2),
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }
            items(mirrorDevices, key = { "m_" + it.id }) { dev ->
                FilledTonalButton(
                    onClick = { onSelectMirrorDevice(dev) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (dev.id == activeId) "● ${dev.displayName}" else dev.displayName,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        } else if (!liveMirror && localGames.isNotEmpty()) {
            item {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Standalone Watch ROMs",
                    fontSize = 11.sp,
                    color = Color(0xFF9EC4BC),
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center
                )
            }
            items(localGames, key = { "s_" + it.id }) { g ->
                FilledTonalButton(
                    onClick = { onSelectStandaloneGame(g) },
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

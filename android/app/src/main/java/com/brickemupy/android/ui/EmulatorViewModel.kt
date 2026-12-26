package com.brickemupy.android.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.brickemupy.android.data.AppPreferencesState
import com.brickemupy.android.data.CustomTamaSession
import com.brickemupy.android.data.DeviceShellOption
import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.data.MissingRomException
import com.brickemupy.android.data.SettingsStore
import com.brickemupy.android.emulation.AttentionCallDetector
import com.brickemupy.android.emulation.AudioEngine
import com.brickemupy.android.util.EmugotchiKeepAliveService
import com.brickemupy.android.emulation.EmulatorBridge
import com.brickemupy.android.emulation.EmulatorCallbacks
import com.brickemupy.android.emulation.TamaColorCallbacks
import com.brickemupy.android.emulation.TamaColorSession
import com.brickemupy.android.model.BrickGameEntry
import com.brickemupy.android.model.ButtonOverlaySpec
import com.brickemupy.android.model.GameControlProfile
import com.brickemupy.android.model.GlobalControlSettings
import com.brickemupy.android.model.HapticStrength
import com.brickemupy.android.model.LcdStyleConfig
import com.brickemupy.android.renderer.BrickHandheldView
import com.brickemupy.android.renderer.BrickSvgScene
import com.brickemupy.android.util.PhoneAttentionNotifier
import com.brickemupy.android.wearsync.PairedWatchInfo
import com.brickemupy.android.wearsync.PhoneWearMirrorHub
import com.brickemupy.android.wearsync.PhoneWearMirrorService
import com.brickemupy.android.wearsync.PhoneWearSyncBus
import com.brickemupy.android.wearsync.WearSyncManager
import com.brickemupy.android.widget.BrickWidgetLiveService
import com.brickemupy.android.widget.BrickWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID

enum class AppDestination(val label: String) {
    PLAY("Play"),
    LIBRARY("Library"),
    COLORS("LCD"),
    CONTROLS("Controls")
}

data class MissingRomUiPrompt(
    val entry: BrickGameEntry,
    val expectedFileName: String
)

data class EmulatorUiState(
    val destination: AppDestination = AppDestination.PLAY,
    val catalog: List<BrickGameEntry> = emptyList(),
    val activeGame: BrickGameEntry? = null,
    val activeScene: BrickSvgScene? = null,
    val isLoadingGame: Boolean = true,
    val loadingStatusText: String = "Powering up handheld…",
    val isPaused: Boolean = false,
    val isStopped: Boolean = false,
    val errorMessage: String? = null,
    val statusMessage: String? = null,
    val missingRomPrompt: MissingRomUiPrompt? = null,
    val isEditingOverlay: Boolean = false,
    val selectedEditButtonId: String? = null,
    val capturingKeyForButtonId: String? = null,
    val showQuickLcdSheet: Boolean = false,
    val pressedButtonIds: Set<String> = emptySet(),
    val clockSyncSupported: Boolean = false,
    val pairedWatches: List<PairedWatchInfo> = emptyList(),
    val isSyncingToWatch: Boolean = false,
    val availableShells: List<DeviceShellOption> = emptyList(),
    val activeShellSpec: String = "",
    val activeVdpName: String? = null,
    val linkedPeerGame: BrickGameEntry? = null,
    val linkedPeerScene: BrickSvgScene? = null,
    val prefs: AppPreferencesState = AppPreferencesState()
) {
    val activeControlProfile: GameControlProfile?
        get() = activeGame?.let { g ->
            prefs.profileFor(g.id, g.buttons.map { it.name })
        }

    val activeLcdStyle: LcdStyleConfig
        get() = prefs.lcdStyleFor(activeGame?.id)
}

class EmulatorViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val settingsStore = SettingsStore(appContext)
    private val repository = GameRepository(appContext)
    private val bridge = EmulatorBridge(appContext)
    private val colorSession = TamaColorSession()
    private val peerBridge = EmulatorBridge(appContext)
    private val peerColorSession = TamaColorSession()
    private val audioEngine = AudioEngine()
    private val wearSyncManager = WearSyncManager(appContext)
    private val sessionMutex = Mutex()

    private val _uiState = MutableStateFlow(EmulatorUiState())
    val uiState: StateFlow<EmulatorUiState> = _uiState.asStateFlow()

    private val attentionDetector = AttentionCallDetector { reason ->
        val active = _uiState.value.activeGame ?: return@AttentionCallDetector
        if (_uiState.value.prefs.attentionCallNotifications) {
            PhoneAttentionNotifier.notifyAttentionCall(
                context = appContext,
                gameId = active.id,
                deviceName = active.displayName,
                detail = reason
            )
        }
    }

    private var handheldViewRef: WeakReference<BrickHandheldView>? = null
    private var peerHandheldViewRef: WeakReference<BrickHandheldView>? = null
    private val activeHardwareKeys = mutableSetOf<Int>()
    @Volatile
    private var isColorSessionActive: Boolean = false
    @Volatile
    private var isPeerColorSessionActive: Boolean = false
    @Volatile
    private var lastVramPersistMs: Long = 0L
    @Volatile
    private var lastColorWearPushMs: Long = 0L
    @Volatile
    private var latestVramBytes: ByteArray? = null
    private var pendingWidgetLaunchGameId: String? = null

    private fun exportCurrentStateBytes(): ByteArray? =
        if (isColorSessionActive) colorSession.exportStateBytes() else bridge.exportStateBytes()

    private val vibrator: Vibrator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }

    init {
        audioEngine.start()

        viewModelScope.launch {
            settingsStore.stateFlow.collect { prefs ->
                audioEngine.setMuted(prefs.audioMuted)
                audioEngine.setVolume(prefs.audioVolume)
                attentionDetector.setEnabled(prefs.attentionCallNotifications)
                _uiState.update { it.copy(prefs = prefs) }
            }
        }

        // Listen for Watch Mirror Mode device switches: automatically kill running ROM & switch on phone!
        viewModelScope.launch {
            PhoneWearSyncBus.switchGameRequested.collect { (gameId, _) ->
                val cat = _uiState.value.catalog.ifEmpty {
                    repository.loadCatalog(_uiState.value.prefs).also { loaded ->
                        _uiState.update { it.copy(catalog = loaded) }
                    }
                }
                val target = cat.firstOrNull { it.id == gameId && it.isPlayable }
                if (target != null && (_uiState.value.activeGame?.id != target.id || _uiState.value.isStopped)) {
                    loadGame(target)
                }
            }
        }

        // Listen for live sync pull requests from paired Wear OS watches
        viewModelScope.launch {
            PhoneWearSyncBus.watchRequestedSync.collect { nodeId ->
                val cur = _uiState.value.activeGame ?: return@collect
                if (cur.isPlayable) {
                    val state = withContext(Dispatchers.IO) { exportCurrentStateBytes() }
                    wearSyncManager.syncGameToWatches(cur, _uiState.value.prefs, repository, state, targetNodeId = nodeId)
                    wearSyncManager.pushPlayableCatalog(
                        _uiState.value.catalog.filter { it.isPlayable },
                        targetNodeId = nodeId
                    )
                }
            }
        }

        // Real-time Phone <-> Watch Live Mirror: handle instant remote button inputs & combos from watch
        PhoneWearMirrorHub.registerForegroundInputHandler { cmd ->
            when {
                cmd.startsWith("P:") -> pressButtonFromWatch(cmd.removePrefix("P:"))
                cmd.startsWith("R:") -> releaseButtonFromWatch(cmd.removePrefix("R:"))
                cmd.startsWith("PULSE:") -> {
                    val btn = cmd.removePrefix("PULSE:")
                    viewModelScope.launch {
                        pressButtonFromWatch(btn)
                        delay(130L)
                        releaseButtonFromWatch(btn)
                    }
                }
                cmd.startsWith("BURST:") -> {
                    val btn = cmd.removePrefix("BURST:")
                    viewModelScope.launch {
                        repeat(3) {
                            pressButtonFromWatch(btn)
                            delay(65L)
                            releaseButtonFromWatch(btn)
                            delay(65L)
                        }
                    }
                }
                cmd.startsWith("COMBO:") -> {
                    val btns = cmd.removePrefix("COMBO:").split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    if (btns.isNotEmpty()) {
                        viewModelScope.launch {
                            btns.forEach { pressButtonFromWatch(it) }
                            delay(165L)
                            btns.forEach { releaseButtonFromWatch(it) }
                        }
                    }
                }
                cmd == "RESET" -> {
                    PhoneWearMirrorHub.setAudioRoutedToWatch(true)
                    audioEngine.reset()
                    resetEmulation()
                    PhoneWearMirrorHub.broadcastAudioReset(appContext)
                }
                cmd == "CLOCK" -> syncClockNow()
            }
        }

        // When a watch starts Live Mirroring while the phone app is open, push active handheld SVG + catalog + live VRAM
        viewModelScope.launch {
            PhoneWearSyncBus.mirrorStarted.collect { nodeId ->
                audioEngine.reset()
                val cur = _uiState.value.activeGame ?: return@collect
                if (cur.isPlayable) {
                    val state = withContext(Dispatchers.IO) { exportCurrentStateBytes() }
                    wearSyncManager.syncGameToWatches(cur, _uiState.value.prefs, repository, state, targetNodeId = nodeId)
                    wearSyncManager.pushPlayableCatalog(
                        _uiState.value.catalog.filter { it.isPlayable },
                        targetNodeId = nodeId
                    )
                    if (isColorSessionActive) {
                        PhoneWearMirrorHub.getLastKnownColorFrame()?.let {
                            PhoneWearMirrorHub.broadcastColorFrame(appContext, it, force = true, gameId = cur.id)
                        }
                    } else {
                        latestVramBytes?.let { PhoneWearMirrorHub.broadcastVram(appContext, it, force = true, gameId = cur.id) }
                    }
                }
            }
        }

        viewModelScope.launch {
            val initialPrefs = settingsStore.stateFlow.first()
            _uiState.update { it.copy(prefs = initialPrefs) }
            val catalog = repository.loadCatalog(initialPrefs)
            _uiState.update { it.copy(catalog = catalog) }

            val requestedId = pendingWidgetLaunchGameId
            pendingWidgetLaunchGameId = null
            val startGame = (requestedId?.let { id -> catalog.firstOrNull { it.id == id && it.isPlayable } })
                ?: catalog.firstOrNull { it.id == initialPrefs.lastGameId && it.isPlayable }
                ?: catalog.firstOrNull { it.fileName.equals("E23PlusMarkII96in1.brick", ignoreCase = true) && it.isPlayable }
                ?: catalog.firstOrNull { it.isPlayable }
                ?: catalog.firstOrNull()

            if (startGame != null) {
                loadGame(startGame)
            } else {
                _uiState.update {
                    it.copy(isLoadingGame = false, errorMessage = "No .brick game files found.")
                }
            }
            refreshPairedWatches()
        }
    }

    fun openGameById(gameId: String) {
        val match = _uiState.value.catalog.firstOrNull { it.id == gameId }
        if (match != null) {
            if (_uiState.value.activeGame?.id != match.id || _uiState.value.isStopped) {
                loadGame(match)
            } else {
                navigateTo(AppDestination.PLAY)
            }
        } else {
            pendingWidgetLaunchGameId = gameId
        }
    }

    fun attachHandheldView(view: BrickHandheldView?) {
        handheldViewRef = if (view != null) WeakReference(view) else null
    }

    fun attachPeerHandheldView(view: BrickHandheldView?) {
        peerHandheldViewRef = if (view != null) WeakReference(view) else null
    }

    fun navigateTo(dest: AppDestination) {
        _uiState.update {
            it.copy(
                destination = dest,
                isEditingOverlay = if (dest != AppDestination.PLAY) false else it.isEditingOverlay
            )
        }
    }

    fun clearStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    fun clearError() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun setShowQuickLcdSheet(show: Boolean) {
        _uiState.update { it.copy(showQuickLcdSheet = show) }
    }

    fun resetViewport() {
        handheldViewRef?.get()?.resetViewport()
    }

    private fun stopLinkedPeerInternal() {
        val peer = _uiState.value.linkedPeerGame
        val active = _uiState.value.activeGame
        runCatching { colorSession.setLinkPeer(null) }
        runCatching { bridge.setLinkPeer(null) }
        if (peer != null) {
            val peerSaveId = if (active != null && active.id == peer.id) "${peer.id}_peer2" else peer.id
            val peerBytes = if (isPeerColorSessionActive) peerColorSession.exportStateBytes() else peerBridge.exportStateBytes()
            peerBytes?.let { repository.saveStateBytes(peerSaveId, it) }
        }
        peerColorSession.stop()
        peerBridge.stopSession()
        isPeerColorSessionActive = false
        peerHandheldViewRef?.get()?.clearColorFrame()
    }

    fun loadGame(entry: BrickGameEntry) {
        viewModelScope.launch {
            sessionMutex.withLock {
                val prevGame = _uiState.value.activeGame
                val wasStopped = _uiState.value.isStopped
                _uiState.update {
                    it.copy(
                        destination = AppDestination.PLAY,
                        isLoadingGame = true,
                        loadingStatusText = if (entry.isParadiseTama) {
                            "Loading ${entry.displayName}…"
                        } else {
                            "Powering up ${entry.displayName}…"
                        },
                        isPaused = false,
                        isStopped = false,
                        errorMessage = null,
                        missingRomPrompt = null,
                        pressedButtonIds = emptySet(),
                        isEditingOverlay = false,
                        linkedPeerGame = null,
                        linkedPeerScene = null
                    )
                }

                // Automatically save & completely kill any linked peer + currently running ROM before launching the new one!
                withContext(Dispatchers.IO) {
                    PhoneWearMirrorService.stopMirror(appContext)
                    stopLinkedPeerInternal()
                    if (prevGame != null && !wasStopped) {
                        exportCurrentStateBytes()?.let { repository.saveStateBytes(prevGame.id, it) }
                        latestVramBytes?.let { repository.saveVramSnapshot(prevGame.id, it) }
                    }
                    colorSession.stop()
                    bridge.stopSession()
                    isColorSessionActive = false
                    audioEngine.reset()
                    PhoneWearMirrorHub.broadcastAudioReset(appContext)
                    PhoneWearMirrorHub.clearLastKnownVram()
                    latestVramBytes = null
                }
                handheldViewRef?.get()?.clearColorFrame()

                val prefs = _uiState.value.prefs
                try {
                    val prepared = repository.prepareSession(entry, prefs)
                    val savedState = withContext(Dispatchers.IO) { repository.loadStateBytes(entry.id) }
                    val shells = repository.listShellOptionsForGame(entry)
                    val activeShellSpec = prefs.deviceShellOverrides[entry.id] ?: ""
                    val vdpFiles = if (entry.isPsTama) {
                        prefs.vdpPathsFor(entry.id).map { File(it) }.filter { it.exists() && it.length() > 0L }
                    } else emptyList()
                    val vdpByteList = vdpFiles.mapNotNull { f ->
                        withContext(Dispatchers.IO) { runCatching { f.readBytes() }.getOrNull() }
                    }
                    val activeVdpName = formatVdpSummary(vdpFiles)

                    attentionDetector.resetForSession(
                        prepared.svgScene,
                        hasDedicatedAttentionIcon = !entry.isColorTama
                    )

                    _uiState.update {
                        it.copy(
                            activeGame = entry,
                            activeScene = prepared.svgScene,
                            availableShells = shells,
                            activeShellSpec = activeShellSpec,
                            activeVdpName = activeVdpName,
                            isLoadingGame = entry.isParadiseTama, // keep spinner visible during Paradise key search
                            isPaused = false,
                            isStopped = false,
                            errorMessage = null,
                            missingRomPrompt = null
                        )
                    }
                    settingsStore.setLastGameId(entry.id)

                    // Start 100% pure-Kotlin Color Tamagotchi core OR Classic core
                    val clockSupported = withContext(Dispatchers.IO) {
                        if (entry.isColorTama) {
                            val devKey = prepared.colorDeviceKey ?: "idl"
                            val romPath = prepared.resolvedRomPath
                                ?: throw MissingRomException(entry, entry.romPathRaw?.substringAfterLast('/') ?: "${entry.displayName}.bin")
                            val savPath = prepared.colorSavePath ?: ""
                            val started = colorSession.start(
                                deviceKey = devKey,
                                romPath = romPath,
                                savPath = savPath,
                                initialStateBytes = savedState,
                                autoSync = prefs.autoSyncClock,
                                cb = createColorCallbacks(entry.id),
                                initialVdpBytes = vdpByteList.firstOrNull(),
                                initialStayAwake = prefs.keepColorDisplayAwake,
                                onProgress = { pct, msg ->
                                    _uiState.update { st ->
                                        st.copy(
                                            isLoadingGame = true,
                                            loadingStatusText = if (pct in 1..99) "$msg ($pct%)" else msg
                                        )
                                    }
                                }
                            )
                            isColorSessionActive = started
                            if (started) {
                                // Attach any additional multi-part VDP files cumulatively
                                for (idx in 1 until vdpByteList.size) {
                                    colorSession.attachVdp(vdpByteList[idx])
                                }
                                colorSession.setSpeed(prefs.emulationSpeed)
                            }
                            started // All Color Tamagotchis (S1C33, ON/Meets, Paradise) have hardware RTC!
                        } else {
                            isColorSessionActive = false
                            val supported = bridge.startSession(
                                configJson = prepared.resolvedConfigJson,
                                callbacks = createEmulatorCallbacks(entry.id),
                                autoSyncClock = prefs.autoSyncClock,
                                initialStateBytes = savedState
                            )
                            bridge.setSpeed(prefs.emulationSpeed)
                            supported
                        }
                    }
                    _uiState.update {
                        it.copy(
                            clockSyncSupported = clockSupported,
                            isLoadingGame = false,
                            loadingStatusText = "Powering up handheld…"
                        )
                    }

                    // If a Wear OS watch is actively mirroring or Watch Face is subscribed, push the newly selected handheld live!
                    if (PhoneWearMirrorHub.hasAnyWearConsumers()) {
                        val targets = (PhoneWearMirrorHub.activeMirrorNodes() + PhoneWearMirrorHub.activeWatchFaceNodes()).distinct()
                        val playable = _uiState.value.catalog.filter { it.isPlayable }
                        viewModelScope.launch(Dispatchers.IO) {
                            for (nodeId in targets) {
                                wearSyncManager.syncGameToWatches(entry, prefs, repository, savedState, targetNodeId = nodeId)
                                wearSyncManager.pushPlayableCatalog(playable, targetNodeId = nodeId)
                            }
                        }
                    }
                } catch (missing: MissingRomException) {
                    _uiState.update {
                        it.copy(
                            activeGame = entry,
                            activeScene = null,
                            isLoadingGame = false,
                            isStopped = false,
                            missingRomPrompt = MissingRomUiPrompt(entry, missing.missingFileName),
                            errorMessage = null
                        )
                    }
                } catch (e: Exception) {
                    _uiState.update {
                        it.copy(
                            activeGame = entry,
                            activeScene = null,
                            isLoadingGame = false,
                            isStopped = true,
                            errorMessage = e.message ?: "Failed to start ${entry.displayName}"
                        )
                    }
                }
            }
        }
    }

    /**
     * Saves progress cleanly and completely kills the currently running ROM (CPU thread, audio,
     * linked peer, background mirror, screen-off keep-alive, and live widget runner).
     */
    fun stopEmulation() {
        viewModelScope.launch {
            sessionMutex.withLock {
                val active = _uiState.value.activeGame
                withContext(Dispatchers.IO) {
                    stopLinkedPeerInternal()
                    if (active != null) {
                        exportCurrentStateBytes()?.let { repository.saveStateBytes(active.id, it) }
                        latestVramBytes?.let { repository.saveVramSnapshot(active.id, it) }
                    }
                    colorSession.stop()
                    bridge.stopSession()
                    isColorSessionActive = false
                    audioEngine.reset()
                    EmugotchiKeepAliveService.stop(appContext)
                    PhoneWearMirrorHub.setKeepAliveEngineActive(false)
                    BrickWidgetLiveService.setKeepAliveEngineActive(appContext, false)
                    PhoneWearMirrorService.stopMirror(appContext)
                    PhoneWearMirrorHub.broadcastAudioReset(appContext)
                    PhoneWearMirrorHub.clearLastKnownVram()
                    BrickWidgetLiveService.stopService(appContext)
                    latestVramBytes = null
                }
                handheldViewRef?.get()?.clearColorFrame()
                _uiState.update {
                    it.copy(
                        activeScene = null,
                        linkedPeerGame = null,
                        linkedPeerScene = null,
                        isPaused = false,
                        isStopped = true,
                        isLoadingGame = false,
                        pressedButtonIds = emptySet(),
                        isEditingOverlay = false,
                        statusMessage = active?.let { g -> "Stopped ${g.displayName}" } ?: "Handheld stopped"
                    )
                }
            }
        }
    }

    private fun createColorCallbacks(gameId: String): TamaColorCallbacks = object : TamaColorCallbacks {
        override fun onFrame(pixelsArgb: IntArray, width: Int, height: Int) {
            handheldViewRef?.get()?.updateColorFrame(pixelsArgb, width, height)
            PhoneWearMirrorHub.notifyColorFrameForObservers(gameId, pixelsArgb, width, height)
            if (PhoneWearMirrorHub.hasAnyWearConsumers()) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastColorWearPushMs >= 95L) {
                    lastColorWearPushMs = now
                    val jpg = TamaColorSession.encodeFrameJpeg(pixelsArgb, quality = 70, width = width, height = height)
                    PhoneWearMirrorHub.broadcastColorFrame(appContext, jpg, gameId = gameId)
                }
            }
        }

        override fun onAudioBatch(packedEvents: ByteArray) {
            // Color cores (S1C33, Nijiiro ON/Meets, Paradise) play crisp 44.1 kHz PCM locally via onPcmAudio;
            // compact event packets are kept for low-bandwidth Wear OS live mirror speaker routing.
            if (PhoneWearMirrorHub.shouldRouteAudioToWatch()) {
                PhoneWearMirrorHub.broadcastAudio(appContext, packedEvents)
            }
        }

        override fun onPcmAudio(samples: ShortArray, sampleRate: Int) {
            if (!PhoneWearMirrorHub.shouldRouteAudioToWatch()) {
                audioEngine.submitPcmSamples(samples, sampleRate)
            }
        }

        override fun onAudioReset() {
            audioEngine.reset()
            if (PhoneWearMirrorHub.shouldRouteAudioToWatch()) {
                PhoneWearMirrorHub.broadcastAudioReset(appContext)
            }
        }

        override fun onClockSyncResult(success: Boolean, message: String) {
            _uiState.update { it.copy(statusMessage = message) }
        }

        override fun onError(message: String) {
            _uiState.update { it.copy(errorMessage = message, isLoadingGame = false) }
        }
    }

    private fun createEmulatorCallbacks(gameId: String): EmulatorCallbacks = object : EmulatorCallbacks {
        override fun onReady() {
            // Emulation thread running
        }

        override fun onVram(vram: ByteArray) {
            latestVramBytes = vram
            attentionDetector.onVram(vram)
            handheldViewRef?.get()?.updateVram(vram)
            if (PhoneWearMirrorHub.hasAnyWearConsumers()) {
                PhoneWearMirrorHub.broadcastVram(appContext, vram, gameId = gameId)
            } else {
                PhoneWearMirrorHub.updateLastKnownVram(gameId, vram)
            }
            val now = System.currentTimeMillis()
            if (now - lastVramPersistMs > 3000L) {
                lastVramPersistMs = now
                repository.saveVramSnapshot(gameId, vram)
            }
        }

        override fun onAudioBatch(packedEvents: ByteArray) {
            if (PhoneWearMirrorHub.shouldRouteAudioToWatch()) {
                PhoneWearMirrorHub.broadcastAudio(appContext, packedEvents)
            } else {
                audioEngine.submitBatch(packedEvents)
            }
        }

        override fun onAudioReset() {
            audioEngine.reset()
            if (PhoneWearMirrorHub.shouldRouteAudioToWatch()) {
                PhoneWearMirrorHub.broadcastAudioReset(appContext)
            }
        }

        override fun onSvgElement(elementId: String, visible: Boolean) {
            handheldViewRef?.get()?.updateSvgOutput(elementId, visible)
        }

        override fun onClockSyncResult(success: Boolean, message: String) {
            _uiState.update { it.copy(statusMessage = message) }
        }

        override fun onError(message: String) {
            _uiState.update { it.copy(errorMessage = message, isLoadingGame = false) }
        }
    }

    // --- Emulation Transport Controls ---
    fun togglePause() {
        val state = _uiState.value
        if (state.isStopped) {
            state.activeGame?.let { loadGame(it) }
            return
        }
        val nextPaused = !state.isPaused
        _uiState.update { it.copy(isPaused = nextPaused, pressedButtonIds = emptySet()) }
        if (nextPaused) {
            EmugotchiKeepAliveService.stop(appContext)
            PhoneWearMirrorHub.setKeepAliveEngineActive(false)
            BrickWidgetLiveService.setKeepAliveEngineActive(appContext, false)
            if (isColorSessionActive) colorSession.pause() else bridge.pause()
            if (_uiState.value.linkedPeerGame != null) {
                if (isPeerColorSessionActive) peerColorSession.pause() else peerBridge.pause()
            }
            audioEngine.reset()
            PhoneWearMirrorHub.broadcastAudioReset(appContext)
            val active = state.activeGame
            if (active != null) {
                viewModelScope.launch(Dispatchers.IO) {
                    exportCurrentStateBytes()?.let { repository.saveStateBytes(active.id, it) }
                    latestVramBytes?.let { repository.saveVramSnapshot(active.id, it) }
                }
            }
        } else {
            if (isColorSessionActive) {
                colorSession.resume()
            } else {
                bridge.resume()
                if (state.prefs.autoSyncClock && state.clockSyncSupported) {
                    bridge.syncClockToAndroidNow(force = false)
                }
            }
            if (_uiState.value.linkedPeerGame != null) {
                if (isPeerColorSessionActive) peerColorSession.resume() else peerBridge.resume()
            }
        }
    }

    fun onActivityPaused() {
        val state = _uiState.value
        val active = state.activeGame
        val haltedByUser = state.isPaused || state.isStopped
        val keepScreenOff = state.prefs.keepRunningScreenOff && !haltedByUser && active != null && state.missingRomPrompt == null

        PhoneWearMirrorHub.setMainAppForeground(false)
        BrickWidgetLiveService.setMainAppForeground(false)

        if (keepScreenOff && active != null) {
            // Keep CPU + audio + Attention Icon detector alive while screen is off, AND passively
            // mirror live frames + button inputs to any Home Screen Widgets so they NEVER freeze!
            PhoneWearMirrorHub.setKeepAliveEngineActive(true)
            BrickWidgetLiveService.setKeepAliveEngineActive(appContext, true)
            EmugotchiKeepAliveService.start(appContext, active.displayName)
            viewModelScope.launch(Dispatchers.IO) {
                exportCurrentStateBytes()?.let { repository.saveStateBytes(active.id, it) }
                latestVramBytes?.let { repository.saveVramSnapshot(active.id, it) }
            }
            return
        }

        PhoneWearMirrorHub.setKeepAliveEngineActive(false)
        BrickWidgetLiveService.setKeepAliveEngineActive(appContext, false)

        if (!haltedByUser && active != null) {
            if (isColorSessionActive) colorSession.pause() else bridge.pause()
            if (state.linkedPeerGame != null) {
                if (isPeerColorSessionActive) peerColorSession.pause() else peerBridge.pause()
            }
            audioEngine.reset()
        }

        // Only promote background services when the user did NOT explicitly Pause or Stop the ROM!
        val hasMirrorWatch = !haltedByUser && PhoneWearMirrorHub.hasMirrorWatches()
        val mirrorNode = PhoneWearMirrorHub.activeMirrorNodes().firstOrNull()
        if (hasMirrorWatch) {
            BrickWidgetLiveService.setWearMirrorActive(appContext, true)
            PhoneWearMirrorService.startForWatch(appContext, mirrorNode ?: "network")
        } else {
            BrickWidgetLiveService.setWearMirrorActive(appContext, false)
        }

        viewModelScope.launch(Dispatchers.IO) {
            if (active != null && !state.isStopped) {
                exportCurrentStateBytes()?.let { repository.saveStateBytes(active.id, it) }
                latestVramBytes?.let { repository.saveVramSnapshot(active.id, it) }
            }

            if (!haltedByUser && BrickWidgetLiveService.hasAnyWidgets(appContext)) {
                BrickWidgetLiveService.resumeAfterMainApp(appContext)
            }
        }
    }

    private fun persistActiveSnapshotAndRefreshWidgets(autoSyncWatch: Boolean = false) {
        val active = _uiState.value.activeGame ?: return
        val prefs = _uiState.value.prefs
        viewModelScope.launch(Dispatchers.IO) {
            val stateBytes = exportCurrentStateBytes()
            if (stateBytes != null) {
                repository.saveStateBytes(active.id, stateBytes)
            }
            latestVramBytes?.let { repository.saveVramSnapshot(active.id, it) }
            if (!PhoneWearMirrorHub.hasMirrorWatches() && !_uiState.value.isPaused && !_uiState.value.isStopped) {
                BrickWidgetProvider.refreshAllWidgets(appContext)
            }
            if (autoSyncWatch && active.isPlayable && PhoneWearMirrorHub.hasMirrorWatches()) {
                val watches = wearSyncManager.queryPairedWatches()
                if (watches.any { it.isCompanionInstalled }) {
                    wearSyncManager.syncGameToWatches(active, prefs, repository, stateBytes)
                }
            }
        }
    }

    fun onActivityResumed() {
        PhoneWearMirrorHub.setMainAppForeground(true)
        PhoneWearMirrorHub.setKeepAliveEngineActive(false)
        BrickWidgetLiveService.setKeepAliveEngineActive(appContext, false)
        PhoneWearMirrorService.stopMirror(appContext)
        EmugotchiKeepAliveService.stop(appContext)
        val state = _uiState.value
        if (!state.isPaused && !state.isStopped && state.activeGame != null && state.missingRomPrompt == null) {
            if (isColorSessionActive) {
                colorSession.resume()
            } else {
                bridge.resume()
                if (state.prefs.autoSyncClock && state.clockSyncSupported) {
                    bridge.syncClockToAndroidNow(force = false)
                }
            }
            if (state.linkedPeerGame != null) {
                if (isPeerColorSessionActive) peerColorSession.resume() else peerBridge.resume()
            }
        }
        refreshPairedWatches()
    }

    // --- Full-Screen LCD Mode ---
    fun toggleFullScreenLcdMode() {
        setFullScreenLcdMode(!_uiState.value.prefs.fullScreenLcdMode)
    }

    fun setFullScreenLcdMode(enabled: Boolean) {
        viewModelScope.launch {
            settingsStore.setFullScreenLcdMode(enabled)
            // When expanding LCD full-width (hiding faceplate buttons), ensure overlay controls are visible
            if (enabled && !_uiState.value.prefs.globalControls.showOverlayControls) {
                settingsStore.updateGlobalControls(
                    _uiState.value.prefs.globalControls.copy(showOverlayControls = true)
                )
            }
        }
    }

    // --- Wear OS Companion & Sync ---
    fun refreshPairedWatches() {
        viewModelScope.launch {
            val watches = wearSyncManager.queryPairedWatches()
            _uiState.update { it.copy(pairedWatches = watches) }
        }
    }

    fun setAutoSyncWearOs(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setAutoSyncWearOs(enabled) }
    }

    fun syncActiveGameToWatch() {
        val active = _uiState.value.activeGame ?: return
        if (!active.isPlayable) {
            _uiState.update { it.copy(statusMessage = "Attach a ROM first before syncing to watch") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isSyncingToWatch = true) }
            val stateBytes = withContext(Dispatchers.IO) { exportCurrentStateBytes() }
            if (stateBytes != null) {
                withContext(Dispatchers.IO) { repository.saveStateBytes(active.id, stateBytes) }
            }
            val result = wearSyncManager.syncGameToWatches(
                entry = active,
                prefs = _uiState.value.prefs,
                repo = repository,
                liveStateBytes = stateBytes
            )
            wearSyncManager.pushPlayableCatalog(_uiState.value.catalog.filter { it.isPlayable })
            val watches = wearSyncManager.queryPairedWatches()
            _uiState.update {
                it.copy(
                    isSyncingToWatch = false,
                    pairedWatches = watches,
                    statusMessage = result.getOrElse { err -> err.message ?: "Watch sync failed" }
                )
            }
        }
    }

    fun triggerRemoteWatchInstall(nodeId: String) {
        viewModelScope.launch {
            val ok = wearSyncManager.triggerRemoteInstallPrompt(nodeId)
            _uiState.update {
                it.copy(
                    statusMessage = if (ok) {
                        "Sent companion install request to watch"
                    } else {
                        "Use 'Share / Install Watch APK' to sideload directly to watch"
                    }
                )
            }
        }
    }

    fun createShareWearApkIntent() = wearSyncManager.createShareEmbeddedWearApkIntent()

    fun setAutoSyncClock(enabled: Boolean) {
        if (isColorSessionActive) {
            colorSession.setAutoSyncClock(enabled)
        } else {
            bridge.setAutoSyncClock(enabled)
            if (enabled && _uiState.value.clockSyncSupported) {
                bridge.syncClockToAndroidNow(force = false)
            }
        }
        viewModelScope.launch { settingsStore.setAutoSyncClock(enabled) }
    }

    fun syncClockNow() {
        if (isColorSessionActive) {
            colorSession.syncClockNow(notify = true)
        } else {
            bridge.syncClockToAndroidNow(force = true)
        }
    }

    fun resetEmulation() {
        if (_uiState.value.isStopped) {
            _uiState.value.activeGame?.let { loadGame(it) }
            return
        }
        if (isColorSessionActive) colorSession.reset() else bridge.reset()
        audioEngine.reset()
        _uiState.update { it.copy(isPaused = false, statusMessage = "Handheld reset") }
    }

    fun cycleSpeed() {
        val speeds = listOf(0.5f, 1.0f, 1.5f, 2.0f, 4.0f)
        val current = _uiState.value.prefs.emulationSpeed
        val idx = speeds.indexOfFirst { kotlin.math.abs(it - current) < 0.05f }
        val next = speeds[(idx + 1) % speeds.size]
        setSpeed(next)
    }

    fun setSpeed(multiplier: Float) {
        if (isColorSessionActive) colorSession.setSpeed(multiplier) else bridge.setSpeed(multiplier)
        viewModelScope.launch {
            settingsStore.setEmulationSpeed(multiplier)
        }
    }

    fun toggleAudioMute() {
        val next = !_uiState.value.prefs.audioMuted
        audioEngine.setMuted(next)
        viewModelScope.launch { settingsStore.setAudioMuted(next) }
    }

    fun setAudioVolume(volume: Float) {
        audioEngine.setVolume(volume)
        viewModelScope.launch { settingsStore.setAudioVolume(volume) }
    }

    // --- Button Input + Haptics ---
    fun pressButton(buttonId: String) {
        if (_uiState.value.isPaused || _uiState.value.isStopped) return
        attentionDetector.onUserInput()
        if (PhoneWearMirrorHub.shouldRouteAudioToWatch()) {
            PhoneWearMirrorHub.setAudioRoutedToWatch(false)
            PhoneWearMirrorHub.broadcastAudioReset(appContext)
        }
        if (isColorSessionActive) colorSession.pressButton(buttonId) else bridge.pressButton(buttonId)
        handheldViewRef?.get()?.setExternalButtonHighlight(buttonId, true)
        _uiState.update { it.copy(pressedButtonIds = it.pressedButtonIds + buttonId) }
        triggerHaptic(_uiState.value.prefs.globalControls.hapticStrength)
    }

    fun releaseButton(buttonId: String) {
        if (_uiState.value.isPaused || _uiState.value.isStopped) return
        if (isColorSessionActive) colorSession.releaseButton(buttonId) else bridge.releaseButton(buttonId)
        handheldViewRef?.get()?.setExternalButtonHighlight(buttonId, false)
        _uiState.update { it.copy(pressedButtonIds = it.pressedButtonIds - buttonId) }
    }

    private fun pressButtonFromWatch(buttonId: String) {
        if (_uiState.value.isPaused || _uiState.value.isStopped) return
        attentionDetector.onUserInput()
        val wasRouted = PhoneWearMirrorHub.shouldRouteAudioToWatch()
        PhoneWearMirrorHub.setAudioRoutedToWatch(true)
        if (!wasRouted) {
            audioEngine.reset()
        }
        if (isColorSessionActive) colorSession.pressButton(buttonId) else bridge.pressButton(buttonId)
        handheldViewRef?.get()?.setExternalButtonHighlight(buttonId, true)
        _uiState.update { it.copy(pressedButtonIds = it.pressedButtonIds + buttonId) }
    }

    private fun releaseButtonFromWatch(buttonId: String) {
        if (_uiState.value.isPaused || _uiState.value.isStopped) return
        if (isColorSessionActive) colorSession.releaseButton(buttonId) else bridge.releaseButton(buttonId)
        handheldViewRef?.get()?.setExternalButtonHighlight(buttonId, false)
        _uiState.update { it.copy(pressedButtonIds = it.pressedButtonIds - buttonId) }
    }

    fun triggerHaptic(strength: HapticStrength) {
        if (strength == HapticStrength.OFF) return
        val vib = vibrator ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(strength.durationMs, strength.amplitude))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(strength.durationMs)
            }
        }
    }

    // --- Hardware Keyboard & Bluetooth/USB Gamepad Input ---
    fun handleKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode == KeyEvent.KEYCODE_BACK ||
            keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_POWER
        ) {
            return false
        }

        // Interactive key-binding capture mode
        val capturingFor = _uiState.value.capturingKeyForButtonId
        if (capturingFor != null) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                bindKeyToButton(capturingFor, keyCode)
                _uiState.update { it.copy(capturingKeyForButtonId = null) }
            }
            return true
        }

        if (_uiState.value.destination != AppDestination.PLAY) return false
        val profile = _uiState.value.activeControlProfile ?: return false

        val matchedButtons = profile.keyBindings.filterValues { it == keyCode }.keys
        if (matchedButtons.isEmpty()) return false

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (activeHardwareKeys.add(keyCode)) {
                    matchedButtons.forEach { pressButton(it) }
                }
                return true
            }
            KeyEvent.ACTION_UP -> {
                activeHardwareKeys.remove(keyCode)
                matchedButtons.forEach { releaseButton(it) }
                return true
            }
        }
        return false
    }

    // --- Per-Device & Default LCD Pixel Color Settings ---
    fun updateLcdStyle(
        forGlobalDefault: Boolean = false,
        transform: (LcdStyleConfig) -> LcdStyleConfig
    ) {
        val state = _uiState.value
        val activeId = state.activeGame?.id
        if (!forGlobalDefault && activeId != null) {
            val updated = transform(state.prefs.lcdStyleFor(activeId))
            viewModelScope.launch { settingsStore.updateDeviceLcdStyle(activeId, updated) }
        } else {
            val updated = transform(state.prefs.lcdStyle)
            viewModelScope.launch { settingsStore.updateLcdStyle(updated) }
        }
    }

    fun resetActiveDeviceLcdStyle() {
        val active = _uiState.value.activeGame ?: return
        viewModelScope.launch {
            settingsStore.resetDeviceLcdStyle(active.id)
            _uiState.update { it.copy(statusMessage = "${active.displayName} now uses default LCD colors") }
        }
    }

    fun applyActiveLcdStyleToDefault() {
        val active = _uiState.value.activeGame ?: return
        val style = _uiState.value.activeLcdStyle
        viewModelScope.launch {
            settingsStore.updateLcdStyle(style)
            _uiState.update { it.copy(statusMessage = "Saved ${active.displayName}'s LCD colors as default") }
        }
    }

    fun setPlayUiCollapsed(collapsed: Boolean) {
        viewModelScope.launch { settingsStore.setPlayUiCollapsed(collapsed) }
    }

    fun setKeepRunningScreenOff(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setKeepRunningScreenOff(enabled) }
        if (!enabled) {
            EmugotchiKeepAliveService.stop(appContext)
            PhoneWearMirrorHub.setKeepAliveEngineActive(false)
            BrickWidgetLiveService.setKeepAliveEngineActive(appContext, false)
        }
    }

    fun setKeepColorDisplayAwake(enabled: Boolean) {
        colorSession.setStayAwake(enabled)
        peerColorSession.setStayAwake(enabled)
        viewModelScope.launch { settingsStore.setKeepColorDisplayAwake(enabled) }
    }

    fun setAttentionCallNotifications(enabled: Boolean) {
        attentionDetector.setEnabled(enabled)
        viewModelScope.launch { settingsStore.setAttentionCallNotifications(enabled) }
    }

    fun setStatusMessage(msg: String) {
        _uiState.update { it.copy(statusMessage = msg) }
    }

    // --- Control Customization & Overlay Layout Editing ---
    fun updateGlobalControls(transform: (GlobalControlSettings) -> GlobalControlSettings) {
        val updated = transform(_uiState.value.prefs.globalControls)
        viewModelScope.launch { settingsStore.updateGlobalControls(updated) }
    }

    fun startOverlayLayoutEditor() {
        updateGlobalControls { it.copy(showOverlayControls = true) }
        _uiState.update {
            it.copy(
                destination = AppDestination.PLAY,
                isEditingOverlay = true,
                selectedEditButtonId = it.activeControlProfile?.buttons?.firstOrNull()?.buttonId
            )
        }
    }

    fun toggleEditOverlayMode() {
        val next = !_uiState.value.isEditingOverlay
        if (next) {
            updateGlobalControls { it.copy(showOverlayControls = true) }
        }
        _uiState.update {
            it.copy(
                isEditingOverlay = next,
                selectedEditButtonId = if (next) it.activeControlProfile?.buttons?.firstOrNull()?.buttonId else null
            )
        }
    }

    fun selectEditButton(buttonId: String?) {
        _uiState.update { it.copy(selectedEditButtonId = buttonId) }
    }

    fun updateOverlayButton(buttonId: String, transform: (ButtonOverlaySpec) -> ButtonOverlaySpec) {
        val profile = _uiState.value.activeControlProfile ?: return
        val updatedButtons = profile.buttons.map { if (it.buttonId == buttonId) transform(it) else it }
        val updatedProfile = profile.copy(buttons = updatedButtons)
        viewModelScope.launch { settingsStore.saveControlProfile(updatedProfile) }
    }

    fun startKeyCapture(buttonId: String) {
        _uiState.update { it.copy(capturingKeyForButtonId = buttonId) }
    }

    fun cancelKeyCapture() {
        _uiState.update { it.copy(capturingKeyForButtonId = null) }
    }

    fun bindKeyToButton(buttonId: String, keyCode: Int) {
        val profile = _uiState.value.activeControlProfile ?: return
        val nextMap = profile.keyBindings.toMutableMap()
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            nextMap.remove(buttonId)
        } else {
            nextMap[buttonId] = keyCode
        }
        viewModelScope.launch {
            settingsStore.saveControlProfile(profile.copy(keyBindings = nextMap))
        }
    }

    fun resetActiveGameControls() {
        val gameId = _uiState.value.activeGame?.id ?: return
        viewModelScope.launch {
            settingsStore.resetControlProfile(gameId)
            _uiState.update { it.copy(statusMessage = "Controls reset to default layout") }
        }
    }

    // --- System File Selector (SAF) Actions ---
    fun onSystemFolderSelected(uri: Uri) {
        viewModelScope.launch {
            settingsStore.setSystemFolderUri(uri.toString())
            val refreshedPrefs = settingsStore.stateFlow.first()
            val catalog = repository.loadCatalog(refreshedPrefs)
            _uiState.update {
                it.copy(
                    catalog = catalog,
                    statusMessage = "Linked system folder • ${catalog.count { g -> g.isPlayable }} playable games"
                )
            }
        }
    }

    fun clearSystemFolder() {
        viewModelScope.launch {
            settingsStore.setSystemFolderUri(null)
            val refreshedPrefs = settingsStore.stateFlow.first()
            val catalog = repository.loadCatalog(refreshedPrefs)
            _uiState.update {
                it.copy(catalog = catalog, statusMessage = "Unlinked system folder")
            }
        }
    }

    fun onImportSystemDocument(uri: Uri) {
        viewModelScope.launch {
            try {
                val prefs = _uiState.value.prefs
                val importedEntry = repository.importDocumentFile(uri, prefs)
                val catalog = repository.loadCatalog(prefs)
                _uiState.update { it.copy(catalog = catalog) }
                if (importedEntry != null) {
                    _uiState.update { it.copy(statusMessage = "Imported ${importedEntry.displayName}") }
                    loadGame(importedEntry)
                } else {
                    _uiState.update {
                        it.copy(statusMessage = "Imported supporting file into local library")
                    }
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = "Import failed: ${e.message}") }
            }
        }
    }

    fun onAttachRomFile(gameEntry: BrickGameEntry, uri: Uri, isSoundRom: Boolean) {
        viewModelScope.launch {
            try {
                val savedPath = repository.importUserRomForGame(gameEntry.id, uri, isSoundRom)
                if (isSoundRom) {
                    settingsStore.setSoundRomOverride(gameEntry.id, savedPath)
                } else {
                    settingsStore.setRomOverride(gameEntry.id, savedPath)
                    // Clear stale saved CPU snapshot from any previous ROM dump so the new ROM boots cleanly
                    withContext(Dispatchers.IO) { repository.deleteStateBytes(gameEntry.id) }
                }
                val refreshedPrefs = settingsStore.stateFlow.first()
                val catalog = repository.loadCatalog(refreshedPrefs)
                val updatedEntry = catalog.firstOrNull { it.id == gameEntry.id } ?: gameEntry
                _uiState.update {
                    it.copy(
                        catalog = catalog,
                        statusMessage = if (isSoundRom) "Attached sound ROM" else "ROM updated! Launching ${updatedEntry.displayName}"
                    )
                }
                if (!isSoundRom) {
                    loadGame(updatedEntry)
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = "Could not attach ROM: ${e.message}") }
            }
        }
    }

    // --- Custom Device Shell Switcher ---
    fun refreshShellOptionsForActiveGame() {
        val active = _uiState.value.activeGame ?: return
        viewModelScope.launch {
            val shells = repository.listShellOptionsForGame(active)
            val currentSpec = _uiState.value.prefs.deviceShellOverrides[active.id] ?: ""
            _uiState.update {
                it.copy(
                    availableShells = shells,
                    activeShellSpec = currentSpec
                )
            }
        }
    }

    fun selectShellForActiveGame(spec: String) {
        val active = _uiState.value.activeGame ?: return
        viewModelScope.launch {
            settingsStore.setDeviceShellOverride(active.id, spec.ifBlank { null })
            val updatedPrefs = settingsStore.stateFlow.first()
            val newScene = repository.reloadShellScene(active, updatedPrefs)
            val shells = repository.listShellOptionsForGame(active)
            val label = shells.firstOrNull { it.spec == spec }?.name ?: "Default Shell"
            _uiState.update {
                it.copy(
                    activeScene = newScene ?: it.activeScene,
                    availableShells = shells,
                    activeShellSpec = spec,
                    statusMessage = "Shell switched to $label"
                )
            }
            if (newScene != null) {
                latestVramBytes?.let { handheldViewRef?.get()?.updateVram(it, instant = true) }
            }
        }
    }

    fun onImportCustomShellForActiveGame(uri: Uri) {
        val active = _uiState.value.activeGame ?: return
        viewModelScope.launch {
            try {
                val imported = repository.importCustomShellSvg(active.id, uri)
                selectShellForActiveGame(imported.spec)
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = "Could not import SVG shell: ${e.message}") }
            }
        }
    }

    // --- Tamagotchi P's Virtual Deco Pierce (VDP: .png / .jpg / .bin / .vdp / .zip) ---
    private fun formatVdpSummary(files: List<File>): String? {
        if (files.isEmpty()) return null
        val names = files.map { it.name.substringAfter('_', it.name) }
        return if (names.size == 1) names.first()
        else "${names.size} files (${names.take(2).joinToString(", ")}${if (names.size > 2) "…" else ""})"
    }

    fun onAttachVdpForActiveGame(uri: Uri) {
        onAttachVdpFilesForActiveGame(listOf(uri))
    }

    fun onAttachVdpFilesForActiveGame(uris: List<Uri>) {
        val active = _uiState.value.activeGame ?: return
        if (!active.isPsTama) {
            _uiState.update { it.copy(statusMessage = "Virtual Deco Pierce is only supported on Tamagotchi P's") }
            return
        }
        if (uris.isEmpty()) return
        viewModelScope.launch {
            try {
                val attachedPaths = mutableListOf<String>()
                var attachedCount = 0
                for (uri in uris) {
                    val path = repository.importVdpFileForGame(active.id, uri)
                    val bytes = withContext(Dispatchers.IO) { File(path).readBytes() }
                    val ok = withContext(Dispatchers.IO) { colorSession.attachVdp(bytes) }
                    if (ok) {
                        attachedPaths.add(path)
                        attachedCount++
                    } else {
                        withContext(Dispatchers.IO) { runCatching { File(path).delete() } }
                    }
                }
                if (attachedCount > 0) {
                    settingsStore.addDeviceVdpPaths(active.id, attachedPaths)
                    val refreshedPrefs = settingsStore.stateFlow.first()
                    val allFiles = refreshedPrefs.vdpPathsFor(active.id)
                        .map { File(it) }
                        .filter { it.exists() && it.length() > 0L }
                    val summary = formatVdpSummary(allFiles)
                    _uiState.update {
                        it.copy(
                            activeVdpName = summary,
                            statusMessage = if (attachedCount == 1) {
                                "Attached Virtual Deco Pierce: ${attachedPaths.first().substringAfterLast('/').substringAfter('_')}"
                            } else {
                                "Attached $attachedCount Virtual Deco Pierce files"
                            }
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(errorMessage = "No valid Tamagotchi P's VDP payload found in selected file(s). Select P's VDP .png / .jpg / .bin / .vdp / .zip files containing TAMAGO data.")
                    }
                }
            } catch (e: Exception) {
                _uiState.update { it.copy(errorMessage = "Could not attach VDP: ${e.message}") }
            }
        }
    }

    fun ejectVdpForActiveGame() {
        val active = _uiState.value.activeGame ?: return
        viewModelScope.launch {
            settingsStore.setDeviceVdpPaths(active.id, emptyList())
            withContext(Dispatchers.IO) { colorSession.attachVdp(null) }
            _uiState.update {
                it.copy(
                    activeVdpName = null,
                    statusMessage = "Ejected Virtual Deco Pierce"
                )
            }
        }
    }

    // --- Multi-Session Support ("Start New Tama") ---
    fun startNewTamaSession(baseEntry: BrickGameEntry, customLabel: String? = null) {
        viewModelScope.launch {
            val prefs = _uiState.value.prefs
            val groupId = baseEntry.modelGroupId
            val existingInGroup = prefs.customSessions.count { it.modelGroupId == groupId }
            val variantPrefix = baseEntry.variantLabel?.takeIf { it.isNotBlank() }?.let { "$it • " } ?: ""
            val label = customLabel?.trim()?.takeIf { it.isNotEmpty() }
                ?: "${variantPrefix}Tama #${existingInGroup + 2}"
            val sessionId = "${baseEntry.baseEntryId}__sess_${UUID.randomUUID().toString().take(8)}"
            val newSession = CustomTamaSession(
                sessionId = sessionId,
                baseEntryId = baseEntry.baseEntryId,
                modelGroupId = groupId,
                label = label,
                variantKey = baseEntry.variantLabel ?: "",
                colorDeviceKey = baseEntry.colorDeviceKeyOverride,
                defaultShellAsset = baseEntry.defaultShellAssetOverride
            )
            // If the parent variant already had a user ROM override, copy that pointer so the new session is immediately playable!
            val inheritedRom = prefs.romOverrides[baseEntry.id]
                ?: baseEntry.parentRomFallbackId?.let { prefs.romOverrides[it] }
                ?: prefs.romOverrides[baseEntry.baseEntryId]
            settingsStore.addCustomSession(newSession)
            if (!inheritedRom.isNullOrBlank() && File(inheritedRom).exists()) {
                settingsStore.setRomOverride(sessionId, inheritedRom)
            }
            val refreshedPrefs = settingsStore.stateFlow.first()
            val catalog = repository.loadCatalog(refreshedPrefs)
            val createdEntry = catalog.firstOrNull { it.id == sessionId }
            _uiState.update {
                it.copy(
                    catalog = catalog,
                    statusMessage = "Created new session: ${createdEntry?.displayName ?: label}"
                )
            }
            if (createdEntry != null && createdEntry.isPlayable) {
                loadGame(createdEntry)
            }
        }
    }

    fun deleteCustomTamaSession(sessionId: String) {
        viewModelScope.launch {
            val wasActive = _uiState.value.activeGame?.id == sessionId
            if (wasActive) {
                stopEmulation()
            }
            withContext(Dispatchers.IO) {
                repository.deleteStateBytes(sessionId)
                repository.deleteColorSaveFile(sessionId)
            }
            settingsStore.removeCustomSession(sessionId)
            settingsStore.clearRomOverride(sessionId)
            settingsStore.setDeviceShellOverride(sessionId, null)
            settingsStore.setDeviceVdpPaths(sessionId, emptyList())
            val refreshedPrefs = settingsStore.stateFlow.first()
            val catalog = repository.loadCatalog(refreshedPrefs)
            _uiState.update {
                it.copy(
                    catalog = catalog,
                    statusMessage = "Removed Tama session"
                )
            }
        }
    }

    // --- Dual-Device Concurrent Emulation & Virtual Link (IR / NFC / UART / 2-Pin) ---
    fun startLinkedPeerDevice(peerEntry: BrickGameEntry) {
        val active = _uiState.value.activeGame ?: return
        if (_uiState.value.isStopped) return
        viewModelScope.launch {
            sessionMutex.withLock {
                withContext(Dispatchers.IO) {
                    stopLinkedPeerInternal()
                }
                val prefs = _uiState.value.prefs
                try {
                    val prepared = repository.prepareSession(peerEntry, prefs)
                    val sameAsPrimary = active.id == peerEntry.id
                    val peerSaveId = if (sameAsPrimary) "${peerEntry.id}_peer2" else peerEntry.id
                    val peerSavedState = withContext(Dispatchers.IO) { repository.loadStateBytes(peerSaveId) }
                    val peerColorSavePath = if (peerEntry.isColorTama) {
                        val base = prepared.colorSavePath ?: ""
                        if (sameAsPrimary && base.endsWith(".sav")) {
                            base.removeSuffix(".sav") + "_peer2.sav"
                        } else {
                            base
                        }
                    } else null

                    val started = withContext(Dispatchers.IO) {
                        if (peerEntry.isColorTama) {
                            val devKey = prepared.colorDeviceKey ?: "idl"
                            val romPath = prepared.resolvedRomPath
                                ?: throw MissingRomException(peerEntry, peerEntry.romPathRaw?.substringAfterLast('/') ?: "${peerEntry.displayName}.bin")
                            val ok = peerColorSession.start(
                                deviceKey = devKey,
                                romPath = romPath,
                                savPath = peerColorSavePath ?: "",
                                initialStateBytes = peerSavedState,
                                autoSync = prefs.autoSyncClock,
                                initialStayAwake = prefs.keepColorDisplayAwake,
                                cb = createPeerColorCallbacks()
                            )
                            isPeerColorSessionActive = ok
                            if (ok) {
                                peerColorSession.setSpeed(prefs.emulationSpeed)
                                if (isColorSessionActive) {
                                    colorSession.setLinkPeer(peerColorSession)
                                }
                            }
                            ok
                        } else {
                            isPeerColorSessionActive = false
                            peerBridge.startSession(
                                configJson = prepared.resolvedConfigJson,
                                callbacks = createPeerEmulatorCallbacks(),
                                autoSyncClock = prefs.autoSyncClock,
                                initialStateBytes = peerSavedState
                            )
                            peerBridge.setSpeed(prefs.emulationSpeed)
                            if (!isColorSessionActive) {
                                bridge.setLinkPeer(peerBridge)
                            }
                            true
                        }
                    }

                    if (started) {
                        _uiState.update {
                            it.copy(
                                linkedPeerGame = peerEntry,
                                linkedPeerScene = prepared.svgScene,
                                statusMessage = "Linked with ${peerEntry.displayName} (Virtual Link active)"
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(errorMessage = "Could not start linked device ${peerEntry.displayName}")
                        }
                    }
                } catch (e: Exception) {
                    _uiState.update {
                        it.copy(errorMessage = "Link failed: ${e.message ?: "Unable to start peer device"}")
                    }
                }
            }
        }
    }

    fun stopLinkedPeerDevice() {
        viewModelScope.launch {
            sessionMutex.withLock {
                val peerName = _uiState.value.linkedPeerGame?.displayName
                withContext(Dispatchers.IO) {
                    stopLinkedPeerInternal()
                }
                _uiState.update {
                    it.copy(
                        linkedPeerGame = null,
                        linkedPeerScene = null,
                        statusMessage = peerName?.let { n -> "Disconnected $n" } ?: "Disconnected linked device"
                    )
                }
            }
        }
    }

    fun pressPeerButton(buttonId: String) {
        if (_uiState.value.isPaused || _uiState.value.isStopped || _uiState.value.linkedPeerGame == null) return
        if (isPeerColorSessionActive) peerColorSession.pressButton(buttonId) else peerBridge.pressButton(buttonId)
        peerHandheldViewRef?.get()?.setExternalButtonHighlight(buttonId, true)
        triggerHaptic(_uiState.value.prefs.globalControls.hapticStrength)
    }

    fun releasePeerButton(buttonId: String) {
        if (_uiState.value.isPaused || _uiState.value.isStopped || _uiState.value.linkedPeerGame == null) return
        if (isPeerColorSessionActive) peerColorSession.releaseButton(buttonId) else peerBridge.releaseButton(buttonId)
        peerHandheldViewRef?.get()?.setExternalButtonHighlight(buttonId, false)
    }

    private fun createPeerColorCallbacks(): TamaColorCallbacks = object : TamaColorCallbacks {
        override fun onFrame(pixelsArgb: IntArray, width: Int, height: Int) {
            peerHandheldViewRef?.get()?.updateColorFrame(pixelsArgb, width, height)
        }
        override fun onAudioBatch(packedEvents: ByteArray) {}
        override fun onAudioReset() {}
        override fun onClockSyncResult(success: Boolean, message: String) {}
        override fun onError(message: String) {
            _uiState.update { it.copy(errorMessage = "Linked device error: $message") }
        }
    }

    private fun createPeerEmulatorCallbacks(): EmulatorCallbacks = object : EmulatorCallbacks {
        override fun onReady() {}
        override fun onVram(vram: ByteArray) {
            peerHandheldViewRef?.get()?.updateVram(vram)
        }
        override fun onAudioBatch(packedEvents: ByteArray) {}
        override fun onAudioReset() {}
        override fun onSvgElement(elementId: String, visible: Boolean) {
            peerHandheldViewRef?.get()?.updateSvgOutput(elementId, visible)
        }
        override fun onClockSyncResult(success: Boolean, message: String) {}
        override fun onError(message: String) {
            _uiState.update { it.copy(errorMessage = "Linked device error: $message") }
        }
    }

    // --- App Appearance ---
    fun setThemeMode(mode: String) {
        viewModelScope.launch { settingsStore.setThemeMode(mode) }
    }

    fun setUseDynamicColor(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setUseDynamicColor(enabled) }
    }

    override fun onCleared() {
        super.onCleared()
        PhoneWearMirrorHub.setMainAppForeground(false)
        PhoneWearMirrorHub.setKeepAliveEngineActive(false)
        PhoneWearMirrorHub.registerForegroundInputHandler(null)
        BrickWidgetLiveService.setMainAppForeground(false)
        BrickWidgetLiveService.setKeepAliveEngineActive(appContext, false)
        EmugotchiKeepAliveService.stop(appContext)
        stopLinkedPeerInternal()
        colorSession.stop()
        bridge.stopSession()
        audioEngine.stop()
    }
}

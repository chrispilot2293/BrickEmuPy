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
import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.data.MissingRomException
import com.brickemupy.android.data.SettingsStore
import com.brickemupy.android.emulation.AudioEngine
import com.brickemupy.android.emulation.EmulatorBridge
import com.brickemupy.android.emulation.EmulatorCallbacks
import com.brickemupy.android.model.BrickGameEntry
import com.brickemupy.android.model.ButtonOverlaySpec
import com.brickemupy.android.model.GameControlProfile
import com.brickemupy.android.model.GlobalControlSettings
import com.brickemupy.android.model.HapticStrength
import com.brickemupy.android.model.LcdStyleConfig
import com.brickemupy.android.renderer.BrickHandheldView
import com.brickemupy.android.renderer.BrickSvgScene
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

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
    val isPaused: Boolean = false,
    val errorMessage: String? = null,
    val statusMessage: String? = null,
    val missingRomPrompt: MissingRomUiPrompt? = null,
    val isEditingOverlay: Boolean = false,
    val selectedEditButtonId: String? = null,
    val capturingKeyForButtonId: String? = null,
    val showQuickLcdSheet: Boolean = false,
    val pressedButtonIds: Set<String> = emptySet(),
    val clockSyncSupported: Boolean = false,
    val prefs: AppPreferencesState = AppPreferencesState()
) {
    val activeControlProfile: GameControlProfile?
        get() = activeGame?.let { g ->
            prefs.profileFor(g.id, g.buttons.map { it.name })
        }
}

class EmulatorViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val settingsStore = SettingsStore(appContext)
    private val repository = GameRepository(appContext)
    private val bridge = EmulatorBridge(appContext)
    private val audioEngine = AudioEngine()

    private val _uiState = MutableStateFlow(EmulatorUiState())
    val uiState: StateFlow<EmulatorUiState> = _uiState.asStateFlow()

    private var handheldViewRef: WeakReference<BrickHandheldView>? = null
    private val activeHardwareKeys = mutableSetOf<Int>()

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
                _uiState.update { it.copy(prefs = prefs) }
            }
        }

        viewModelScope.launch {
            val initialPrefs = settingsStore.stateFlow.first()
            _uiState.update { it.copy(prefs = initialPrefs) }
            val catalog = repository.loadCatalog(initialPrefs)
            _uiState.update { it.copy(catalog = catalog) }

            val startGame = catalog.firstOrNull { it.id == initialPrefs.lastGameId && it.isPlayable }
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
        }
    }

    fun attachHandheldView(view: BrickHandheldView?) {
        handheldViewRef = if (view != null) WeakReference(view) else null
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

    fun loadGame(entry: BrickGameEntry) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    destination = AppDestination.PLAY,
                    isLoadingGame = true,
                    isPaused = false,
                    errorMessage = null,
                    missingRomPrompt = null,
                    pressedButtonIds = emptySet(),
                    isEditingOverlay = false
                )
            }

            withContext(Dispatchers.IO) {
                bridge.stopSession()
                audioEngine.reset()
            }

            val prefs = _uiState.value.prefs
            try {
                val prepared = repository.prepareSession(entry, prefs)
                val oldScene = _uiState.value.activeScene

                _uiState.update {
                    it.copy(
                        activeGame = entry,
                        activeScene = prepared.svgScene,
                        isLoadingGame = false,
                        isPaused = false,
                        errorMessage = null,
                        missingRomPrompt = null
                    )
                }
                settingsStore.setLastGameId(entry.id)

                // Start Python CPU emulation core in background thread
                val clockSupported = withContext(Dispatchers.IO) {
                    val supported = bridge.startSession(
                        configJson = prepared.resolvedConfigJson,
                        callbacks = createEmulatorCallbacks(),
                        autoSyncClock = prefs.autoSyncClock
                    )
                    bridge.setSpeed(prefs.emulationSpeed)
                    supported
                }
                _uiState.update { it.copy(clockSyncSupported = clockSupported) }

                // Safely recycle old scene bitmaps after new scene is active
                if (oldScene != null && oldScene !== prepared.svgScene) {
                    oldScene.recycle()
                }
            } catch (missing: MissingRomException) {
                _uiState.update {
                    it.copy(
                        activeGame = entry,
                        isLoadingGame = false,
                        missingRomPrompt = MissingRomUiPrompt(entry, missing.missingFileName),
                        errorMessage = null
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        activeGame = entry,
                        isLoadingGame = false,
                        errorMessage = e.message ?: "Failed to start ${entry.displayName}"
                    )
                }
            }
        }
    }

    private fun createEmulatorCallbacks(): EmulatorCallbacks = object : EmulatorCallbacks {
        override fun onReady() {
            // Emulation thread running
        }

        override fun onVram(vram: ByteArray) {
            handheldViewRef?.get()?.updateVram(vram)
        }

        override fun onAudioBatch(packedEvents: ByteArray) {
            audioEngine.submitBatch(packedEvents)
        }

        override fun onAudioReset() {
            audioEngine.reset()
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
        val nextPaused = !_uiState.value.isPaused
        _uiState.update { it.copy(isPaused = nextPaused) }
        if (nextPaused) {
            bridge.pause()
            audioEngine.reset()
        } else {
            bridge.resume()
            if (_uiState.value.prefs.autoSyncClock && _uiState.value.clockSyncSupported) {
                bridge.syncClockToAndroidNow(force = false)
            }
        }
    }

    fun onActivityPaused() {
        if (!_uiState.value.isPaused && _uiState.value.activeGame != null) {
            bridge.pause()
            audioEngine.reset()
        }
    }

    fun onActivityResumed() {
        if (!_uiState.value.isPaused && _uiState.value.activeGame != null && _uiState.value.missingRomPrompt == null) {
            bridge.resume()
            if (_uiState.value.prefs.autoSyncClock && _uiState.value.clockSyncSupported) {
                bridge.syncClockToAndroidNow(force = false)
            }
        }
    }

    fun setAutoSyncClock(enabled: Boolean) {
        bridge.setAutoSyncClock(enabled)
        viewModelScope.launch { settingsStore.setAutoSyncClock(enabled) }
        if (enabled && _uiState.value.clockSyncSupported) {
            bridge.syncClockToAndroidNow(force = false)
        }
    }

    fun syncClockNow() {
        bridge.syncClockToAndroidNow(force = true)
    }

    fun resetEmulation() {
        bridge.reset()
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
        bridge.setSpeed(multiplier)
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
        bridge.pressButton(buttonId)
        handheldViewRef?.get()?.setExternalButtonHighlight(buttonId, true)
        _uiState.update { it.copy(pressedButtonIds = it.pressedButtonIds + buttonId) }
        triggerHaptic(_uiState.value.prefs.globalControls.hapticStrength)
    }

    fun releaseButton(buttonId: String) {
        bridge.releaseButton(buttonId)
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

    // --- LCD Pixel Color & Display Settings ---
    fun updateLcdStyle(transform: (LcdStyleConfig) -> LcdStyleConfig) {
        val updated = transform(_uiState.value.prefs.lcdStyle)
        viewModelScope.launch { settingsStore.updateLcdStyle(updated) }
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
                }
                val refreshedPrefs = settingsStore.stateFlow.first()
                val catalog = repository.loadCatalog(refreshedPrefs)
                val updatedEntry = catalog.firstOrNull { it.id == gameEntry.id } ?: gameEntry
                _uiState.update {
                    it.copy(
                        catalog = catalog,
                        statusMessage = if (isSoundRom) "Attached sound ROM" else "ROM attached! Launching ${updatedEntry.displayName}"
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

    // --- App Appearance ---
    fun setThemeMode(mode: String) {
        viewModelScope.launch { settingsStore.setThemeMode(mode) }
    }

    fun setUseDynamicColor(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setUseDynamicColor(enabled) }
    }

    override fun onCleared() {
        super.onCleared()
        bridge.stopSession()
        audioEngine.stop()
        _uiState.value.activeScene?.recycle()
    }
}

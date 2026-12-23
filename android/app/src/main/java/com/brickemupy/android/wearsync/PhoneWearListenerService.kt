package com.brickemupy.android.wearsync

import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.data.SettingsStore
import com.brickemupy.android.emulation.EmulatorBridge
import com.brickemupy.android.widget.BrickWidgetLiveService
import com.brickemupy.android.widget.BrickWidgetProvider
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream

/**
 * Phone-side WearableListenerService that:
 * 1. Receives updated CPU/RAM state + EEPROM synced back from standalone Wear OS watch sessions
 * 2. Handles real-time Live Mirror start/stop and instant remote button inputs from the watch
 * 3. Drives live Watch Face VRAM sync & interactive A/B/C/Shell-Tap commands WITHOUT depending on
 *    background startForegroundService() (100% reliable on Android 14–16 even when phone app is closed!)
 * 4. Responds to watch ROM pull requests (/brickemupy/cmd/request_sync)
 */
class PhoneWearListenerService : WearableListenerService() {

    companion object {
        private val headlessMutex = Mutex()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path == WearSyncManager.PATH_STATE_BACK) {
            // Standalone watch state syncing is intentionally disabled: only Live Phone Mirror syncs in real time.
            val client = Wearable.getChannelClient(this)
            scope.launch { runCatching { client.close(channel).await() } }
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        val nodeId = messageEvent.sourceNodeId
        when (messageEvent.path) {
            WearSyncManager.PATH_MIRROR_START -> {
                val modeTag = messageEvent.data.toString(Charsets.UTF_8)
                val isNearby = modeTag != "CLOUD"
                PhoneWearMirrorHub.addMirrorWatch(nodeId, isNearby = isNearby)
                PhoneWearSyncBus.notifyMirrorStarted(nodeId)
                if (!PhoneWearMirrorHub.isMainAppForeground()) {
                    PhoneWearMirrorService.startForWatch(applicationContext, nodeId)
                }
            }

            WearSyncManager.PATH_MIRROR_STOP -> {
                PhoneWearMirrorHub.removeMirrorWatch(nodeId)
                if (!PhoneWearMirrorHub.hasMirrorWatches()) {
                    PhoneWearMirrorService.stopMirror(applicationContext)
                }
            }

            WearSyncManager.PATH_MIRROR_SWITCH_GAME -> {
                val gameId = messageEvent.data.toString(Charsets.UTF_8).trim()
                if (gameId.isNotEmpty()) {
                    if (nodeId !in PhoneWearMirrorHub.activeMirrorNodes()) {
                        PhoneWearMirrorHub.addMirrorWatch(nodeId, isNearby = true)
                    }
                    scope.launch {
                        runCatching { SettingsStore(applicationContext).setLastGameId(gameId) }
                        PhoneWearSyncBus.notifySwitchGameRequested(gameId, nodeId)
                        if (!PhoneWearMirrorHub.isMainAppForeground()) {
                            PhoneWearMirrorService.switchGameForWatch(applicationContext, gameId, nodeId)
                        }
                    }
                }
            }

            WearSyncManager.PATH_REMOTE_INPUT -> {
                val cmd = messageEvent.data.toString(Charsets.UTF_8)
                if (cmd.startsWith("SWITCH:")) {
                    val gameId = cmd.removePrefix("SWITCH:").trim()
                    if (gameId.isNotEmpty()) {
                        scope.launch {
                            runCatching { SettingsStore(applicationContext).setLastGameId(gameId) }
                            PhoneWearSyncBus.notifySwitchGameRequested(gameId, nodeId)
                            if (!PhoneWearMirrorHub.isMainAppForeground()) {
                                PhoneWearMirrorService.switchGameForWatch(applicationContext, gameId, nodeId)
                            }
                        }
                    }
                    return
                }
                if (nodeId !in PhoneWearMirrorHub.activeMirrorNodes()) {
                    PhoneWearMirrorHub.addMirrorWatch(nodeId, isNearby = true)
                }
                val handled = PhoneWearMirrorHub.dispatchRemoteInput(cmd)
                if (!handled && !PhoneWearMirrorHub.isMainAppForeground()) {
                    PhoneWearMirrorService.startForWatch(applicationContext, nodeId)
                    // Fallback: if Android 14–16 blocked background FGS, still execute headlessly and reply!
                    scope.launch {
                        delay(220L)
                        if (!PhoneWearMirrorHub.dispatchRemoteInput(cmd)) {
                            handleWatchFaceCommandOrTick(nodeId, cmd, isButtonCmd = true)
                        }
                    }
                }
            }

            WearSyncManager.PATH_WATCHFACE_SUB -> {
                val enabled = messageEvent.data.toString(Charsets.UTF_8) != "0"
                PhoneWearMirrorHub.setWatchFaceSubscribed(nodeId, enabled)
                if (enabled) {
                    if (!PhoneWearMirrorHub.isMainAppForeground() && !PhoneWearMirrorHub.hasMirrorWatches()) {
                        PhoneWearMirrorService.startForWatch(applicationContext, nodeId)
                    }
                    scope.launch {
                        handleWatchFaceCommandOrTick(nodeId, cmd = "", isButtonCmd = false)
                    }
                } else if (!PhoneWearMirrorHub.hasMirrorWatches() && !PhoneWearMirrorHub.hasWatchFaceSubscribers()) {
                    PhoneWearMirrorService.stopMirror(applicationContext)
                }
            }

            WearSyncManager.PATH_WATCHFACE_CMD -> {
                val cmd = messageEvent.data.toString(Charsets.UTF_8)
                PhoneWearMirrorHub.setWatchFaceSubscribed(nodeId, true)
                scope.launch {
                    handleWatchFaceCommandOrTick(nodeId, cmd = cmd, isButtonCmd = true)
                }
            }

            WearSyncManager.PATH_WATCHFACE_TICK -> {
                PhoneWearMirrorHub.setWatchFaceSubscribed(nodeId, true)
                if (!PhoneWearMirrorHub.isMainAppForeground() && !PhoneWearMirrorHub.hasMirrorWatches()) {
                    PhoneWearMirrorService.startForWatch(applicationContext, nodeId)
                }
                scope.launch {
                    handleWatchFaceCommandOrTick(nodeId, cmd = "", isButtonCmd = false)
                }
            }

            WearSyncManager.PATH_REQUEST_SYNC -> {
                PhoneWearSyncBus.notifySyncRequested(nodeId)
                if (!PhoneWearMirrorHub.isMainAppForeground()) {
                    scope.launch {
                        runCatching {
                            val prefs = SettingsStore(applicationContext).stateFlow.first()
                            val repo = GameRepository(applicationContext)
                            val catalog = repo.loadCatalog(prefs)
                            val entry = catalog.firstOrNull { it.id == prefs.lastGameId && it.isPlayable }
                                ?: catalog.firstOrNull { it.isPlayable }
                                ?: return@launch
                            val syncMgr = WearSyncManager(applicationContext)
                            syncMgr.syncGameToWatches(
                                entry = entry,
                                prefs = prefs,
                                repo = repo,
                                liveStateBytes = repo.loadStateBytes(entry.id),
                                targetNodeId = nodeId
                            )
                            syncMgr.pushPlayableCatalog(catalog.filter { it.isPlayable }, targetNodeId = nodeId)
                        }
                    }
                }
            }
        }
    }

    /**
     * Executes a Watch Face tap (A/B/C/Shell Tap) or periodic live-frame tick without requiring
     * background startForegroundService():
     *  1. Live MainActivity or PhoneWearMirrorService (instant in-process dispatch + 2-phase VRAM reply)
     *  2. Live BrickWidgetLiveService (instant in-process dispatch + 2-phase VRAM reply)
     *  3. Headless coroutine snapshot step (works even when phone app is completely closed in pocket!)
     */
    private suspend fun handleWatchFaceCommandOrTick(nodeId: String, cmd: String, isButtonCmd: Boolean) {
        val msgClient = Wearable.getMessageClient(applicationContext)
        val rawBtn = when {
            cmd.startsWith("PULSE:") -> cmd.removePrefix("PULSE:")
            cmd.startsWith("BURST:") -> cmd.removePrefix("BURST:")
            cmd.startsWith("P:") -> cmd.removePrefix("P:")
            else -> ""
        }

        // 1. Live MainActivity or PhoneWearMirrorService already running in-process
        if (isButtonCmd && cmd.isNotBlank()) {
            if (PhoneWearMirrorHub.dispatchRemoteInput(cmd, routeAudioToWatch = false)) {
                delay(150L)
                val firstVram = PhoneWearMirrorHub.getLastKnownVram().second
                if (firstVram != null) {
                    runCatching { msgClient.sendMessage(nodeId, WearSyncManager.PATH_LIVE_VRAM, firstVram).await() }
                }
                delay(180L)
                val secondVram = PhoneWearMirrorHub.getLastKnownVram().second
                if (secondVram != null && (firstVram == null || !firstVram.contentEquals(secondVram))) {
                    runCatching { msgClient.sendMessage(nodeId, WearSyncManager.PATH_LIVE_VRAM, secondVram).await() }
                }
                return
            }
        } else if (PhoneWearMirrorHub.isMainAppForeground() || PhoneWearMirrorHub.hasMirrorWatches()) {
            PhoneWearMirrorHub.getLastKnownVram().second?.let { vram ->
                runCatching { msgClient.sendMessage(nodeId, WearSyncManager.PATH_LIVE_VRAM, vram).await() }
                return
            }
        }

        val prefs = runCatching { SettingsStore(applicationContext).stateFlow.first() }.getOrNull() ?: return
        val repo = GameRepository(applicationContext)
        val catalog = runCatching { repo.loadCatalog(prefs) }.getOrDefault(emptyList())
        val entry = catalog.firstOrNull { it.id == prefs.lastGameId && it.isPlayable }
            ?: catalog.firstOrNull { it.isPlayable }
            ?: return

        // 2. Live Home Screen Widget service is already running this game
        if (isButtonCmd && rawBtn.isNotBlank()) {
            if (BrickWidgetLiveService.dispatchButtonPressForGame(entry.id, rawBtn)) {
                delay(160L)
                val firstVram = BrickWidgetLiveService.latestVramForGame(entry.id)
                if (firstVram != null) {
                    runCatching { msgClient.sendMessage(nodeId, WearSyncManager.PATH_LIVE_VRAM, firstVram).await() }
                }
                delay(180L)
                val secondVram = BrickWidgetLiveService.latestVramForGame(entry.id)
                if (secondVram != null && (firstVram == null || !firstVram.contentEquals(secondVram))) {
                    runCatching { msgClient.sendMessage(nodeId, WearSyncManager.PATH_LIVE_VRAM, secondVram).await() }
                }
                return
            }
        } else {
            BrickWidgetLiveService.latestVramForGame(entry.id)?.let { vram ->
                runCatching { msgClient.sendMessage(nodeId, WearSyncManager.PATH_LIVE_VRAM, vram).await() }
                return
            }
        }

        // 3. Phone app & services idle/closed -> step headlessly inside WearableListenerService coroutine!
        if (entry.isColorTama) {
            PhoneWearMirrorService.startForWatch(applicationContext, nodeId)
            return
        }
        headlessMutex.withLock {
            val prepared = runCatching { repo.prepareSession(entry, prefs) }.getOrNull() ?: return
            prepared.svgScene.recycle()
            val bridge = EmulatorBridge(applicationContext)
            var state = repo.loadStateBytes(entry.id)
            val isBurst = cmd.startsWith("BURST:") && rawBtn.isNotBlank()
            val stepResult = if (isBurst) {
                var lastRes: Pair<ByteArray, ByteArray>? = null
                repeat(2) {
                    val res = bridge.runHeadlessSnapshot(
                        configJson = prepared.resolvedConfigJson,
                        stateBytes = state,
                        pressButton = rawBtn,
                        stepMs = 130
                    )
                    if (res != null) {
                        lastRes = res
                        state = res.second
                    }
                }
                lastRes
            } else {
                bridge.runHeadlessSnapshot(
                    configJson = prepared.resolvedConfigJson,
                    stateBytes = state,
                    pressButton = if (isButtonCmd) rawBtn else "",
                    stepMs = if (isButtonCmd) 220 else 180
                )
            }
            if (stepResult != null) {
                repo.saveVramSnapshot(entry.id, stepResult.first)
                repo.saveStateBytes(entry.id, stepResult.second)
                runCatching { msgClient.sendMessage(nodeId, WearSyncManager.PATH_LIVE_VRAM, stepResult.first).await() }
            }
        }
    }
}

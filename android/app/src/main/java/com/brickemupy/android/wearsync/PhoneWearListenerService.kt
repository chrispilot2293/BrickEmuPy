package com.brickemupy.android.wearsync

import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.data.SettingsStore
import com.brickemupy.android.widget.BrickWidgetProvider
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
 * 3. Responds to watch ROM pull requests (/brickemupy/cmd/request_sync)
 */
class PhoneWearListenerService : WearableListenerService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path != WearSyncManager.PATH_STATE_BACK) return
        val client = Wearable.getChannelClient(this)
        scope.launch {
            runCatching {
                val zipBytes = client.getInputStream(channel).await().use { it.readBytes() }
                client.close(channel).await()
                applyStateBackZip(zipBytes)
            }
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

            WearSyncManager.PATH_REMOTE_INPUT -> {
                val cmd = messageEvent.data.toString(Charsets.UTF_8)
                if (nodeId !in PhoneWearMirrorHub.activeMirrorNodes()) {
                    PhoneWearMirrorHub.addMirrorWatch(nodeId, isNearby = true)
                }
                val handled = PhoneWearMirrorHub.dispatchRemoteInput(cmd)
                if (!handled && !PhoneWearMirrorHub.isMainAppForeground()) {
                    PhoneWearMirrorService.startForWatch(applicationContext, nodeId)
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
                            WearSyncManager(applicationContext).syncGameToWatches(
                                entry = entry,
                                prefs = prefs,
                                repo = repo,
                                liveStateBytes = repo.loadStateBytes(entry.id),
                                targetNodeId = nodeId
                            )
                        }
                    }
                }
            }
        }
    }

    private fun applyStateBackZip(zipBytes: ByteArray) {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var ze = zis.nextEntry
            while (ze != null) {
                if (!ze.isDirectory) entries[ze.name] = zis.readBytes()
                zis.closeEntry()
                ze = zis.nextEntry
            }
        }
        val metaText = entries["meta.json"]?.toString(Charsets.UTF_8) ?: return
        val gameId = json.parseToJsonElement(metaText).jsonObject["id"]?.jsonPrimitive?.content ?: return
        val repo = GameRepository(applicationContext)
        entries["state.bin"]?.let { repo.saveStateBytes(gameId, it) }
        entries["eeprom.bin"]?.let { repo.eepromFileFor(gameId).writeBytes(it) }
        PhoneWearSyncBus.notifyStateUpdated(gameId)
        BrickWidgetProvider.refreshAllWidgets(applicationContext)
    }
}

package com.brickemupy.wear

import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Background WearableListenerService on Wear OS that receives:
 *  - ROM + SVG + live CPU/EEPROM state ZIP bundles pushed from the paired phone over ChannelClient
 *  - Real-time 256-byte live VRAM frames pushed from the phone during Live Mirror Mode & Watch Face Sync
 */
class WearSyncListenerService : WearableListenerService() {

    companion object {
        const val PATH_SYNC_BUNDLE = "/brickemupy/sync/bundle"
        const val PATH_STATE_BACK = "/brickemupy/sync/state_back"
        const val PATH_REQUEST_SYNC = "/brickemupy/cmd/request_sync"
        const val PATH_MIRROR_START = "/brickemupy/mirror/start"
        const val PATH_MIRROR_STOP = "/brickemupy/mirror/stop"
        const val PATH_LIVE_VRAM = "/brickemupy/mirror/vram"
        const val PATH_LIVE_AUDIO = "/brickemupy/mirror/audio"
        const val PATH_LIVE_AUDIO_RESET = "/brickemupy/mirror/audio_reset"
        const val PATH_REMOTE_INPUT = "/brickemupy/mirror/input"
        const val PATH_WATCHFACE_CMD = "/brickemupy/watchface/cmd"
        const val PATH_WATCHFACE_TICK = "/brickemupy/watchface/tick"
        const val PATH_WATCHFACE_SUB = "/brickemupy/watchface/sub"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var lastComplicationRefreshMs = 0L
    @Volatile
    private var lastSavedVram: ByteArray? = null

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        if (channel.path != PATH_SYNC_BUNDLE) return
        val client = Wearable.getChannelClient(this)
        scope.launch {
            runCatching {
                val inputStream = client.getInputStream(channel).await()
                val zipBytes = inputStream.use { it.readBytes() }
                client.close(channel).await()
                val store = WearSyncedStore(applicationContext)
                val syncedId = store.unpackSyncedBundle(zipBytes)
                if (syncedId != null) {
                    WearSyncBus.notifyBundleReceived(syncedId)
                    BrickComplicationRefresher.requestLcdRefresh(applicationContext)
                }
            }
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path == PATH_LIVE_VRAM && messageEvent.data.isNotEmpty()) {
            val copy = messageEvent.data.copyOf()
            WearSyncBus.notifyLiveVram(copy)
            WatchFaceLiveUpdater.notifyFreshVramArrived()

            val prev = lastSavedVram
            val changed = prev == null || !prev.contentEquals(copy)
            val now = android.os.SystemClock.uptimeMillis()
            if (changed && (now - lastComplicationRefreshMs > 550L)) {
                lastComplicationRefreshMs = now
                lastSavedVram = copy
                scope.launch {
                    val store = WearSyncedStore(applicationContext)
                    store.activeGameId?.let { id -> store.saveLastVram(id, copy) }
                    BrickComplicationRefresher.requestLcdRefresh(applicationContext)
                }
            }
        }
    }
}

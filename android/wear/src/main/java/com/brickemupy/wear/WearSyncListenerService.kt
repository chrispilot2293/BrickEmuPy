package com.brickemupy.wear

import android.os.SystemClock
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.concurrent.atomic.AtomicLong

/**
 * Background WearableListenerService on Wear OS that receives:
 *  - ROM + SVG + live CPU/EEPROM state ZIP bundles pushed from the paired phone over ChannelClient
 *  - Playable phone catalog updates for Mirror Mode device switching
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
        const val PATH_LIVE_COLOR = "/brickemupy/mirror/color"
        const val PATH_LIVE_AUDIO = "/brickemupy/mirror/audio"
        const val PATH_LIVE_AUDIO_RESET = "/brickemupy/mirror/audio_reset"
        const val PATH_REMOTE_INPUT = "/brickemupy/mirror/input"
        const val PATH_WATCHFACE_CMD = "/brickemupy/watchface/cmd"
        const val PATH_WATCHFACE_TICK = "/brickemupy/watchface/tick"
        const val PATH_WATCHFACE_SUB = "/brickemupy/watchface/sub"
        const val PATH_MIRROR_SWITCH_GAME = "/brickemupy/mirror/switch_game"
        const val PATH_PLAYABLE_CATALOG = "/brickemupy/sync/catalog"
        const val PATH_ATTENTION_ALERT = "/brickemupy/alert/attention"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastDiskSaveMs = AtomicLong(0L)
    @Volatile
    private var lastRenderedVram: ByteArray? = null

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
                    WearSceneCache.invalidate(syncedId)
                    WearSyncBus.notifyBundleReceived(syncedId)
                    if (store.liveMirrorMode) {
                        BrickComplicationRefresher.requestLcdRefresh(applicationContext)
                    }
                }
            }
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        when (messageEvent.path) {
            PATH_PLAYABLE_CATALOG -> {
                if (messageEvent.data.isNotEmpty()) {
                    val text = messageEvent.data.toString(Charsets.UTF_8)
                    WearSyncedStore(applicationContext).saveRemoteCatalog(text)
                    WearSyncBus.notifyCatalogUpdated()
                }
            }
            PATH_ATTENTION_ALERT -> {
                val raw = messageEvent.data.toString(Charsets.UTF_8)
                val parts = raw.split("|", limit = 2)
                val deviceName = parts.getOrNull(0)?.ifBlank { "Emugotchi" } ?: "Emugotchi"
                val detail = parts.getOrNull(1)?.ifBlank { "Needs your attention!" } ?: "Needs your attention!"
                WearAttentionNotifier.notifyAttentionCall(applicationContext, deviceName, detail)
            }
            PATH_LIVE_COLOR -> {
                if (messageEvent.data.isEmpty()) return
                val store = WearSyncedStore(applicationContext)
                if (!store.liveMirrorMode) return
                val copy = messageEvent.data.copyOf()
                WearSyncBus.notifyLiveColor(copy)
                WatchFaceLiveUpdater.notifyFreshVramArrived()
                val activeId = store.activeGameId
                if (activeId != null) {
                    WearLiveColorCache.put(activeId, copy)
                    BrickComplicationRefresher.requestLcdRefreshCoalesced(applicationContext)
                }
            }
            PATH_LIVE_VRAM -> {
                if (messageEvent.data.isEmpty()) return
                val store = WearSyncedStore(applicationContext)
                // In Standalone mode, phone state/VRAM syncing is completely disabled!
                if (!store.liveMirrorMode) return

                val copy = messageEvent.data.copyOf()
                WearSyncBus.notifyLiveVram(copy)
                WatchFaceLiveUpdater.notifyFreshVramArrived()

                val activeId = store.activeGameId
                if (activeId != null) {
                    // ALWAYS update lock-free in-memory cache immediately — NEVER drop a frame!
                    WearLiveVramCache.put(activeId, copy)
                }

                val prev = lastRenderedVram
                val changed = prev == null || !prev.contentEquals(copy)
                if (changed) {
                    lastRenderedVram = copy
                    // Coalesced with trailing-edge guarantee so rapid/post-tap frames NEVER get dropped!
                    BrickComplicationRefresher.requestLcdRefreshCoalesced(applicationContext)
                }

                val now = SystemClock.uptimeMillis()
                if (activeId != null && (now - lastDiskSaveMs.get() >= 1500L)) {
                    lastDiskSaveMs.set(now)
                    scope.launch {
                        store.saveLastVram(activeId, copy)
                    }
                }
            }
        }
    }
}

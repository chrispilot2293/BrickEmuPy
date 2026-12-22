package com.brickemupy.wear

import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Background WearableListenerService on Wear OS that receives ROM + SVG + live CPU/EEPROM state
 * ZIP streams pushed from the paired Android phone over ChannelClient.
 */
class WearSyncListenerService : WearableListenerService() {

    companion object {
        const val PATH_SYNC_BUNDLE = "/brickemupy/sync/bundle"
        const val PATH_STATE_BACK = "/brickemupy/sync/state_back"
        const val PATH_REQUEST_SYNC = "/brickemupy/cmd/request_sync"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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
                }
            }
        }
    }
}

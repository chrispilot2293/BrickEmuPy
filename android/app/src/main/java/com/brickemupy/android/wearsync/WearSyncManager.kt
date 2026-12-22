package com.brickemupy.android.wearsync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.brickemupy.android.data.AppPreferencesState
import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.model.BrickGameEntry
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class PairedWatchInfo(
    val nodeId: String,
    val displayName: String,
    val isCompanionInstalled: Boolean
)

object PhoneWearSyncBus {
    private val _stateUpdatedFromWatch = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val stateUpdatedFromWatch: SharedFlow<String> = _stateUpdatedFromWatch.asSharedFlow()

    private val _watchRequestedSync = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val watchRequestedSync: SharedFlow<String> = _watchRequestedSync.asSharedFlow()

    private val _mirrorStarted = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val mirrorStarted: SharedFlow<String> = _mirrorStarted.asSharedFlow()

    fun notifyStateUpdated(gameId: String) {
        _stateUpdatedFromWatch.tryEmit(gameId)
    }

    fun notifySyncRequested(nodeId: String) {
        _watchRequestedSync.tryEmit(nodeId)
    }

    fun notifyMirrorStarted(nodeId: String) {
        _mirrorStarted.tryEmit(nodeId)
    }
}

/**
 * Coordinates real-time Phone -> Watch VRAM mirroring (~256–512 bytes/frame over MessageClient)
 * and instant Watch -> Phone remote button inputs, working seamlessly whether MainActivity is open
 * or PhoneWearMirrorService is running in the background while the phone is in your pocket.
 */
object PhoneWearMirrorHub {
    private val mirrorNodes = ConcurrentHashMap.newKeySet<String>()
    private val mainAppForeground = AtomicBoolean(false)
    private val lastVramSentMs = AtomicLong(0L)
    @Volatile
    private var lastSentVram: ByteArray? = null
    @Volatile
    private var foregroundInputHandler: ((String) -> Unit)? = null
    @Volatile
    private var backgroundInputHandler: ((String) -> Unit)? = null

    private const val MIN_VRAM_INTERVAL_MS = 55L // ~18 FPS real-time Bluetooth mirror

    fun addMirrorWatch(nodeId: String) {
        mirrorNodes.add(nodeId)
        lastSentVram = null
        lastVramSentMs.set(0L)
    }

    fun removeMirrorWatch(nodeId: String) {
        mirrorNodes.remove(nodeId)
    }

    fun hasMirrorWatches(): Boolean = mirrorNodes.isNotEmpty()

    fun activeMirrorNodes(): Set<String> = mirrorNodes.toSet()

    fun isMainAppForeground(): Boolean = mainAppForeground.get()

    fun setMainAppForeground(active: Boolean) {
        mainAppForeground.set(active)
    }

    fun registerForegroundInputHandler(handler: ((String) -> Unit)?) {
        foregroundInputHandler = handler
    }

    fun registerBackgroundInputHandler(handler: ((String) -> Unit)?) {
        backgroundInputHandler = handler
    }

    fun dispatchRemoteInput(command: String): Boolean {
        val fg = foregroundInputHandler
        if (mainAppForeground.get() && fg != null) {
            fg.invoke(command)
            return true
        }
        val bg = backgroundInputHandler
        if (bg != null) {
            bg.invoke(command)
            return true
        }
        return false
    }

    /**
     * Streams a tiny raw VRAM frame (256–512 bytes) to every actively mirroring Wear OS watch.
     */
    fun broadcastVram(context: Context, vram: ByteArray, force: Boolean = false) {
        if (mirrorNodes.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        if (!force) {
            val prev = lastSentVram
            if (prev != null && prev.contentEquals(vram)) return
            if (now - lastVramSentMs.get() < MIN_VRAM_INTERVAL_MS) return
        }
        lastVramSentMs.set(now)
        val copy = vram.copyOf()
        lastSentVram = copy
        val client = Wearable.getMessageClient(context.applicationContext)
        for (nodeId in mirrorNodes) {
            client.sendMessage(nodeId, WearSyncManager.PATH_LIVE_VRAM, copy)
        }
    }
}

/**
 * Manages Wear OS paired watch detection, automatic companion install helpers,
 * real-time Phone <-> Watch VRAM mirroring, and full ROM + SVG + live CPU/EEPROM state syncing.
 */
class WearSyncManager(private val context: Context) {

    companion object {
        const val WEAR_CAPABILITY = "brickemupy_wear_companion"
        const val PATH_SYNC_BUNDLE = "/brickemupy/sync/bundle"
        const val PATH_STATE_BACK = "/brickemupy/sync/state_back"
        const val PATH_REQUEST_SYNC = "/brickemupy/cmd/request_sync"
        const val PATH_MIRROR_START = "/brickemupy/mirror/start"
        const val PATH_MIRROR_STOP = "/brickemupy/mirror/stop"
        const val PATH_LIVE_VRAM = "/brickemupy/mirror/vram"
        const val PATH_REMOTE_INPUT = "/brickemupy/mirror/input"
    }

    suspend fun queryPairedWatches(): List<PairedWatchInfo> = withContext(Dispatchers.IO) {
        val nodes = runCatching {
            Wearable.getNodeClient(context).connectedNodes.await()
        }.getOrDefault(emptyList())

        if (nodes.isEmpty()) return@withContext emptyList()

        val capInfo = runCatching {
            Wearable.getCapabilityClient(context)
                .getCapability(WEAR_CAPABILITY, CapabilityClient.FILTER_ALL)
                .await()
        }.getOrNull()

        val installedNodeIds = capInfo?.nodes?.map { it.id }?.toSet() ?: emptySet()
        nodes.map { n ->
            PairedWatchInfo(
                nodeId = n.id,
                displayName = n.displayName,
                isCompanionInstalled = n.id in installedNodeIds
            )
        }
    }

    /**
     * Pushes the active game (.brick, .svg, ROMs, live CPU state, EEPROM, LCD style)
     * directly into the watch's internal flash storage over Wearable ChannelClient.
     */
    suspend fun syncGameToWatches(
        entry: BrickGameEntry,
        prefs: AppPreferencesState,
        repo: GameRepository,
        liveStateBytes: ByteArray?,
        targetNodeId: String? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val watches = queryPairedWatches()
            val targets = if (targetNodeId != null) {
                watches.filter { it.nodeId == targetNodeId }
            } else {
                watches
            }
            if (targets.isEmpty()) {
                throw IllegalStateException("No paired Wear OS watch connected")
            }

            val bundleZip = repo.buildWearSyncBundle(entry, prefs, liveStateBytes)
            val channelClient = Wearable.getChannelClient(context)
            var sentCount = 0
            for (watch in targets) {
                runCatching {
                    val channel = channelClient.openChannel(watch.nodeId, PATH_SYNC_BUNDLE).await()
                    val out = channelClient.getOutputStream(channel).await()
                    out.use { it.write(bundleZip) }
                    channelClient.close(channel).await()
                    sentCount++
                }
            }
            if (sentCount == 0) {
                throw IllegalStateException("Could not push ROM bundle to paired watch")
            }
            val names = targets.joinToString(", ") { it.displayName }
            val sizeKb = (bundleZip.size / 1024).coerceAtLeast(1)
            "Pushed ${entry.displayName} ($sizeKb KB) to $names internal storage"
        }
    }

    /**
     * Triggers Wear OS RemoteActivityHelper install prompt on watches without the companion app.
     */
    suspend fun triggerRemoteInstallPrompt(nodeId: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val helper = RemoteActivityHelper(context, Executors.newSingleThreadExecutor())
            val intent = Intent(Intent.ACTION_VIEW)
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .setData(Uri.parse("market://details?id=${context.packageName}"))
            helper.startRemoteActivity(intent, nodeId)
            true
        }.getOrDefault(false)
    }

    /**
     * Extracts the embedded signed Wear OS companion APK (res/raw/android_wear_micro_apk.apk)
     * to a FileProvider-shared cache file so the user can beam/install it straight onto any paired watch.
     */
    fun createShareEmbeddedWearApkIntent(): Intent? {
        return runCatching {
            val resId = context.resources.getIdentifier("android_wear_micro_apk", "raw", context.packageName)
            if (resId == 0) return null
            val outDir = File(context.cacheDir, "wear_apk_export").apply { mkdirs() }
            val outFile = File(outDir, "BrickEmuPy-WearOS-v1.4.0-signed.apk")
            context.resources.openRawResource(resId).use { input ->
                outFile.outputStream().use { output -> input.copyTo(output) }
            }
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
            Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.android.package-archive"
                putExtra(Intent.EXTRA_STREAM, contentUri)
                putExtra(Intent.EXTRA_SUBJECT, "BrickEmuPy Wear OS Companion APK")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }.getOrNull()
    }
}

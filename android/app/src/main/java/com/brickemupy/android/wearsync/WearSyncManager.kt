package com.brickemupy.android.wearsync

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.FileProvider
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.brickemupy.android.data.AppPreferencesState
import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.emulation.AudioEngine
import com.brickemupy.android.model.BrickGameEntry
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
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

    private val _switchGameRequested = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 4)
    val switchGameRequested: SharedFlow<Pair<String, String>> = _switchGameRequested.asSharedFlow()

    fun notifyStateUpdated(gameId: String) {
        _stateUpdatedFromWatch.tryEmit(gameId)
    }

    fun notifySyncRequested(nodeId: String) {
        _watchRequestedSync.tryEmit(nodeId)
    }

    fun notifyMirrorStarted(nodeId: String) {
        _mirrorStarted.tryEmit(nodeId)
    }

    fun notifySwitchGameRequested(gameId: String, nodeId: String) {
        _switchGameRequested.tryEmit(gameId to nodeId)
    }
}

/**
 * Coordinates real-time Phone -> Watch VRAM mirroring (~256–512 bytes/frame over MessageClient),
 * coalesced low-bandwidth Watch Speaker audio streaming, and instant Watch -> Phone remote button
 * inputs, working seamlessly whether MainActivity is open or PhoneWearMirrorService is running in
 * the background while the phone is in your pocket.
 */
object PhoneWearMirrorHub {
    private val mirrorNodes = ConcurrentHashMap.newKeySet<String>()
    private val watchFaceSubNodes = ConcurrentHashMap.newKeySet<String>()
    private val cloudOnlyNodes = ConcurrentHashMap.newKeySet<String>()
    private val networkClients = ConcurrentHashMap.newKeySet<String>()
    private val mainAppForeground = AtomicBoolean(false)
    private val keepAliveEngineActive = AtomicBoolean(false)
    private val audioRoutedToWatch = AtomicBoolean(false)
    private val forceNextVramPush = AtomicBoolean(false)
    private val lastBtVramSentMs = AtomicLong(0L)
    private val lastCloudVramSentMs = AtomicLong(0L)
    private val lastNetVramSentMs = AtomicLong(0L)
    private val lastWatchFacePushMs = AtomicLong(0L)
    private val lastColorSentMs = AtomicLong(0L)
    @Volatile
    private var lastSentVram: ByteArray? = null
    @Volatile
    private var lastKnownVram: ByteArray? = null
    @Volatile
    private var lastKnownColorFrame: ByteArray? = null
    @Volatile
    private var lastKnownGameId: String? = null
    @Volatile
    private var foregroundInputHandler: ((String) -> Unit)? = null
    @Volatile
    private var backgroundInputHandler: ((String) -> Unit)? = null
    @Volatile
    private var vramMirrorObserver: ((String, ByteArray) -> Unit)? = null
    @Volatile
    private var colorMirrorObserver: ((String, IntArray, Int, Int) -> Unit)? = null

    private val audioLock = Any()
    private val audioOutBuf = ByteArrayOutputStream(8192)
    private val audioScheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "BrickEmuPy-WearAudioTx").apply { isDaemon = true }
    }
    private var pendingAudioFlush: ScheduledFuture<*>? = null
    @Volatile
    private var lastAudioContext: Context? = null

    private const val MIN_BT_VRAM_INTERVAL_MS = 55L     // ~18 FPS over Bluetooth
    private const val MIN_NET_VRAM_INTERVAL_MS = 48L    // ~20 FPS over Direct Wi-Fi / Network TCP
    private const val MIN_CLOUD_VRAM_INTERVAL_MS = 140L // ~7 FPS adaptive cadence for Cloud Sync (Wi-Fi / Mobile LTE)
    private const val MIN_WATCHFACE_PUSH_INTERVAL_MS = 320L // ~3 FPS gentle live Watch Face updates without flooding BT
    private const val MIN_COLOR_FRAME_INTERVAL_MS = 95L // ~10.5 FPS compressed 128x128 RGB Color Tamagotchi stream
    private const val AUDIO_COALESCE_FAST_MS = 75L      // Lets full SPLB32 beep runs collapse into 1 tiny 40-byte event!
    private const val AUDIO_COALESCE_CLOUD_MS = 100L    // Cloud Sync (Wi-Fi / Mobile LTE)
    private const val AUDIO_IMMEDIATE_FLUSH_BYTES = 16384

    fun addMirrorWatch(nodeId: String, isNearby: Boolean = true) {
        if (nodeId.startsWith("net:")) {
            addNetworkClient(nodeId.removePrefix("net:"))
            return
        }
        mirrorNodes.add(nodeId)
        if (isNearby) cloudOnlyNodes.remove(nodeId) else cloudOnlyNodes.add(nodeId)
        audioRoutedToWatch.set(true)
        lastSentVram = null
        lastBtVramSentMs.set(0L)
        lastCloudVramSentMs.set(0L)
    }

    fun removeMirrorWatch(nodeId: String) {
        if (nodeId.startsWith("net:")) {
            removeNetworkClient(nodeId.removePrefix("net:"))
            return
        }
        mirrorNodes.remove(nodeId)
        cloudOnlyNodes.remove(nodeId)
        if (!hasMirrorWatches()) {
            audioRoutedToWatch.set(false)
            clearPendingAudio()
        }
    }

    fun setWatchFaceSubscribed(nodeId: String, subscribed: Boolean) {
        if (subscribed) {
            watchFaceSubNodes.add(nodeId)
            lastWatchFacePushMs.set(0L)
            forceNextVramPush.set(true)
        } else {
            watchFaceSubNodes.remove(nodeId)
        }
    }

    fun hasWatchFaceSubscribers(): Boolean = watchFaceSubNodes.isNotEmpty()

    fun hasAnyWearConsumers(): Boolean = hasMirrorWatches() || hasWatchFaceSubscribers()

    fun updateLastKnownVram(gameId: String?, vram: ByteArray) {
        val copy = vram.copyOf()
        lastKnownVram = copy
        if (gameId != null) {
            lastKnownGameId = gameId
            vramMirrorObserver?.invoke(gameId, copy)
        }
    }

    fun clearLastKnownVram() {
        lastKnownVram = null
        lastSentVram = null
    }

    fun getLastKnownVram(): Pair<String?, ByteArray?> = lastKnownGameId to lastKnownVram?.copyOf()

    fun addNetworkClient(clientId: String) {
        networkClients.add(clientId)
        audioRoutedToWatch.set(true)
        lastSentVram = null
        lastNetVramSentMs.set(0L)
    }

    fun removeNetworkClient(clientId: String) {
        networkClients.remove(clientId)
        if (!hasMirrorWatches()) {
            audioRoutedToWatch.set(false)
            clearPendingAudio()
        }
    }

    fun hasMirrorWatches(): Boolean = mirrorNodes.isNotEmpty() || networkClients.isNotEmpty()

    fun activeMirrorNodes(): Set<String> {
        val out = LinkedHashSet<String>(mirrorNodes.size + networkClients.size)
        out.addAll(mirrorNodes)
        for (cid in networkClients) out.add("net:$cid")
        return out
    }

    fun activeWatchFaceNodes(): Set<String> = watchFaceSubNodes.toSet()

    fun isMainAppForeground(): Boolean = mainAppForeground.get()

    fun setMainAppForeground(active: Boolean) {
        mainAppForeground.set(active)
    }

    fun isKeepAliveEngineActive(): Boolean = keepAliveEngineActive.get()

    fun setKeepAliveEngineActive(active: Boolean) {
        keepAliveEngineActive.set(active)
    }

    fun setAudioRoutedToWatch(routed: Boolean) {
        val next = routed && hasMirrorWatches()
        audioRoutedToWatch.set(next)
        if (!next) {
            clearPendingAudio()
        }
    }

    /**
     * Returns true when audio should play exclusively on the Wear OS watch speaker instead of the
     * phone speaker (i.e., watch app is actively mirroring via Bluetooth, Wi-Fi Direct, or Cloud Sync,
     * and either the phone app is in background or the latest interaction came from the watch).
     */
    fun shouldRouteAudioToWatch(): Boolean {
        if (!hasMirrorWatches()) return false
        return !mainAppForeground.get() || audioRoutedToWatch.get()
    }

    fun registerForegroundInputHandler(handler: ((String) -> Unit)?) {
        foregroundInputHandler = handler
    }

    fun registerBackgroundInputHandler(handler: ((String) -> Unit)?) {
        backgroundInputHandler = handler
    }

    fun registerVramMirrorObserver(observer: ((String, ByteArray) -> Unit)?) {
        vramMirrorObserver = observer
    }

    fun registerColorMirrorObserver(observer: ((String, IntArray, Int, Int) -> Unit)?) {
        colorMirrorObserver = observer
    }

    fun notifyColorFrameForObservers(gameId: String, pixelsArgb: IntArray, width: Int, height: Int) {
        colorMirrorObserver?.invoke(gameId, pixelsArgb, width, height)
    }

    fun dispatchRemoteInput(command: String, routeAudioToWatch: Boolean = true): Boolean {
        if (routeAudioToWatch && hasMirrorWatches()) {
            audioRoutedToWatch.set(true)
        }
        forceNextVramPush.set(true)
        val fg = foregroundInputHandler
        if ((mainAppForeground.get() || keepAliveEngineActive.get()) && fg != null) {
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
     * Streams a tiny raw VRAM frame (256–512 bytes) to every actively mirroring Wear OS watch
     * (Bluetooth, Direct Wi-Fi/Network TCP, and Wi-Fi/Mobile Cloud Sync), pushes ~3 Hz live updates
     * to any subscribed WFF Watch Face, and notifies any local widget observer.
     */
    fun broadcastVram(
        context: Context,
        vram: ByteArray,
        force: Boolean = false,
        gameId: String? = null
    ) {
        val copy = vram.copyOf()
        lastKnownVram = copy
        if (gameId != null) {
            lastKnownGameId = gameId
            vramMirrorObserver?.invoke(gameId, copy)
        }

        val now = SystemClock.uptimeMillis()
        val hasMirror = hasMirrorWatches()
        val hasWfSub = watchFaceSubNodes.isNotEmpty()
        if (!hasMirror && !hasWfSub) return

        val prev = lastSentVram
        val changed = prev == null || !prev.contentEquals(copy)
        val urgent = force || forceNextVramPush.compareAndSet(true, false)
        if (!urgent && !changed) return

        var sentAny = false

        // 1. Direct Wi-Fi / Hotspot / VPN / Mobile TCP clients (full 20 FPS!)
        if (networkClients.isNotEmpty() && (urgent || now - lastNetVramSentMs.get() >= MIN_NET_VRAM_INTERVAL_MS)) {
            lastNetVramSentMs.set(now)
            NetworkMirrorServer.broadcastVram(copy)
            sentAny = true
        }

        // 2. Wearable MessageClient nodes (Bluetooth nearby at ~18 FPS, Cloud Sync Wi-Fi/Mobile at ~7 FPS)
        if (mirrorNodes.isNotEmpty()) {
            val client = Wearable.getMessageClient(context.applicationContext)
            val btReady = urgent || (now - lastBtVramSentMs.get() >= MIN_BT_VRAM_INTERVAL_MS)
            val cloudReady = urgent || (now - lastCloudVramSentMs.get() >= MIN_CLOUD_VRAM_INTERVAL_MS)
            var sentBt = false
            var sentCloud = false
            for (nodeId in mirrorNodes) {
                val isCloud = nodeId in cloudOnlyNodes
                if (!isCloud && btReady) {
                    client.sendMessage(nodeId, WearSyncManager.PATH_LIVE_VRAM, copy)
                    sentBt = true
                    sentAny = true
                } else if (isCloud && cloudReady) {
                    client.sendMessage(nodeId, WearSyncManager.PATH_LIVE_VRAM, copy)
                    sentCloud = true
                    sentAny = true
                }
            }
            if (sentBt) lastBtVramSentMs.set(now)
            if (sentCloud) lastCloudVramSentMs.set(now)
        }

        // 3. Passive Watch Face Live Sync subscribers (not actively in WearMainActivity)
        if (hasWfSub && (urgent || now - lastWatchFacePushMs.get() >= MIN_WATCHFACE_PUSH_INTERVAL_MS)) {
            val client = Wearable.getMessageClient(context.applicationContext)
            var sentWf = false
            for (nodeId in watchFaceSubNodes) {
                if (nodeId !in mirrorNodes) {
                    client.sendMessage(nodeId, WearSyncManager.PATH_LIVE_VRAM, copy)
                    sentWf = true
                    sentAny = true
                }
            }
            if (sentWf) lastWatchFacePushMs.set(now)
        }

        if (sentAny) {
            lastSentVram = copy
        }
    }

    /**
     * Coalesces and compresses packed audio events before streaming over Direct Wi-Fi TCP and/or
     * Wearable MessageClient (Bluetooth / Cloud Sync Wi-Fi & Mobile Data).
     */
    fun broadcastAudio(context: Context, packedEvents: ByteArray) {
        if (!hasMirrorWatches() || packedEvents.isEmpty()) return
        val appCtx = context.applicationContext
        lastAudioContext = appCtx
        val cloudOnly = networkClients.isEmpty() && mirrorNodes.isNotEmpty() && mirrorNodes.all { it in cloudOnlyNodes }
        val coalesceMs = if (cloudOnly) AUDIO_COALESCE_CLOUD_MS else AUDIO_COALESCE_FAST_MS

        var immediateChunk: ByteArray? = null
        synchronized(audioLock) {
            audioOutBuf.write(packedEvents)
            if (audioOutBuf.size() >= AUDIO_IMMEDIATE_FLUSH_BYTES) {
                immediateChunk = audioOutBuf.toByteArray()
                audioOutBuf.reset()
                pendingAudioFlush?.cancel(false)
                pendingAudioFlush = null
            } else if (pendingAudioFlush == null) {
                pendingAudioFlush = audioScheduler.schedule(
                    { flushAudioBuffer() },
                    coalesceMs,
                    TimeUnit.MILLISECONDS
                )
            }
        }
        immediateChunk?.let { sendEncodedAudio(appCtx, it) }
    }

    fun broadcastAudioReset(context: Context) {
        clearPendingAudio()
        if (networkClients.isNotEmpty()) {
            NetworkMirrorServer.broadcastAudioReset()
        }
        if (mirrorNodes.isNotEmpty()) {
            val client = Wearable.getMessageClient(context.applicationContext)
            for (nodeId in mirrorNodes) {
                client.sendMessage(nodeId, WearSyncManager.PATH_LIVE_AUDIO_RESET, ByteArray(0))
            }
        }
    }

    private fun clearPendingAudio() {
        synchronized(audioLock) {
            audioOutBuf.reset()
            pendingAudioFlush?.cancel(false)
            pendingAudioFlush = null
        }
    }

    private fun flushAudioBuffer() {
        val chunk: ByteArray
        synchronized(audioLock) {
            pendingAudioFlush = null
            if (audioOutBuf.size() == 0) return
            chunk = audioOutBuf.toByteArray()
            audioOutBuf.reset()
        }
        val ctx = lastAudioContext ?: return
        if (!hasMirrorWatches()) return
        sendEncodedAudio(ctx, chunk)
    }

    private fun sendEncodedAudio(appCtx: Context, rawBatch: ByteArray) {
        if (!hasMirrorWatches()) return
        val encoded = AudioEngine.WireCodec.encode(rawBatch)
        if (networkClients.isNotEmpty()) {
            NetworkMirrorServer.broadcastAudio(encoded)
        }
        val nodes = mirrorNodes.toList()
        if (nodes.isNotEmpty()) {
            val client = Wearable.getMessageClient(appCtx)
            for (nodeId in nodes) {
                client.sendMessage(nodeId, WearSyncManager.PATH_LIVE_AUDIO, encoded)
            }
        }
    }

    /**
     * Streams a compressed 128x128 RGB Color Tamagotchi JPEG frame to connected Wear OS watches
     * and awake Watch Face subscribers at ~12.5 FPS.
     */
    fun broadcastColorFrame(context: Context, encodedFrame: ByteArray, force: Boolean = false, gameId: String? = null) {
        val copy = encodedFrame.copyOf()
        lastKnownColorFrame = copy
        if (gameId != null) lastKnownGameId = gameId
        val hasMirror = hasMirrorWatches()
        val hasWf = watchFaceSubNodes.isNotEmpty()
        if (!hasMirror && !hasWf) return

        val now = SystemClock.uptimeMillis()
        if (!force && (now - lastColorSentMs.get() < MIN_COLOR_FRAME_INTERVAL_MS)) return
        lastColorSentMs.set(now)

        if (networkClients.isNotEmpty()) {
            NetworkMirrorServer.broadcastColorFrame(copy)
        }
        val targets = (mirrorNodes + watchFaceSubNodes).distinct()
        if (targets.isNotEmpty()) {
            val client = Wearable.getMessageClient(context.applicationContext)
            for (nodeId in targets) {
                client.sendMessage(nodeId, WearSyncManager.PATH_LIVE_COLOR, copy)
            }
        }
    }

    fun getLastKnownColorFrame(): ByteArray? = lastKnownColorFrame?.copyOf()

    fun broadcastAttentionAlert(context: Context, deviceName: String, detail: String) {
        val payload = "$deviceName|$detail".toByteArray(Charsets.UTF_8)
        val appCtx = context.applicationContext
        val targets = (mirrorNodes + watchFaceSubNodes).distinct()
        val client = Wearable.getMessageClient(appCtx)
        if (targets.isNotEmpty()) {
            for (nodeId in targets) {
                client.sendMessage(nodeId, WearSyncManager.PATH_ATTENTION_ALERT, payload)
            }
        } else {
            Wearable.getNodeClient(appCtx).connectedNodes.addOnSuccessListener { nodes ->
                for (n in nodes) {
                    client.sendMessage(n.id, WearSyncManager.PATH_ATTENTION_ALERT, payload)
                }
            }
        }
    }
}

/**
 * Manages Wear OS paired watch detection (Bluetooth + Cloud Sync Wi-Fi/Mobile + Direct Wi-Fi TCP),
 * real-time Phone <-> Watch VRAM & audio mirroring, and full ROM + SVG + live CPU/EEPROM state syncing.
 */
class WearSyncManager(private val context: Context) {

    companion object {
        const val WEAR_CAPABILITY = "brickemupy_wear_companion"
        const val PHONE_CAPABILITY = "brickemupy_phone_companion"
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

    suspend fun queryPairedWatches(): List<PairedWatchInfo> = withContext(Dispatchers.IO) {
        val nodes = runCatching {
            Wearable.getNodeClient(context).connectedNodes.await()
        }.getOrDefault(emptyList())

        val capInfo = runCatching {
            Wearable.getCapabilityClient(context)
                .getCapability(WEAR_CAPABILITY, CapabilityClient.FILTER_REACHABLE)
                .await()
        }.getOrNull()

        val installedNodeIds = capInfo?.nodes?.map { it.id }?.toSet() ?: emptySet()
        val combined = LinkedHashMap<String, PairedWatchInfo>()
        for (n in nodes) {
            combined[n.id] = PairedWatchInfo(
                nodeId = n.id,
                displayName = if (n.isNearby) n.displayName else "${n.displayName} (Cloud Wi-Fi/Mobile)",
                isCompanionInstalled = n.id in installedNodeIds
            )
        }
        capInfo?.nodes?.forEach { n ->
            if (n.id !in combined) {
                combined[n.id] = PairedWatchInfo(
                    nodeId = n.id,
                    displayName = if (n.isNearby) n.displayName else "${n.displayName} (Cloud Wi-Fi/Mobile)",
                    isCompanionInstalled = true
                )
            }
        }
        combined.values.toList()
    }

    /**
     * Pushes the active game (.brick, .svg, ROMs, live CPU state, EEPROM, LCD style, and Phone Wi-Fi IP)
     * directly into the watch's internal flash storage over Wearable ChannelClient and/or Direct Wi-Fi TCP.
     */
    suspend fun syncGameToWatches(
        entry: BrickGameEntry,
        prefs: AppPreferencesState,
        repo: GameRepository,
        liveStateBytes: ByteArray?,
        targetNodeId: String? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val bundleZip = repo.buildWearSyncBundle(entry, prefs, liveStateBytes)
            val sizeKb = (bundleZip.size / 1024).coerceAtLeast(1)

            // Direct Wi-Fi / Network TCP target
            if (targetNodeId != null && targetNodeId.startsWith("net:")) {
                NetworkMirrorServer.broadcastBundle(bundleZip, targetNodeId)
                return@runCatching "Pushed ${entry.displayName} ($sizeKb KB) over Wi-Fi/Network"
            }

            var sentCount = 0
            val sentNames = mutableListOf<String>()

            if (targetNodeId == null && NetworkMirrorServer.connectedClientCount() > 0) {
                NetworkMirrorServer.broadcastBundle(bundleZip)
                sentCount += NetworkMirrorServer.connectedClientCount()
                sentNames.add("Wi-Fi Watch")
            }

            val watches = queryPairedWatches()
            val targets = if (targetNodeId != null) {
                watches.filter { it.nodeId == targetNodeId }
            } else {
                watches
            }
            if (targets.isNotEmpty()) {
                val channelClient = Wearable.getChannelClient(context)
                for (watch in targets) {
                    runCatching {
                        val channel = channelClient.openChannel(watch.nodeId, PATH_SYNC_BUNDLE).await()
                        val out = channelClient.getOutputStream(channel).await()
                        out.use { it.write(bundleZip) }
                        channelClient.close(channel).await()
                        sentCount++
                        sentNames.add(watch.displayName)
                    }
                }
            }

            if (sentCount == 0) {
                throw IllegalStateException("No Wear OS watch connected via Bluetooth, Wi-Fi, or Cloud Sync")
            }
            "Pushed ${entry.displayName} ($sizeKb KB) to ${sentNames.joinToString(", ")}"
        }
    }

    /**
     * Pushes a compact list of playable phone handhelds to watches so Mirror Mode can switch
     * directly to any playable ROM on the phone (shutting down the previous ROM automatically).
     */
    suspend fun pushPlayableCatalog(
        playableEntries: List<BrickGameEntry>,
        targetNodeId: String? = null
    ) = withContext(Dispatchers.IO) {
        if (playableEntries.isEmpty()) return@withContext
        val payload = playableEntries.joinToString("\n") { e ->
            "${e.id}|${e.displayName.replace('|', ' ')}|${e.core}"
        }.toByteArray(Charsets.UTF_8)
        if (targetNodeId != null && targetNodeId.startsWith("net:")) {
            NetworkMirrorServer.broadcastCatalog(payload, targetNodeId)
            return@withContext
        }
        if (targetNodeId == null && NetworkMirrorServer.connectedClientCount() > 0) {
            NetworkMirrorServer.broadcastCatalog(payload)
        }
        val watches = queryPairedWatches()
        val targets = if (targetNodeId != null) watches.filter { it.nodeId == targetNodeId } else watches
        val msgClient = Wearable.getMessageClient(context)
        for (w in targets) {
            runCatching { msgClient.sendMessage(w.nodeId, PATH_PLAYABLE_CATALOG, payload).await() }
        }
    }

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

    fun createShareEmbeddedWearApkIntent(): Intent? {
        return runCatching {
            val resId = context.resources.getIdentifier("android_wear_micro_apk", "raw", context.packageName)
            if (resId == 0) return null
            val outDir = File(context.cacheDir, "wear_apk_export").apply { mkdirs() }
            val outFile = File(outDir, "Emugotchi-WearOS-v3.0.0-signed.apk")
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
                putExtra(Intent.EXTRA_SUBJECT, "Emugotchi Wear OS Companion APK")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }.getOrNull()
    }
}

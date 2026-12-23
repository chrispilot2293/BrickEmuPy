package com.brickemupy.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.brickemupy.android.emulation.AudioEngine
import com.brickemupy.android.emulation.EmulatorBridge
import com.brickemupy.android.emulation.EmulatorCallbacks
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class WatchTransportMode(val shortBadge: String) {
    BLUETOOTH("BT • "),
    WIFI_DIRECT("WIFI • "),
    CLOUD_SYNC("CLOUD • "),
    LOCAL("")
}

/**
 * Process-wide hot Wear OS runtime owned by [WearBackgroundService].
 *
 * Keeps the active handheld SVG scene, Live Phone Mirror connection (Bluetooth / Wi-Fi Direct / Cloud),
 * OR Standalone Watch Python session warm in memory even when [WearMainActivity] is closed:
 *  1. Reopening the Wear OS app attaches in < 20 ms with zero SVG re-parse, zero reconnect, and zero delay.
 *  2. Feeds the WFF Watch Face complication at maximum live FPS (~20 FPS while screen awake) with
 *     zero headless cold-starts and instant < 20 ms button tap dispatch!
 *  3. Automatically sleeps / mutes when the watch screen turns off to protect battery.
 */
object WearRuntimeManager : MessageClient.OnMessageReceivedListener {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sessionMutex = Mutex()
    private val initialized = AtomicBoolean(false)
    private val activityForeground = AtomicBoolean(false)
    private val watchFaceActive = AtomicBoolean(false)
    private val ambientActive = AtomicBoolean(false)
    private val screenInteractive = AtomicBoolean(true)
    private val messageListenerRegistered = AtomicBoolean(false)
    private val lastVramDiskSaveMs = AtomicLong(0L)
    private val lastWatchFacePushMs = AtomicLong(0L)

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var bridge: EmulatorBridge? = null
    @Volatile
    private var audioEngine: AudioEngine? = null
    @Volatile
    private var networkClient: WatchNetworkMirrorClient? = null
    @Volatile
    private var connectedPhoneNodeId: String? = null
    @Volatile
    private var isLiveMirrorActive: Boolean = false
    @Volatile
    private var latestVram: ByteArray? = null
    @Volatile
    private var latestColorFrame: ByteArray? = null
    @Volatile
    private var lastPushedWatchFaceVram: ByteArray? = null

    // Lightweight foreground view hooks (set by WearMainActivity while visible)
    @Volatile
    private var liveVramUiHook: ((ByteArray) -> Unit)? = null
    @Volatile
    private var liveColorUiHook: ((ByteArray) -> Unit)? = null
    @Volatile
    private var svgOutputUiHook: ((String, Boolean) -> Unit)? = null
    @Volatile
    private var statusUiHook: ((String) -> Unit)? = null

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val pendingUiVram = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)
    private val uiVramFlushPosted = AtomicBoolean(false)
    private val pendingUiColor = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)
    private val uiColorFlushPosted = AtomicBoolean(false)

    private val _activePrepared = MutableStateFlow<WearPreparedGame?>(null)
    val activePrepared: StateFlow<WearPreparedGame?> = _activePrepared.asStateFlow()

    private val _liveMirrorActive = MutableStateFlow(true)
    val liveMirrorActive: StateFlow<Boolean> = _liveMirrorActive.asStateFlow()

    private val _transportMode = MutableStateFlow(WatchTransportMode.LOCAL)
    val transportMode: StateFlow<WatchTransportMode> = _transportMode.asStateFlow()

    fun isRunning(): Boolean = _activePrepared.value != null

    fun isLiveMirror(): Boolean = isLiveMirrorActive

    fun isLiveListenerActive(): Boolean = messageListenerRegistered.get()

    fun currentGame(): WearGameItem? = _activePrepared.value?.item

    fun currentLatestVram(): ByteArray? = latestVram

    fun currentLatestColorFrame(): ByteArray? = latestColorFrame

    fun isNetworkMirrorConnected(): Boolean = networkClient?.isConnected() == true

    private fun dispatchVramToUiMainThread(vram: ByteArray) {
        pendingUiVram.set(vram)
        if (uiVramFlushPosted.compareAndSet(false, true)) {
            mainHandler.post {
                uiVramFlushPosted.set(false)
                val latest = pendingUiVram.getAndSet(null) ?: return@post
                liveVramUiHook?.invoke(latest)
            }
        }
    }

    private fun dispatchColorToUiMainThread(frameBytes: ByteArray) {
        pendingUiColor.set(frameBytes)
        if (uiColorFlushPosted.compareAndSet(false, true)) {
            mainHandler.post {
                uiColorFlushPosted.set(false)
                val latest = pendingUiColor.getAndSet(null) ?: return@post
                liveColorUiHook?.invoke(latest)
            }
        }
    }

    fun ensureInitialized(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (initialized.compareAndSet(false, true)) {
            val store = WearSyncedStore(ctx)
            isLiveMirrorActive = store.liveMirrorMode
            _liveMirrorActive.value = store.liveMirrorMode
            bridge = EmulatorBridge(ctx)
            audioEngine = AudioEngine().apply {
                setMuted(true) // Only unmuted while WearMainActivity is interactively in foreground!
                start()
            }
            networkClient = WatchNetworkMirrorClient(
                context = ctx,
                onVram = { data -> handleIncomingMirrorVram(data) },
                onAudio = { data -> handleIncomingMirrorAudio(data) },
                onAudioReset = { audioEngine?.reset() },
                onBundle = { zipBytes ->
                    val syncedId = runCatching { store.unpackSyncedBundle(zipBytes) }.getOrNull()
                    if (syncedId != null) {
                        WearSceneCache.invalidate(syncedId)
                        WearSyncBus.notifyBundleReceived(syncedId)
                        if (store.liveMirrorMode) {
                            scope.launch {
                                val target = store.listGames().firstOrNull { it.id == syncedId }
                                if (target != null) {
                                    loadOrAttachGame(ctx, target, useLiveMirror = true, forceReload = true)
                                }
                            }
                            BrickComplicationRefresher.requestLcdRefresh(ctx)
                        }
                    }
                },
                onDisconnected = {
                    if (_transportMode.value == WatchTransportMode.WIFI_DIRECT) {
                        _transportMode.value = WatchTransportMode.LOCAL
                    }
                },
                onCatalog = { catalogBytes ->
                    if (catalogBytes.isNotEmpty()) {
                        store.saveRemoteCatalog(catalogBytes.toString(Charsets.UTF_8))
                        WearSyncBus.notifyCatalogUpdated()
                    }
                },
                onColorFrame = { frameBytes -> handleIncomingMirrorColor(frameBytes) }
            )
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
            screenInteractive.set(pm?.isInteractive ?: true)
            registerMessageListener(ctx)
        }
    }

    private fun registerMessageListener(ctx: Context) {
        if (messageListenerRegistered.compareAndSet(false, true)) {
            runCatching { Wearable.getMessageClient(ctx).addListener(this) }
        }
    }

    private fun unregisterMessageListener(ctx: Context) {
        if (messageListenerRegistered.compareAndSet(true, false)) {
            runCatching { Wearable.getMessageClient(ctx).removeListener(this) }
        }
    }

    fun attachUi(
        vramHook: (ByteArray) -> Unit,
        colorHook: (ByteArray) -> Unit,
        svgOutputHook: (String, Boolean) -> Unit,
        statusHook: (String) -> Unit
    ) {
        liveVramUiHook = vramHook
        liveColorUiHook = colorHook
        svgOutputUiHook = svgOutputHook
        statusUiHook = statusHook
        latestVram?.let { dispatchVramToUiMainThread(it) }
        latestColorFrame?.let { dispatchColorToUiMainThread(it) }
    }

    fun detachUi() {
        liveVramUiHook = null
        liveColorUiHook = null
        svgOutputUiHook = null
        statusUiHook = null
    }

    fun setActivityForeground(context: Context, foreground: Boolean) {
        ensureInitialized(context)
        val ctx = context.applicationContext
        val store = WearSyncedStore(ctx)
        activityForeground.set(foreground)
        WatchFaceLiveUpdater.setWearActivityForeground(foreground)

        if (foreground) {
            registerMessageListener(ctx)
            audioEngine?.setMuted(store.audioMuted || ambientActive.get())
            if (store.backgroundRunningEnabled) {
                WearBackgroundService.start(ctx)
            }
            if (isLiveMirrorActive) {
                // Always wake/verify phone mirror session on foreground resume so controls & live frames
                // reconnect immediately even if PhoneWearMirrorService idled or nodeId changed!
                scope.launch { ensureMirrorSessionAlive(ctx) }
            } else {
                bridge?.resume()
            }
        } else {
            // Mute watch speaker whenever user leaves WearMainActivity (Watch Face stays silent!)
            audioEngine?.setMuted(true)
            audioEngine?.reset()
            persistQuickSnapshot(ctx)

            if (store.backgroundRunningEnabled) {
                // Keep session HOT in background for instant <20ms reopen & maximum-FPS Watch Face!
                WearBackgroundService.start(ctx)
                updatePowerState(ctx)
            } else {
                // User explicitly turned off Background Running -> suspend cleanly
                if (isLiveMirrorActive) {
                    stopPhoneMirrorSessionAsync(ctx)
                } else {
                    bridge?.pause()
                }
                WearBackgroundService.stop(ctx)
            }
        }
    }

    fun setAmbient(context: Context, ambient: Boolean) {
        ensureInitialized(context)
        val ctx = context.applicationContext
        val store = WearSyncedStore(ctx)
        ambientActive.set(ambient)
        if (ambient) {
            audioEngine?.setMuted(true)
            audioEngine?.reset()
            if (!store.liveAodRefresh) {
                if (isLiveMirrorActive) stopPhoneMirrorSessionAsync(ctx) else bridge?.pause()
            }
            persistQuickSnapshot(ctx)
        } else {
            audioEngine?.setMuted(store.audioMuted || !activityForeground.get())
            if (isLiveMirrorActive) {
                scope.launch { ensureMirrorSessionAlive(ctx) }
            } else {
                bridge?.resume()
            }
        }
    }

    fun setWatchFaceActive(context: Context, active: Boolean) {
        ensureInitialized(context)
        val ctx = context.applicationContext
        watchFaceActive.set(active)
        val store = WearSyncedStore(ctx)
        if (active && store.backgroundRunningEnabled) {
            WearBackgroundService.start(ctx)
            scope.launch {
                ensureActiveGameWarm(ctx)
                updatePowerState(ctx)
            }
        } else {
            updatePowerState(ctx)
        }
    }

    fun onScreenInteractiveChanged(context: Context, interactive: Boolean) {
        ensureInitialized(context)
        val ctx = context.applicationContext
        screenInteractive.set(interactive)
        updatePowerState(ctx)
    }

    fun setAudioMuted(muted: Boolean) {
        audioEngine?.setMuted(muted || !activityForeground.get() || ambientActive.get())
        if (muted) audioEngine?.reset()
    }

    private fun updatePowerState(ctx: Context) {
        val interactive = screenInteractive.get()
        val activeNeed = activityForeground.get() || (watchFaceActive.get() && interactive)
        if (activeNeed) {
            registerMessageListener(ctx)
            if (isLiveMirrorActive) {
                if (connectedPhoneNodeId == null && networkClient?.isConnected() != true) {
                    scope.launch { startPhoneMirrorSession(ctx) }
                }
            } else {
                bridge?.resume()
            }
        } else if (!interactive) {
            // Screen is off / dimmed away from activity -> save battery!
            audioEngine?.setMuted(true)
            audioEngine?.reset()
            if (!isLiveMirrorActive) {
                bridge?.pause()
            }
            persistQuickSnapshot(ctx)
        }
    }

    /**
     * Ensures the saved active handheld is loaded and running in memory (e.g. when Watch Face wakes
     * after a watch reboot or service restart).
     */
    suspend fun ensureActiveGameWarm(context: Context): WearPreparedGame? {
        ensureInitialized(context)
        val ctx = context.applicationContext
        _activePrepared.value?.let { existing ->
            val store = WearSyncedStore(ctx)
            if (store.activeGameId == null || store.activeGameId == existing.item.id) {
                return existing
            }
        }
        val store = WearSyncedStore(ctx)
        val games = store.listGames()
        val target = games.firstOrNull { it.id == store.activeGameId } ?: games.firstOrNull() ?: return null
        return loadOrAttachGame(ctx, target, useLiveMirror = store.liveMirrorMode, forceReload = false)
    }

    /**
     * Loads a handheld or returns immediately (< 5 ms) if it is already hot in [WearRuntimeManager]!
     */
    suspend fun loadOrAttachGame(
        context: Context,
        item: WearGameItem,
        useLiveMirror: Boolean,
        forceReload: Boolean = false
    ): WearPreparedGame? = sessionMutex.withLock {
        ensureInitialized(context)
        val ctx = context.applicationContext
        val store = WearSyncedStore(ctx)
        // Color Tamagotchis (S1C33) only run via Live Phone Mirror (native C core lives on phone)
        val effectiveLiveMirror = if (item.core.equals("S1C33", ignoreCase = true)) true else useLiveMirror

        val current = _activePrepared.value
        if (!forceReload && current != null && current.item.id == item.id && isLiveMirrorActive == effectiveLiveMirror) {
            if (effectiveLiveMirror) {
                ensureMirrorSessionAlive(ctx)
            } else {
                bridge?.resume()
            }
            if (store.backgroundRunningEnabled) {
                WearBackgroundService.start(ctx)
            }
            return@withLock current
        }

        // Cleanly save & stop any previous standalone session
        current?.item?.let { prev ->
            if (!isLiveMirrorActive) {
                bridge?.exportStateBytes()?.let { store.saveLocalState(prev, it) }
                bridge?.stopSession()
                audioEngine?.reset()
            }
        }

        val prepared = runCatching { store.prepareGame(item) }.getOrNull() ?: return@withLock null
        store.activeGameId = item.id
        WearSceneCache.invalidate(item.id)
        latestVram = WearLiveVramCache.get(item.id) ?: store.loadLastVram(item.id)
        latestColorFrame = if (item.core.equals("S1C33", ignoreCase = true)) WearLiveColorCache.get(item.id) else null
        lastPushedWatchFaceVram = null
        _activePrepared.value = prepared

        if (effectiveLiveMirror) {
            bridge?.stopSession()
            audioEngine?.reset()
            isLiveMirrorActive = true
            _liveMirrorActive.value = true
            val ok = startPhoneMirrorSession(ctx)
            if (ok) {
                when (_transportMode.value) {
                    WatchTransportMode.WIFI_DIRECT -> postStatus("Connected via Wi-Fi Direct")
                    WatchTransportMode.CLOUD_SYNC -> postStatus("Connected via Wi-Fi / Mobile Cloud")
                    else -> {}
                }
            } else {
                // Keep Live Mirror enabled (never permanently overwrite user's store.liveMirrorMode!)
                // so reopening or tapping once the phone is reachable immediately reconnects.
                postStatus("Phone unreachable — tap Menu to switch to Standalone")
            }
        } else {
            isLiveMirrorActive = false
            _liveMirrorActive.value = false
            stopPhoneMirrorSessionAsync(ctx)
            startLocalEmulation(ctx, prepared)
        }

        if (store.backgroundRunningEnabled) {
            WearBackgroundService.start(ctx)
        }

        // Do NOT manually call oldScene.recycle() here: Compose/HWUI RenderThread may still be
        // finishing a frame using oldScene's cached Bitmaps; ART GC reclaims them safely!
        latestVram?.let { dispatchVramToUiMainThread(it) }
        latestColorFrame?.let { dispatchColorToUiMainThread(it) }
        prepared
    }

    suspend fun stopAll(context: Context, keepService: Boolean = false) = sessionMutex.withLock {
        val ctx = context.applicationContext
        val store = WearSyncedStore(ctx)
        val prev = _activePrepared.value
        if (!isLiveMirrorActive && prev != null) {
            bridge?.exportStateBytes()?.let { store.saveLocalState(prev.item, it) }
        }
        bridge?.stopSession()
        audioEngine?.reset()
        if (isLiveMirrorActive) {
            stopPhoneMirrorSessionAsync(ctx)
        }
        isLiveMirrorActive = false
        _liveMirrorActive.value = false
        latestVram = null
        latestColorFrame = null
        _activePrepared.value = null
        if (!keepService) {
            WearBackgroundService.stop(ctx)
        }
    }

    private fun postStatus(msg: String) {
        mainHandler.post { statusUiHook?.invoke(msg) }
    }

    private fun startLocalEmulation(ctx: Context, prepared: WearPreparedGame) {
        val store = WearSyncedStore(ctx)
        val b = bridge ?: return
        val targetFps = if (prepared.item.core.equals("SPLB32", ignoreCase = true)) 18 else 26
        b.startSession(
            configJson = prepared.resolvedConfigJson,
            callbacks = object : EmulatorCallbacks {
                override fun onReady() {}
                override fun onVram(vram: ByteArray) {
                    if (isLiveMirrorActive) return
                    handleFrame(ctx, prepared.item.id, vram, fromMirror = false)
                }
                override fun onAudioBatch(packedEvents: ByteArray) {
                    if (!isLiveMirrorActive && activityForeground.get() && !ambientActive.get() && !store.audioMuted) {
                        audioEngine?.submitBatch(packedEvents)
                    }
                }
                override fun onAudioReset() {
                    audioEngine?.reset()
                }
                override fun onSvgElement(elementId: String, visible: Boolean) {
                    mainHandler.post { svgOutputUiHook?.invoke(elementId, visible) }
                }
                override fun onClockSyncResult(success: Boolean, message: String) {
                    postStatus(message)
                }
                override fun onError(message: String) {
                    postStatus(message)
                }
            },
            autoSyncClock = true,
            initialStateBytes = prepared.initialStateBytes,
            targetFps = targetFps
        )
    }

    private fun handleFrame(ctx: Context, gameId: String, vram: ByteArray, fromMirror: Boolean) {
        val copy = vram.copyOf()
        latestVram = copy
        WearLiveVramCache.put(gameId, copy)
        if (fromMirror) {
            WatchFaceLiveUpdater.notifyFreshVramArrived()
        }
        dispatchVramToUiMainThread(copy)

        // Drive Watch Face complication directly at maximum live FPS when Watch Face is visible!
        if (!activityForeground.get() && watchFaceActive.get() && screenInteractive.get()) {
            val prev = lastPushedWatchFaceVram
            if (prev == null || !prev.contentEquals(copy)) {
                lastPushedWatchFaceVram = copy
                lastWatchFacePushMs.set(SystemClock.uptimeMillis())
                BrickComplicationRefresher.requestLcdRefreshCoalesced(ctx)
            }
        }

        val now = SystemClock.uptimeMillis()
        if (now - lastVramDiskSaveMs.get() >= 2500L) {
            lastVramDiskSaveMs.set(now)
            scope.launch {
                WearSyncedStore(ctx).saveLastVram(gameId, copy)
            }
        }
    }

    fun handleIncomingMirrorVram(data: ByteArray) {
        val ctx = appContext ?: return
        if (!isLiveMirrorActive || data.isEmpty()) return
        val gameId = _activePrepared.value?.item?.id ?: WearSyncedStore(ctx).activeGameId ?: return
        handleFrame(ctx, gameId, data, fromMirror = true)
    }

    fun handleIncomingMirrorColor(frameBytes: ByteArray) {
        val ctx = appContext ?: return
        if (!isLiveMirrorActive || frameBytes.isEmpty()) return
        val gameId = _activePrepared.value?.item?.id ?: WearSyncedStore(ctx).activeGameId ?: return
        val copy = frameBytes.copyOf()
        latestColorFrame = copy
        WearLiveColorCache.put(gameId, copy)
        WatchFaceLiveUpdater.notifyFreshVramArrived()
        dispatchColorToUiMainThread(copy)
        if (!activityForeground.get() && watchFaceActive.get() && screenInteractive.get()) {
            BrickComplicationRefresher.requestLcdRefreshCoalesced(ctx)
        }
    }

    private fun handleIncomingMirrorAudio(data: ByteArray) {
        val ctx = appContext ?: return
        if (!isLiveMirrorActive || !activityForeground.get() || ambientActive.get() || data.isEmpty()) return
        if (WearSyncedStore(ctx).audioMuted) return
        val decoded = AudioEngine.WireCodec.decode(data)
        if (decoded.isNotEmpty()) {
            audioEngine?.submitBatch(decoded)
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        val ctx = appContext ?: return
        when (messageEvent.path) {
            WearSyncListenerService.PATH_PLAYABLE_CATALOG -> {
                if (messageEvent.data.isNotEmpty()) {
                    WearSyncedStore(ctx).saveRemoteCatalog(messageEvent.data.toString(Charsets.UTF_8))
                    WearSyncBus.notifyCatalogUpdated()
                }
            }
            WearSyncListenerService.PATH_LIVE_VRAM -> handleIncomingMirrorVram(messageEvent.data)
            WearSyncListenerService.PATH_LIVE_COLOR -> handleIncomingMirrorColor(messageEvent.data)
            WearSyncListenerService.PATH_LIVE_AUDIO -> handleIncomingMirrorAudio(messageEvent.data)
            WearSyncListenerService.PATH_LIVE_AUDIO_RESET -> audioEngine?.reset()
        }
    }

    fun pressButton(id: String) {
        if (isLiveMirrorActive) sendRemoteCommand("P:$id") else bridge?.pressButton(id)
    }

    fun releaseButton(id: String) {
        if (isLiveMirrorActive) sendRemoteCommand("R:$id") else bridge?.releaseButton(id)
    }

    fun pulseButton(id: String) {
        if (isLiveMirrorActive) {
            sendRemoteCommand("PULSE:$id")
        } else {
            scope.launch {
                bridge?.pressButton(id)
                delay(125L)
                bridge?.releaseButton(id)
            }
        }
    }

    fun burstButton(id: String) {
        if (isLiveMirrorActive) {
            sendRemoteCommand("BURST:$id")
        } else {
            scope.launch {
                repeat(3) {
                    bridge?.pressButton(id)
                    delay(65L)
                    bridge?.releaseButton(id)
                    delay(65L)
                }
            }
        }
    }

    fun comboButtons(ids: List<String>) {
        if (ids.isEmpty()) return
        if (isLiveMirrorActive) {
            sendRemoteCommand("COMBO:${ids.joinToString(",")}")
        } else {
            scope.launch {
                ids.forEach { bridge?.pressButton(it) }
                delay(165L)
                ids.forEach { bridge?.releaseButton(it) }
            }
        }
    }

    fun resetHandheld() {
        if (isLiveMirrorActive) {
            sendRemoteCommand("RESET")
        } else {
            bridge?.reset()
            audioEngine?.reset()
        }
    }

    fun syncClock() {
        if (isLiveMirrorActive) {
            sendRemoteCommand("CLOCK")
        } else {
            bridge?.syncClockToAndroidNow(force = true)
        }
    }

    fun sendRemoteCommand(cmd: String) {
        val ctx = appContext ?: return
        val net = networkClient
        if (net != null && net.isConnected() && net.sendInput(cmd)) {
            return
        }
        val nodeId = connectedPhoneNodeId
        val payload = cmd.toByteArray(Charsets.UTF_8)
        val client = Wearable.getMessageClient(ctx)
        if (nodeId != null) {
            client.sendMessage(nodeId, WearSyncListenerService.PATH_REMOTE_INPUT, payload)
                .addOnFailureListener {
                    // Cached phone node went stale or disconnected — re-discover & retry automatically!
                    connectedPhoneNodeId = null
                    scope.launch {
                        if (startPhoneMirrorSession(ctx)) {
                            val retryNet = networkClient
                            if (retryNet != null && retryNet.isConnected()) {
                                retryNet.sendInput(cmd)
                            } else {
                                connectedPhoneNodeId?.let { freshId ->
                                    runCatching {
                                        client.sendMessage(freshId, WearSyncListenerService.PATH_REMOTE_INPUT, payload).await()
                                    }
                                }
                            }
                        }
                    }
                }
        } else {
            scope.launch {
                if (startPhoneMirrorSession(ctx)) {
                    val retryNet = networkClient
                    if (retryNet != null && retryNet.isConnected()) {
                        retryNet.sendInput(cmd)
                    } else {
                        connectedPhoneNodeId?.let { freshId ->
                            runCatching {
                                client.sendMessage(freshId, WearSyncListenerService.PATH_REMOTE_INPUT, payload).await()
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun ensureMirrorSessionAlive(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        val net = networkClient
        if (net != null && net.isConnected()) {
            _transportMode.value = WatchTransportMode.WIFI_DIRECT
            return@withContext true
        }
        val existingId = connectedPhoneNodeId
        if (existingId != null) {
            val tag = if (_transportMode.value == WatchTransportMode.CLOUD_SYNC) "CLOUD" else "BT"
            val pingOk = runCatching {
                Wearable.getMessageClient(ctx)
                    .sendMessage(existingId, WearSyncListenerService.PATH_MIRROR_START, tag.toByteArray(Charsets.UTF_8))
                    .await()
                true
            }.getOrDefault(false)
            if (pingOk) return@withContext true
            connectedPhoneNodeId = null
        }
        startPhoneMirrorSession(ctx)
    }

    suspend fun sendMirrorSwitchGame(context: Context, gameId: String): Boolean = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        val ctx = context.applicationContext
        val net = networkClient
        if (net != null && net.isConnected() && net.sendInput("SWITCH:$gameId")) {
            return@withContext true
        }
        val phoneId = connectedPhoneNodeId ?: findReachablePhoneNode(ctx)?.id?.also { connectedPhoneNodeId = it }
            ?: return@withContext false
        runCatching {
            Wearable.getMessageClient(ctx)
                .sendMessage(phoneId, WearSyncListenerService.PATH_MIRROR_SWITCH_GAME, gameId.toByteArray(Charsets.UTF_8))
                .await()
            true
        }.getOrDefault(false)
    }

    suspend fun requestSyncFromPhone(context: Context): String = withContext(Dispatchers.IO) {
        ensureInitialized(context)
        val ctx = context.applicationContext
        val net = networkClient
        if (net != null && net.isConnected() && net.sendInput("SYNC_REQ")) {
            return@withContext "Pulling active ROM over Wi-Fi…"
        }
        val phone = findReachablePhoneNode(ctx) ?: return@withContext "No phone reachable (BT/Wi-Fi/Cloud)"
        val ok = runCatching {
            Wearable.getMessageClient(ctx)
                .sendMessage(phone.id, WearSyncListenerService.PATH_REQUEST_SYNC, ByteArray(0))
                .await()
            true
        }.getOrDefault(false)
        if (ok) "Pulling active ROM from phone…" else "Could not reach phone"
    }

    suspend fun findReachablePhoneNode(ctx: Context): com.google.android.gms.wearable.Node? {
        val connected = runCatching { Wearable.getNodeClient(ctx).connectedNodes.await() }
            .getOrDefault(emptyList())
        val capNodes = runCatching {
            Wearable.getCapabilityClient(ctx)
                .getCapability("brickemupy_phone_companion", CapabilityClient.FILTER_REACHABLE)
                .await()
                .nodes
        }.getOrDefault(emptySet())
        val all = (connected + capNodes).distinctBy { it.id }
        return all.firstOrNull { it.isNearby } ?: all.firstOrNull()
    }

    suspend fun startPhoneMirrorSession(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        networkClient?.disconnect(notify = false)
        val phone = findReachablePhoneNode(ctx)
        val store = WearSyncedStore(ctx)

        if (phone != null && phone.isNearby) {
            connectedPhoneNodeId = phone.id
            val ok = runCatching {
                Wearable.getMessageClient(ctx)
                    .sendMessage(phone.id, WearSyncListenerService.PATH_MIRROR_START, "BT".toByteArray(Charsets.UTF_8))
                    .await()
                true
            }.getOrDefault(false)
            if (ok) {
                _transportMode.value = WatchTransportMode.BLUETOOTH
                return@withContext true
            }
        }

        val candidates = listOfNotNull(store.lastPhoneNetworkHost)
        if (networkClient?.connectAuto(candidates) == true) {
            connectedPhoneNodeId = null
            _transportMode.value = WatchTransportMode.WIFI_DIRECT
            return@withContext true
        }

        if (phone != null) {
            connectedPhoneNodeId = phone.id
            val ok = runCatching {
                Wearable.getMessageClient(ctx)
                    .sendMessage(phone.id, WearSyncListenerService.PATH_MIRROR_START, "CLOUD".toByteArray(Charsets.UTF_8))
                    .await()
                true
            }.getOrDefault(false)
            if (ok) {
                _transportMode.value = WatchTransportMode.CLOUD_SYNC
                return@withContext true
            }
        }

        _transportMode.value = WatchTransportMode.LOCAL
        false
    }

    fun stopPhoneMirrorSessionAsync(ctx: Context) {
        networkClient?.disconnect(notify = false)
        val nodeId = connectedPhoneNodeId
        if (nodeId != null) {
            runCatching {
                Wearable.getMessageClient(ctx)
                    .sendMessage(nodeId, WearSyncListenerService.PATH_MIRROR_STOP, ByteArray(0))
            }
        }
        connectedPhoneNodeId = null
        _transportMode.value = WatchTransportMode.LOCAL
    }

    private fun persistQuickSnapshot(ctx: Context) {
        val current = _activePrepared.value ?: return
        val vram = latestVram
        val store = WearSyncedStore(ctx)
        scope.launch {
            if (vram != null) {
                store.saveLastVram(current.item.id, vram)
            }
            if (!isLiveMirrorActive) {
                bridge?.exportStateBytes()?.let { store.saveLocalState(current.item, it) }
            }
            BrickComplicationRefresher.requestLcdRefresh(ctx)
        }
    }
}

/**
 * Persistent Wear OS Foreground Service that keeps [WearRuntimeManager] alive in the background so:
 *  - Reopening the Wear OS app is instantaneous (< 20 ms, zero reconnect or SVG reload delay)
 *  - The Watch Face updates live at full speed (~20 FPS) while the watch screen is awake
 *  - Automatically sleeps when the screen turns off to preserve watch battery life
 */
class WearBackgroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "brickemupy_wear_bg"
        private const val NOTIFICATION_ID = 4301
        const val ACTION_START = "com.brickemupy.wear.ACTION_BG_START"
        const val ACTION_STOP = "com.brickemupy.wear.ACTION_BG_STOP"

        @Volatile
        private var running = false

        fun isRunning(): Boolean = running

        fun start(context: Context) {
            val ctx = context.applicationContext
            if (!WearSyncedStore(ctx).backgroundRunningEnabled) return
            val intent = Intent(ctx, WearBackgroundService::class.java).apply { action = ACTION_START }
            runCatching { ContextCompat.startForegroundService(ctx, intent) }
        }

        fun stop(context: Context) {
            val ctx = context.applicationContext
            val intent = Intent(ctx, WearBackgroundService::class.java).apply { action = ACTION_STOP }
            runCatching { ctx.startService(intent) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var screenReceiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> WearRuntimeManager.onScreenInteractiveChanged(applicationContext, true)
                Intent.ACTION_SCREEN_OFF -> WearRuntimeManager.onScreenInteractiveChanged(applicationContext, false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        WearRuntimeManager.ensureInitialized(applicationContext)
        createChannel()
        startForegroundCompat()
        if (!screenReceiverRegistered) {
            screenReceiverRegistered = true
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
                ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        scope.launch {
            WearRuntimeManager.ensureActiveGameWarm(applicationContext)
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        if (screenReceiverRegistered) {
            screenReceiverRegistered = false
            runCatching { unregisterReceiver(screenReceiver) }
        }
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Emugotchi Watch Background",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Keeps Wear OS emulator & live Watch Face warm for instant reopen and high FPS"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun startForegroundCompat() {
        val openPi = PendingIntent.getActivity(
            this,
            301,
            Intent(this, WearMainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this,
            302,
            Intent(this, WearBackgroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val title = WearRuntimeManager.currentGame()?.displayName ?: "Emugotchi Watch"
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText("Running in background for instant reopen & live Watch Face")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        }
    }
}

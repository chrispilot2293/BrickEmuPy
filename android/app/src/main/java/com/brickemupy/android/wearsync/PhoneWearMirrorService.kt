package com.brickemupy.android.wearsync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.brickemupy.android.MainActivity
import com.brickemupy.android.R
import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.data.SettingsStore
import com.brickemupy.android.emulation.EmulatorBridge
import com.brickemupy.android.emulation.EmulatorCallbacks
import com.brickemupy.android.emulation.TamaColorCallbacks
import com.brickemupy.android.emulation.TamaColorSession
import com.brickemupy.android.widget.BrickWidgetLiveService
import com.brickemupy.android.widget.BrickWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Lightweight Phone Foreground Service that runs the active handheld natively on the phone's fast
 * CPU when the user opens BrickEmuPy on their Wear OS watch while the phone app is closed/in-pocket,
 * streaming 256-byte live VRAM frames (or 128x128 RGB Color JPEG frames), live Watch Speaker audio,
 * and accepting instant remote button presses, device switches, and simultaneous button combos.
 */
class PhoneWearMirrorService : Service() {

    companion object {
        const val ACTION_START_MIRROR = "com.brickemupy.android.wearsync.START_MIRROR"
        const val ACTION_SWITCH_GAME = "com.brickemupy.android.wearsync.SWITCH_GAME"
        const val ACTION_STOP_MIRROR = "com.brickemupy.android.wearsync.STOP_MIRROR"
        const val EXTRA_NODE_ID = "extra_node_id"
        const val EXTRA_GAME_ID = "extra_game_id"

        private const val CHANNEL_ID = "brickemupy_wear_mirror"
        private const val NOTIFICATION_ID = 4202

        @Volatile
        var isServiceRunning: Boolean = false
            private set

        fun startForWatch(context: Context, nodeId: String) {
            val intent = Intent(context.applicationContext, PhoneWearMirrorService::class.java).apply {
                action = ACTION_START_MIRROR
                putExtra(EXTRA_NODE_ID, nodeId)
            }
            runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }

        fun switchGameForWatch(context: Context, gameId: String, nodeId: String) {
            val intent = Intent(context.applicationContext, PhoneWearMirrorService::class.java).apply {
                action = ACTION_SWITCH_GAME
                putExtra(EXTRA_GAME_ID, gameId)
                putExtra(EXTRA_NODE_ID, nodeId)
            }
            runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }

        fun stopMirror(context: Context) {
            val intent = Intent(context.applicationContext, PhoneWearMirrorService::class.java).apply {
                action = ACTION_STOP_MIRROR
            }
            runCatching { context.applicationContext.startService(intent) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mirrorMutex = Mutex()
    private lateinit var bridge: EmulatorBridge
    private val colorSession = TamaColorSession()
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var activeGameId: String? = null
    @Volatile
    private var activeIsColor: Boolean = false
    @Volatile
    private var activeGameTitle: String = "Handheld"
    @Volatile
    private var latestVram: ByteArray? = null

    private fun pressActive(btn: String) {
        if (activeIsColor) colorSession.pressButton(btn) else bridge.pressButton(btn)
    }

    private fun releaseActive(btn: String) {
        if (activeIsColor) colorSession.releaseButton(btn) else bridge.releaseButton(btn)
    }

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        NetworkMirrorServer.start(applicationContext)
        bridge = EmulatorBridge(applicationContext)
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BrickEmuPy:WearMirror")?.apply {
            setReferenceCounted(false)
            runCatching { acquire(30 * 60 * 1000L) }
        }
        createChannel()
        startForegroundCompat()

        PhoneWearMirrorHub.registerBackgroundInputHandler { cmd ->
            runCatching {
                if (wakeLock?.isHeld == false) wakeLock?.acquire(30 * 60 * 1000L)
            }
            when {
                cmd.startsWith("P:") -> pressActive(cmd.removePrefix("P:"))
                cmd.startsWith("R:") -> releaseActive(cmd.removePrefix("R:"))
                cmd.startsWith("PULSE:") -> {
                    val btn = cmd.removePrefix("PULSE:")
                    scope.launch {
                        pressActive(btn)
                        delay(130L)
                        releaseActive(btn)
                    }
                }
                cmd.startsWith("BURST:") -> {
                    val btn = cmd.removePrefix("BURST:")
                    scope.launch {
                        repeat(3) {
                            pressActive(btn)
                            delay(65L)
                            releaseActive(btn)
                            delay(65L)
                        }
                    }
                }
                cmd.startsWith("COMBO:") -> {
                    val btns = cmd.removePrefix("COMBO:").split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    if (btns.isNotEmpty()) {
                        scope.launch {
                            btns.forEach { pressActive(it) }
                            delay(165L)
                            btns.forEach { releaseActive(it) }
                        }
                    }
                }
                cmd == "RESET" -> {
                    if (activeIsColor) colorSession.reset() else bridge.reset()
                    PhoneWearMirrorHub.broadcastAudioReset(applicationContext)
                }
                cmd == "CLOCK" -> {
                    if (activeIsColor) colorSession.syncClockNow(notify = false)
                    else bridge.syncClockToAndroidNow(force = true)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        when (intent?.action) {
            ACTION_STOP_MIRROR -> {
                persistAndStop()
                return START_NOT_STICKY
            }
            ACTION_START_MIRROR, ACTION_SWITCH_GAME -> {
                val nodeId = intent.getStringExtra(EXTRA_NODE_ID)
                val requestedGameId = if (intent.action == ACTION_SWITCH_GAME) {
                    intent.getStringExtra(EXTRA_GAME_ID)
                } else null
                if (!nodeId.isNullOrBlank()) {
                    PhoneWearMirrorHub.addMirrorWatch(nodeId)
                }
                if (PhoneWearMirrorHub.isMainAppForeground()) {
                    // MainActivity is already running & mirroring live VRAM + watch audio; avoid duplicate emulator!
                    persistAndStop()
                    return START_NOT_STICKY
                }
                BrickWidgetLiveService.setWearMirrorActive(applicationContext, true)
                scope.launch {
                    ensureRunningAndSyncBundle(nodeId, requestedGameId)
                }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun ensureRunningAndSyncBundle(targetNodeId: String?, requestedGameId: String? = null) =
        mirrorMutex.withLock {
            val settingsStore = SettingsStore(applicationContext)
            if (!requestedGameId.isNullOrBlank()) {
                runCatching { settingsStore.setLastGameId(requestedGameId) }
            }
            val prefs = runCatching { settingsStore.stateFlow.first() }.getOrNull() ?: return@withLock
            val repo = GameRepository(applicationContext)
            val catalog = repo.loadCatalog(prefs)
            val targetId = requestedGameId ?: prefs.lastGameId
            val entry = catalog.firstOrNull { it.id == targetId && it.isPlayable }
                ?: catalog.firstOrNull { it.id == prefs.lastGameId && it.isPlayable }
                ?: catalog.firstOrNull { it.isPlayable }
                ?: return@withLock

            val alreadyRunning = activeGameId == entry.id
            if (!alreadyRunning) {
                // Save and completely kill any previously running ROM before starting the new one!
                persistCurrentState()
                PhoneWearMirrorHub.broadcastAudioReset(applicationContext)
                PhoneWearMirrorHub.clearLastKnownVram()
                runCatching { colorSession.stop() }
                runCatching { bridge.stopSession() }
                activeGameId = null
                activeIsColor = false
                latestVram = null

                val prepared = runCatching { repo.prepareSession(entry, prefs) }.getOrNull() ?: return@withLock
                prepared.svgScene.recycle() // Service only needs CPU + VRAM/Color + audio bytes!
                activeGameId = entry.id
                activeIsColor = entry.isColorTama
                activeGameTitle = entry.displayName
                updateNotification()

                val savedState = repo.loadStateBytes(entry.id)
                if (entry.isColorTama) {
                    val devKey = prepared.colorDeviceKey ?: "idl"
                    val romPath = prepared.resolvedRomPath ?: return@withLock
                    val savPath = prepared.colorSavePath ?: ""
                    var lastEncMs = 0L
                    colorSession.start(
                        deviceKey = devKey,
                        romPath = romPath,
                        savPath = savPath,
                        initialStateBytes = savedState,
                        autoSync = prefs.autoSyncClock,
                        initialStayAwake = prefs.keepColorDisplayAwake,
                        cb = object : TamaColorCallbacks {
                            override fun onFrame(pixelsArgb: IntArray, width: Int, height: Int) {
                                PhoneWearMirrorHub.notifyColorFrameForObservers(entry.id, pixelsArgb, width, height)
                                val now = android.os.SystemClock.uptimeMillis()
                                if (now - lastEncMs >= 85L && PhoneWearMirrorHub.hasAnyWearConsumers()) {
                                    lastEncMs = now
                                    val jpg = TamaColorSession.encodeFrameJpeg(pixelsArgb, quality = 70, width = width, height = height)
                                    PhoneWearMirrorHub.broadcastColorFrame(applicationContext, jpg, gameId = entry.id)
                                }
                            }
                            override fun onAudioBatch(packedEvents: ByteArray) {
                                PhoneWearMirrorHub.broadcastAudio(applicationContext, packedEvents)
                            }
                            override fun onAudioReset() {
                                PhoneWearMirrorHub.broadcastAudioReset(applicationContext)
                            }
                            override fun onClockSyncResult(success: Boolean, message: String) {}
                            override fun onError(message: String) {}
                        }
                    )
                } else {
                    bridge.startSession(
                        configJson = prepared.resolvedConfigJson,
                        callbacks = object : EmulatorCallbacks {
                            override fun onReady() {}
                            override fun onVram(vram: ByteArray) {
                                latestVram = vram
                                PhoneWearMirrorHub.broadcastVram(applicationContext, vram, gameId = entry.id)
                            }
                            override fun onAudioBatch(packedEvents: ByteArray) {
                                // Stream audio exclusively to the watch speaker — keep pocket phone silent!
                                PhoneWearMirrorHub.broadcastAudio(applicationContext, packedEvents)
                            }
                            override fun onAudioReset() {
                                PhoneWearMirrorHub.broadcastAudioReset(applicationContext)
                            }
                            override fun onSvgElement(elementId: String, visible: Boolean) {}
                            override fun onClockSyncResult(success: Boolean, message: String) {}
                            override fun onError(message: String) {}
                        },
                        autoSyncClock = prefs.autoSyncClock,
                        initialStateBytes = savedState,
                        targetFps = 20
                    )
                }
            }

            // Push matching SVG/manifest bundle + full playable phone catalog, then send fresh VRAM
            runCatching {
                val syncMgr = WearSyncManager(applicationContext)
                val state = if (activeIsColor) colorSession.exportStateBytes() else bridge.exportStateBytes()
                syncMgr.syncGameToWatches(
                    entry = entry,
                    prefs = prefs,
                    repo = repo,
                    liveStateBytes = state,
                    targetNodeId = targetNodeId
                )
                syncMgr.pushPlayableCatalog(catalog.filter { it.isPlayable }, targetNodeId = targetNodeId)
            }
            latestVram?.let { PhoneWearMirrorHub.broadcastVram(applicationContext, it, force = true, gameId = activeGameId) }
        }

    private fun persistCurrentState() {
        val id = activeGameId ?: return
        val repo = GameRepository(applicationContext)
        runCatching {
            val st = if (activeIsColor) colorSession.exportStateBytes() else bridge.exportStateBytes()
            st?.let { repo.saveStateBytes(id, it) }
            latestVram?.let { repo.saveVramSnapshot(id, it) }
        }
    }

    private fun persistAndStop() {
        isServiceRunning = false
        PhoneWearMirrorHub.registerBackgroundInputHandler(null)
        PhoneWearMirrorHub.broadcastAudioReset(applicationContext)
        persistCurrentState()
        runCatching { colorSession.stop() }
        runCatching { bridge.stopSession() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        activeGameId = null
        activeIsColor = false
        BrickWidgetLiveService.setWearMirrorActive(applicationContext, false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isServiceRunning = false
        PhoneWearMirrorHub.registerBackgroundInputHandler(null)
        persistCurrentState()
        runCatching { colorSession.stop() }
        runCatching { bridge.stopSession() }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        BrickWidgetLiveService.setWearMirrorActive(applicationContext, false)
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Wear OS Live Mirror",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Streams live handheld display, watch audio, and remote controls to your Wear OS watch"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openPi = PendingIntent.getActivity(
            this,
            201,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this,
            202,
            Intent(this, PhoneWearMirrorService::class.java).apply { action = ACTION_STOP_MIRROR },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Wear OS Live Mirror: $activeGameTitle")
            .setContentText("Streaming real-time LCD display & audio to watch speaker")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPi)
            .addAction(0, "Stop Mirror", stopPi)
            .build()
    }

    private fun startForegroundCompat() {
        val notif = buildNotification()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification())
    }
}

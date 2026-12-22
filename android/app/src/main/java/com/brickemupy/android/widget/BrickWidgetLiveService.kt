package com.brickemupy.android.widget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.brickemupy.android.MainActivity
import com.brickemupy.android.R
import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.data.SettingsStore
import com.brickemupy.android.emulation.AudioEngine
import com.brickemupy.android.emulation.EmulatorBridge
import com.brickemupy.android.emulation.EmulatorCallbacks
import com.brickemupy.android.model.LcdStyleConfig
import com.brickemupy.android.renderer.BrickSvgScene
import com.brickemupy.android.wearsync.PhoneWearMirrorHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Foreground Service keeping placed BrickEmuPy Home Screen Widgets running in real time with
 * live LCD updates and live 44.1 kHz piezo audio. Automatically yields the Python GIL when
 * MainActivity is foreground or PhoneWearMirrorService is actively streaming to Wear OS (mirroring
 * those live VRAM frames straight into matching widgets!) so only ONE Python CPU thread ever runs.
 */
class BrickWidgetLiveService : Service() {

    companion object {
        const val ACTION_START_OR_SYNC = "com.brickemupy.android.widget.LIVE_START_OR_SYNC"
        const val ACTION_BUTTON_PRESS = "com.brickemupy.android.widget.LIVE_BUTTON_PRESS"
        const val ACTION_TOGGLE_MUTE = "com.brickemupy.android.widget.LIVE_TOGGLE_MUTE"
        const val ACTION_WIDGET_RESIZED = "com.brickemupy.android.widget.LIVE_WIDGET_RESIZED"
        const val ACTION_WIDGET_DELETED = "com.brickemupy.android.widget.LIVE_WIDGET_DELETED"
        const val ACTION_PAUSE_FOR_MAIN_APP = "com.brickemupy.android.widget.LIVE_PAUSE_FOR_APP"
        const val ACTION_RESUME_AFTER_MAIN_APP = "com.brickemupy.android.widget.LIVE_RESUME_AFTER_APP"
        const val ACTION_WEAR_MIRROR_STATE = "com.brickemupy.android.widget.LIVE_WEAR_MIRROR_STATE"
        const val EXTRA_MIRROR_ACTIVE = "extra_mirror_active"
        const val ACTION_STOP_SERVICE = "com.brickemupy.android.widget.LIVE_STOP"

        private const val CHANNEL_ID = "brickemupy_live_widget"
        private const val NOTIFICATION_ID = 4201
        // 155 ms (~6.5 FPS) cap + VRAM change deduplication prevents Android AppWidgetService Binder throttling
        private const val MIN_FRAME_PUSH_INTERVAL_MS = 155L

        @Volatile
        private var mainAppForeground: Boolean = false
        @Volatile
        private var wearMirrorActive: Boolean = false

        fun startOrSync(context: Context, appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID) {
            if (!hasAnyWidgets(context)) return
            val intent = Intent(context, BrickWidgetLiveService::class.java).apply {
                action = ACTION_START_OR_SYNC
                if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    putExtra(BrickWidgetProvider.EXTRA_WIDGET_ID, appWidgetId)
                }
            }
            launchService(context, intent)
        }

        fun sendButtonPress(context: Context, appWidgetId: Int, buttonId: String) {
            val intent = Intent(context, BrickWidgetLiveService::class.java).apply {
                action = ACTION_BUTTON_PRESS
                putExtra(BrickWidgetProvider.EXTRA_WIDGET_ID, appWidgetId)
                putExtra(BrickWidgetProvider.EXTRA_BUTTON_ID, buttonId)
            }
            launchService(context, intent)
        }

        fun toggleMute(context: Context, appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID) {
            val intent = Intent(context, BrickWidgetLiveService::class.java).apply {
                action = ACTION_TOGGLE_MUTE
                putExtra(BrickWidgetProvider.EXTRA_WIDGET_ID, appWidgetId)
            }
            launchService(context, intent)
        }

        fun notifyWidgetResized(context: Context, appWidgetId: Int) {
            if (!hasAnyWidgets(context)) return
            val intent = Intent(context, BrickWidgetLiveService::class.java).apply {
                action = ACTION_WIDGET_RESIZED
                putExtra(BrickWidgetProvider.EXTRA_WIDGET_ID, appWidgetId)
            }
            launchService(context, intent)
        }

        fun notifyWidgetDeleted(context: Context, appWidgetId: Int) {
            val intent = Intent(context, BrickWidgetLiveService::class.java).apply {
                action = ACTION_WIDGET_DELETED
                putExtra(BrickWidgetProvider.EXTRA_WIDGET_ID, appWidgetId)
            }
            runCatching { context.startService(intent) }
        }

        fun pauseForMainApp(context: Context) {
            mainAppForeground = true
            if (!hasAnyWidgets(context)) return
            val intent = Intent(context, BrickWidgetLiveService::class.java).apply {
                action = ACTION_PAUSE_FOR_MAIN_APP
            }
            runCatching { context.startService(intent) }
        }

        fun resumeAfterMainApp(context: Context) {
            mainAppForeground = false
            if (!hasAnyWidgets(context)) return
            val intent = Intent(context, BrickWidgetLiveService::class.java).apply {
                action = ACTION_RESUME_AFTER_MAIN_APP
            }
            launchService(context, intent)
        }

        fun setWearMirrorActive(context: Context, active: Boolean) {
            wearMirrorActive = active
            if (!hasAnyWidgets(context)) return
            val intent = Intent(context, BrickWidgetLiveService::class.java).apply {
                action = ACTION_WEAR_MIRROR_STATE
                putExtra(EXTRA_MIRROR_ACTIVE, active)
            }
            if (active) {
                runCatching { context.startService(intent) }
            } else {
                launchService(context, intent)
            }
        }

        fun hasAnyWidgets(context: Context): Boolean {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, BrickWidgetProvider::class.java))
            return ids.isNotEmpty()
        }

        private fun launchService(context: Context, intent: Intent) {
            runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
            }
        }
    }

    private class WidgetRuntime(
        val appWidgetId: Int,
        val gameId: String,
        val gameTitle: String,
        val config: BrickWidgetConfig,
        val scene: BrickSvgScene,
        val bridge: EmulatorBridge,
        val audioEngine: AudioEngine,
        var lcdStyle: LcdStyleConfig,
        @Volatile var bmpW: Int,
        @Volatile var bmpH: Int,
        @Volatile var soundEnabled: Boolean,
        val lastPushMs: AtomicLong = AtomicLong(0L),
        val renderInFlight: AtomicBoolean = AtomicBoolean(false),
        @Volatile var lastVram: ByteArray? = null,
        @Volatile var lastPushedVram: ByteArray? = null
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtimes = ConcurrentHashMap<Int, WidgetRuntime>()
    private val screenOn = AtomicBoolean(true)
    @Volatile
    private var globalMuted: Boolean = false
    private var wakeLock: PowerManager.WakeLock? = null

    private fun shouldEmulateLocally(): Boolean =
        screenOn.get() && !mainAppForeground && !wearMirrorActive

    private fun updateWakeLock() {
        val shouldHold = shouldEmulateLocally() && runtimes.isNotEmpty()
        runCatching {
            val wl = wakeLock ?: return
            if (shouldHold) {
                if (!wl.isHeld) wl.acquire(30 * 60 * 1000L) // 30-min safety timeout, renewed on interactions
            } else {
                if (wl.isHeld) wl.release()
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn.set(false)
                    pauseAllRuntimes(persist = true)
                    updateWakeLock()
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    screenOn.set(true)
                    if (shouldEmulateLocally()) {
                        resumeAllRuntimes(reloadFromDisk = false)
                        updateWakeLock()
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        screenOn.set(pm?.isInteractive ?: true)
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BrickEmuPy:LiveWidget")?.apply {
            setReferenceCounted(false)
        }
        createNotificationChannel()
        startForegroundCompat()

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)

        // When Wear OS Live Mirror is running, mirror its live VRAM straight into matching widgets
        // so widgets stay updated in real time without running a competing Python thread!
        PhoneWearMirrorHub.registerVramMirrorObserver { gameId, vram ->
            if (!screenOn.get() || mainAppForeground) return@registerVramMirrorObserver
            for (rt in runtimes.values) {
                if (rt.gameId == gameId) {
                    pushFrameIfChanged(rt, vram)
                }
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Keep placed home screen widgets alive even when the user swipes BrickEmuPy from Recents
        if (hasAnyWidgets(applicationContext)) {
            startOrSync(applicationContext)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        val action = intent?.action ?: ACTION_START_OR_SYNC
        val targetId = intent?.getIntExtra(
            BrickWidgetProvider.EXTRA_WIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        when (action) {
            ACTION_STOP_SERVICE -> {
                stopAllRuntimes(persist = true)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_PAUSE_FOR_MAIN_APP -> {
                pauseAllRuntimes(persist = true)
            }

            ACTION_WEAR_MIRROR_STATE -> {
                val active = intent?.getBooleanExtra(EXTRA_MIRROR_ACTIVE, false) ?: false
                wearMirrorActive = active
                if (active) {
                    pauseAllRuntimes(persist = true)
                } else if (shouldEmulateLocally()) {
                    scope.launch {
                        syncActiveWidgets(forceRebuildId = AppWidgetManager.INVALID_APPWIDGET_ID)
                        if (shouldEmulateLocally()) {
                            resumeAllRuntimes(reloadFromDisk = true)
                        }
                    }
                }
            }

            ACTION_RESUME_AFTER_MAIN_APP -> {
                scope.launch {
                    syncActiveWidgets(forceRebuildId = AppWidgetManager.INVALID_APPWIDGET_ID)
                    if (shouldEmulateLocally()) {
                        resumeAllRuntimes(reloadFromDisk = true)
                    }
                }
            }

            ACTION_WIDGET_DELETED -> {
                if (targetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    stopRuntime(targetId, persist = false)
                }
                if (!hasAnyWidgets(this)) {
                    stopAllRuntimes(persist = false)
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }

            ACTION_WIDGET_RESIZED -> {
                scope.launch {
                    syncActiveWidgets(forceRebuildId = targetId)
                }
            }

            ACTION_TOGGLE_MUTE -> {
                if (targetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    val rt = runtimes[targetId]
                    val nextSound = !(rt?.soundEnabled ?: (WidgetPreferences.load(this, targetId)?.soundEnabled ?: true))
                    WidgetPreferences.setSoundEnabled(this, targetId, nextSound)
                    rt?.let {
                        it.soundEnabled = nextSound
                        it.audioEngine.setMuted(globalMuted || !nextSound)
                    }
                    scope.launch {
                        val mgr = AppWidgetManager.getInstance(applicationContext)
                        BrickWidgetProvider.pushFullWidgetLayout(
                            context = applicationContext,
                            appWidgetManager = mgr,
                            appWidgetId = targetId,
                            scene = rt?.scene,
                            vram = rt?.lastVram
                        )
                    }
                } else {
                    globalMuted = !globalMuted
                    runtimes.values.forEach { rt ->
                        rt.audioEngine.setMuted(globalMuted || !rt.soundEnabled)
                    }
                }
                updateNotification()
            }

            ACTION_BUTTON_PRESS -> {
                val btnId = intent?.getStringExtra(BrickWidgetProvider.EXTRA_BUTTON_ID)
                if (targetId != AppWidgetManager.INVALID_APPWIDGET_ID && !btnId.isNullOrBlank()) {
                    scope.launch {
                        if (wearMirrorActive && PhoneWearMirrorHub.dispatchRemoteInput("PULSE:$btnId")) {
                            return@launch
                        }
                        ensureWidgetStarted(targetId)
                        val rt = runtimes[targetId] ?: return@launch
                        if (!screenOn.get()) screenOn.set(true)
                        rt.bridge.resume()
                        rt.audioEngine.setMuted(globalMuted || !rt.soundEnabled)
                        updateWakeLock()
                        rt.bridge.pressButton(btnId)
                        delay(135L)
                        rt.bridge.releaseButton(btnId)
                    }
                }
            }

            ACTION_START_OR_SYNC -> {
                scope.launch {
                    syncActiveWidgets(forceRebuildId = targetId)
                }
            }
        }
        return START_STICKY
    }

    private suspend fun syncActiveWidgets(forceRebuildId: Int) {
        val mgr = AppWidgetManager.getInstance(applicationContext)
        val ids = mgr.getAppWidgetIds(ComponentName(applicationContext, BrickWidgetProvider::class.java))
        if (ids.isEmpty()) {
            stopAllRuntimes(persist = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val validSet = ids.toSet()
        for (existingId in runtimes.keys.toList()) {
            if (existingId !in validSet) {
                stopRuntime(existingId, persist = true)
            }
        }
        for (id in ids) {
            if (id == forceRebuildId) {
                stopRuntime(id, persist = true)
            }
            ensureWidgetStarted(id)
        }
        updateNotification()
    }

    private suspend fun ensureWidgetStarted(appWidgetId: Int) {
        val existing = runtimes[appWidgetId]
        val cfg = WidgetPreferences.load(applicationContext, appWidgetId)
        val settingsStore = SettingsStore(applicationContext)
        val prefs = runCatching { settingsStore.stateFlow.first() }.getOrNull() ?: return
        val repo = GameRepository(applicationContext)
        val catalog = runCatching { repo.loadCatalog(prefs) }.getOrDefault(emptyList())

        val targetGame = catalog.firstOrNull { it.id == cfg?.gameId && it.isPlayable }
            ?: catalog.firstOrNull { it.id == prefs.lastGameId && it.isPlayable }
            ?: catalog.firstOrNull { it.isPlayable }
            ?: return

        val effectiveCfg = cfg ?: BrickWidgetConfig(
            appWidgetId = appWidgetId,
            gameId = targetGame.id,
            gameTitle = targetGame.displayName
        )

        val mgr = AppWidgetManager.getInstance(applicationContext)
        val sizeVariantCount = if (effectiveCfg.framelessSvgButtons) {
            BrickWidgetProvider.resolveWidgetSizes(mgr, appWidgetId).size.coerceAtLeast(1)
        } else {
            1
        }

        if (existing != null &&
            existing.gameId == targetGame.id &&
            existing.config == effectiveCfg
        ) {
            existing.lcdStyle = prefs.lcdStyle
            val (bw, bh) = BrickWidgetProvider.computeAspectPreservingBitmapSize(
                existing.scene,
                effectiveCfg.fullScreenLcd && !effectiveCfg.framelessSvgButtons,
                sizeVariantCount
            )
            existing.bmpW = bw
            existing.bmpH = bh
            BrickWidgetProvider.pushFullWidgetLayout(
                context = applicationContext,
                appWidgetManager = mgr,
                appWidgetId = appWidgetId,
                scene = existing.scene,
                vram = existing.lastVram
            )
            updateWakeLock()
            return
        }

        if (existing != null) {
            stopRuntime(appWidgetId, persist = true)
        }

        val prepared = runCatching { repo.prepareSession(targetGame, prefs) }.getOrNull() ?: return
        val (bw, bh) = BrickWidgetProvider.computeAspectPreservingBitmapSize(
            prepared.svgScene,
            effectiveCfg.fullScreenLcd && !effectiveCfg.framelessSvgButtons,
            sizeVariantCount
        )
        val savedState = repo.loadStateBytes(targetGame.id)
        val initialVram = repo.loadVramSnapshot(targetGame.id)

        val audio = AudioEngine().apply {
            setVolume(prefs.audioVolume)
            setMuted(globalMuted || !effectiveCfg.soundEnabled || prefs.audioMuted || mainAppForeground || !screenOn.get())
            start()
        }
        val bridge = EmulatorBridge(applicationContext)

        val runtime = WidgetRuntime(
            appWidgetId = appWidgetId,
            gameId = targetGame.id,
            gameTitle = targetGame.displayName,
            config = effectiveCfg,
            scene = prepared.svgScene,
            bridge = bridge,
            audioEngine = audio,
            lcdStyle = prefs.lcdStyle,
            bmpW = bw,
            bmpH = bh,
            soundEnabled = effectiveCfg.soundEnabled,
            lastVram = initialVram
        )
        runtimes[appWidgetId] = runtime
        updateWakeLock()

        // Push full layout (controls / SVG hitboxes + initial frame) once
        BrickWidgetProvider.pushFullWidgetLayout(
            context = applicationContext,
            appWidgetManager = mgr,
            appWidgetId = appWidgetId,
            scene = prepared.svgScene,
            vram = initialVram
        )

        // Start real-time live emulation at 10 FPS (deduplicated Binder IPC, full real-time clock & audio!)
        bridge.startSession(
            configJson = prepared.resolvedConfigJson,
            callbacks = object : EmulatorCallbacks {
                override fun onReady() {
                    if (!shouldEmulateLocally()) {
                        bridge.pause()
                    }
                }

                override fun onVram(vram: ByteArray) {
                    if (!shouldEmulateLocally()) {
                        runtime.lastVram = vram
                        return
                    }
                    pushFrameIfChanged(runtime, vram)
                }

                override fun onAudioBatch(packedEvents: ByteArray) {
                    if (shouldEmulateLocally() && !globalMuted && runtime.soundEnabled) {
                        runtime.audioEngine.submitBatch(packedEvents)
                    }
                }

                override fun onAudioReset() {
                    runtime.audioEngine.reset()
                }

                override fun onSvgElement(elementId: String, visible: Boolean) {}
                override fun onClockSyncResult(success: Boolean, message: String) {}
                override fun onError(message: String) {}
            },
            autoSyncClock = prefs.autoSyncClock,
            initialStateBytes = savedState,
            targetFps = 10
        )
    }

    private fun pushFrameIfChanged(runtime: WidgetRuntime, vram: ByteArray) {
        runtime.lastVram = vram
        val prevPushed = runtime.lastPushedVram
        if (prevPushed != null && prevPushed.contentEquals(vram)) return
        val now = SystemClock.uptimeMillis()
        val prevMs = runtime.lastPushMs.get()
        if (now - prevMs < MIN_FRAME_PUSH_INTERVAL_MS) return
        if (!runtime.renderInFlight.compareAndSet(false, true)) return
        runtime.lastPushMs.set(now)
        val vramCopy = vram.copyOf()
        runtime.lastPushedVram = vramCopy

        scope.launch(Dispatchers.Default) {
            try {
                val bmp = runtime.scene.renderCompositeBitmap(
                    outWidth = runtime.bmpW,
                    outHeight = runtime.bmpH,
                    vram = vramCopy,
                    style = runtime.lcdStyle,
                    fullScreenLcd = runtime.config.fullScreenLcd && !runtime.config.framelessSvgButtons
                )
                val widgetMgr = AppWidgetManager.getInstance(applicationContext)
                val partial = BrickWidgetProvider.buildPartialImageRemoteViews(
                    context = applicationContext,
                    appWidgetManager = widgetMgr,
                    appWidgetId = runtime.appWidgetId,
                    frameless = runtime.config.framelessSvgButtons,
                    bmp = bmp
                )
                widgetMgr.partiallyUpdateAppWidget(runtime.appWidgetId, partial)
            } catch (_: Throwable) {
            } finally {
                runtime.renderInFlight.set(false)
            }
        }
    }

    private fun pauseAllRuntimes(persist: Boolean) {
        val repo = GameRepository(applicationContext)
        for (rt in runtimes.values) {
            rt.bridge.pause()
            rt.audioEngine.setMuted(true)
            rt.audioEngine.reset()
            if (persist) {
                scope.launch {
                    rt.bridge.exportStateBytes()?.let { repo.saveStateBytes(rt.gameId, it) }
                    rt.lastVram?.let { repo.saveVramSnapshot(rt.gameId, it) }
                }
            }
        }
        updateWakeLock()
    }

    private fun resumeAllRuntimes(reloadFromDisk: Boolean) {
        val repo = GameRepository(applicationContext)
        scope.launch {
            val prefs = runCatching { SettingsStore(applicationContext).stateFlow.first() }.getOrNull()
            for (rt in runtimes.values) {
                if (prefs != null) {
                    rt.lcdStyle = prefs.lcdStyle
                    rt.audioEngine.setVolume(prefs.audioVolume)
                }
                if (reloadFromDisk) {
                    repo.loadStateBytes(rt.gameId)?.let { rt.bridge.importStateBytes(it) }
                }
                rt.audioEngine.setMuted(globalMuted || !rt.soundEnabled || (prefs?.audioMuted ?: false))
                rt.bridge.resume()
            }
            updateWakeLock()
        }
    }

    private fun stopRuntime(appWidgetId: Int, persist: Boolean) {
        val rt = runtimes.remove(appWidgetId) ?: return
        if (persist) {
            val repo = GameRepository(applicationContext)
            runCatching {
                rt.bridge.exportStateBytes()?.let { repo.saveStateBytes(rt.gameId, it) }
                rt.lastVram?.let { repo.saveVramSnapshot(rt.gameId, it) }
            }
        }
        runCatching { rt.bridge.stopSession() }
        runCatching { rt.audioEngine.stop() }
        runCatching { rt.scene.recycle() }
        updateWakeLock()
    }

    private fun stopAllRuntimes(persist: Boolean) {
        for (id in runtimes.keys.toList()) {
            stopRuntime(id, persist = persist)
        }
        updateWakeLock()
    }

    override fun onDestroy() {
        PhoneWearMirrorHub.registerVramMirrorObserver(null)
        runCatching { unregisterReceiver(screenReceiver) }
        stopAllRuntimes(persist = true)
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        scope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Live Home Screen Widgets",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps BrickEmuPy home screen widgets running in real time with sound"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val activeNames = runtimes.values.map { it.gameTitle }.distinct().take(2).joinToString(", ")
        val title = if (activeNames.isNotEmpty()) "Live Widget: $activeNames" else "BrickEmuPy Live Widget"
        val text = if (globalMuted) "Running in real time • Audio muted" else "Running in real time with audio • Auto-pauses when screen is off"

        val openPi = PendingIntent.getActivity(
            this,
            101,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val mutePi = PendingIntent.getService(
            this,
            102,
            Intent(this, BrickWidgetLiveService::class.java).apply { action = ACTION_TOGGLE_MUTE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this,
            103,
            Intent(this, BrickWidgetLiveService::class.java).apply { action = ACTION_STOP_SERVICE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPi)
            .addAction(0, if (globalMuted) "Unmute" else "Mute", mutePi)
            .addAction(0, "Stop Live", stopPi)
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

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
 * Streamlined Real-Time Home Screen Widget Service:
 *  - Drives continuous live LCD updates (~6.5 FPS, deduplicated via lastPushedVram) & 44.1 kHz audio
 *    using single-layout partiallyUpdateAppWidget() so BroadcastReceiver button PendingIntents NEVER break.
 *  - Exposes direct in-process dispatchButtonPressDirect / applyMuteDirect for zero-latency widget clicks.
 *  - Automatically yields the Python GIL when MainActivity is foreground or PhoneWearMirrorService is
 *    streaming to Wear OS (mirroring those live VRAM frames straight into matching widgets!).
 */
class BrickWidgetLiveService : Service() {

    companion object {
        const val ACTION_START_OR_SYNC = "com.brickemupy.android.widget.LIVE_START_OR_SYNC"
        const val ACTION_TOGGLE_MUTE = "com.brickemupy.android.widget.LIVE_TOGGLE_MUTE"
        const val ACTION_WIDGET_DELETED = "com.brickemupy.android.widget.LIVE_WIDGET_DELETED"
        const val ACTION_PAUSE_FOR_MAIN_APP = "com.brickemupy.android.widget.LIVE_PAUSE_FOR_APP"
        const val ACTION_RESUME_AFTER_MAIN_APP = "com.brickemupy.android.widget.LIVE_RESUME_AFTER_APP"
        const val ACTION_WEAR_MIRROR_STATE = "com.brickemupy.android.widget.LIVE_WEAR_MIRROR_STATE"
        const val EXTRA_MIRROR_ACTIVE = "extra_mirror_active"
        const val ACTION_STOP_SERVICE = "com.brickemupy.android.widget.LIVE_STOP"

        private const val CHANNEL_ID = "brickemupy_live_widget"
        private const val NOTIFICATION_ID = 4201
        private const val MIN_FRAME_PUSH_INTERVAL_MS = 150L

        @Volatile
        private var activeInstance: BrickWidgetLiveService? = null
        @Volatile
        private var mainAppForeground: Boolean = false
        @Volatile
        private var wearMirrorActive: Boolean = false

        /**
         * Direct in-process button dispatch from BrickWidgetProvider's BroadcastReceiver — avoids
         * Android 14–16 PendingIntent.getForegroundService restrictions entirely!
         */
        fun dispatchButtonPressDirect(appWidgetId: Int, buttonId: String): Boolean {
            val svc = activeInstance ?: return false
            if (wearMirrorActive && PhoneWearMirrorHub.dispatchRemoteInput("PULSE:$buttonId")) {
                return true
            }
            val rt = svc.runtimes[appWidgetId] ?: return false
            svc.handleDirectButtonPress(rt, buttonId)
            return true
        }

        fun applyMuteDirect(appWidgetId: Int, soundEnabled: Boolean): Boolean {
            val svc = activeInstance ?: return false
            val rt = svc.runtimes[appWidgetId] ?: return false
            svc.handleDirectMute(rt, soundEnabled)
            return true
        }

        fun startOrSync(context: Context, appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID) {
            if (!hasAnyWidgets(context)) return
            val intent = Intent(context.applicationContext, BrickWidgetLiveService::class.java).apply {
                action = ACTION_START_OR_SYNC
                if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    putExtra(BrickWidgetProvider.EXTRA_WIDGET_ID, appWidgetId)
                }
            }
            launchService(context, intent)
        }

        fun notifyWidgetDeleted(context: Context, appWidgetId: Int) {
            val svc = activeInstance
            if (svc != null) {
                svc.handleWidgetDeleted(appWidgetId)
                return
            }
            val intent = Intent(context.applicationContext, BrickWidgetLiveService::class.java).apply {
                action = ACTION_WIDGET_DELETED
                putExtra(BrickWidgetProvider.EXTRA_WIDGET_ID, appWidgetId)
            }
            runCatching { context.applicationContext.startService(intent) }
        }

        fun stopService(context: Context) {
            val intent = Intent(context.applicationContext, BrickWidgetLiveService::class.java).apply {
                action = ACTION_STOP_SERVICE
            }
            runCatching { context.applicationContext.startService(intent) }
        }

        fun pauseForMainApp(context: Context) {
            mainAppForeground = true
            activeInstance?.pauseAllRuntimes(persist = true)
        }

        fun resumeAfterMainApp(context: Context) {
            mainAppForeground = false
            if (!hasAnyWidgets(context)) return
            val intent = Intent(context.applicationContext, BrickWidgetLiveService::class.java).apply {
                action = ACTION_RESUME_AFTER_MAIN_APP
            }
            launchService(context, intent)
        }

        fun setWearMirrorActive(context: Context, active: Boolean) {
            wearMirrorActive = active
            if (!hasAnyWidgets(context)) return
            val svc = activeInstance
            if (active) {
                svc?.pauseAllRuntimes(persist = true)
            } else if (svc != null) {
                svc.onWearMirrorEnded()
            } else {
                val intent = Intent(context.applicationContext, BrickWidgetLiveService::class.java).apply {
                    action = ACTION_WEAR_MIRROR_STATE
                    putExtra(EXTRA_MIRROR_ACTIVE, false)
                }
                launchService(context, intent)
            }
        }

        fun hasAnyWidgets(context: Context): Boolean {
            val mgr = AppWidgetManager.getInstance(context.applicationContext)
            val ids = mgr.getAppWidgetIds(ComponentName(context.applicationContext, BrickWidgetProvider::class.java))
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
                if (!wl.isHeld) wl.acquire(30 * 60 * 1000L)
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
        activeInstance = this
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
                if (active) pauseAllRuntimes(persist = true) else onWearMirrorEnded()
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
                handleWidgetDeleted(targetId)
                if (!hasAnyWidgets(this)) return START_NOT_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                globalMuted = !globalMuted
                runtimes.values.forEach { rt ->
                    rt.audioEngine.setMuted(globalMuted || !rt.soundEnabled)
                }
                updateNotification()
            }
            ACTION_START_OR_SYNC -> {
                scope.launch {
                    syncActiveWidgets(forceRebuildId = targetId)
                }
            }
        }
        return START_STICKY
    }

    private fun onWearMirrorEnded() {
        if (!shouldEmulateLocally()) return
        scope.launch {
            syncActiveWidgets(forceRebuildId = AppWidgetManager.INVALID_APPWIDGET_ID)
            if (shouldEmulateLocally()) {
                resumeAllRuntimes(reloadFromDisk = true)
            }
        }
    }

    private fun handleDirectButtonPress(rt: WidgetRuntime, buttonId: String) {
        scope.launch {
            if (!screenOn.get()) screenOn.set(true)
            rt.bridge.resume()
            rt.audioEngine.setMuted(globalMuted || !rt.soundEnabled)
            updateWakeLock()
            rt.bridge.pressButton(buttonId)
            delay(135L)
            rt.bridge.releaseButton(buttonId)
        }
    }

    private fun handleDirectMute(rt: WidgetRuntime, soundEnabled: Boolean) {
        rt.soundEnabled = soundEnabled
        rt.audioEngine.setMuted(globalMuted || !soundEnabled)
        updateNotification()
        scope.launch {
            val mgr = AppWidgetManager.getInstance(applicationContext)
            BrickWidgetProvider.renderAndPushWidget(
                context = applicationContext,
                appWidgetManager = mgr,
                appWidgetId = rt.appWidgetId,
                pressButtonId = null,
                forceStep = false,
                scene = rt.scene,
                vramOverride = rt.lastVram
            )
        }
    }

    private fun handleWidgetDeleted(appWidgetId: Int) {
        if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            stopRuntime(appWidgetId, persist = false)
        }
        if (!hasAnyWidgets(this)) {
            stopAllRuntimes(persist = false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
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
            if (existingId !in validSet) stopRuntime(existingId, persist = true)
        }
        for (id in ids) {
            if (id == forceRebuildId) stopRuntime(id, persist = true)
            ensureWidgetStarted(id)
        }
        updateNotification()
    }

    private suspend fun ensureWidgetStarted(appWidgetId: Int) {
        val existing = runtimes[appWidgetId]
        val cfg = WidgetPreferences.load(applicationContext, appWidgetId)
        val prefs = runCatching { SettingsStore(applicationContext).stateFlow.first() }.getOrNull() ?: return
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

        if (existing != null && existing.gameId == targetGame.id && existing.config == effectiveCfg) {
            existing.lcdStyle = prefs.lcdStyle
            val (bw, bh) = BrickWidgetProvider.computeAspectPreservingBitmapSize(existing.scene, effectiveCfg.fullScreenLcd)
            existing.bmpW = bw
            existing.bmpH = bh
            BrickWidgetProvider.renderAndPushWidget(
                context = applicationContext,
                appWidgetManager = mgr,
                appWidgetId = appWidgetId,
                pressButtonId = null,
                forceStep = false,
                scene = existing.scene,
                vramOverride = existing.lastVram
            )
            updateWakeLock()
            return
        }

        if (existing != null) stopRuntime(appWidgetId, persist = true)

        val prepared = runCatching { repo.prepareSession(targetGame, prefs) }.getOrNull() ?: return
        val (bw, bh) = BrickWidgetProvider.computeAspectPreservingBitmapSize(prepared.svgScene, effectiveCfg.fullScreenLcd)
        val savedState = repo.loadStateBytes(targetGame.id)
        val initialVram = repo.loadVramSnapshot(targetGame.id)

        val audio = AudioEngine().apply {
            setVolume(prefs.audioVolume)
            setMuted(globalMuted || !effectiveCfg.soundEnabled || prefs.audioMuted || !shouldEmulateLocally())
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

        // Push complete framed layout with broadcast PendingIntents once
        BrickWidgetProvider.renderAndPushWidget(
            context = applicationContext,
            appWidgetManager = mgr,
            appWidgetId = appWidgetId,
            pressButtonId = null,
            forceStep = false,
            scene = prepared.svgScene,
            vramOverride = initialVram
        )

        bridge.startSession(
            configJson = prepared.resolvedConfigJson,
            callbacks = object : EmulatorCallbacks {
                override fun onReady() {
                    if (!shouldEmulateLocally()) bridge.pause()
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
        if (now - runtime.lastPushMs.get() < MIN_FRAME_PUSH_INTERVAL_MS) return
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
                    fullScreenLcd = runtime.config.fullScreenLcd
                )
                val partial = RemoteViews(applicationContext.packageName, R.layout.widget_brick).apply {
                    setImageViewBitmap(R.id.widget_device_image, bmp)
                }
                AppWidgetManager.getInstance(applicationContext).partiallyUpdateAppWidget(runtime.appWidgetId, partial)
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
        for (id in runtimes.keys.toList()) stopRuntime(id, persist = persist)
        updateWakeLock()
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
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
                description = "Keeps BrickEmuPy home screen widgets updating in real time with sound"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val activeNames = runtimes.values.map { it.gameTitle }.distinct().take(2).joinToString(", ")
        val title = if (activeNames.isNotEmpty()) "Live Widget: $activeNames" else "BrickEmuPy Live Widget"
        val text = if (globalMuted) "Running in real time • Audio muted" else "Updating in real time • Auto-pauses when screen is off"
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

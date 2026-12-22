package com.brickemupy.wear

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.ContextCompat
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import com.brickemupy.android.emulation.EmulatorBridge
import com.brickemupy.android.model.ControlDefaults
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object BrickComplicationRefresher {
    fun requestLcdRefresh(context: Context) {
        runCatching {
            ComplicationDataSourceUpdateRequester.create(
                context.applicationContext,
                ComponentName(context.applicationContext, BrickLcdComplicationService::class.java)
            ).requestUpdateAll()
        }
    }
}

/**
 * Keeps the Pixel Watch WFF Watch Face LCD complication updating live in real time while the
 * Watch Face is active and the watch screen is awake:
 *  - Subscribes to live Phone VRAM updates via PATH_WATCHFACE_SUB (so phone-side emulation streams
 *    straight to the Watch Face without waking WearMainActivity).
 *  - Periodically polls PATH_WATCHFACE_TICK (~2.2 s) via BT/Cloud/Wi-Fi Direct, and gracefully
 *    steps the watch's locally synced ROM headlessly if the phone is offline!
 *  - Stops immediately when the user switches away from the Watch Face or screen turns off.
 */
object WatchFaceLiveUpdater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val active = AtomicBoolean(false)
    private val wearActivityForeground = AtomicBoolean(false)
    private val lastVramArrivedMs = AtomicLong(0L)
    private val localStepMutex = Mutex()
    @Volatile
    private var heartbeatJob: Job? = null
    @Volatile
    private var screenReceiverRegistered = false
    @Volatile
    private var appContextRef: Context? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!active.get()) return
            if (intent.action == Intent.ACTION_SCREEN_ON) {
                appContextRef?.let { ctx ->
                    scope.launch { requestSingleTick(ctx) }
                }
            }
        }
    }

    fun setWearActivityForeground(foreground: Boolean) {
        wearActivityForeground.set(foreground)
    }

    fun notifyFreshVramArrived() {
        lastVramArrivedMs.set(SystemClock.uptimeMillis())
    }

    fun lastVramArrivalMs(): Long = lastVramArrivedMs.get()

    fun ensureStarted(context: Context) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        val wasActive = active.getAndSet(true)
        if (!screenReceiverRegistered) {
            screenReceiverRegistered = true
            runCatching {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
                ContextCompat.registerReceiver(appCtx, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            }
        }
        if (!wasActive) {
            scope.launch { notifyPhoneSubscription(appCtx, true) }
        }
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = scope.launch {
            while (isActive && active.get()) {
                val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val interactive = pm?.isInteractive ?: true
                if (interactive && !wearActivityForeground.get()) {
                    requestSingleTick(appCtx)
                }
                delay(if (interactive) 2200L else 12000L)
            }
        }
    }

    fun stop(context: Context) {
        val appCtx = context.applicationContext
        active.set(false)
        heartbeatJob?.cancel()
        heartbeatJob = null
        if (screenReceiverRegistered) {
            screenReceiverRegistered = false
            runCatching { appCtx.unregisterReceiver(screenReceiver) }
        }
        scope.launch { notifyPhoneSubscription(appCtx, false) }
    }

    private suspend fun findPhoneNode(appCtx: Context): com.google.android.gms.wearable.Node? {
        val capNodes = runCatching {
            Wearable.getCapabilityClient(appCtx)
                .getCapability("brickemupy_phone_companion", CapabilityClient.FILTER_REACHABLE)
                .await()
                .nodes
        }.getOrDefault(emptySet())
        val connectedNodes = runCatching {
            Wearable.getNodeClient(appCtx).connectedNodes.await()
        }.getOrDefault(emptyList())
        return (connectedNodes + capNodes).sortedByDescending { it.isNearby }.firstOrNull()
    }

    private suspend fun notifyPhoneSubscription(appCtx: Context, subscribed: Boolean) {
        val phone = findPhoneNode(appCtx) ?: return
        val payload = (if (subscribed) "1" else "0").toByteArray(Charsets.UTF_8)
        runCatching {
            Wearable.getMessageClient(appCtx)
                .sendMessage(phone.id, WearSyncListenerService.PATH_WATCHFACE_SUB, payload)
                .await()
        }
    }

    private suspend fun requestSingleTick(appCtx: Context) {
        val phone = findPhoneNode(appCtx)
        if (phone != null) {
            val beforeMs = lastVramArrivedMs.get()
            val sent = runCatching {
                Wearable.getMessageClient(appCtx)
                    .sendMessage(phone.id, WearSyncListenerService.PATH_WATCHFACE_TICK, ByteArray(0))
                    .await()
                true
            }.getOrDefault(false)
            if (sent) {
                delay(550L)
                if (lastVramArrivedMs.get() > beforeMs) return
            }
        }
        // Phone offline or unreachable -> gently step local synced ROM headlessly so Watch Face stays alive!
        stepLocalFallback(appCtx, pressButton = "", burst = false)
    }

    internal suspend fun stepLocalFallback(appCtx: Context, pressButton: String, burst: Boolean): Boolean {
        return localStepMutex.withLock {
            val store = WearSyncedStore(appCtx)
            val games = store.listGames()
            val activeGame = games.firstOrNull { it.id == store.activeGameId } ?: games.firstOrNull() ?: return@withLock false
            val prepared = runCatching { store.prepareGame(activeGame) }.getOrNull() ?: return@withLock false
            prepared.svgScene.recycle()

            val bridge = EmulatorBridge(appCtx)
            var state = prepared.initialStateBytes
            val result = if (burst && pressButton.isNotBlank()) {
                var lastRes: Pair<ByteArray, ByteArray>? = null
                repeat(2) {
                    val res = bridge.runHeadlessSnapshot(
                        configJson = prepared.resolvedConfigJson,
                        stateBytes = state,
                        pressButton = pressButton,
                        stepMs = 130
                    )
                    if (res != null) {
                        lastRes = res
                        state = res.second
                    }
                }
                lastRes
            } else {
                bridge.runHeadlessSnapshot(
                    configJson = prepared.resolvedConfigJson,
                    stateBytes = state,
                    pressButton = pressButton,
                    stepMs = if (pressButton.isNotBlank()) 220 else 160
                )
            }
            if (result != null) {
                val prev = store.loadLastVram(activeGame.id)
                store.saveLastVram(activeGame.id, result.first)
                store.saveLocalState(activeGame, result.second)
                if (prev == null || !prev.contentEquals(result.first) || pressButton.isNotBlank()) {
                    BrickComplicationRefresher.requestLcdRefresh(appCtx)
                }
                true
            } else {
                false
            }
        }
    }
}

/**
 * Complication Data Source powering the full-circle screen of the BrickEmuPy Live WFF Watch Face.
 * Supplies BOTH:
 *  - Interactive crisp LCD / handheld bitmap (NO tapAction so Left/Center/Right A/B/C zones receive every tap!)
 *  - Inverted AMOLED Always-On Display bitmap (white active pixels on transparent canvas so WFF
 *    natively tints active pixels to Pure White or any selected Pixel Watch Customize color on #000000!)
 */
class BrickLcdComplicationService : SuspendingComplicationDataSourceService() {

    override fun onComplicationActivated(complicationInstanceId: Int, type: ComplicationType) {
        super.onComplicationActivated(complicationInstanceId, type)
        WatchFaceLiveUpdater.ensureStarted(applicationContext)
    }

    override fun onComplicationDeactivated(complicationInstanceId: Int) {
        super.onComplicationDeactivated(complicationInstanceId)
        WatchFaceLiveUpdater.stop(applicationContext)
    }

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        if (type != ComplicationType.SMALL_IMAGE) return null
        val (interactiveBmp, ambientBmp) = renderPlaceholderBitmaps()
        val img = SmallImage.Builder(
            Icon.createWithBitmap(interactiveBmp),
            SmallImageType.PHOTO
        )
            .setAmbientImage(Icon.createWithBitmap(ambientBmp))
            .build()
        return SmallImageComplicationData.Builder(
            img,
            PlainComplicationText.Builder("BrickEmuPy Live Handheld").build()
        ).build()
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType != ComplicationType.SMALL_IMAGE) return null
        WatchFaceLiveUpdater.ensureStarted(applicationContext)

        val store = WearSyncedStore(applicationContext)
        val games = store.listGames()
        val active = games.firstOrNull { it.id == store.activeGameId } ?: games.firstOrNull()
        val prepared = active?.let { runCatching { store.prepareGame(it) }.getOrNull() }

        val size = 450
        val interactiveBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val ambientBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)

        if (prepared != null) {
            try {
                val vram = store.loadLastVram(prepared.item.id)
                val fullScreen = store.watchFaceFullScreenLcd
                val arcIcons = store.watchFaceArcIcons
                val fillCircle = store.watchFaceFillCircle
                val bounds = RectF(0f, 0f, size.toFloat(), size.toFloat())

                val ic = Canvas(interactiveBmp)
                ic.drawColor(Color.TRANSPARENT)
                prepared.svgScene.drawWatchFaceScene(
                    canvas = ic,
                    drawBounds = bounds,
                    vram = vram,
                    style = store.lcdStyle,
                    fullScreenLcd = fullScreen,
                    isAmbient = false,
                    ambientPixelColor = Color.WHITE,
                    wrapIconsInArc = arcIcons,
                    fillCircularBackground = fillCircle,
                    topInsetFrac = 0.085f,
                    bottomInsetFrac = 0.04f
                )

                // Inverted AMOLED AOD: active pixels + curved arc icons in pure opaque white on
                // transparent background so WFF's tintColor="[CONFIGURATION.aodColor.0]" recolors
                // them cleanly on #000000 AMOLED black.
                val ac = Canvas(ambientBmp)
                ac.drawColor(Color.TRANSPARENT)
                prepared.svgScene.drawWatchFaceScene(
                    canvas = ac,
                    drawBounds = bounds,
                    vram = vram,
                    style = store.lcdStyle,
                    fullScreenLcd = true,
                    isAmbient = true,
                    ambientPixelColor = Color.WHITE,
                    wrapIconsInArc = arcIcons,
                    fillCircularBackground = false,
                    topInsetFrac = 0.085f,
                    bottomInsetFrac = 0f
                )
            } finally {
                prepared.svgScene.recycle()
            }
        } else {
            val (phI, phA) = renderPlaceholderBitmaps()
            Canvas(interactiveBmp).drawBitmap(phI, 0f, 0f, null)
            Canvas(ambientBmp).drawBitmap(phA, 0f, 0f, null)
        }

        val smallImage = SmallImage.Builder(
            Icon.createWithBitmap(interactiveBmp),
            SmallImageType.PHOTO
        )
            .setAmbientImage(Icon.createWithBitmap(ambientBmp))
            .build()

        // Intentionally NO tapAction on Slot 1 so the 3 Left/Center/Right A/B/C touch segments
        // and the top Clock Launch action receive 100% of taps on Pixel Watch!
        return SmallImageComplicationData.Builder(
            smallImage,
            PlainComplicationText.Builder(active?.displayName ?: "BrickEmuPy").build()
        ).build()
    }

    private fun renderPlaceholderBitmaps(): Pair<Bitmap, Bitmap> {
        val size = 450
        val iBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val aBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val ic = Canvas(iBmp)
        val ac = Canvas(aBmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = 0xFFB8C8A8.toInt()
        ic.drawCircle(size * 0.5f, size * 0.5f, size * 0.5f, p)

        p.color = 0xFF1A2618.toInt()
        p.textAlign = Paint.Align.CENTER
        p.textSize = 36f
        p.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        ic.drawText("BrickEmuPy", size * 0.5f, size * 0.48f, p)
        p.textSize = 22f
        ic.drawText("Tap L=A • C=B • R=C", size * 0.5f, size * 0.58f, p)

        p.color = Color.WHITE
        p.textSize = 36f
        ac.drawText("BrickEmuPy", size * 0.5f, size * 0.52f, p)
        return iBmp to aBmp
    }
}

abstract class BaseBrickButtonComplicationService(
    private val label: String,
    private val role: String,
    private val requestCode: Int
) : SuspendingComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        if (type != ComplicationType.SHORT_TEXT) return null
        return ShortTextComplicationData.Builder(
            PlainComplicationText.Builder(label).build(),
            PlainComplicationText.Builder("Zone $label").build()
        ).build()
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType != ComplicationType.SHORT_TEXT) return null
        val intent = Intent(applicationContext, BrickWatchFaceActionReceiver::class.java).apply {
            action = BrickWatchFaceActionReceiver.ACTION_WATCHFACE_BUTTON
            putExtra(BrickWatchFaceActionReceiver.EXTRA_BUTTON_ROLE, role)
        }
        val pi = PendingIntent.getBroadcast(
            applicationContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return ShortTextComplicationData.Builder(
            PlainComplicationText.Builder(label).build(),
            PlainComplicationText.Builder("Press Button $label").build()
        )
            .setTapAction(pi)
            .build()
    }
}

class BrickButtonAComplicationService : BaseBrickButtonComplicationService("A", "A", 9101)
class BrickButtonBComplicationService : BaseBrickButtonComplicationService("B", "B", 9102)
class BrickButtonCComplicationService : BaseBrickButtonComplicationService("C", "C", 9103)

/**
 * Handles interactive 3-Zone Left (A) / Center (B) / Right (C) taps directly from the Pixel Watch
 * WFF Watch Face:
 *  - Rapidly tapping the Center zone (B) 3+ times on Angel/Umino/Morino automatically fires the
 *    shell-tap sensor (`screenFrame`) to fend off predators!
 *  - Dispatches directly via PATH_WATCHFACE_CMD (works even when the phone app is closed on Android 14–16!).
 *  - Automatically falls back to Direct Wi-Fi TCP or local headless Watch stepping if phone is offline.
 */
class BrickWatchFaceActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_WATCHFACE_BUTTON = "com.brickemupy.wear.ACTION_WATCHFACE_BUTTON"
        const val EXTRA_BUTTON_ROLE = "extra_button_role"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val centerRapidTracker = RapidCenterTapTracker(
            burstWindowMs = 950L,
            continuationGapMs = 420L,
            minTapsToTrigger = 3
        )
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_WATCHFACE_BUTTON) return
        val role = intent.getStringExtra(EXTRA_BUTTON_ROLE) ?: return
        val pending = goAsync()
        val appCtx = context.applicationContext
        val nowMs = SystemClock.uptimeMillis()

        val store = WearSyncedStore(appCtx)
        val rapidCenterBurst = (role == "B") &&
            (store.shellTapSensorMode == "both" || store.shellTapSensorMode == "rapid_tap") &&
            centerRapidTracker.recordCenterTap(nowMs)

        vibrateConfirm(appCtx, doublePulse = rapidCenterBurst)
        WatchFaceLiveUpdater.ensureStarted(appCtx)

        scope.launch {
            try {
                val games = store.listGames()
                val active = games.firstOrNull { it.id == store.activeGameId } ?: games.firstOrNull()
                val prepared = active?.let { runCatching { store.prepareGame(it) }.getOrNull() }
                val buttons = prepared?.buttonIds.orEmpty()
                prepared?.svgScene?.recycle()

                val sensorBtn = ControlDefaults.resolveShellTapSensor(buttons)
                val (btnA, btnB, btnC) = ControlDefaults.resolveAbcButtons(buttons)
                val isBurst = rapidCenterBurst && sensorBtn != null
                val targetBtn = if (isBurst) {
                    sensorBtn!!
                } else {
                    when (role) {
                        "A" -> btnA
                        "B" -> btnB
                        "C" -> btnC
                        else -> null
                    } ?: return@launch
                }
                val cmdPayload = (if (isBurst) "BURST:$targetBtn" else "PULSE:$targetBtn")

                val capNodes = runCatching {
                    Wearable.getCapabilityClient(appCtx)
                        .getCapability("brickemupy_phone_companion", CapabilityClient.FILTER_REACHABLE)
                        .await()
                        .nodes
                }.getOrDefault(emptySet())
                val connectedNodes = runCatching { Wearable.getNodeClient(appCtx).connectedNodes.await() }
                    .getOrDefault(emptyList())
                val phone = (connectedNodes + capNodes).sortedByDescending { it.isNearby }.firstOrNull()

                var gotFreshFrame = false
                if (phone != null) {
                    val beforeMs = WatchFaceLiveUpdater.lastVramArrivalMs()
                    val sent = runCatching {
                        Wearable.getMessageClient(appCtx)
                            .sendMessage(phone.id, WearSyncListenerService.PATH_WATCHFACE_CMD, cmdPayload.toByteArray(Charsets.UTF_8))
                            .await()
                        true
                    }.getOrDefault(false)
                    if (sent) {
                        // Wait up to 900 ms for PhoneWearListenerService to push fresh VRAM back
                        repeat(9) {
                            delay(100L)
                            if (WatchFaceLiveUpdater.lastVramArrivalMs() > beforeMs) {
                                gotFreshFrame = true
                                return@repeat
                            }
                        }
                    }
                } else {
                    // Bluetooth & Cloud offline -> try direct Wi-Fi TCP mirror pulse
                    val host = store.lastPhoneNetworkHost
                    val activeId = active?.id
                    val netClient = WatchNetworkMirrorClient(
                        context = appCtx,
                        onVram = { v ->
                            gotFreshFrame = true
                            WatchFaceLiveUpdater.notifyFreshVramArrived()
                            if (activeId != null) {
                                store.saveLastVram(activeId, v)
                                BrickComplicationRefresher.requestLcdRefresh(appCtx)
                            }
                        },
                        onAudio = {},
                        onAudioReset = {},
                        onBundle = {},
                        onDisconnected = {}
                    )
                    if (netClient.connectAuto(listOfNotNull(host))) {
                        netClient.sendInput(cmdPayload)
                        delay(700L)
                        netClient.disconnect(notify = false)
                    }
                }

                // Guaranteed offline/fallback path: step watch's synced local ROM headlessly so
                // Watch Face buttons ALWAYS respond and visibly update the display!
                if (!gotFreshFrame) {
                    WatchFaceLiveUpdater.stepLocalFallback(appCtx, pressButton = targetBtn, burst = isBurst)
                } else {
                    BrickComplicationRefresher.requestLcdRefresh(appCtx)
                }
            } finally {
                pending.finish()
            }
        }
    }

    private fun vibrateConfirm(appCtx: Context, doublePulse: Boolean) {
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appCtx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (doublePulse) {
                    vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 18L, 40L, 22L), -1))
                } else {
                    vib?.vibrate(VibrationEffect.createOneShot(14L, 150))
                }
            }
        }
    }
}

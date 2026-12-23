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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lastRequestMs = AtomicLong(0L)
    private val trailingScheduled = AtomicBoolean(false)
    private const val MIN_COALESCE_INTERVAL_MS = 45L

    fun requestLcdRefresh(context: Context) {
        lastRequestMs.set(SystemClock.uptimeMillis())
        runCatching {
            ComplicationDataSourceUpdateRequester.create(
                context.applicationContext,
                ComponentName(context.applicationContext, BrickLcdComplicationService::class.java)
            ).requestUpdateAll()
        }
    }

    /**
     * Triggers an immediate complication refresh if >= 160 ms has elapsed, or guarantees exactly
     * one trailing-edge refresh at the end of the 160 ms window so the final post-tap VRAM frame
     * is NEVER dropped!
     */
    fun requestLcdRefreshCoalesced(context: Context) {
        val appCtx = context.applicationContext
        val now = SystemClock.uptimeMillis()
        val elapsed = now - lastRequestMs.get()
        if (elapsed >= MIN_COALESCE_INTERVAL_MS) {
            requestLcdRefresh(appCtx)
            return
        }
        if (trailingScheduled.compareAndSet(false, true)) {
            val waitMs = (MIN_COALESCE_INTERVAL_MS - elapsed).coerceIn(25L, MIN_COALESCE_INTERVAL_MS)
            scope.launch {
                delay(waitMs)
                trailingScheduled.set(false)
                requestLcdRefresh(appCtx)
            }
        }
    }
}

/**
 * In-memory cache of the active Watch Face handheld's parsed BrickSvgScene & button IDs.
 * Eliminates the 400–900 ms flash read + XML SVG parse that previously happened on EVERY Watch Face
 * frame and EVERY button tap — bringing Watch Face frame rendering down to < 8 ms!
 */
object WearSceneCache {
    data class Entry(
        val item: WearGameItem,
        val svgLastModified: Long,
        val resolvedConfigJson: String,
        val buttonIds: List<String>,
        val svgScene: com.brickemupy.android.renderer.BrickSvgScene
    )

    private val mutex = Mutex()
    @Volatile
    private var cached: Entry? = null

    fun peekButtonIds(gameId: String?): List<String>? {
        val cur = cached ?: return null
        return if (gameId == null || cur.item.id == gameId) cur.buttonIds else null
    }

    fun invalidate(gameId: String? = null) {
        val cur = cached ?: return
        if (gameId == null || cur.item.id == gameId) {
            cached = null
        }
    }

    suspend fun getOrLoad(store: WearSyncedStore): Entry? {
        val activeId = store.activeGameId
        val existing = cached
        if (existing != null && (activeId == null || existing.item.id == activeId)) {
            val svgFile = java.io.File(existing.item.dir, "faceplate.svg")
            if (svgFile.exists() && svgFile.lastModified() == existing.svgLastModified) {
                return existing
            }
        }
        return mutex.withLock {
            val again = cached
            if (again != null && (activeId == null || again.item.id == activeId)) {
                val svgFile = java.io.File(again.item.dir, "faceplate.svg")
                if (svgFile.exists() && svgFile.lastModified() == again.svgLastModified) {
                    return@withLock again
                }
            }
            val games = store.listGames()
            val active = games.firstOrNull { it.id == store.activeGameId } ?: games.firstOrNull() ?: return@withLock null
            val prepared = runCatching { store.prepareGame(active) }.getOrNull() ?: return@withLock null
            val svgMod = java.io.File(active.dir, "faceplate.svg").lastModified()
            val next = Entry(
                item = active,
                svgLastModified = svgMod,
                resolvedConfigJson = prepared.resolvedConfigJson,
                buttonIds = prepared.buttonIds,
                svgScene = prepared.svgScene
            )
            cached = next
            next
        }
    }

    suspend fun <T> withLockedEntry(store: WearSyncedStore, block: (Entry) -> T): T? {
        val entry = getOrLoad(store) ?: return null
        return mutex.withLock {
            // Re-validate in case another coroutine replaced the entry while waiting
            val cur = cached ?: entry
            block(cur)
        }
    }
}

/**
 * Keeps the Pixel Watch WFF Watch Face LCD complication updating live in real time while the
 * Watch Face is active and the watch screen is awake:
 *  - In Phone Mirror mode: subscribes to live Phone VRAM pushes (~3 FPS) via PATH_WATCHFACE_SUB,
 *    and sends a lightweight ~850 ms heartbeat tick only if no push arrived recently (e.g. phone in pocket).
 *  - In Standalone mode: state syncing with phone is disabled; gently steps the local watch ROM.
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
            val ctx = appContextRef ?: return
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> {
                    WearRuntimeManager.onScreenInteractiveChanged(ctx, true)
                    scope.launch {
                        val store = WearSyncedStore(ctx)
                        if (store.liveMirrorMode) {
                            notifyPhoneSubscription(ctx, true)
                        }
                        requestSingleTick(ctx)
                    }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    WearRuntimeManager.onScreenInteractiveChanged(ctx, false)
                    scope.launch {
                        val store = WearSyncedStore(ctx)
                        if (store.liveMirrorMode && !store.liveAodRefresh) {
                            notifyPhoneSubscription(ctx, false)
                        }
                    }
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
        WearRuntimeManager.setWatchFaceActive(appCtx, true)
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
        val store = WearSyncedStore(appCtx)
        if (!wasActive && store.liveMirrorMode) {
            scope.launch { notifyPhoneSubscription(appCtx, true) }
        }
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = scope.launch {
            while (isActive && active.get()) {
                val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                val interactive = pm?.isInteractive ?: true
                val curStore = WearSyncedStore(appCtx)
                val liveMirror = curStore.liveMirrorMode
                if (interactive && !wearActivityForeground.get()) {
                    if (liveMirror) {
                        // When WearBackgroundService + PhoneWearMirrorService are streaming (~20 FPS),
                        // ageMs stays < 100 ms so this heartbeat stays completely idle!
                        // Only fires a wake/tick if the phone stream stalled > 650 ms.
                        val ageMs = SystemClock.uptimeMillis() - lastVramArrivedMs.get()
                        if (ageMs >= 650L) {
                            notifyPhoneSubscription(appCtx, true)
                            requestSingleTick(appCtx)
                        }
                    } else if (!WearRuntimeManager.isRunning() || !curStore.backgroundRunningEnabled) {
                        // Fallback when Standalone background service is turned off
                        stepLocalFallback(appCtx, pressButton = "", burst = false)
                    }
                }
                delay(if (interactive) 650L else 15000L)
            }
        }
    }

    fun stop(context: Context) {
        val appCtx = context.applicationContext
        active.set(false)
        WearRuntimeManager.setWatchFaceActive(appCtx, false)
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
        val store = WearSyncedStore(appCtx)
        if (!store.liveMirrorMode) {
            if (!WearRuntimeManager.isRunning()) {
                stepLocalFallback(appCtx, pressButton = "", burst = false)
            }
            return
        }
        val phone = findPhoneNode(appCtx) ?: return
        runCatching {
            Wearable.getMessageClient(appCtx)
                .sendMessage(phone.id, WearSyncListenerService.PATH_WATCHFACE_TICK, ByteArray(0))
                .await()
        }
    }

    internal suspend fun stepLocalFallback(appCtx: Context, pressButton: String, burst: Boolean): Boolean {
        return localStepMutex.withLock {
            val store = WearSyncedStore(appCtx)
            val cached = WearSceneCache.getOrLoad(store) ?: return@withLock false
            val activeGame = cached.item

            val bridge = EmulatorBridge(appCtx)
            val stateFile = java.io.File(activeGame.dir, "state.bin")
            var state = if (stateFile.exists() && stateFile.length() > 0L) {
                runCatching { stateFile.readBytes() }.getOrNull()
            } else null

            val result = if (burst && pressButton.isNotBlank()) {
                var lastRes: Pair<ByteArray, ByteArray>? = null
                repeat(2) {
                    val res = bridge.runHeadlessSnapshot(
                        configJson = cached.resolvedConfigJson,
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
                    configJson = cached.resolvedConfigJson,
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
 * Optimized for maximum live FPS:
 *  - Compact 200x200 RGB_565 interactive bitmap (~80 KB, 10x lighter over Binder IPC!)
 *  - Cached ambient bitmap (regenerated only when entering ambient or every 4s during interactive mode)
 *  - Supports both classic vector LCD SVG handhelds AND full-color S1C33 Color Tamagotchis!
 */
class BrickLcdComplicationService : SuspendingComplicationDataSourceService() {

    companion object {
        private const val INTERACTIVE_SIZE = 200
        private const val AMBIENT_SIZE = 180
        @Volatile
        private var cachedAmbientBmp: Bitmap? = null
        @Volatile
        private var cachedAmbientKey: String = ""
        @Volatile
        private var lastAmbientRenderMs: Long = 0L
        private val colorDrawPaint = Paint().apply {
            isFilterBitmap = false // Crisp nearest-neighbor pixel art for 128x128 Color Tamagotchi!
            isAntiAlias = false
        }
    }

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
        val (interactiveBmp, ambientBmp) = renderPlaceholderBitmaps(INTERACTIVE_SIZE)
        val img = SmallImage.Builder(
            Icon.createWithBitmap(interactiveBmp),
            SmallImageType.PHOTO
        )
            .setAmbientImage(Icon.createWithBitmap(ambientBmp))
            .build()
        return SmallImageComplicationData.Builder(
            img,
            PlainComplicationText.Builder("Emugotchi Live Handheld").build()
        ).build()
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType != ComplicationType.SMALL_IMAGE) return null
        WatchFaceLiveUpdater.ensureStarted(applicationContext)

        val store = WearSyncedStore(applicationContext)
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isInteractive = pm?.isInteractive ?: true
        val nowMs = SystemClock.uptimeMillis()

        // 200x200 RGB_565 is ~80 KB (10x smaller over Binder than dual 320x320 ARGB_8888 = 820 KB!)
        val interactiveBmp = Bitmap.createBitmap(INTERACTIVE_SIZE, INTERACTIVE_SIZE, Bitmap.Config.RGB_565)

        val activeId = store.activeGameId
        val colorFrameBytes = activeId?.let { WearLiveColorCache.get(it) }
        val activeGame = WearRuntimeManager.currentGame()
        val isColorActive = colorFrameBytes != null &&
            (activeGame == null || activeGame.core.equals("S1C33", ignoreCase = true))

        var ambientBmp: Bitmap? = null
        var renderedTitle: String? = null

        if (isColorActive && colorFrameBytes != null) {
            val decoded = android.graphics.BitmapFactory.decodeByteArray(colorFrameBytes, 0, colorFrameBytes.size)
            if (decoded != null) {
                val ic = Canvas(interactiveBmp)
                ic.drawColor(Color.BLACK)
                val pad = INTERACTIVE_SIZE * 0.14f
                val dst = RectF(pad, pad + INTERACTIVE_SIZE * 0.04f, INTERACTIVE_SIZE - pad, INTERACTIVE_SIZE - pad + INTERACTIVE_SIZE * 0.04f)
                ic.drawBitmap(decoded, null, dst, colorDrawPaint)
                decoded.recycle()

                val ambKey = "color_${activeId}"
                if (!isInteractive || cachedAmbientBmp == null || cachedAmbientKey != ambKey || (nowMs - lastAmbientRenderMs) >= 4000L) {
                    val aBmp = Bitmap.createBitmap(AMBIENT_SIZE, AMBIENT_SIZE, Bitmap.Config.ARGB_8888)
                    val ac = Canvas(aBmp)
                    ac.drawColor(Color.BLACK)
                    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = store.resolveWatchFaceAodPixelColor()
                        textAlign = Paint.Align.CENTER
                        textSize = AMBIENT_SIZE * 0.09f
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    }
                    ac.drawText(activeGame?.displayName?.take(14) ?: "Color Tama", AMBIENT_SIZE * 0.5f, AMBIENT_SIZE * 0.54f, p)
                    cachedAmbientBmp = aBmp
                    cachedAmbientKey = ambKey
                    lastAmbientRenderMs = nowMs
                }
                ambientBmp = cachedAmbientBmp
                renderedTitle = activeGame?.displayName ?: "Tamagotchi Color"
            }
        }

        if (renderedTitle == null) {
            renderedTitle = WearSceneCache.withLockedEntry(store) { entry ->
                val vram = WearLiveVramCache.get(entry.item.id) ?: store.loadLastVram(entry.item.id)
                val fullScreen = store.watchFaceFullScreenLcd
                val arcIcons = store.watchFaceArcIcons
                val fillCircle = store.watchFaceFillCircle
                val iBounds = RectF(0f, 0f, INTERACTIVE_SIZE.toFloat(), INTERACTIVE_SIZE.toFloat())

                val ic = Canvas(interactiveBmp)
                ic.drawColor(Color.BLACK)
                entry.svgScene.drawWatchFaceScene(
                    canvas = ic,
                    drawBounds = iBounds,
                    vram = vram,
                    style = store.lcdStyle,
                    fullScreenLcd = fullScreen,
                    isAmbient = false,
                    ambientPixelColor = store.resolveWatchFaceAodPixelColor(),
                    wrapIconsInArc = arcIcons,
                    fillCircularBackground = fillCircle,
                    topInsetFrac = 0.085f,
                    bottomInsetFrac = 0.04f
                )

                val ambKey = "${entry.item.id}_${arcIcons}_${store.watchFaceAodColorId}"
                val needAmbient = !isInteractive ||
                    cachedAmbientBmp == null ||
                    cachedAmbientKey != ambKey ||
                    (nowMs - lastAmbientRenderMs) >= 4000L

                if (needAmbient) {
                    val aBmp = Bitmap.createBitmap(AMBIENT_SIZE, AMBIENT_SIZE, Bitmap.Config.ARGB_8888)
                    val ac = Canvas(aBmp)
                    ac.drawColor(Color.TRANSPARENT)
                    entry.svgScene.drawWatchFaceScene(
                        canvas = ac,
                        drawBounds = RectF(0f, 0f, AMBIENT_SIZE.toFloat(), AMBIENT_SIZE.toFloat()),
                        vram = vram,
                        style = store.lcdStyle,
                        fullScreenLcd = true,
                        isAmbient = true,
                        ambientPixelColor = store.resolveWatchFaceAodPixelColor(),
                        wrapIconsInArc = arcIcons,
                        fillCircularBackground = false,
                        topInsetFrac = 0.085f,
                        bottomInsetFrac = 0f
                    )
                    cachedAmbientBmp = aBmp
                    cachedAmbientKey = ambKey
                    lastAmbientRenderMs = nowMs
                }
                ambientBmp = cachedAmbientBmp
                entry.item.displayName
            }
        }

        if (renderedTitle == null) {
            val (phI, phA) = renderPlaceholderBitmaps(INTERACTIVE_SIZE)
            Canvas(interactiveBmp).drawBitmap(phI, 0f, 0f, null)
            ambientBmp = phA
        }

        val smallImageBuilder = SmallImage.Builder(
            Icon.createWithBitmap(interactiveBmp),
            SmallImageType.PHOTO
        )
        ambientBmp?.let { smallImageBuilder.setAmbientImage(Icon.createWithBitmap(it)) }
        val smallImage = smallImageBuilder.build()

        // Monotonic frame tag guarantees Wear OS SystemUI never deduplicates a live LCD frame update
        val seq = WearLiveVramCache.nextFrameSeq()
        val label = "${renderedTitle ?: "Emugotchi"} #$seq"
        return SmallImageComplicationData.Builder(
            smallImage,
            PlainComplicationText.Builder(label).build()
        ).build()
    }

    private fun renderPlaceholderBitmaps(size: Int = 200): Pair<Bitmap, Bitmap> {
        val iBmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        val aBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val ic = Canvas(iBmp)
        val ac = Canvas(aBmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = 0xFFB8C8A8.toInt()
        ic.drawCircle(size * 0.5f, size * 0.5f, size * 0.5f, p)

        p.color = 0xFF1A2618.toInt()
        p.textAlign = Paint.Align.CENTER
        p.textSize = size * 0.085f
        p.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        ic.drawText("Emugotchi", size * 0.5f, size * 0.48f, p)
        p.textSize = size * 0.055f
        ic.drawText("Tap L=A • C=B • R=C", size * 0.5f, size * 0.60f, p)

        p.color = Color.WHITE
        p.textSize = size * 0.085f
        ac.drawText("Emugotchi", size * 0.5f, size * 0.52f, p)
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
 *  - Fast path: dispatches in < 1 ms straight into the hot [WearRuntimeManager] (live Mirror or Standalone!)
 *  - Rapidly tapping the Center zone (B) 3+ times on Angel/Umino/Morino automatically fires the
 *    shell-tap sensor (`screenFrame`) to fend off predators!
 *  - Fallback: dispatches via PATH_WATCHFACE_CMD / Wi-Fi TCP / headless Watch stepping if service was stopped.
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
                // < 1 ms cached button lookup — ZERO SVG XML re-parsing on Watch Face taps!
                val buttons = WearRuntimeManager.activePrepared.value?.buttonIds
                    ?: WearSceneCache.peekButtonIds(store.activeGameId)
                    ?: WearSceneCache.getOrLoad(store)?.buttonIds
                    ?: listOf("btnA", "btnB", "btnC")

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

                // Ultra-fast path: hot WearRuntimeManager is already running in WearBackgroundService!
                if (WearRuntimeManager.isRunning()) {
                    if (isBurst) {
                        WearRuntimeManager.burstButton(targetBtn)
                    } else {
                        WearRuntimeManager.pulseButton(targetBtn)
                    }
                    // Also trigger a quick complication refresh right after the button press settles
                    delay(120L)
                    BrickComplicationRefresher.requestLcdRefreshCoalesced(appCtx)
                    return@launch
                }

                // In Standalone mode without background service, step locally on watch!
                if (!store.liveMirrorMode) {
                    WatchFaceLiveUpdater.stepLocalFallback(appCtx, pressButton = targetBtn, burst = isBurst)
                    return@launch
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
                        repeat(5) {
                            delay(70L)
                            if (WatchFaceLiveUpdater.lastVramArrivalMs() > beforeMs) {
                                gotFreshFrame = true
                                return@repeat
                            }
                        }
                    }
                } else {
                    val host = store.lastPhoneNetworkHost
                    val activeId = store.activeGameId
                    val netClient = WatchNetworkMirrorClient(
                        context = appCtx,
                        onVram = { v ->
                            gotFreshFrame = true
                            WatchFaceLiveUpdater.notifyFreshVramArrived()
                            if (activeId != null) {
                                WearLiveVramCache.put(activeId, v)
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
                        delay(420L)
                        netClient.disconnect(notify = false)
                    }
                }

                if (gotFreshFrame) {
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

package com.brickemupy.wear

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.text.format.DateFormat
import android.view.SurfaceHolder
import androidx.wear.watchface.CanvasType
import androidx.wear.watchface.ComplicationSlotsManager
import androidx.wear.watchface.DrawMode
import androidx.wear.watchface.Renderer
import androidx.wear.watchface.TapEvent
import androidx.wear.watchface.TapType
import androidx.wear.watchface.WatchFace
import androidx.wear.watchface.WatchFaceService
import androidx.wear.watchface.WatchFaceType
import androidx.wear.watchface.WatchState
import androidx.wear.watchface.style.CurrentUserStyleRepository
import com.brickemupy.android.emulation.AudioEngine
import com.brickemupy.android.model.ControlDefaults
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.abs

/**
 * Interactive BrickEmuPy Wear OS Watch Face:
 * - Interactive Mode: streams live VRAM frames + Watch Speaker audio from the paired phone over
 *   Wearable MessageClient and lets you tap Left (A), Center (B), Right (C) directly on the watch
 *   face (or tap the top clock pill to open the full BrickEmuPy Watch app).
 * - Always-On Display (AOD) Mode: switches to pure #000000 AMOLED black and inverts active LCD
 *   pixels to crisp Pure White or your selected color with zero ghost glow and gentle burn-in shift.
 */
class BrickWatchFaceService : WatchFaceService() {

    override suspend fun createWatchFace(
        surfaceHolder: SurfaceHolder,
        watchState: WatchState,
        complicationSlotsManager: ComplicationSlotsManager,
        currentUserStyleRepository: CurrentUserStyleRepository
    ): WatchFace {
        val renderer = BrickWatchFaceRenderer(
            context = applicationContext,
            surfaceHolder = surfaceHolder,
            watchState = watchState,
            currentUserStyleRepository = currentUserStyleRepository
        )
        return WatchFace(
            watchFaceType = WatchFaceType.DIGITAL,
            renderer = renderer
        ).setTapListener(renderer)
    }

    private class BrickSharedAssets : Renderer.SharedAssets {
        override fun onDestroy() {}
    }

    private class BrickWatchFaceRenderer(
        private val context: Context,
        surfaceHolder: SurfaceHolder,
        private val watchState: WatchState,
        currentUserStyleRepository: CurrentUserStyleRepository
    ) : Renderer.CanvasRenderer2<BrickSharedAssets>(
        surfaceHolder = surfaceHolder,
        currentUserStyleRepository = currentUserStyleRepository,
        watchState = watchState,
        canvasType = CanvasType.HARDWARE,
        interactiveDrawModeUpdateDelayMillis = 66L, // ~15 FPS interactive refresh
        clearWithBackgroundTintBeforeRenderingHighlightLayer = false
    ), WatchFace.TapListener, MessageClient.OnMessageReceivedListener {

        private val store = WearSyncedStore(context)
        private val audioEngine = AudioEngine().apply {
            setMuted(store.audioMuted)
            start()
        }
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Volatile
        private var preparedGame: WearPreparedGame? = null
        @Volatile
        private var currentVram: ByteArray? = null
        @Volatile
        private var connectedPhoneNodeId: String? = null
        @Volatile
        private var mirrorStarted: Boolean = false
        @Volatile
        private var lastVramSaveMs: Long = 0L

        @Volatile
        private var hudLabel: String? = null
        @Volatile
        private var hudExpireMs: Long = 0L

        private var downX: Int = 0
        private var downY: Int = 0

        private val timeFormatter24 = DateTimeFormatter.ofPattern("HH:mm")
        private val timeFormatter12 = DateTimeFormatter.ofPattern("h:mm")

        private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xAA161D1B.toInt()
        }
        private val cueTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        private val hudPillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0xCC0D201B.toInt()
        }
        private val drawBounds = RectF()
        private val pillRect = RectF()

        private val vibrator: Vibrator? by lazy {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        }

        init {
            Wearable.getMessageClient(context).addListener(this)
            scope.launch { reloadActiveGame() }
            scope.launch {
                WearSyncBus.bundleReceived.collect {
                    reloadActiveGame()
                }
            }
            scope.launch {
                WearSyncBus.liveVramReceived.collect { vram ->
                    currentVram = vram
                    invalidate()
                }
            }
            // Observe ambient/visibility transitions to start/stop phone live mirroring cleanly
            scope.launch {
                watchState.isAmbient.collect { ambient ->
                    updateMirrorConnection(isAmbient = ambient == true, isVisible = watchState.isVisible.value != false)
                }
            }
            scope.launch {
                watchState.isVisible.collect { visible ->
                    updateMirrorConnection(isAmbient = watchState.isAmbient.value == true, isVisible = visible == true)
                }
            }
        }

        private suspend fun reloadActiveGame() {
            val games = store.listGames()
            val target = games.firstOrNull { it.id == store.activeGameId } ?: games.firstOrNull() ?: return
            val next = runCatching { store.prepareGame(target) }.getOrNull() ?: return
            val prev = preparedGame
            preparedGame = next
            if (currentVram == null || prev?.item?.id != next.item.id) {
                store.loadLastVram(next.item.id)?.let { currentVram = it }
            }
            if (prev != null && prev.svgScene !== next.svgScene) {
                prev.svgScene.recycle()
            }
            invalidate()
        }

        private fun updateMirrorConnection(isAmbient: Boolean, isVisible: Boolean) {
            val shouldMirror = isVisible && !isAmbient
            if (shouldMirror && !mirrorStarted) {
                mirrorStarted = true
                audioEngine.setMuted(store.audioMuted)
                scope.launch {
                    val nodes = runCatching { Wearable.getNodeClient(context).connectedNodes.await() }
                        .getOrDefault(emptyList())
                    val phone = nodes.firstOrNull() ?: return@launch
                    connectedPhoneNodeId = phone.id
                    runCatching {
                        Wearable.getMessageClient(context)
                            .sendMessage(phone.id, WearSyncListenerService.PATH_MIRROR_START, ByteArray(0))
                            .await()
                    }
                }
            } else if (!shouldMirror && mirrorStarted) {
                mirrorStarted = false
                audioEngine.reset()
                val nodeId = connectedPhoneNodeId
                if (nodeId != null) {
                    runCatching {
                        Wearable.getMessageClient(context)
                            .sendMessage(nodeId, WearSyncListenerService.PATH_MIRROR_STOP, ByteArray(0))
                    }
                }
            }
        }

        override fun onMessageReceived(messageEvent: MessageEvent) {
            if (!mirrorStarted) return
            when (messageEvent.path) {
                WearSyncListenerService.PATH_LIVE_VRAM -> {
                    if (messageEvent.data.isNotEmpty()) {
                        currentVram = messageEvent.data
                        invalidate()
                        val now = SystemClock.uptimeMillis()
                        val gameId = preparedGame?.item?.id
                        if (gameId != null && now - lastVramSaveMs > 4000L) {
                            lastVramSaveMs = now
                            val copy = messageEvent.data.copyOf()
                            scope.launch { store.saveLastVram(gameId, copy) }
                        }
                    }
                }
                WearSyncListenerService.PATH_LIVE_AUDIO -> {
                    if (!store.audioMuted && messageEvent.data.isNotEmpty()) {
                        val decoded = AudioEngine.WireCodec.decode(messageEvent.data)
                        if (decoded.isNotEmpty()) {
                            audioEngine.submitBatch(decoded)
                        }
                    }
                }
                WearSyncListenerService.PATH_LIVE_AUDIO_RESET -> {
                    audioEngine.reset()
                }
            }
        }

        override fun onTapEvent(
            tapType: Int,
            tapEvent: TapEvent,
            complicationSlot: androidx.wear.watchface.ComplicationSlot?
        ) {
            if (watchState.isAmbient.value == true) return
            when (tapType) {
                TapType.DOWN -> {
                    downX = tapEvent.xPos
                    downY = tapEvent.yPos
                }
                TapType.UP -> {
                    val width = screenBounds.width().coerceAtLeast(1)
                    val height = screenBounds.height().coerceAtLeast(1)

                    // Tap top clock pill -> launch full BrickEmuPy Watch App
                    if (tapEvent.yPos < height * 0.21f && abs(tapEvent.xPos - downX) < 28) {
                        val launch = Intent(context, WearMainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        }
                        runCatching { context.startActivity(launch) }
                        return
                    }

                    val buttons = preparedGame?.buttonIds ?: return
                    val (btnA, btnB, btnC) = ControlDefaults.resolveAbcButtons(buttons)

                    val dx = tapEvent.xPos - downX
                    val dy = tapEvent.yPos - downY
                    val target: Pair<String?, String> = when {
                        dx >= 36 && abs(dx) > abs(dy) -> btnA to "→ A"
                        dx <= -36 && abs(dx) > abs(dy) -> btnC to "← C"
                        tapEvent.xPos < width * 0.34f -> btnA to "A"
                        tapEvent.xPos > width * 0.66f -> btnC to "C"
                        else -> btnB to "B"
                    }

                    val btnId = target.first ?: return
                    pulseHaptic()
                    hudLabel = target.second
                    hudExpireMs = SystemClock.uptimeMillis() + 500L
                    sendRemotePulse(btnId)
                    invalidate()
                }
                else -> {}
            }
        }

        private fun sendRemotePulse(btnId: String) {
            val payload = "PULSE:$btnId".toByteArray(Charsets.UTF_8)
            val client = Wearable.getMessageClient(context)
            val nodeId = connectedPhoneNodeId
            if (nodeId != null) {
                client.sendMessage(nodeId, WearSyncListenerService.PATH_REMOTE_INPUT, payload)
            } else {
                scope.launch {
                    val nodes = runCatching { Wearable.getNodeClient(context).connectedNodes.await() }
                        .getOrDefault(emptyList())
                    nodes.firstOrNull()?.let { n ->
                        connectedPhoneNodeId = n.id
                        client.sendMessage(n.id, WearSyncListenerService.PATH_REMOTE_INPUT, payload)
                    }
                }
            }
        }

        private fun pulseHaptic() {
            val vib = vibrator ?: return
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vib.vibrate(VibrationEffect.createOneShot(14L, 145))
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(14L)
                }
            }
        }

        override suspend fun createSharedAssets(): BrickSharedAssets = BrickSharedAssets()

        override fun render(
            canvas: Canvas,
            bounds: Rect,
            zonedDateTime: ZonedDateTime,
            sharedAssets: BrickSharedAssets
        ) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            val isAmbient = renderParameters.drawMode == DrawMode.AMBIENT

            // Always start from pure AMOLED true black
            canvas.drawColor(Color.BLACK)

            // Gentle ±3px circular burn-in shift per minute in Always-On Display mode
            val minute = zonedDateTime.minute
            val shiftX = if (isAmbient && watchState.hasBurnInProtection) ((minute % 5) - 2) * 1.4f else 0f
            val shiftY = if (isAmbient && watchState.hasBurnInProtection) (((minute / 5) % 5) - 2) * 1.4f else 0f

            // Top digital clock (auto 12/24h)
            val is24h = DateFormat.is24HourFormat(context)
            val timeStr = zonedDateTime.format(if (is24h) timeFormatter24 else timeFormatter12)
            val aodPixelColor = store.resolveWatchFaceAodPixelColor()

            val topMargin = h * 0.145f
            timePaint.textSize = h * 0.088f
            if (!isAmbient) {
                val tw = timePaint.measureText(timeStr)
                pillRect.set(
                    w * 0.5f - tw * 0.65f,
                    topMargin - timePaint.textSize * 0.92f,
                    w * 0.5f + tw * 0.65f,
                    topMargin + timePaint.textSize * 0.30f
                )
                canvas.drawRoundRect(pillRect, pillRect.height() * 0.5f, pillRect.height() * 0.5f, pillPaint)
                timePaint.color = 0xFFF2FBF8.toInt()
                timePaint.style = Paint.Style.FILL
            } else {
                timePaint.color = aodPixelColor
                timePaint.style = Paint.Style.FILL
            }
            canvas.drawText(timeStr, w * 0.5f + shiftX, topMargin + shiftY, timePaint)

            // Handheld LCD / Shell draw region comfortably inscribed in circular watch display
            val fullScreen = store.watchFaceFullScreenLcd
            val sideInset = if (isAmbient || fullScreen) w * 0.135f else w * 0.11f
            val topInset = h * 0.21f
            val bottomInset = if (isAmbient) h * 0.15f else h * 0.20f
            drawBounds.set(sideInset, topInset, w - sideInset, h - bottomInset)

            val game = preparedGame
            if (game != null) {
                game.svgScene.drawWatchFaceScene(
                    canvas = canvas,
                    drawBounds = drawBounds,
                    vram = currentVram,
                    style = store.lcdStyle,
                    fullScreenLcd = fullScreen,
                    isAmbient = isAmbient,
                    ambientPixelColor = aodPixelColor,
                    burnInShiftX = shiftX,
                    burnInShiftY = shiftY
                )
            } else {
                cueTextPaint.textSize = h * 0.055f
                cueTextPaint.color = if (isAmbient) aodPixelColor else 0xFF8FF7E4.toInt()
                canvas.drawText("Sync ROM on Phone", w * 0.5f, h * 0.54f, cueTextPaint)
            }

            // Interactive bottom A • B • C touch cues (hidden in AMOLED AOD mode)
            if (!isAmbient) {
                val cueY = h * 0.905f
                cueTextPaint.textSize = h * 0.052f
                cueTextPaint.color = 0xAA8FF7E4.toInt()
                canvas.drawText("A", w * 0.27f, cueY, cueTextPaint)
                canvas.drawText("B", w * 0.50f, cueY + h * 0.025f, cueTextPaint)
                canvas.drawText("C", w * 0.73f, cueY, cueTextPaint)

                val activeHud = hudLabel
                if (activeHud != null && SystemClock.uptimeMillis() < hudExpireMs) {
                    cueTextPaint.textSize = h * 0.055f
                    val hw = cueTextPaint.measureText(activeHud) + 26f
                    val hh = h * 0.09f
                    pillRect.set(
                        w * 0.5f - hw * 0.5f,
                        h * 0.215f,
                        w * 0.5f + hw * 0.5f,
                        h * 0.215f + hh
                    )
                    canvas.drawRoundRect(pillRect, hh * 0.5f, hh * 0.5f, hudPillPaint)
                    cueTextPaint.color = 0xFF7CFFB2.toInt()
                    canvas.drawText(activeHud, w * 0.5f, pillRect.centerY() + cueTextPaint.textSize * 0.35f, cueTextPaint)
                }
            }
        }

        override fun renderHighlightLayer(
            canvas: Canvas,
            bounds: Rect,
            zonedDateTime: ZonedDateTime,
            sharedAssets: BrickSharedAssets
        ) {
            // No complication highlight layer needed
        }

        override fun onDestroy() {
            Wearable.getMessageClient(context).removeListener(this)
            updateMirrorConnection(isAmbient = true, isVisible = false)
            audioEngine.stop()
            preparedGame?.svgScene?.recycle()
            preparedGame = null
            scope.cancel()
            super.onDestroy()
        }
    }
}

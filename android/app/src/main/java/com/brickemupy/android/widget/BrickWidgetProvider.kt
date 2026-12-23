package com.brickemupy.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import com.brickemupy.android.MainActivity
import com.brickemupy.android.R
import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.data.SettingsStore
import com.brickemupy.android.emulation.EmulatorBridge
import com.brickemupy.android.model.ControlDefaults
import com.brickemupy.android.renderer.BrickSvgScene
import com.brickemupy.android.renderer.FaceplateButtonBounds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Hybrid Real-Time + Broadcast-Fallback Home Screen Widget Provider supporting BOTH:
 *  1. Framed Live Widget (header, mute/refresh pills, full SVG or full-screen LCD, quick buttons)
 *  2. Frameless On-Shell Widget (transparent aspect-preserving SVG casing with 1:1 on-shell button
 *     hitboxes + LCD tap to open full app)
 *
 * Reliability guarantees on Android 12–16:
 *  - EVERY interactive button (framed A/B/C/Mute/Refresh AND frameless on-shell SVG buttons) uses
 *    PendingIntent.getBroadcast (NEVER PendingIntent.getForegroundService!).
 *  - ALWAYS pushes a single-layout RemoteViews (NEVER RemoteViews(Map<SizeF, RemoteViews>)) so
 *    BrickWidgetLiveService's partiallyUpdateAppWidget() live frame swaps NEVER break button clicks!
 */
class BrickWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_WIDGET_BUTTON = "com.brickemupy.android.widget.ACTION_WIDGET_BUTTON"
        const val ACTION_WIDGET_REFRESH = "com.brickemupy.android.widget.ACTION_WIDGET_REFRESH"
        const val ACTION_WIDGET_TOGGLE_MUTE = "com.brickemupy.android.widget.ACTION_WIDGET_TOGGLE_MUTE"
        const val EXTRA_WIDGET_ID = "extra_widget_id"
        const val EXTRA_BUTTON_ID = "extra_button_id"
        const val EXTRA_LAUNCH_GAME_ID = "extra_launch_game_id"

        private const val MAX_WIDGET_BITMAP_PIXELS = 155_000f // ~620 KB ARGB_8888, safely below 1 MB Binder limit

        private val SVG_BTN_HIT_IDS = intArrayOf(
            R.id.svg_btn_hit_0, R.id.svg_btn_hit_1, R.id.svg_btn_hit_2, R.id.svg_btn_hit_3,
            R.id.svg_btn_hit_4, R.id.svg_btn_hit_5, R.id.svg_btn_hit_6, R.id.svg_btn_hit_7,
            R.id.svg_btn_hit_8, R.id.svg_btn_hit_9, R.id.svg_btn_hit_10, R.id.svg_btn_hit_11,
            R.id.svg_btn_hit_12, R.id.svg_btn_hit_13, R.id.svg_btn_hit_14, R.id.svg_btn_hit_15
        )

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun refreshAllWidgets(context: Context) {
            val appCtx = context.applicationContext
            val mgr = AppWidgetManager.getInstance(appCtx)
            val ids = mgr.getAppWidgetIds(ComponentName(appCtx, BrickWidgetProvider::class.java))
            if (ids.isEmpty()) return
            for (id in ids) {
                scope.launch {
                    renderAndPushWidget(appCtx, mgr, id, pressButtonId = null, forceStep = false, scene = null, vramOverride = null)
                }
            }
            BrickWidgetLiveService.startOrSync(appCtx)
        }

        fun updateWidgetNow(context: Context, appWidgetId: Int) {
            val appCtx = context.applicationContext
            val mgr = AppWidgetManager.getInstance(appCtx)
            scope.launch {
                renderAndPushWidget(appCtx, mgr, appWidgetId, pressButtonId = null, forceStep = true, scene = null, vramOverride = null)
                BrickWidgetLiveService.startOrSync(appCtx, appWidgetId)
            }
        }

        fun computeAspectPreservingBitmapSize(
            scene: BrickSvgScene,
            fullScreenLcd: Boolean
        ): Pair<Int, Int> {
            val aspect = if (fullScreenLcd) {
                val lcd = scene.lcdDisplayBounds
                (lcd.width() / lcd.height().coerceAtLeast(1f)).coerceIn(0.30f, 3.5f)
            } else {
                (scene.viewBoxWidth / scene.viewBoxHeight.coerceAtLeast(1f)).coerceIn(0.30f, 3.5f)
            }
            // Scale BOTH dimensions together so bmpW/bmpH ALWAYS matches aspect (zero internal letterbox!)
            var h = sqrt(MAX_WIDGET_BITMAP_PIXELS / aspect)
            var w = h * aspect
            val maxW = 520f
            val maxH = 580f
            if (w > maxW) {
                val k = maxW / w
                w *= k
                h *= k
            }
            if (h > maxH) {
                val k = maxH / h
                w *= k
                h *= k
            }
            val bmpW = w.roundToInt().coerceAtLeast(120)
            val bmpH = h.roundToInt().coerceAtLeast(120)
            return bmpW to bmpH
        }

        /**
         * Selects clickable on-shell SVG buttons for the frameless widget, excluding full-screen
         * sensor frames (screenFrame) and oversized decorative bounds so real physical shell buttons
         * are never obscured, and sorting largest-first so compact tactile buttons sit on top.
         */
        internal fun filterInteractiveShellButtons(
            buttons: List<FaceplateButtonBounds>,
            viewBoxWidth: Float,
            viewBoxHeight: Float
        ): List<FaceplateButtonBounds> {
            val totalArea = (viewBoxWidth * viewBoxHeight).coerceAtLeast(1f)
            return buttons
                .filter { b ->
                    !b.buttonId.equals("screenFrame", ignoreCase = true) &&
                        !b.bounds.isEmpty &&
                        (b.bounds.width() * b.bounds.height()) < totalArea * 0.48f
                }
                .sortedByDescending { it.bounds.width() * it.bounds.height() }
        }

        private fun resolveCurrentWidgetSizeDp(context: Context, opts: Bundle): Pair<Float, Float> {
            val isLand = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                @Suppress("DEPRECATION")
                val sizes = opts.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                if (!sizes.isNullOrEmpty()) {
                    val chosen = if (isLand) {
                        sizes.maxByOrNull { it.width - it.height } ?: sizes.first()
                    } else {
                        sizes.maxByOrNull { it.height - it.width } ?: sizes.first()
                    }
                    if (chosen.width >= 40f && chosen.height >= 40f) {
                        return chosen.width to chosen.height
                    }
                }
            }
            val wDp = opts.getInt(
                if (isLand) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,
                200
            ).toFloat().coerceAtLeast(96f)
            val hDp = opts.getInt(
                if (isLand) AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT,
                260
            ).toFloat().coerceAtLeast(96f)
            // Conservative 6dp inset on fallback metrics so widget_shell_stage never clips on launcher padding
            return (wDp - 6f).coerceAtLeast(88f) to (hDp - 6f).coerceAtLeast(88f)
        }

        /**
         * Computes non-overlapping, accurately centered button hitboxes (left, top, width, height) in
         * widget_shell_stage dp coordinates so neighboring shell buttons (e.g. Tamagotchi A/B/C) never
         * drift off their drawn icons or steal clicks from each other.
         */
        internal fun computeStageButtonHitboxes(
            buttons: List<FaceplateButtonBounds>,
            stageW: Float,
            stageH: Float,
            svgScale: Float
        ): List<FloatArray> {
            val centersX = FloatArray(buttons.size)
            val centersY = FloatArray(buttons.size)
            val rawWs = FloatArray(buttons.size)
            val rawHs = FloatArray(buttons.size)
            for (i in buttons.indices) {
                val b = buttons[i].bounds
                rawWs[i] = (b.width() * svgScale).coerceAtLeast(6f)
                rawHs[i] = (b.height() * svgScale).coerceAtLeast(6f)
                centersX[i] = (b.left + b.right) * 0.5f * svgScale
                centersY[i] = (b.top + b.bottom) * 0.5f * svgScale
            }

            val minTapDp = 28f
            val result = ArrayList<FloatArray>(buttons.size)
            for (i in buttons.indices) {
                var maxAllowedW = stageW
                var maxAllowedH = stageH
                for (j in buttons.indices) {
                    if (i == j) continue
                    val dx = kotlin.math.abs(centersX[i] - centersX[j])
                    val dy = kotlin.math.abs(centersY[i] - centersY[j])
                    // Same horizontal band -> prevent X overlap across the midpoint
                    if (dy < max(rawHs[i], rawHs[j]) * 1.4f && dx > 1f) {
                        maxAllowedW = kotlin.math.min(maxAllowedW, dx * 0.94f)
                    }
                    // Same vertical column -> prevent Y overlap across the midpoint
                    if (dx < max(rawWs[i], rawWs[j]) * 1.4f && dy > 1f) {
                        maxAllowedH = kotlin.math.min(maxAllowedH, dy * 0.94f)
                    }
                }
                val desiredW = max(rawWs[i] * 1.18f, minTapDp)
                val desiredH = max(rawHs[i] * 1.18f, minTapDp)
                val hitW = desiredW.coerceAtMost(max(rawWs[i], maxAllowedW)).coerceAtMost(stageW)
                val hitH = desiredH.coerceAtMost(max(rawHs[i], maxAllowedH)).coerceAtMost(stageH)
                val leftDp = (centersX[i] - hitW * 0.5f).coerceIn(0f, (stageW - hitW).coerceAtLeast(0f))
                val topDp = (centersY[i] - hitH * 0.5f).coerceIn(0f, (stageH - hitH).coerceAtLeast(0f))
                result.add(floatArrayOf(leftDp, topDp, hitW, hitH))
            }
            return result
        }

        private fun buildFramelessRemoteViews(
            context: Context,
            appWidgetId: Int,
            wDp: Float,
            hDp: Float,
            scene: BrickSvgScene,
            bmp: Bitmap,
            launchPi: PendingIntent
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_brick_frameless)
            views.setImageViewBitmap(R.id.widget_device_image, bmp)

            val safeW = wDp.coerceAtLeast(88f)
            val safeH = hDp.coerceAtLeast(88f)
            val (_, _, svgScale) = scene.computeDeviceFitTransform(safeW, safeH)
            val stageW = (scene.viewBoxWidth * svgScale).coerceIn(48f, safeW)
            val stageH = (scene.viewBoxHeight * svgScale).coerceIn(48f, safeH)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Lock widget_shell_stage to exact SVG aspect dimensions (centered inside launcher cell).
                // Because widget_device_image AND every button hitbox live inside widget_shell_stage,
                // their coordinate spaces are 100% locked together even if the launcher adds padding!
                views.setViewLayoutWidth(R.id.widget_shell_stage, stageW, TypedValue.COMPLEX_UNIT_DIP)
                views.setViewLayoutHeight(R.id.widget_shell_stage, stageH, TypedValue.COMPLEX_UNIT_DIP)

                // Direct LCD screen tap target opens MainActivity straight into this handheld
                val lcd = scene.lcdDisplayBounds
                val lcdL = (lcd.left * svgScale).coerceIn(0f, (stageW - 12f).coerceAtLeast(0f))
                val lcdT = (lcd.top * svgScale).coerceIn(0f, (stageH - 12f).coerceAtLeast(0f))
                val lcdW = (lcd.width() * svgScale).coerceIn(20f, (stageW - lcdL).coerceAtLeast(20f))
                val lcdH = (lcd.height() * svgScale).coerceIn(20f, (stageH - lcdT).coerceAtLeast(20f))

                views.setViewVisibility(R.id.svg_lcd_hit, View.VISIBLE)
                views.setViewLayoutMargin(R.id.svg_lcd_hit, RemoteViews.MARGIN_LEFT, lcdL, TypedValue.COMPLEX_UNIT_DIP)
                views.setViewLayoutMargin(R.id.svg_lcd_hit, RemoteViews.MARGIN_TOP, lcdT, TypedValue.COMPLEX_UNIT_DIP)
                views.setViewLayoutWidth(R.id.svg_lcd_hit, lcdW, TypedValue.COMPLEX_UNIT_DIP)
                views.setViewLayoutHeight(R.id.svg_lcd_hit, lcdH, TypedValue.COMPLEX_UNIT_DIP)
                views.setOnClickPendingIntent(R.id.svg_lcd_hit, launchPi)

                // Map up to 16 independent on-shell button hitboxes 1:1 over the drawn SVG buttons
                // using reliable BroadcastReceiver PendingIntents (NEVER getForegroundService!)
                val buttons = filterInteractiveShellButtons(scene.buttonBounds, scene.viewBoxWidth, scene.viewBoxHeight)
                    .take(SVG_BTN_HIT_IDS.size)
                val hitboxes = computeStageButtonHitboxes(buttons, stageW, stageH, svgScale)

                for (i in SVG_BTN_HIT_IDS.indices) {
                    val hitId = SVG_BTN_HIT_IDS[i]
                    val btn = buttons.getOrNull(i)
                    val rect = hitboxes.getOrNull(i)
                    if (btn != null && rect != null) {
                        views.setViewVisibility(hitId, View.VISIBLE)
                        views.setViewLayoutMargin(hitId, RemoteViews.MARGIN_LEFT, rect[0], TypedValue.COMPLEX_UNIT_DIP)
                        views.setViewLayoutMargin(hitId, RemoteViews.MARGIN_TOP, rect[1], TypedValue.COMPLEX_UNIT_DIP)
                        views.setViewLayoutWidth(hitId, rect[2], TypedValue.COMPLEX_UNIT_DIP)
                        views.setViewLayoutHeight(hitId, rect[3], TypedValue.COMPLEX_UNIT_DIP)
                        views.setContentDescription(hitId, ControlDefaults.friendlyLabel(btn.buttonId))

                        val btnIntent = Intent(context, BrickWidgetProvider::class.java).apply {
                            action = ACTION_WIDGET_BUTTON
                            putExtra(EXTRA_WIDGET_ID, appWidgetId)
                            putExtra(EXTRA_BUTTON_ID, btn.buttonId)
                        }
                        views.setOnClickPendingIntent(
                            hitId,
                            PendingIntent.getBroadcast(
                                context,
                                appWidgetId * 100 + 20 + i,
                                btnIntent,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                        )
                    } else {
                        views.setViewVisibility(hitId, View.GONE)
                    }
                }
            } else {
                // Pre-Android 12 fallback: tap device to open full app
                views.setOnClickPendingIntent(R.id.widget_device_image, launchPi)
                views.setViewVisibility(R.id.svg_lcd_hit, View.GONE)
                for (hitId in SVG_BTN_HIT_IDS) {
                    views.setViewVisibility(hitId, View.GONE)
                }
            }
            return views
        }

        internal suspend fun renderAndPushWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            pressButtonId: String?,
            forceStep: Boolean,
            scene: BrickSvgScene? = null,
            vramOverride: ByteArray? = null,
            optionsOverride: Bundle? = null
        ) {
            val settingsStore = SettingsStore(context)
            val prefs = runCatching { settingsStore.stateFlow.first() }.getOrNull() ?: return
            val repo = GameRepository(context)
            val catalog = runCatching { repo.loadCatalog(prefs) }.getOrDefault(emptyList())

            val widgetCfg = WidgetPreferences.load(context, appWidgetId)
            val targetGame = catalog.firstOrNull { it.id == widgetCfg?.gameId && it.isPlayable }
                ?: catalog.firstOrNull { it.id == prefs.lastGameId && it.isPlayable }
                ?: catalog.firstOrNull { it.isPlayable }

            if (targetGame == null) {
                val emptyViews = RemoteViews(context.packageName, R.layout.widget_brick)
                emptyViews.setTextViewText(R.id.widget_title, "Emugotchi")
                appWidgetManager.updateAppWidget(appWidgetId, emptyViews)
                return
            }

            val frameless = widgetCfg?.framelessSvgButtons ?: false
            val fullScreenLcd = (widgetCfg?.fullScreenLcd ?: false) && !frameless
            val showQuickBtns = widgetCfg?.showQuickButtons ?: true
            val soundEnabled = widgetCfg?.soundEnabled ?: true

            var ownedScene: BrickSvgScene? = null
            var resolvedConfigJson: String? = null
            val activeScene = scene ?: run {
                val prepared = runCatching { repo.prepareSession(targetGame, prefs) }.getOrNull() ?: run {
                    val fallbackViews = RemoteViews(context.packageName, R.layout.widget_brick)
                    fallbackViews.setTextViewText(R.id.widget_title, targetGame.displayName)
                    appWidgetManager.updateAppWidget(appWidgetId, fallbackViews)
                    return
                }
                ownedScene = prepared.svgScene
                resolvedConfigJson = prepared.resolvedConfigJson
                prepared.svgScene
            }

            try {
                var vram = vramOverride ?: repo.loadVramSnapshot(targetGame.id)
                if ((pressButtonId != null || forceStep || vram == null) && vramOverride == null) {
                    val cfgJson = resolvedConfigJson ?: runCatching { repo.prepareSession(targetGame, prefs) }.getOrNull()?.also {
                        it.svgScene.recycle()
                    }?.resolvedConfigJson
                    if (cfgJson != null) {
                        val bridge = EmulatorBridge(context)
                        val savedState = repo.loadStateBytes(targetGame.id)
                        val stepResult = bridge.runHeadlessSnapshot(
                            configJson = cfgJson,
                            stateBytes = savedState,
                            pressButton = pressButtonId ?: "",
                            stepMs = if (pressButtonId != null) 220 else 160
                        )
                        if (stepResult != null) {
                            vram = stepResult.first
                            repo.saveVramSnapshot(targetGame.id, stepResult.first)
                            repo.saveStateBytes(targetGame.id, stepResult.second)
                        }
                    }
                }

                val (pxW, pxH) = computeAspectPreservingBitmapSize(activeScene, fullScreenLcd)
                val bmp = activeScene.renderCompositeBitmap(
                    outWidth = pxW,
                    outHeight = pxH,
                    vram = vram,
                    style = prefs.lcdStyleFor(targetGame.id),
                    fullScreenLcd = fullScreenLcd
                )

                val launchIntent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(EXTRA_LAUNCH_GAME_ID, targetGame.id)
                }
                val launchPi = PendingIntent.getActivity(
                    context,
                    appWidgetId * 100 + 1,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                if (frameless) {
                    val opts = optionsOverride ?: appWidgetManager.getAppWidgetOptions(appWidgetId)
                    val (wDp, hDp) = resolveCurrentWidgetSizeDp(context, opts)
                    val rv = buildFramelessRemoteViews(
                        context = context,
                        appWidgetId = appWidgetId,
                        wDp = wDp,
                        hDp = hDp,
                        scene = activeScene,
                        bmp = bmp,
                        launchPi = launchPi
                    )
                    appWidgetManager.updateAppWidget(appWidgetId, rv)
                    return
                }

                val views = RemoteViews(context.packageName, R.layout.widget_brick)
                views.setTextViewText(R.id.widget_title, targetGame.displayName)
                views.setTextViewText(R.id.widget_btn_mute, if (soundEnabled) "🔊" else "🔇")
                views.setImageViewBitmap(R.id.widget_device_image, bmp)
                views.setOnClickPendingIntent(R.id.widget_device_image, launchPi)
                views.setOnClickPendingIntent(R.id.widget_title, launchPi)

                // Mute toggle -> reliable BroadcastReceiver PendingIntent
                val muteIntent = Intent(context, BrickWidgetProvider::class.java).apply {
                    action = ACTION_WIDGET_TOGGLE_MUTE
                    putExtra(EXTRA_WIDGET_ID, appWidgetId)
                }
                views.setOnClickPendingIntent(
                    R.id.widget_btn_mute,
                    PendingIntent.getBroadcast(
                        context,
                        appWidgetId * 100 + 2,
                        muteIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )

                // Refresh / wake live widget -> reliable BroadcastReceiver PendingIntent
                val refreshIntent = Intent(context, BrickWidgetProvider::class.java).apply {
                    action = ACTION_WIDGET_REFRESH
                    putExtra(EXTRA_WIDGET_ID, appWidgetId)
                }
                views.setOnClickPendingIntent(
                    R.id.widget_btn_refresh,
                    PendingIntent.getBroadcast(
                        context,
                        appWidgetId * 100 + 3,
                        refreshIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )

                // Interactive handheld quick buttons (A / B / C) -> reliable BroadcastReceiver PendingIntents
                val btnSlots = listOf(R.id.widget_btn_1, R.id.widget_btn_2, R.id.widget_btn_3)
                val primaryBtns = selectPrimaryWidgetButtons(targetGame.buttons.map { it.name })
                if (showQuickBtns && primaryBtns.isNotEmpty()) {
                    views.setViewVisibility(R.id.widget_controls_row, View.VISIBLE)
                    btnSlots.forEachIndexed { index, viewId ->
                        val btnId = primaryBtns.getOrNull(index)
                        if (btnId != null) {
                            views.setViewVisibility(viewId, View.VISIBLE)
                            views.setTextViewText(viewId, ControlDefaults.friendlyLabel(btnId))
                            val btnIntent = Intent(context, BrickWidgetProvider::class.java).apply {
                                action = ACTION_WIDGET_BUTTON
                                putExtra(EXTRA_WIDGET_ID, appWidgetId)
                                putExtra(EXTRA_BUTTON_ID, btnId)
                            }
                            views.setOnClickPendingIntent(
                                viewId,
                                PendingIntent.getBroadcast(
                                    context,
                                    appWidgetId * 100 + 10 + index,
                                    btnIntent,
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                )
                            )
                        } else {
                            views.setViewVisibility(viewId, View.GONE)
                        }
                    }
                } else {
                    views.setViewVisibility(R.id.widget_controls_row, View.GONE)
                }

                appWidgetManager.updateAppWidget(appWidgetId, views)
            } finally {
                ownedScene?.recycle()
            }
        }

        private fun selectPrimaryWidgetButtons(allButtons: List<String>): List<String> {
            val (btnA, btnB, btnC) = ControlDefaults.resolveAbcButtons(allButtons)
            return listOfNotNull(btnA, btnB, btnC).distinct().take(3)
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pendingResult = goAsync()
        val appCtx = context.applicationContext
        scope.launch {
            try {
                for (id in appWidgetIds) {
                    renderAndPushWidget(appCtx, appWidgetManager, id, pressButtonId = null, forceStep = false)
                }
                BrickWidgetLiveService.startOrSync(appCtx)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        val pendingResult = goAsync()
        val appCtx = context.applicationContext
        scope.launch {
            try {
                renderAndPushWidget(
                    context = appCtx,
                    appWidgetManager = appWidgetManager,
                    appWidgetId = appWidgetId,
                    pressButtonId = null,
                    forceStep = false,
                    optionsOverride = newOptions
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        val appCtx = context.applicationContext
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                refreshAllWidgets(appCtx)
            }
            ACTION_WIDGET_BUTTON -> {
                val widgetId = intent.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                val btnId = intent.getStringExtra(EXTRA_BUTTON_ID)
                if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID || btnId.isNullOrBlank()) return

                // Fast path: live service is already running in-process -> instant tap + audio + live frame!
                if (BrickWidgetLiveService.dispatchButtonPressDirect(widgetId, btnId)) {
                    return
                }
                // Guaranteed fallback: step immediately via broadcast goAsync(), then wake live service
                val pendingResult = goAsync()
                val mgr = AppWidgetManager.getInstance(appCtx)
                scope.launch {
                    try {
                        renderAndPushWidget(appCtx, mgr, widgetId, pressButtonId = btnId, forceStep = true)
                        BrickWidgetLiveService.forceWakeAndSync(appCtx, widgetId)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
            ACTION_WIDGET_TOGGLE_MUTE -> {
                val widgetId = intent.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
                val nextSound = !(WidgetPreferences.load(appCtx, widgetId)?.soundEnabled ?: true)
                WidgetPreferences.setSoundEnabled(appCtx, widgetId, nextSound)
                if (BrickWidgetLiveService.applyMuteDirect(widgetId, nextSound)) {
                    return
                }
                val pendingResult = goAsync()
                val mgr = AppWidgetManager.getInstance(appCtx)
                scope.launch {
                    try {
                        renderAndPushWidget(appCtx, mgr, widgetId, pressButtonId = null, forceStep = false)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
            ACTION_WIDGET_REFRESH -> {
                val widgetId = intent.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
                val pendingResult = goAsync()
                val mgr = AppWidgetManager.getInstance(appCtx)
                scope.launch {
                    try {
                        renderAndPushWidget(appCtx, mgr, widgetId, pressButtonId = null, forceStep = true)
                        BrickWidgetLiveService.forceWakeAndSync(appCtx, widgetId)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        for (id in appWidgetIds) {
            WidgetPreferences.delete(context, id)
            BrickWidgetLiveService.notifyWidgetDeleted(context.applicationContext, id)
        }
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        BrickWidgetLiveService.stopService(context.applicationContext)
    }
}

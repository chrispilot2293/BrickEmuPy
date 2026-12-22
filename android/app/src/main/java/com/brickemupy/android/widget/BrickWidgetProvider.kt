package com.brickemupy.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import com.brickemupy.android.MainActivity
import com.brickemupy.android.R
import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.data.SettingsStore
import com.brickemupy.android.model.ControlDefaults
import com.brickemupy.android.renderer.BrickSvgScene
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Home Screen AppWidgetProvider supporting:
 *  - Real-time live display + live audio via BrickWidgetLiveService
 *  - Frameless SVG Controls Mode (transparent floating handheld with touch hitboxes mapped 1:1
 *    directly onto the drawn SVG buttons, and LCD screen tap to open the full app)
 *  - Framed Mode (with optional Full-Screen LCD, quick bottom buttons, mute toggle, and refresh)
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

        private val SVG_BTN_WRAP_IDS = intArrayOf(
            R.id.svg_btn_wrap_0, R.id.svg_btn_wrap_1, R.id.svg_btn_wrap_2, R.id.svg_btn_wrap_3,
            R.id.svg_btn_wrap_4, R.id.svg_btn_wrap_5, R.id.svg_btn_wrap_6, R.id.svg_btn_wrap_7,
            R.id.svg_btn_wrap_8, R.id.svg_btn_wrap_9, R.id.svg_btn_wrap_10, R.id.svg_btn_wrap_11,
            R.id.svg_btn_wrap_12, R.id.svg_btn_wrap_13, R.id.svg_btn_wrap_14, R.id.svg_btn_wrap_15
        )
        private val SVG_BTN_HIT_IDS = intArrayOf(
            R.id.svg_btn_hit_0, R.id.svg_btn_hit_1, R.id.svg_btn_hit_2, R.id.svg_btn_hit_3,
            R.id.svg_btn_hit_4, R.id.svg_btn_hit_5, R.id.svg_btn_hit_6, R.id.svg_btn_hit_7,
            R.id.svg_btn_hit_8, R.id.svg_btn_hit_9, R.id.svg_btn_hit_10, R.id.svg_btn_hit_11,
            R.id.svg_btn_hit_12, R.id.svg_btn_hit_13, R.id.svg_btn_hit_14, R.id.svg_btn_hit_15
        )

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun refreshAllWidgets(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, BrickWidgetProvider::class.java))
            if (ids.isEmpty()) return
            BrickWidgetLiveService.startOrSync(context.applicationContext)
        }

        fun updateWidgetNow(context: Context, appWidgetId: Int) {
            val appCtx = context.applicationContext
            val mgr = AppWidgetManager.getInstance(appCtx)
            scope.launch {
                pushFullWidgetLayout(appCtx, mgr, appWidgetId, scene = null, vram = null)
                BrickWidgetLiveService.startOrSync(appCtx, appWidgetId)
            }
        }

        /**
         * Returns the estimated on-screen widget pixel size (widthPx, heightPx) from launcher options.
         */
        fun getWidgetScreenPixels(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ): Pair<Int, Int> {
            val opts = appWidgetManager.getAppWidgetOptions(appWidgetId)
            val isLandscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val dpW = if (isLandscape) {
                opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 220)
            } else {
                opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 200)
            }.coerceIn(110, 560)
            val dpH = if (isLandscape) {
                opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 240)
            } else {
                opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 300)
            }.coerceIn(120, 720)

            val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
            val pxW = (dpW * density).roundToInt().coerceAtLeast(180)
            val pxH = (dpH * density).roundToInt().coerceAtLeast(180)
            return pxW to pxH
        }

        /**
         * Computes a Binder-safe composite Bitmap size matching the widget's exact aspect ratio.
         */
        fun computeBitmapSize(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            frameless: Boolean
        ): Pair<Int, Int> {
            val (rawW, rawH) = getWidgetScreenPixels(context, appWidgetManager, appWidgetId)
            val targetH = if (frameless) rawH else (rawH * 0.78f).roundToInt().coerceAtLeast(180)
            val pixels = rawW.toFloat() * targetH.toFloat()
            val downscale = if (pixels > MAX_WIDGET_BITMAP_PIXELS) {
                sqrt(MAX_WIDGET_BITMAP_PIXELS / pixels)
            } else {
                1f
            }
            val bmpW = (rawW * downscale).roundToInt().coerceIn(160, 560)
            val bmpH = (targetH * downscale).roundToInt().coerceIn(160, 680)
            return bmpW to bmpH
        }

        /**
         * Builds and pushes the full RemoteViews tree (either Frameless SVG-button-mapped layout
         * or Framed layout with header/mute/quick buttons).
         */
        internal suspend fun pushFullWidgetLayout(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            scene: BrickSvgScene?,
            vram: ByteArray?
        ) {
            val settingsStore = SettingsStore(context)
            val prefs = runCatching { settingsStore.stateFlow.first() }.getOrNull() ?: return
            val repo = GameRepository(context)
            val catalog = runCatching { repo.loadCatalog(prefs) }.getOrDefault(emptyList())

            val widgetCfg = WidgetPreferences.load(context, appWidgetId)
            val targetGame = catalog.firstOrNull { it.id == widgetCfg?.gameId && it.isPlayable }
                ?: catalog.firstOrNull { it.id == prefs.lastGameId && it.isPlayable }
                ?: catalog.firstOrNull { it.isPlayable }
                ?: return

            val frameless = widgetCfg?.framelessSvgButtons ?: false
            val fullScreenLcd = (widgetCfg?.fullScreenLcd ?: false) && !frameless
            val showQuickBtns = widgetCfg?.showQuickButtons ?: true
            val soundEnabled = widgetCfg?.soundEnabled ?: true

            var ownedScene: BrickSvgScene? = null
            val activeScene = scene ?: run {
                val prepared = runCatching { repo.prepareSession(targetGame, prefs) }.getOrNull() ?: return
                ownedScene = prepared.svgScene
                prepared.svgScene
            }

            try {
                val activeVram = vram ?: repo.loadVramSnapshot(targetGame.id)
                val (bmpW, bmpH) = computeBitmapSize(context, appWidgetManager, appWidgetId, frameless)
                val bmp = activeScene.renderCompositeBitmap(
                    outWidth = bmpW,
                    outHeight = bmpH,
                    vram = activeVram,
                    style = prefs.lcdStyle,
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
                    val views = RemoteViews(context.packageName, R.layout.widget_brick_frameless)
                    views.setImageViewBitmap(R.id.widget_device_image, bmp)

                    val (widgetPxW, widgetPxH) = getWidgetScreenPixels(context, appWidgetManager, appWidgetId)
                    val (svgLeft, svgTop, svgScale) = activeScene.computeDeviceFitTransform(
                        widgetPxW.toFloat(),
                        widgetPxH.toFloat()
                    )
                    val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
                    val minTapPx = (24f * density)

                    // Map LCD screen region -> tap LCD to launch full BrickEmuPy app
                    val lcd = activeScene.lcdDisplayBounds
                    val lcdL = (svgLeft + lcd.left * svgScale).roundToInt().coerceIn(0, widgetPxW - 1)
                    val lcdT = (svgTop + lcd.top * svgScale).roundToInt().coerceIn(0, widgetPxH - 1)
                    val lcdR = (svgLeft + lcd.right * svgScale).roundToInt().coerceIn(lcdL + 1, widgetPxW)
                    val lcdB = (svgTop + lcd.bottom * svgScale).roundToInt().coerceIn(lcdT + 1, widgetPxH)
                    views.setViewPadding(
                        R.id.svg_lcd_wrap,
                        lcdL,
                        lcdT,
                        (widgetPxW - lcdR).coerceAtLeast(0),
                        (widgetPxH - lcdB).coerceAtLeast(0)
                    )
                    views.setOnClickPendingIntent(R.id.svg_lcd_hit, launchPi)

                    // Map up to 16 SVG drawn buttons 1:1 onto transparent interactive hitboxes!
                    val buttons = activeScene.buttonBounds.take(SVG_BTN_WRAP_IDS.size)
                    for (i in SVG_BTN_WRAP_IDS.indices) {
                        val wrapId = SVG_BTN_WRAP_IDS[i]
                        val hitId = SVG_BTN_HIT_IDS[i]
                        val btn = buttons.getOrNull(i)
                        if (btn != null) {
                            val rawL = svgLeft + btn.bounds.left * svgScale
                            val rawT = svgTop + btn.bounds.top * svgScale
                            val rawR = svgLeft + btn.bounds.right * svgScale
                            val rawB = svgTop + btn.bounds.bottom * svgScale
                            val cx = (rawL + rawR) * 0.5f
                            val cy = (rawT + rawB) * 0.5f
                            val halfW = max((rawR - rawL) * 0.55f, minTapPx * 0.5f)
                            val halfH = max((rawB - rawT) * 0.55f, minTapPx * 0.5f)

                            val padL = (cx - halfW).roundToInt().coerceIn(0, widgetPxW - 4)
                            val padT = (cy - halfH).roundToInt().coerceIn(0, widgetPxH - 4)
                            val rightEdge = (cx + halfW).roundToInt().coerceIn(padL + 4, widgetPxW)
                            val bottomEdge = (cy + halfH).roundToInt().coerceIn(padT + 4, widgetPxH)
                            val padR = (widgetPxW - rightEdge).coerceAtLeast(0)
                            val padB = (widgetPxH - bottomEdge).coerceAtLeast(0)

                            views.setViewVisibility(wrapId, View.VISIBLE)
                            views.setViewPadding(wrapId, padL, padT, padR, padB)
                            views.setContentDescription(hitId, ControlDefaults.friendlyLabel(btn.buttonId))

                            val btnIntent = Intent(context, BrickWidgetProvider::class.java).apply {
                                action = ACTION_WIDGET_BUTTON
                                putExtra(EXTRA_WIDGET_ID, appWidgetId)
                                putExtra(EXTRA_BUTTON_ID, btn.buttonId)
                            }
                            val btnPi = PendingIntent.getBroadcast(
                                context,
                                appWidgetId * 100 + 10 + i,
                                btnIntent,
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                            views.setOnClickPendingIntent(hitId, btnPi)
                        } else {
                            views.setViewVisibility(wrapId, View.GONE)
                        }
                    }

                    appWidgetManager.updateAppWidget(appWidgetId, views)
                } else {
                    val views = RemoteViews(context.packageName, R.layout.widget_brick)
                    views.setTextViewText(R.id.widget_title, targetGame.displayName)
                    views.setImageViewBitmap(R.id.widget_device_image, bmp)
                    views.setOnClickPendingIntent(R.id.widget_device_image, launchPi)
                    views.setOnClickPendingIntent(R.id.widget_title, launchPi)

                    // Sound mute/unmute toggle pill
                    views.setTextViewText(R.id.widget_btn_mute, if (soundEnabled) "🔊" else "🔇")
                    val muteIntent = Intent(context, BrickWidgetProvider::class.java).apply {
                        action = ACTION_WIDGET_TOGGLE_MUTE
                        putExtra(EXTRA_WIDGET_ID, appWidgetId)
                    }
                    val mutePi = PendingIntent.getBroadcast(
                        context,
                        appWidgetId * 100 + 2,
                        muteIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    views.setOnClickPendingIntent(R.id.widget_btn_mute, mutePi)

                    // Refresh / Restart live widget pill
                    val refreshIntent = Intent(context, BrickWidgetProvider::class.java).apply {
                        action = ACTION_WIDGET_REFRESH
                        putExtra(EXTRA_WIDGET_ID, appWidgetId)
                    }
                    val refreshPi = PendingIntent.getBroadcast(
                        context,
                        appWidgetId * 100 + 3,
                        refreshIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    views.setOnClickPendingIntent(R.id.widget_btn_refresh, refreshPi)

                    // Interactive bottom quick buttons (up to 3 primary buttons)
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
                                val btnPi = PendingIntent.getBroadcast(
                                    context,
                                    appWidgetId * 100 + 10 + index,
                                    btnIntent,
                                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                                )
                                views.setOnClickPendingIntent(viewId, btnPi)
                            } else {
                                views.setViewVisibility(viewId, View.GONE)
                            }
                        }
                    } else {
                        views.setViewVisibility(R.id.widget_controls_row, View.GONE)
                    }

                    appWidgetManager.updateAppWidget(appWidgetId, views)
                }
            } finally {
                ownedScene?.recycle()
            }
        }

        private fun selectPrimaryWidgetButtons(allButtons: List<String>): List<String> {
            if (allButtons.size <= 3) return allButtons
            val preferred = mutableListOf<String>()
            val findMatch: (List<String>) -> String? = { keys ->
                allButtons.firstOrNull { b -> keys.any { b.lowercase().contains(it) } && b !in preferred }
            }
            findMatch(listOf("btna", "left", "select"))?.let { preferred.add(it) }
            findMatch(listOf("btnb", "rotate", "action", "fire", "start", "down"))?.let { preferred.add(it) }
            findMatch(listOf("btnc", "right", "cancel", "reset"))?.let { preferred.add(it) }
            for (b in allButtons) {
                if (preferred.size >= 3) break
                if (b !in preferred) preferred.add(b)
            }
            return preferred.take(3)
        }
    }

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val pendingResult = goAsync()
        val appCtx = context.applicationContext
        scope.launch {
            try {
                for (id in appWidgetIds) {
                    pushFullWidgetLayout(appCtx, appWidgetManager, id, scene = null, vram = null)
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
        BrickWidgetLiveService.notifyWidgetResized(context.applicationContext, appWidgetId)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        val widgetId = intent.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        when (action) {
            ACTION_WIDGET_BUTTON -> {
                val btnId = intent.getStringExtra(EXTRA_BUTTON_ID) ?: return
                if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    BrickWidgetLiveService.sendButtonPress(context.applicationContext, widgetId, btnId)
                }
            }
            ACTION_WIDGET_TOGGLE_MUTE -> {
                if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    BrickWidgetLiveService.toggleMute(context.applicationContext, widgetId)
                }
            }
            ACTION_WIDGET_REFRESH -> {
                if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    BrickWidgetLiveService.startOrSync(context.applicationContext, widgetId)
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
        val stopIntent = Intent(context.applicationContext, BrickWidgetLiveService::class.java).apply {
            action = BrickWidgetLiveService.ACTION_STOP_SERVICE
        }
        runCatching { context.applicationContext.startService(stopIntent) }
    }
}

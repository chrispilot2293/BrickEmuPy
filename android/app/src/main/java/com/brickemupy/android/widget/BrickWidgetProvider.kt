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
import com.brickemupy.android.model.ControlDefaults
import com.brickemupy.android.renderer.BrickSvgScene
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Home Screen AppWidgetProvider supporting:
 *  - Real-time live display + live audio via BrickWidgetLiveService
 *  - Frameless SVG Controls Mode: preserves exact SVG aspect ratio (fitCenter, never squished!),
 *    uses Android 12+ OPTION_APPWIDGET_SIZES + RemoteViews(sizeMapping) with flat layout-margin
 *    hitboxes positioned 1:1 over every drawn SVG button, and PendingIntent.getForegroundService
 *    so every tap works reliably on Android 12–16!
 *  - Framed Mode (with mute toggle, quick bottom buttons, optional Full-Screen LCD, and refresh)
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
         * Computes a Binder-safe composite Bitmap size matching the **exact SVG aspect ratio**
         * (or LCD aspect ratio in Full-Screen LCD mode) so fitCenter NEVER squishes the image.
         */
        fun computeAspectPreservingBitmapSize(
            scene: BrickSvgScene,
            fullScreenLcd: Boolean
        ): Pair<Int, Int> {
            val aspect = if (fullScreenLcd) {
                val lcd = scene.lcdDisplayBounds
                (lcd.width() / lcd.height().coerceAtLeast(1f)).coerceIn(0.45f, 2.2f)
            } else {
                (scene.viewBoxWidth / scene.viewBoxHeight.coerceAtLeast(1f)).coerceIn(0.45f, 2.2f)
            }
            val h = sqrt(MAX_WIDGET_BITMAP_PIXELS / aspect)
            val w = h * aspect
            val bmpW = w.roundToInt().coerceIn(160, 560)
            val bmpH = h.roundToInt().coerceIn(160, 620)
            return bmpW to bmpH
        }

        /**
         * Creates a PendingIntent that directly invokes BrickWidgetLiveService as a user-initiated
         * foreground service — immune to Android 12–16 BroadcastReceiver FGS start restrictions!
         */
        private fun createLiveServicePendingIntent(
            context: Context,
            requestCode: Int,
            serviceIntent: Intent
        ): PendingIntent {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(context, requestCode, serviceIntent, flags)
            } else {
                PendingIntent.getService(context, requestCode, serviceIntent, flags)
            }
        }

        /**
         * Builds a single Frameless RemoteViews tailored to the exact launcher widget dimensions (wDp, hDp).
         */
        private fun buildFramelessRemoteViewsForSize(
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

            val safeW = wDp.coerceAtLeast(96f)
            val safeH = hDp.coerceAtLeast(96f)
            val (svgLeft, svgTop, svgScale) = scene.computeDeviceFitTransform(safeW, safeH)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Position LCD tap target directly over lcdDisplayBounds (opens full app)
                val lcd = scene.lcdDisplayBounds
                val lcdL = (svgLeft + lcd.left * svgScale).coerceIn(0f, safeW - 12f)
                val lcdT = (svgTop + lcd.top * svgScale).coerceIn(0f, safeH - 12f)
                val lcdW = (lcd.width() * svgScale).coerceIn(24f, safeW - lcdL)
                val lcdH = (lcd.height() * svgScale).coerceIn(24f, safeH - lcdT)

                views.setViewLayoutMargin(R.id.svg_lcd_hit, RemoteViews.MARGIN_LEFT, lcdL, TypedValue.COMPLEX_UNIT_DIP)
                views.setViewLayoutMargin(R.id.svg_lcd_hit, RemoteViews.MARGIN_TOP, lcdT, TypedValue.COMPLEX_UNIT_DIP)
                views.setViewLayoutWidth(R.id.svg_lcd_hit, lcdW, TypedValue.COMPLEX_UNIT_DIP)
                views.setViewLayoutHeight(R.id.svg_lcd_hit, lcdH, TypedValue.COMPLEX_UNIT_DIP)
                views.setOnClickPendingIntent(R.id.svg_lcd_hit, launchPi)

                // Position up to 16 independent button hit targets 1:1 over the drawn SVG buttons!
                val buttons = scene.buttonBounds.take(SVG_BTN_HIT_IDS.size)
                val minTapDp = 30f
                for (i in SVG_BTN_HIT_IDS.indices) {
                    val hitId = SVG_BTN_HIT_IDS[i]
                    val btn = buttons.getOrNull(i)
                    if (btn != null) {
                        val rawL = svgLeft + btn.bounds.left * svgScale
                        val rawT = svgTop + btn.bounds.top * svgScale
                        val rawW = btn.bounds.width() * svgScale
                        val rawH = btn.bounds.height() * svgScale
                        val cx = rawL + rawW * 0.5f
                        val cy = rawT + rawH * 0.5f

                        val hitW = max(rawW * 1.18f, minTapDp).coerceAtMost(safeW)
                        val hitH = max(rawH * 1.18f, minTapDp).coerceAtMost(safeH)
                        val leftDp = (cx - hitW * 0.5f).coerceIn(0f, (safeW - hitW).coerceAtLeast(0f))
                        val topDp = (cy - hitH * 0.5f).coerceIn(0f, (safeH - hitH).coerceAtLeast(0f))

                        views.setViewVisibility(hitId, View.VISIBLE)
                        views.setViewLayoutMargin(hitId, RemoteViews.MARGIN_LEFT, leftDp, TypedValue.COMPLEX_UNIT_DIP)
                        views.setViewLayoutMargin(hitId, RemoteViews.MARGIN_TOP, topDp, TypedValue.COMPLEX_UNIT_DIP)
                        views.setViewLayoutWidth(hitId, hitW, TypedValue.COMPLEX_UNIT_DIP)
                        views.setViewLayoutHeight(hitId, hitH, TypedValue.COMPLEX_UNIT_DIP)
                        views.setContentDescription(hitId, ControlDefaults.friendlyLabel(btn.buttonId))

                        val pressIntent = Intent(context, BrickWidgetLiveService::class.java).apply {
                            action = BrickWidgetLiveService.ACTION_BUTTON_PRESS
                            putExtra(EXTRA_WIDGET_ID, appWidgetId)
                            putExtra(EXTRA_BUTTON_ID, btn.buttonId)
                        }
                        val btnPi = createLiveServicePendingIntent(
                            context,
                            appWidgetId * 100 + 10 + i,
                            pressIntent
                        )
                        views.setOnClickPendingIntent(hitId, btnPi)
                    } else {
                        views.setViewVisibility(hitId, View.GONE)
                    }
                }
            } else {
                // Pre-Android 12 fallback: tap device to open full app
                views.setOnClickPendingIntent(R.id.widget_device_image, launchPi)
                views.setViewVisibility(R.id.svg_lcd_hit, View.GONE)
            }
            return views
        }

        /**
         * Builds and pushes the full RemoteViews tree (Frameless multi-size SVG-button-mapped layout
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
                val (bmpW, bmpH) = computeAspectPreservingBitmapSize(activeScene, fullScreenLcd)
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
                    val opts = appWidgetManager.getAppWidgetOptions(appWidgetId)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        @Suppress("DEPRECATION")
                        val sizes = opts.getParcelableArrayList<SizeF>(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                        if (!sizes.isNullOrEmpty()) {
                            val mapping = LinkedHashMap<SizeF, RemoteViews>()
                            for (sz in sizes) {
                                mapping[sz] = buildFramelessRemoteViewsForSize(
                                    context,
                                    appWidgetId,
                                    sz.width,
                                    sz.height,
                                    activeScene,
                                    bmp,
                                    launchPi
                                )
                            }
                            appWidgetManager.updateAppWidget(appWidgetId, RemoteViews(mapping))
                        } else {
                            val isLand = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                            val wDp = opts.getInt(
                                if (isLand) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,
                                200
                            ).toFloat()
                            val hDp = opts.getInt(
                                if (isLand) AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT,
                                260
                            ).toFloat()
                            val rv = buildFramelessRemoteViewsForSize(
                                context,
                                appWidgetId,
                                wDp,
                                hDp,
                                activeScene,
                                bmp,
                                launchPi
                            )
                            appWidgetManager.updateAppWidget(appWidgetId, rv)
                        }
                    } else {
                        val rv = buildFramelessRemoteViewsForSize(
                            context,
                            appWidgetId,
                            200f,
                            260f,
                            activeScene,
                            bmp,
                            launchPi
                        )
                        appWidgetManager.updateAppWidget(appWidgetId, rv)
                    }
                } else {
                    val views = RemoteViews(context.packageName, R.layout.widget_brick)
                    views.setTextViewText(R.id.widget_title, targetGame.displayName)
                    views.setImageViewBitmap(R.id.widget_device_image, bmp)
                    views.setOnClickPendingIntent(R.id.widget_device_image, launchPi)
                    views.setOnClickPendingIntent(R.id.widget_title, launchPi)

                    // Sound mute/unmute toggle pill (directly invokes foreground service!)
                    views.setTextViewText(R.id.widget_btn_mute, if (soundEnabled) "🔊" else "🔇")
                    val muteIntent = Intent(context, BrickWidgetLiveService::class.java).apply {
                        action = BrickWidgetLiveService.ACTION_TOGGLE_MUTE
                        putExtra(EXTRA_WIDGET_ID, appWidgetId)
                    }
                    views.setOnClickPendingIntent(
                        R.id.widget_btn_mute,
                        createLiveServicePendingIntent(context, appWidgetId * 100 + 2, muteIntent)
                    )

                    // Refresh / Restart live widget pill
                    val refreshIntent = Intent(context, BrickWidgetLiveService::class.java).apply {
                        action = BrickWidgetLiveService.ACTION_START_OR_SYNC
                        putExtra(EXTRA_WIDGET_ID, appWidgetId)
                    }
                    views.setOnClickPendingIntent(
                        R.id.widget_btn_refresh,
                        createLiveServicePendingIntent(context, appWidgetId * 100 + 3, refreshIntent)
                    )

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
                                val btnIntent = Intent(context, BrickWidgetLiveService::class.java).apply {
                                    action = BrickWidgetLiveService.ACTION_BUTTON_PRESS
                                    putExtra(EXTRA_WIDGET_ID, appWidgetId)
                                    putExtra(EXTRA_BUTTON_ID, btnId)
                                }
                                views.setOnClickPendingIntent(
                                    viewId,
                                    createLiveServicePendingIntent(context, appWidgetId * 100 + 10 + index, btnIntent)
                                )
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
            findMatch(listOf("btnb", "center", "rotate", "action", "fire", "start", "down"))?.let { preferred.add(it) }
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
        val pendingResult = goAsync()
        val appCtx = context.applicationContext
        scope.launch {
            try {
                pushFullWidgetLayout(appCtx, appWidgetManager, appWidgetId, scene = null, vram = null)
                BrickWidgetLiveService.notifyWidgetResized(appCtx, appWidgetId)
            } finally {
                pendingResult.finish()
            }
        }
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

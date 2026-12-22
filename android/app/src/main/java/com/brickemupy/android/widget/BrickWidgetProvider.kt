package com.brickemupy.android.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import com.brickemupy.android.MainActivity
import com.brickemupy.android.R
import com.brickemupy.android.data.GameRepository
import com.brickemupy.android.data.SettingsStore
import com.brickemupy.android.emulation.EmulatorBridge
import com.brickemupy.android.model.ControlDefaults
import com.brickemupy.android.renderer.BrickSvgScene
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Home Screen AppWidgetProvider (reverted to the rock-solid broadcast-driven architecture):
 * renders the selected BrickEmuPy handheld with its full device SVG UI (or Full-Screen LCD mode),
 * live LCD pixels in the user's chosen colors, tap-to-open-game action, and reliable broadcast
 * interactive quick handheld buttons right on the home screen.
 */
class BrickWidgetProvider : AppWidgetProvider() {

    companion object {
        const val ACTION_WIDGET_BUTTON = "com.brickemupy.android.widget.ACTION_WIDGET_BUTTON"
        const val ACTION_WIDGET_REFRESH = "com.brickemupy.android.widget.ACTION_WIDGET_REFRESH"
        const val EXTRA_WIDGET_ID = "extra_widget_id"
        const val EXTRA_BUTTON_ID = "extra_button_id"
        const val EXTRA_LAUNCH_GAME_ID = "extra_launch_game_id"

        private const val MAX_WIDGET_BITMAP_PIXELS = 155_000f // ~620 KB ARGB_8888, safely below 1 MB Binder limit

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun refreshAllWidgets(context: Context) {
            val appCtx = context.applicationContext
            val mgr = AppWidgetManager.getInstance(appCtx)
            val ids = mgr.getAppWidgetIds(ComponentName(appCtx, BrickWidgetProvider::class.java))
            if (ids.isEmpty()) return
            for (id in ids) {
                scope.launch {
                    renderAndPushWidget(appCtx, mgr, id, pressButtonId = null, forceStep = false)
                }
            }
        }

        fun updateWidgetNow(context: Context, appWidgetId: Int) {
            val appCtx = context.applicationContext
            val mgr = AppWidgetManager.getInstance(appCtx)
            scope.launch {
                renderAndPushWidget(appCtx, mgr, appWidgetId, pressButtonId = null, forceStep = true)
            }
        }

        private fun computeAspectPreservingBitmapSize(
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
            val bmpW = w.roundToInt().coerceIn(160, 520)
            val bmpH = h.roundToInt().coerceIn(160, 580)
            return bmpW to bmpH
        }

        internal suspend fun renderAndPushWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            pressButtonId: String?,
            forceStep: Boolean
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_brick)
            val settingsStore = SettingsStore(context)
            val prefs = runCatching { settingsStore.stateFlow.first() }.getOrNull() ?: return
            val repo = GameRepository(context)
            val catalog = runCatching { repo.loadCatalog(prefs) }.getOrDefault(emptyList())

            val widgetCfg = WidgetPreferences.load(context, appWidgetId)
            val targetGame = catalog.firstOrNull { it.id == widgetCfg?.gameId && it.isPlayable }
                ?: catalog.firstOrNull { it.id == prefs.lastGameId && it.isPlayable }
                ?: catalog.firstOrNull { it.isPlayable }

            if (targetGame == null) {
                views.setTextViewText(R.id.widget_title, "BrickEmuPy")
                appWidgetManager.updateAppWidget(appWidgetId, views)
                return
            }

            val fullScreenLcd = widgetCfg?.fullScreenLcd ?: false
            val showQuickBtns = widgetCfg?.showQuickButtons ?: true
            views.setTextViewText(R.id.widget_title, targetGame.displayName)

            val prepared = runCatching { repo.prepareSession(targetGame, prefs) }.getOrNull()
            if (prepared == null) {
                appWidgetManager.updateAppWidget(appWidgetId, views)
                return
            }

            try {
                // Use latest saved VRAM snapshot, or step headlessly when a widget button is tapped or no snapshot exists yet
                var vram = repo.loadVramSnapshot(targetGame.id)
                if (pressButtonId != null || forceStep || vram == null) {
                    val bridge = EmulatorBridge(context)
                    val savedState = repo.loadStateBytes(targetGame.id)
                    val stepResult = bridge.runHeadlessSnapshot(
                        configJson = prepared.resolvedConfigJson,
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

                val (pxW, pxH) = computeAspectPreservingBitmapSize(prepared.svgScene, fullScreenLcd)
                val bmp = prepared.svgScene.renderCompositeBitmap(
                    outWidth = pxW,
                    outHeight = pxH,
                    vram = vram,
                    style = prefs.lcdStyle,
                    fullScreenLcd = fullScreenLcd
                )
                views.setImageViewBitmap(R.id.widget_device_image, bmp)

                // Tap device image or title -> open MainActivity straight into this handheld
                val launchIntent = Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(EXTRA_LAUNCH_GAME_ID, targetGame.id)
                }
                val launchPi = PendingIntent.getActivity(
                    context,
                    appWidgetId * 10 + 1,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                views.setOnClickPendingIntent(R.id.widget_device_image, launchPi)
                views.setOnClickPendingIntent(R.id.widget_title, launchPi)

                // Refresh button click -> broadcast directly to BrickWidgetProvider
                val refreshIntent = Intent(context, BrickWidgetProvider::class.java).apply {
                    action = ACTION_WIDGET_REFRESH
                    putExtra(EXTRA_WIDGET_ID, appWidgetId)
                }
                val refreshPi = PendingIntent.getBroadcast(
                    context,
                    appWidgetId * 10 + 2,
                    refreshIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                views.setOnClickPendingIntent(R.id.widget_btn_refresh, refreshPi)

                // Interactive handheld quick buttons (up to 3 primary A/B/C buttons from the .brick config)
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
                                appWidgetId * 10 + 3 + index,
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
            } finally {
                prepared.svgScene.recycle()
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
                renderAndPushWidget(appCtx, appWidgetManager, appWidgetId, pressButtonId = null, forceStep = false)
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action ?: return
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                refreshAllWidgets(context.applicationContext)
            }
            ACTION_WIDGET_BUTTON,
            ACTION_WIDGET_REFRESH -> {
                val widgetId = intent.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
                if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
                val btnId = if (action == ACTION_WIDGET_BUTTON) intent.getStringExtra(EXTRA_BUTTON_ID) else null
                val pendingResult = goAsync()
                val appCtx = context.applicationContext
                val mgr = AppWidgetManager.getInstance(appCtx)
                scope.launch {
                    try {
                        renderAndPushWidget(
                            context = appCtx,
                            appWidgetManager = mgr,
                            appWidgetId = widgetId,
                            pressButtonId = btnId,
                            forceStep = true
                        )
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
        }
    }
}

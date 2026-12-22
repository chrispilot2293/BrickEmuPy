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
 * Hybrid Real-Time + Broadcast-Fallback Home Screen Widget Provider:
 *  - Every interactive button (A, B, C, Mute, Refresh) uses PendingIntent.getBroadcast (NEVER
 *    PendingIntent.getForegroundService!) so taps are 100% reliable on Android 12–16!
 *  - Continuous real-time LCD updates & live audio are driven by BrickWidgetLiveService using
 *    clean single-layout partiallyUpdateAppWidget() calls that never break button PendingIntents.
 *  - If Android ever stops BrickWidgetLiveService in the background, button presses STILL execute
 *    immediately via headless snapshot stepping and restart live updates automatically.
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
            forceStep: Boolean,
            scene: BrickSvgScene? = null,
            vramOverride: ByteArray? = null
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
            val soundEnabled = widgetCfg?.soundEnabled ?: true
            views.setTextViewText(R.id.widget_title, targetGame.displayName)
            views.setTextViewText(R.id.widget_btn_mute, if (soundEnabled) "🔊" else "🔇")

            var ownedScene: BrickSvgScene? = null
            var resolvedConfigJson: String? = null
            val activeScene = scene ?: run {
                val prepared = runCatching { repo.prepareSession(targetGame, prefs) }.getOrNull() ?: run {
                    appWidgetManager.updateAppWidget(appWidgetId, views)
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
                    appWidgetId * 100 + 1,
                    launchIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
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
                renderAndPushWidget(appCtx, appWidgetManager, appWidgetId, pressButtonId = null, forceStep = false)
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
                        BrickWidgetLiveService.startOrSync(appCtx, widgetId)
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
                        BrickWidgetLiveService.startOrSync(appCtx, widgetId)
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

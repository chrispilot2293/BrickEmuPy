package com.brickemupy.android.widget

import android.content.Context

data class BrickWidgetConfig(
    val appWidgetId: Int,
    val gameId: String,
    val gameTitle: String,
    val fullScreenLcd: Boolean = false,
    val showQuickButtons: Boolean = true
)

object WidgetPreferences {
    private const val PREFS_NAME = "brickemupy_home_widgets"

    fun save(context: Context, config: BrickWidgetConfig) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("w_${config.appWidgetId}_gameId", config.gameId)
            .putString("w_${config.appWidgetId}_title", config.gameTitle)
            .putBoolean("w_${config.appWidgetId}_fullLcd", config.fullScreenLcd)
            .putBoolean("w_${config.appWidgetId}_quickBtns", config.showQuickButtons)
            .apply()
    }

    fun load(context: Context, appWidgetId: Int): BrickWidgetConfig? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val gameId = prefs.getString("w_${appWidgetId}_gameId", null) ?: return null
        val title = prefs.getString("w_${appWidgetId}_title", "BrickEmuPy") ?: "BrickEmuPy"
        val fullLcd = prefs.getBoolean("w_${appWidgetId}_fullLcd", false)
        val quickBtns = prefs.getBoolean("w_${appWidgetId}_quickBtns", true)
        return BrickWidgetConfig(appWidgetId, gameId, title, fullLcd, quickBtns)
    }

    fun delete(context: Context, appWidgetId: Int) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .remove("w_${appWidgetId}_gameId")
            .remove("w_${appWidgetId}_title")
            .remove("w_${appWidgetId}_fullLcd")
            .remove("w_${appWidgetId}_quickBtns")
            .remove("w_${appWidgetId}_frameless")
            .remove("w_${appWidgetId}_sound")
            .apply()
    }
}

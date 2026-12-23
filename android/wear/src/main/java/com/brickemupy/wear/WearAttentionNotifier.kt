package com.brickemupy.wear

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicLong

/**
 * Posts high-priority Wear OS notifications + tactile alert vibration when an emulated virtual pet
 * calls for attention (either from local Standalone watch emulation or relayed from the phone).
 */
object WearAttentionNotifier {
    private const val CHANNEL_ID = "emugotchi_wear_attention"
    private const val NOTIFICATION_ID = 4401
    private val lastPostedMs = AtomicLong(0L)

    fun notifyAttentionCall(context: Context, deviceName: String, detail: String = "Needs your attention!") {
        val ctx = context.applicationContext
        val store = WearSyncedStore(ctx)
        if (!store.attentionAlertsEnabled) return

        val now = SystemClock.uptimeMillis()
        val prev = lastPostedMs.get()
        if (now - prev < 15_000L) return
        if (!lastPostedMs.compareAndSet(prev, now)) return

        ensureChannel(ctx)
        val openPi = PendingIntent.getActivity(
            ctx,
            401,
            Intent(ctx, WearMainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("$deviceName needs attention!")
            .setContentText(detail)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()

        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(NOTIFICATION_ID, notif)
        }

        // Gentle double-buzz haptic on watch wrist
        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createWaveform(longArrayOf(0L, 120L, 90L, 160L), -1))
            } else {
                @Suppress("DEPRECATION")
                vib?.vibrate(250L)
            }
        }
    }

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Emugotchi Attention Calls",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts on your watch when your virtual pet calls for attention"
                enableVibration(true)
            }
            nm.createNotificationChannel(ch)
        }
    }
}

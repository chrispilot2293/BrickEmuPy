package com.brickemupy.android.util

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.brickemupy.android.MainActivity
import com.brickemupy.android.R
import com.brickemupy.android.wearsync.PhoneWearMirrorHub
import com.brickemupy.android.widget.BrickWidgetProvider
import java.util.concurrent.atomic.AtomicLong

/**
 * Posts high-priority Android notifications (and relays to paired Wear OS watches) when an
 * emulated virtual pet calls for attention.
 */
object PhoneAttentionNotifier {
    private const val CHANNEL_ID = "emugotchi_attention_calls"
    private const val NOTIFICATION_ID = 5201
    private val lastPostedMs = AtomicLong(0L)

    fun notifyAttentionCall(
        context: Context,
        gameId: String,
        deviceName: String,
        detail: String = "Needs your attention!"
    ) {
        val ctx = context.applicationContext
        val now = SystemClock.uptimeMillis()
        val prev = lastPostedMs.get()
        if (now - prev < 15_000L) return
        if (!lastPostedMs.compareAndSet(prev, now)) return

        ensureChannel(ctx)
        val openIntent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(BrickWidgetProvider.EXTRA_LAUNCH_GAME_ID, gameId)
        }
        val openPi = PendingIntent.getActivity(
            ctx,
            5202,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("$deviceName needs attention!")
            .setContentText("$detail • Tap to check on your pet")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()

        runCatching {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.notify(NOTIFICATION_ID, notif)
        }

        // Also relay to paired Wear OS watch (respects Wear OS user's own Attention Alerts toggle!)
        runCatching {
            PhoneWearMirrorHub.broadcastAttentionAlert(ctx, deviceName, detail)
        }
    }

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Emugotchi Attention Calls",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Alerts when your virtual pet calls for attention"
                enableVibration(true)
            }
            nm.createNotificationChannel(channel)
        }
    }
}

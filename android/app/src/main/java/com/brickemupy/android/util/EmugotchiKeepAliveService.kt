package com.brickemupy.android.util

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.brickemupy.android.MainActivity
import com.brickemupy.android.R

/**
 * Lightweight Foreground Service + PARTIAL_WAKE_LOCK that keeps the active Emugotchi handheld
 * running live when the user enables "Keep Running with Screen Off".
 */
class EmugotchiKeepAliveService : Service() {

    companion object {
        private const val CHANNEL_ID = "emugotchi_screen_off_run"
        private const val NOTIFICATION_ID = 5301
        const val ACTION_START = "com.brickemupy.android.ACTION_KEEP_ALIVE_START"
        const val ACTION_STOP = "com.brickemupy.android.ACTION_KEEP_ALIVE_STOP"
        const val EXTRA_DEVICE_NAME = "device_name"

        fun start(context: Context, deviceName: String) {
            val ctx = context.applicationContext
            val intent = Intent(ctx, EmugotchiKeepAliveService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_DEVICE_NAME, deviceName)
            }
            runCatching { ContextCompat.startForegroundService(ctx, intent) }
        }

        fun stop(context: Context) {
            val ctx = context.applicationContext
            runCatching { ctx.stopService(Intent(ctx, EmugotchiKeepAliveService::class.java)) }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var activeDeviceName: String = "Emugotchi"

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Emugotchi:ScreenOffRun")?.apply {
            setReferenceCounted(false)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        intent?.getStringExtra(EXTRA_DEVICE_NAME)?.takeIf { it.isNotBlank() }?.let {
            activeDeviceName = it
        }
        startForegroundCompat()
        acquireWakeLock()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        runCatching {
            val wl = wakeLock ?: return
            if (!wl.isHeld) {
                wl.acquire(4 * 60 * 60 * 1000L) // 4h safety cap, refreshed while active
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Emugotchi Screen-Off Running",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps your active virtual pet running while your screen is off"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundCompat() {
        val openPi = PendingIntent.getActivity(
            this,
            5302,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this,
            5303,
            Intent(this, EmugotchiKeepAliveService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("$activeDeviceName running in background")
            .setContentText("Screen-off emulation active • Tap to return")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPi)
            .addAction(0, "Stop", stopPi)
            .build()
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        }
    }
}

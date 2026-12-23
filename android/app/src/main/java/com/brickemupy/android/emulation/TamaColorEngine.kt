package com.brickemupy.android.emulation

import android.graphics.Bitmap
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-level JNI bindings to libtamaemu.so (maragotchi/tamaemu, GPL-3.0) for S1C33 Color Tamagotchis:
 * Plus Color, Hexagontchi, iD, iD Melody, iD L, P's, 4U, and 4U+.
 */
object TamaColorNative {
    @Volatile
    var isAvailable: Boolean = false
        private set

    init {
        isAvailable = runCatching {
            System.loadLibrary("tamaemu")
            true
        }.getOrDefault(false)
    }

    @JvmStatic external fun nativeCreate(deviceKey: String, romPath: String, savPath: String): Long
    @JvmStatic external fun nativeStepFrame(
        handle: Long,
        btnMask: Int,
        rtcMult: Int,
        stayAwake: Boolean,
        wallRelSec: Double,
        outPixels: IntArray,
        outAudio: ByteArray
    ): Int
    @JvmStatic external fun nativeSyncClock(
        handle: Long,
        year: Int, month: Int, day: Int, dow: Int,
        hour24: Int, minute: Int, second: Int
    )
    @JvmStatic external fun nativeReset(handle: Long)
    @JvmStatic external fun nativeNfcTouch(handle: Long, on: Boolean)
    @JvmStatic external fun nativeExportState(handle: Long): ByteArray?
    @JvmStatic external fun nativeImportState(handle: Long, stateBytes: ByteArray): Boolean
    @JvmStatic external fun nativeFlushSave(handle: Long, savPath: String?): Boolean
    @JvmStatic external fun nativeDestroy(handle: Long)
}

interface TamaColorCallbacks {
    fun onFrame(pixelsArgb: IntArray, width: Int, height: Int)
    fun onAudioBatch(packedEvents: ByteArray)
    fun onAudioReset()
    fun onClockSyncResult(success: Boolean, message: String)
    fun onError(message: String)
}

/**
 * 60 FPS native-C runner for Color Series Tamagotchis (S1C33), sharing BrickEmuPy's AudioEngine,
 * clock sync, state snapshots, and live Wear OS / Widget streaming architecture.
 */
class TamaColorSession {
    companion object {
        const val PANEL_W = 128
        const val PANEL_H = 128
        private const val FRAME_NS = 16_666_667L
        private const val FLASH_FLUSH_INTERVAL_MS = 10_000L

        fun encodeFrameJpeg(pixelsArgb: IntArray, quality: Int = 72): ByteArray {
            val bmp = Bitmap.createBitmap(PANEL_W, PANEL_H, Bitmap.Config.ARGB_8888)
            bmp.setPixels(pixelsArgb, 0, PANEL_W, 0, 0, PANEL_W, PANEL_H)
            val baos = ByteArrayOutputStream(4096)
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            bmp.recycle()
            return baos.toByteArray()
        }
    }

    private val handleLock = Any()
    private val nativeHandle = AtomicLong(0L)
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val buttonMask = AtomicInteger(0)
    private val rtcMult = AtomicInteger(1)
    private val stayAwake = AtomicBoolean(false)
    private val autoSyncClock = AtomicBoolean(true)
    @Volatile
    private var thread: Thread? = null
    @Volatile
    private var savPath: String = ""
    @Volatile
    private var callbacks: TamaColorCallbacks? = null

    fun isRunning(): Boolean = running.get() && nativeHandle.get() != 0L

    fun start(
        deviceKey: String,
        romPath: String,
        savPath: String,
        initialStateBytes: ByteArray?,
        autoSync: Boolean,
        cb: TamaColorCallbacks
    ): Boolean {
        stop()
        if (!TamaColorNative.isAvailable) {
            cb.onError("Native Color Tamagotchi core (libtamaemu.so) unavailable on this ABI")
            return false
        }
        val h = TamaColorNative.nativeCreate(deviceKey, romPath, savPath)
        if (h == 0L) {
            cb.onError("Could not initialize Color Tamagotchi ($deviceKey). Verify the 4 MB or 8 MB firmware dump.")
            return false
        }

        this.savPath = savPath
        this.callbacks = cb
        this.autoSyncClock.set(autoSync)
        this.buttonMask.set(0)
        this.paused.set(false)
        this.nativeHandle.set(h)

        if (initialStateBytes != null && initialStateBytes.isNotEmpty()) {
            TamaColorNative.nativeImportState(h, initialStateBytes)
        }
        if (autoSync) {
            applyAndroidRtcInternal(h)
        }

        running.set(true)
        val t = Thread({ runLoop() }, "BrickEmuPy-TamaColor").apply {
            isDaemon = true
            start()
        }
        thread = t
        return true
    }

    fun stop() {
        running.set(false)
        paused.set(false)
        val t = thread
        thread = null
        if (t != null && t !== Thread.currentThread() && t.isAlive) {
            runCatching { t.join(1500L) }
        }
        synchronized(handleLock) {
            val h = nativeHandle.getAndSet(0L)
            if (h != 0L) {
                TamaColorNative.nativeFlushSave(h, savPath)
                TamaColorNative.nativeDestroy(h)
            }
        }
        callbacks?.onAudioReset()
        callbacks = null
    }

    fun pause() {
        paused.set(true)
        callbacks?.onAudioReset()
        synchronized(handleLock) {
            val h = nativeHandle.get()
            if (h != 0L) TamaColorNative.nativeFlushSave(h, savPath)
        }
    }

    fun resume() {
        paused.set(false)
        if (autoSyncClock.get()) {
            syncClockNow(notify = false)
        }
    }

    fun reset() {
        synchronized(handleLock) {
            val h = nativeHandle.get()
            if (h != 0L) {
                TamaColorNative.nativeReset(h)
                if (autoSyncClock.get()) applyAndroidRtcInternal(h)
            }
        }
        callbacks?.onAudioReset()
    }

    fun setSpeed(multiplier: Float) {
        val m = when {
            multiplier >= 3.5f -> 4
            multiplier >= 1.8f -> 2
            else -> 1
        }
        rtcMult.set(m)
    }

    fun setStayAwake(enabled: Boolean) {
        stayAwake.set(enabled)
    }

    fun setAutoSyncClock(enabled: Boolean) {
        autoSyncClock.set(enabled)
        if (enabled) syncClockNow(notify = false)
    }

    fun syncClockNow(notify: Boolean = true) {
        val msg = synchronized(handleLock) {
            val h = nativeHandle.get()
            if (h == 0L) return@synchronized null
            applyAndroidRtcInternal(h)
        }
        if (notify && msg != null) {
            callbacks?.onClockSyncResult(true, msg)
        }
    }

    fun pressButton(buttonId: String) {
        val lower = buttonId.lowercase()
        when {
            lower.contains("nfc") || lower.contains("touch") -> {
                synchronized(handleLock) {
                    val h = nativeHandle.get()
                    if (h != 0L) TamaColorNative.nativeNfcTouch(h, true)
                }
            }
            else -> {
                val bit = mapButtonBit(lower)
                if (bit != 0) buttonMask.getAndUpdate { it or bit }
            }
        }
    }

    fun releaseButton(buttonId: String) {
        val lower = buttonId.lowercase()
        when {
            lower.contains("nfc") || lower.contains("touch") -> {
                synchronized(handleLock) {
                    val h = nativeHandle.get()
                    if (h != 0L) TamaColorNative.nativeNfcTouch(h, false)
                }
            }
            else -> {
                val bit = mapButtonBit(lower)
                if (bit != 0) buttonMask.getAndUpdate { it and bit.inv() }
            }
        }
    }

    fun exportStateBytes(): ByteArray? = synchronized(handleLock) {
        val h = nativeHandle.get()
        if (h == 0L) return null
        TamaColorNative.nativeFlushSave(h, savPath)
        TamaColorNative.nativeExportState(h)
    }

    private fun mapButtonBit(lower: String): Int = when {
        lower == "btna" || lower == "a" || lower.contains("left") -> 1
        lower == "btnb" || lower == "b" || lower.contains("center") || lower.contains("middle") -> 2
        lower == "btnc" || lower == "c" || lower.contains("right") -> 4
        else -> 0
    }

    private fun applyAndroidRtcInternal(h: Long): String {
        val cal = Calendar.getInstance()
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val dow = (cal.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY).coerceIn(0, 6)
        val hour24 = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val second = cal.get(Calendar.SECOND)
        TamaColorNative.nativeSyncClock(h, year, month, day, dow, hour24, minute, second)
        val h12 = if (hour24 % 12 == 0) 12 else hour24 % 12
        val ampm = if (hour24 >= 12) "PM" else "AM"
        return "Synced S1C33 hardware RTC to $h12:${"%02d".format(minute)} $ampm ($month/$day/$year)"
    }

    private fun runLoop() {
        val pixels = IntArray(PANEL_W * PANEL_H)
        val audioBuf = ByteArray(40 * 256)
        val startNs = System.nanoTime()
        var nextFrameNs = startNs
        var lastFlashFlushMs = SystemClock.uptimeMillis()

        while (running.get()) {
            if (paused.get()) {
                runCatching { Thread.sleep(40L) }
                nextFrameNs = System.nanoTime()
                continue
            }

            val nowNs = System.nanoTime()
            val relSec = (nowNs - startNs) / 1e9
            val audioBytes = synchronized(handleLock) {
                val h = nativeHandle.get()
                if (h == 0L) return@synchronized -1
                TamaColorNative.nativeStepFrame(
                    handle = h,
                    btnMask = buttonMask.get(),
                    rtcMult = rtcMult.get(),
                    stayAwake = stayAwake.get(),
                    wallRelSec = relSec,
                    outPixels = pixels,
                    outAudio = audioBuf
                )
            }
            if (audioBytes < 0) break

            val cb = callbacks
            if (cb != null) {
                cb.onFrame(pixels, PANEL_W, PANEL_H)
                if (audioBytes > 0) {
                    cb.onAudioBatch(audioBuf.copyOf(audioBytes))
                }
            }

            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - lastFlashFlushMs >= FLASH_FLUSH_INTERVAL_MS) {
                lastFlashFlushMs = nowMs
                synchronized(handleLock) {
                    val h = nativeHandle.get()
                    if (h != 0L) TamaColorNative.nativeFlushSave(h, savPath)
                }
            }

            nextFrameNs += FRAME_NS
            val sleepNs = nextFrameNs - System.nanoTime()
            if (sleepNs > 1_000_000L) {
                val ms = sleepNs / 1_000_000L
                val remNs = (sleepNs % 1_000_000L).toInt()
                runCatching { Thread.sleep(ms.coerceAtMost(20L), remNs) }
            } else if (sleepNs < -100_000_000L) {
                nextFrameNs = System.nanoTime()
            }
        }
    }
}

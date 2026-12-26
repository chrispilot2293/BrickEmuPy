package com.brickemupy.android.emulation

import android.graphics.Bitmap
import android.os.SystemClock
import com.brickemupy.android.cores.KotlinColorCore
import com.brickemupy.android.cores.capybara.CapybaraColorCore
import com.brickemupy.android.cores.nijiiro.NijiiroColorCore
import com.brickemupy.android.cores.s1c33.S1C33ColorCore
import java.io.ByteArrayOutputStream
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

interface TamaColorCallbacks {
    fun onFrame(pixelsArgb: IntArray, width: Int, height: Int)
    fun onAudioBatch(packedEvents: ByteArray)
    fun onPcmAudio(samples: ShortArray, sampleRate: Int) {}
    fun onAudioReset()
    fun onClockSyncResult(success: Boolean, message: String)
    fun onError(message: String)
}

/**
 * 100% Pure-Kotlin (ART) 60 FPS runner for ALL Color Series Tamagotchis:
 *  - S1C33 (Plus Color, Hexagontchi, iD, iD Melody, iD L, P's + VDP, 4U, 4U+ + IR/NFC Link)
 *  - GPBT03 ARM926 (Tamagotchi ON / Meets)
 *  - Sonix Cortex-M3 (Tamagotchi Paradise + Rotary Zoom Dial + UART Link + PCM Audio)
 */
class TamaColorSession {
    companion object {
        const val PANEL_W = 128
        const val PANEL_H = 128
        private const val FRAME_NS = 16_666_667L
        private const val FLASH_FLUSH_INTERVAL_MS = 10_000L

        fun encodeFrameJpeg(
            pixelsArgb: IntArray,
            quality: Int = 72,
            width: Int = PANEL_W,
            height: Int = PANEL_H
        ): ByteArray {
            val w = width.coerceAtLeast(1)
            val h = height.coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.setPixels(pixelsArgb, 0, w, 0, 0, w, h)
            val baos = ByteArrayOutputStream(4096)
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
            bmp.recycle()
            return baos.toByteArray()
        }

        fun createCore(
            deviceKey: String,
            romPath: String,
            savPath: String,
            onProgress: ((percent: Int, message: String) -> Unit)? = null
        ): KotlinColorCore? {
            return when (deviceKey.lowercase()) {
                "on_meets", "on", "meets", "gpbt03" ->
                    NijiiroColorCore.create(romPath = romPath, savPath = savPath)
                "paradise", "sonix", "sonix_cm3", "capybara" ->
                    CapybaraColorCore.create(romPath = romPath, savPath = savPath, onProgress = onProgress)
                else ->
                    S1C33ColorCore.create(deviceKey = deviceKey, romPath = romPath, savPath = savPath)
            }
        }
    }

    private val coreLock = Any()
    private val activeCore = AtomicReference<KotlinColorCore?>(null)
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

    fun isRunning(): Boolean = running.get() && activeCore.get() != null

    fun getActiveCore(): KotlinColorCore? = activeCore.get()

    fun setLinkPeer(peer: TamaColorSession?) {
        val myCore = activeCore.get() ?: return
        val peerCore = peer?.activeCore?.get()
        myCore.setLinkPeer(peerCore)
        if (peerCore != null) {
            peerCore.setLinkPeer(myCore)
        }
    }

    fun attachVdp(vdpBytes: ByteArray?): Boolean = synchronized(coreLock) {
        val core = activeCore.get() ?: return false
        core.attachVdp(vdpBytes)
    }

    fun hasVdpAttached(): Boolean = synchronized(coreLock) {
        activeCore.get()?.hasVdpAttached() ?: false
    }

    fun start(
        deviceKey: String,
        romPath: String,
        savPath: String,
        initialStateBytes: ByteArray?,
        autoSync: Boolean,
        cb: TamaColorCallbacks,
        initialVdpBytes: ByteArray? = null,
        initialStayAwake: Boolean = false,
        onProgress: ((percent: Int, message: String) -> Unit)? = null
    ): Boolean {
        stop()

        val core = runCatching { createCore(deviceKey, romPath, savPath, onProgress) }.getOrNull()
        if (core == null) {
            val hint = when (deviceKey.lowercase()) {
                "on_meets", "on", "meets", "gpbt03" -> "Verify the 8 MB Tamagotchi ON / Meets ROM dump."
                "paradise", "sonix", "sonix_cm3", "capybara" -> "Verify the Sonix Tamagotchi Paradise flash dump."
                else -> "Verify the 4 MB or 8 MB S1C33 firmware dump."
            }
            cb.onError("Could not initialize Color Tamagotchi ($deviceKey). $hint")
            return false
        }

        this.savPath = savPath
        this.callbacks = cb
        this.autoSyncClock.set(autoSync)
        this.stayAwake.set(initialStayAwake)
        this.buttonMask.set(0)
        this.paused.set(false)
        this.activeCore.set(core)

        if (initialStateBytes != null && initialStateBytes.isNotEmpty()) {
            runCatching { core.importStateBytes(initialStateBytes) }
        }
        if (initialVdpBytes != null && initialVdpBytes.isNotEmpty()) {
            runCatching { core.attachVdp(initialVdpBytes) }
        }
        if (autoSync) {
            applyAndroidRtcInternal(core)
        }

        running.set(true)
        val t = Thread({ runLoop() }, "Emugotchi-Color-${core.coreTag}").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY + 1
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
        synchronized(coreLock) {
            val core = activeCore.getAndSet(null)
            if (core != null) {
                runCatching { core.setLinkPeer(null) }
                runCatching { core.flushSave(savPath) }
                runCatching { core.destroy() }
            }
        }
        callbacks?.onAudioReset()
        callbacks = null
    }

    fun pause() {
        paused.set(true)
        callbacks?.onAudioReset()
        synchronized(coreLock) {
            activeCore.get()?.let { runCatching { it.flushSave(savPath) } }
        }
    }

    fun resume() {
        paused.set(false)
        if (autoSyncClock.get()) {
            syncClockNow(notify = false)
        }
    }

    fun reset() {
        synchronized(coreLock) {
            val core = activeCore.get()
            if (core != null) {
                core.reset()
                if (autoSyncClock.get()) applyAndroidRtcInternal(core)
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
        val msg = synchronized(coreLock) {
            val core = activeCore.get() ?: return@synchronized null
            applyAndroidRtcInternal(core)
        }
        if (notify && msg != null) {
            callbacks?.onClockSyncResult(true, msg)
        }
    }

    fun pressButton(buttonId: String) {
        val lower = buttonId.lowercase()
        when {
            lower.contains("nfc") || lower.contains("touch") -> {
                synchronized(coreLock) {
                    activeCore.get()?.setNfcTouch(true)
                }
            }
            lower == "btndialup" || lower == "dialup" -> {
                synchronized(coreLock) {
                    activeCore.get()?.setDialEvent(+1, false)
                }
            }
            lower == "btndialdown" || lower == "dialdown" -> {
                synchronized(coreLock) {
                    activeCore.get()?.setDialEvent(-1, false)
                }
            }
            lower == "btndialpress" || lower == "dialpress" -> {
                buttonMask.getAndUpdate { it or 8 }
                synchronized(coreLock) {
                    activeCore.get()?.setDialEvent(0, true)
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
                synchronized(coreLock) {
                    activeCore.get()?.setNfcTouch(false)
                }
            }
            lower == "btndialpress" || lower == "dialpress" -> {
                buttonMask.getAndUpdate { it and 8.inv() }
                synchronized(coreLock) {
                    activeCore.get()?.setDialEvent(0, false)
                }
            }
            lower == "btndialup" || lower == "dialup" || lower == "btndialdown" || lower == "dialdown" -> {
                // Quadrature step already queued on press
            }
            else -> {
                val bit = mapButtonBit(lower)
                if (bit != 0) buttonMask.getAndUpdate { it and bit.inv() }
            }
        }
    }

    fun exportStateBytes(): ByteArray? = synchronized(coreLock) {
        val core = activeCore.get() ?: return null
        runCatching { core.flushSave(savPath) }
        runCatching { core.exportStateBytes() }.getOrNull()
    }

    private fun mapButtonBit(lower: String): Int = when {
        lower == "btna" || lower == "a" || lower.contains("left") -> 1
        lower == "btnb" || lower == "b" || lower.contains("center") || lower.contains("middle") -> 2
        lower == "btnc" || lower == "c" || lower.contains("right") -> 4
        else -> 0
    }

    private fun applyAndroidRtcInternal(core: KotlinColorCore): String {
        val cal = Calendar.getInstance()
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val dow = (cal.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY).coerceIn(0, 6)
        val hour24 = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val second = cal.get(Calendar.SECOND)
        core.syncClock(year, month, day, dow, hour24, minute, second)
        val h12 = if (hour24 % 12 == 0) 12 else hour24 % 12
        val ampm = if (hour24 >= 12) "PM" else "AM"
        return "Synced ${core.coreTag} RTC to $h12:${"%02d".format(minute)} $ampm ($month/$day/$year)"
    }

    private fun runLoop() {
        val initialCore = activeCore.get() ?: return
        var panelW = initialCore.panelWidth.coerceAtLeast(1)
        var panelH = initialCore.panelHeight.coerceAtLeast(1)
        var pixels = IntArray(panelW * panelH)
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
            var audioBatch: ByteArray? = null
            var pcmPair: Pair<ShortArray, Int>? = null
            var ok = false

            synchronized(coreLock) {
                val core = activeCore.get() ?: return@synchronized
                if (core.panelWidth != panelW || core.panelHeight != panelH) {
                    panelW = core.panelWidth.coerceAtLeast(1)
                    panelH = core.panelHeight.coerceAtLeast(1)
                    pixels = IntArray(panelW * panelH)
                }
                audioBatch = core.stepFrame(
                    btnMask = buttonMask.get(),
                    rtcMult = rtcMult.get(),
                    stayAwake = stayAwake.get(),
                    wallRelSec = relSec,
                    outPixels = pixels
                )
                pcmPair = core.drainPcmSamples()
                ok = true
            }
            if (!ok) break

            val cb = callbacks
            if (cb != null) {
                cb.onFrame(pixels, panelW, panelH)
                val batch = audioBatch
                if (batch != null && batch.isNotEmpty()) {
                    cb.onAudioBatch(batch)
                }
                val pcm = pcmPair
                if (pcm != null && pcm.first.isNotEmpty()) {
                    cb.onPcmAudio(pcm.first, pcm.second)
                }
            }

            val nowMs = SystemClock.uptimeMillis()
            if (nowMs - lastFlashFlushMs >= FLASH_FLUSH_INTERVAL_MS) {
                lastFlashFlushMs = nowMs
                synchronized(coreLock) {
                    activeCore.get()?.let { runCatching { it.flushSave(savPath) } }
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

package com.brickemupy.android.emulation

import android.content.Context
import android.os.SystemClock
import com.brickemupy.android.cores.KotlinClassicCore
import com.brickemupy.android.cores.classic.KotlinClassicCoreFactory
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Emulation bridge that prefers 100% pure-Kotlin (ART) classic cores
 * (E0C6200, SPLB32, HT943, HT4BIT, HTG12N0) for native-speed execution,
 * zero GIL/JNI overhead, and live peer-to-peer linking, while preserving
 * Chaquopy Python fallback for remaining legacy brick-game cores.
 */
class EmulatorBridge(private val context: Context) {

    private val activeKotlinRunner = AtomicReference<KotlinClassicRunner?>(null)
    private val activePythonSession = AtomicReference<PyObject?>(null)

    private fun ensurePython(): Python {
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(context.applicationContext))
        }
        return Python.getInstance()
    }

    fun getActiveKotlinCore(): KotlinClassicCore? = activeKotlinRunner.get()?.core

    fun setLinkPeer(peer: EmulatorBridge?) {
        val myCore = activeKotlinRunner.get()?.core ?: return
        val peerCore = peer?.activeKotlinRunner?.get()?.core
        myCore.setLinkPeer(peerCore)
        if (peerCore != null) {
            peerCore.setLinkPeer(myCore)
        }
    }

    fun startSession(
        configJson: String,
        callbacks: EmulatorCallbacks,
        autoSyncClock: Boolean = true,
        initialStateBytes: ByteArray? = null,
        targetFps: Int = 60
    ): Boolean {
        stopSession()

        // Priority 1: Pure Kotlin (ART) native core
        val kotlinCore = runCatching { KotlinClassicCoreFactory.create(configJson) }.getOrNull()
        if (kotlinCore != null) {
            val runner = KotlinClassicRunner(
                core = kotlinCore,
                callbacks = callbacks,
                autoSyncClock = autoSyncClock,
                initialStateBytes = initialStateBytes,
                targetFps = targetFps.coerceIn(15, 60)
            )
            activeKotlinRunner.set(runner)
            runner.start()
            return kotlinCore.isClockSyncSupported
        }

        // Fallback: Chaquopy Python core for legacy brick-game MCUs
        val py = ensurePython()
        val module = py.getModule("android_emulator")
        val session = module.callAttr(
            "create_session",
            configJson,
            callbacks,
            autoSyncClock,
            initialStateBytes,
            targetFps
        )
        activePythonSession.set(session)
        session.callAttr("start")
        return runCatching { session.callAttr("is_clock_sync_supported").toBoolean() }.getOrDefault(false)
    }

    fun stopSession() {
        val oldKotlin = activeKotlinRunner.getAndSet(null)
        if (oldKotlin != null) {
            runCatching { oldKotlin.stop() }
        }
        val oldPy = activePythonSession.getAndSet(null)
        if (oldPy != null) {
            runCatching { oldPy.callAttr("stop") }
        }
    }

    fun pause() {
        activeKotlinRunner.get()?.pause()
        activePythonSession.get()?.let { runCatching { it.callAttr("pause") } }
    }

    fun resume() {
        activeKotlinRunner.get()?.resume()
        activePythonSession.get()?.let { runCatching { it.callAttr("resume") } }
    }

    fun reset() {
        activeKotlinRunner.get()?.reset()
        activePythonSession.get()?.let { runCatching { it.callAttr("reset") } }
    }

    fun setSpeed(multiplier: Float) {
        activeKotlinRunner.get()?.setSpeed(multiplier)
        activePythonSession.get()?.let { runCatching { it.callAttr("set_speed", multiplier.toDouble()) } }
    }

    fun pressButton(name: String) {
        activeKotlinRunner.get()?.setButton(name, true)
        activePythonSession.get()?.let { runCatching { it.callAttr("press_button", name) } }
    }

    fun releaseButton(name: String) {
        activeKotlinRunner.get()?.setButton(name, false)
        activePythonSession.get()?.let { runCatching { it.callAttr("release_button", name) } }
    }

    fun setAutoSyncClock(enabled: Boolean) {
        activeKotlinRunner.get()?.setAutoSyncClock(enabled)
        activePythonSession.get()?.let { runCatching { it.callAttr("set_auto_sync_clock", enabled) } }
    }

    fun syncClockToAndroidNow(force: Boolean = true) {
        val cal = Calendar.getInstance()
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val hour24 = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val second = cal.get(Calendar.SECOND)

        val kt = activeKotlinRunner.get()
        if (kt != null) {
            kt.syncClockNow(month, day, hour24, minute, second, force)
            return
        }
        val session = activePythonSession.get() ?: return
        runCatching {
            session.callAttr("sync_clock_now", month, day, hour24, minute, second, force)
        }
    }

    fun exportStateBytes(): ByteArray? {
        val kt = activeKotlinRunner.get()
        if (kt != null) {
            return runCatching { kt.exportStateBytes() }.getOrNull()
        }
        val session = activePythonSession.get() ?: return null
        return runCatching {
            val res = session.callAttr("export_state_bytes")
            res?.toJava(ByteArray::class.java)
        }.getOrNull()
    }

    fun importStateBytes(stateBytes: ByteArray) {
        val kt = activeKotlinRunner.get()
        if (kt != null) {
            runCatching { kt.importStateBytes(stateBytes) }
            return
        }
        val session = activePythonSession.get() ?: return
        runCatching { session.callAttr("import_state_bytes", stateBytes) }
    }

    /**
     * Runs a fast headless step for Home Screen Widgets, returning (vramBytes, newStateBytes).
     * Uses the pure-Kotlin core directly when supported for instant, low-battery widget refreshes.
     */
    fun runHeadlessSnapshot(
        configJson: String,
        stateBytes: ByteArray? = null,
        pressButton: String = "",
        stepMs: Int = 180
    ): Pair<ByteArray, ByteArray>? {
        val ktCore = runCatching { KotlinClassicCoreFactory.create(configJson) }.getOrNull()
        if (ktCore != null) {
            return runCatching {
                if (stateBytes != null && stateBytes.isNotEmpty()) {
                    ktCore.importStateBytes(stateBytes)
                }
                val totalCycles = ((ktCore.clockHz * stepMs.coerceIn(16, 2000)) / 1000L).coerceAtLeast(1L)
                if (pressButton.isNotBlank()) {
                    ktCore.setButton(pressButton, true)
                    val holdCycles = (totalCycles * 6L) / 10L
                    ktCore.stepCycles(holdCycles.coerceAtLeast(1L))
                    ktCore.setButton(pressButton, false)
                    val remCycles = (totalCycles - holdCycles).coerceAtLeast(1L)
                    ktCore.stepCycles(remCycles)
                } else {
                    ktCore.stepCycles(totalCycles)
                }
                val vram = ktCore.getVram()
                val nextState = ktCore.exportStateBytes()
                vram to nextState
            }.getOrNull()
        }

        return runCatching {
            val py = ensurePython()
            val module = py.getModule("android_emulator")
            val tuple = module.callAttr(
                "run_headless_snapshot",
                configJson,
                stateBytes,
                pressButton,
                stepMs
            )
            val list = tuple.asList()
            val vram = list[0].toJava(ByteArray::class.java)
            val state = list[1].toJava(ByteArray::class.java)
            vram to state
        }.getOrNull()
    }

    private class KotlinClassicRunner(
        val core: KotlinClassicCore,
        private val callbacks: EmulatorCallbacks,
        autoSyncClock: Boolean,
        private val initialStateBytes: ByteArray?,
        private val targetFps: Int
    ) {
        private val coreLock = Any()
        private val running = AtomicBoolean(false)
        private val paused = AtomicBoolean(false)
        private val autoSync = AtomicBoolean(autoSyncClock)
        @Volatile
        private var speedMultiplier: Double = 1.0
        @Volatile
        private var thread: Thread? = null
        private var autoSyncedOnce = false

        fun start() {
            if (!running.compareAndSet(false, true)) return
            val t = Thread({ runLoop() }, "Emugotchi-KotlinCore").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 1
                start()
            }
            thread = t
        }

        fun stop() {
            running.set(false)
            paused.set(false)
            val t = thread
            thread = null
            if (t != null && t !== Thread.currentThread() && t.isAlive) {
                runCatching { t.join(1200L) }
            }
            synchronized(coreLock) {
                core.setLinkPeer(null)
            }
            callbacks.onAudioReset()
        }

        fun pause() {
            paused.set(true)
            callbacks.onAudioReset()
        }

        fun resume() {
            paused.set(false)
        }

        fun reset() {
            synchronized(coreLock) {
                core.reset()
                autoSyncedOnce = false
            }
            callbacks.onAudioReset()
        }

        fun setSpeed(multiplier: Float) {
            speedMultiplier = multiplier.toDouble().coerceIn(0.25, 8.0)
        }

        fun setButton(name: String, pressed: Boolean) {
            synchronized(coreLock) {
                core.setButton(name, pressed)
            }
        }

        fun setAutoSyncClock(enabled: Boolean) {
            autoSync.set(enabled)
        }

        fun syncClockNow(month: Int, day: Int, hour24: Int, minute: Int, second: Int, force: Boolean) {
            val (ok, msg) = synchronized(coreLock) {
                core.syncClockNow(month, day, hour24, minute, second, force)
            }
            if (force || ok) {
                callbacks.onClockSyncResult(ok, msg)
            }
        }

        fun exportStateBytes(): ByteArray = synchronized(coreLock) {
            core.exportStateBytes()
        }

        fun importStateBytes(bytes: ByteArray) {
            synchronized(coreLock) {
                core.importStateBytes(bytes)
            }
        }

        private fun runLoop() {
            try {
                synchronized(coreLock) {
                    if (initialStateBytes != null && initialStateBytes.isNotEmpty()) {
                        core.importStateBytes(initialStateBytes)
                    }
                }
                callbacks.onReady()

                val frameNs = (1_000_000_000L / targetFps.coerceAtLeast(15))
                val clockHz = core.clockHz.coerceAtLeast(1000L)
                var nextFrameNs = System.nanoTime()
                var cycleRemainder = 0.0
                var emulatedMs = 0.0

                while (running.get()) {
                    if (paused.get()) {
                        runCatching { Thread.sleep(35L) }
                        nextFrameNs = System.nanoTime()
                        continue
                    }

                    val mult = speedMultiplier
                    val frameSec = (1.0 / targetFps) * mult
                    val exactCycles = clockHz * frameSec + cycleRemainder
                    val cyclesToRun = exactCycles.toLong().coerceAtLeast(1L)
                    cycleRemainder = exactCycles - cyclesToRun

                    val wallSec = SystemClock.elapsedRealtimeNanos() / 1e9
                    val vram: ByteArray
                    val audioBytes: ByteArray

                    synchronized(coreLock) {
                        core.stepCycles(cyclesToRun)
                        emulatedMs += frameSec * 1000.0
                        if (!autoSyncedOnce && autoSync.get() && core.isClockSyncSupported && emulatedMs >= 1100.0) {
                            autoSyncedOnce = true
                            val cal = Calendar.getInstance()
                            val (ok, msg) = core.syncClockNow(
                                month = cal.get(Calendar.MONTH) + 1,
                                day = cal.get(Calendar.DAY_OF_MONTH),
                                hour24 = cal.get(Calendar.HOUR_OF_DAY),
                                minute = cal.get(Calendar.MINUTE),
                                second = cal.get(Calendar.SECOND),
                                force = false
                            )
                            if (ok) {
                                callbacks.onClockSyncResult(true, msg)
                            }
                        }
                        vram = core.getVram()
                        audioBytes = core.drainAudioEvents(wallSec)
                    }

                    callbacks.onVram(vram)
                    if (audioBytes.isNotEmpty()) {
                        callbacks.onAudioBatch(audioBytes)
                    }

                    nextFrameNs += frameNs
                    val sleepNs = nextFrameNs - System.nanoTime()
                    val maxSleepMs = (frameNs / 1_000_000L) + 4L
                    if (sleepNs > 800_000L) {
                        val ms = sleepNs / 1_000_000L
                        val remNs = (sleepNs % 1_000_000L).toInt()
                        runCatching { Thread.sleep(ms.coerceAtMost(maxSleepMs), remNs) }
                    } else if (sleepNs < -(frameNs * 4L)) {
                        nextFrameNs = System.nanoTime()
                    }
                }
            } catch (e: Exception) {
                callbacks.onError("Kotlin core error: ${e.message ?: e::class.java.simpleName}")
            }
        }
    }
}

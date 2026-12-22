package com.brickemupy.android.emulation

import android.content.Context
import android.os.Process
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.util.Calendar
import java.util.concurrent.atomic.AtomicReference

/**
 * Kotlin bridge managing the Chaquopy Python interpreter and active AndroidEmulatorSession.
 * Launches the Python CPU loop on an Android THREAD_PRIORITY_AUDIO thread so foreground services
 * (Home Screen Widgets & Wear OS Live Mirror) stay scheduled on fast CPU cores even when MainActivity
 * is closed or in the background.
 */
class EmulatorBridge(private val context: Context) {

    private val activeSession = AtomicReference<PyObject?>(null)
    private val cpuThread = AtomicReference<Thread?>(null)

    private fun ensurePython(): Python {
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(context.applicationContext))
        }
        return Python.getInstance()
    }

    fun startSession(
        configJson: String,
        callbacks: EmulatorCallbacks,
        autoSyncClock: Boolean = true,
        initialStateBytes: ByteArray? = null,
        targetFps: Int = 60
    ): Boolean {
        stopSession()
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
        activeSession.set(session)
        val supported = runCatching { session.callAttr("is_clock_sync_supported").toBoolean() }.getOrDefault(false)
        val thread = Thread({
            runCatching {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            }
            runCatching {
                session.callAttr("run_blocking")
            }
        }, "BrickEmuPy-CPU").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
        cpuThread.set(thread)
        return supported
    }

    fun stopSession() {
        val old = activeSession.getAndSet(null)
        val t = cpuThread.getAndSet(null)
        if (old != null) {
            runCatching { old.callAttr("stop") }
        }
        if (t != null && t !== Thread.currentThread() && t.isAlive) {
            runCatching { t.join(1500L) }
        }
    }

    fun pause() {
        activeSession.get()?.let { runCatching { it.callAttr("pause") } }
    }

    fun resume() {
        activeSession.get()?.let { runCatching { it.callAttr("resume") } }
    }

    fun reset() {
        activeSession.get()?.let { runCatching { it.callAttr("reset") } }
    }

    fun setSpeed(multiplier: Float) {
        activeSession.get()?.let { runCatching { it.callAttr("set_speed", multiplier.toDouble()) } }
    }

    fun pressButton(name: String) {
        activeSession.get()?.let { runCatching { it.callAttr("press_button", name) } }
    }

    fun releaseButton(name: String) {
        activeSession.get()?.let { runCatching { it.callAttr("release_button", name) } }
    }

    fun setAutoSyncClock(enabled: Boolean) {
        activeSession.get()?.let { runCatching { it.callAttr("set_auto_sync_clock", enabled) } }
    }

    fun syncClockToAndroidNow(force: Boolean = true) {
        val session = activeSession.get() ?: return
        val cal = Calendar.getInstance()
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val hour24 = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        val second = cal.get(Calendar.SECOND)
        runCatching {
            session.callAttr("sync_clock_now", month, day, hour24, minute, second, force)
        }
    }

    fun exportStateBytes(): ByteArray? {
        val session = activeSession.get() ?: return null
        return runCatching {
            val res = session.callAttr("export_state_bytes")
            res?.toJava(ByteArray::class.java)
        }.getOrNull()
    }

    fun importStateBytes(stateBytes: ByteArray) {
        val session = activeSession.get() ?: return
        runCatching { session.callAttr("import_state_bytes", stateBytes) }
    }

    /**
     * Runs a fast headless step for Home Screen Widgets, returning (vramBytes, newStateBytes).
     */
    fun runHeadlessSnapshot(
        configJson: String,
        stateBytes: ByteArray? = null,
        pressButton: String = "",
        stepMs: Int = 180
    ): Pair<ByteArray, ByteArray>? {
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
}

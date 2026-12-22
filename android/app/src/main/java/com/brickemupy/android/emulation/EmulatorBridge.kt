package com.brickemupy.android.emulation

import android.content.Context
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.util.Calendar
import java.util.concurrent.atomic.AtomicReference

/**
 * Kotlin bridge managing the Chaquopy Python interpreter and active AndroidEmulatorSession.
 */
class EmulatorBridge(private val context: Context) {

    private val activeSession = AtomicReference<PyObject?>(null)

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
        session.callAttr("start")
        return runCatching { session.callAttr("is_clock_sync_supported").toBoolean() }.getOrDefault(false)
    }

    fun stopSession() {
        val old = activeSession.getAndSet(null)
        if (old != null) {
            runCatching { old.callAttr("stop") }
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

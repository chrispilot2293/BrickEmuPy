package com.brickemupy.android.emulation

import android.content.Context
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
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

    fun startSession(configJson: String, callbacks: EmulatorCallbacks) {
        stopSession()
        val py = ensurePython()
        val module = py.getModule("android_emulator")
        val session = module.callAttr("create_session", configJson, callbacks)
        activeSession.set(session)
        session.callAttr("start")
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
}

package com.brickemupy.android.emulation

/**
 * Callback interface invoked from Python (Chaquopy) into Kotlin.
 * Kept via ProGuard rules so Python JNI lookups always resolve.
 */
interface EmulatorCallbacks {
    fun onReady()
    fun onVram(vram: ByteArray)
    fun onAudioPlay(
        channel: Int,
        freq: Double,
        noise: Boolean,
        amplitude: Double,
        goalTimeSec: Double,
        durationSec: Double
    )
    fun onAudioStop(channel: Int, goalTimeSec: Double)
    fun onAudioReset()
    fun onSvgElement(elementId: String, visible: Boolean)
    fun onError(message: String)
}

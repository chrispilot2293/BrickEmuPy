package com.brickemupy.android.emulation

/**
 * Callback interface invoked from Python (Chaquopy) into Kotlin.
 * Kept via ProGuard rules so Python JNI lookups always resolve.
 */
interface EmulatorCallbacks {
    fun onReady()
    fun onVram(vram: ByteArray)
    fun onAudioBatch(packedEvents: ByteArray)
    fun onAudioReset()
    fun onSvgElement(elementId: String, visible: Boolean)
    fun onClockSyncResult(success: Boolean, message: String)
    fun onError(message: String)
}

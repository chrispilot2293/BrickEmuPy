package com.brickemupy.android.cores

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Shared 40-byte little-endian audio event packet builder matching [com.brickemupy.android.emulation.AudioEngine.submitBatch].
 * Every pure-Kotlin core emits audio events in this exact zero-overhead wire format so AudioEngine
 * and Wear OS Watch Speaker streaming work identically across all classic & color handhelds.
 */
class KotlinAudioBatchBuilder(initialCapacityEvents: Int = 64) {
    private var buf = ByteBuffer.allocate(initialCapacityEvents * 40).order(ByteOrder.LITTLE_ENDIAN)
    private var count = 0

    private fun ensureCapacity(extraEvents: Int = 1) {
        val needed = (count + extraEvents) * 40
        if (needed > buf.capacity()) {
            val nextCap = maxOf(buf.capacity() * 2, needed)
            val next = ByteBuffer.allocate(nextCap).order(ByteOrder.LITTLE_ENDIAN)
            next.put(buf.array(), 0, count * 40)
            buf = next
        }
    }

    fun emitTone(
        channel: Int,
        freq: Double,
        amplitude: Double,
        goalTimeSec: Double,
        durationSec: Double = 0.0,
        noise: Boolean = false,
        square: Boolean = false
    ) {
        ensureCapacity(1)
        var flags = 0
        if (noise) flags = flags or 2
        if (square) flags = flags or 4
        buf.putInt(channel)
        buf.putInt(flags)
        buf.putDouble(freq)
        buf.putDouble(amplitude)
        buf.putDouble(goalTimeSec)
        buf.putDouble(durationSec)
        count++
    }

    fun emitStop(channel: Int, goalTimeSec: Double) {
        ensureCapacity(1)
        buf.putInt(channel)
        buf.putInt(1) // isStop
        buf.putDouble(0.0)
        buf.putDouble(0.0)
        buf.putDouble(goalTimeSec)
        buf.putDouble(0.0)
        count++
    }

    fun isEmpty(): Boolean = count == 0

    fun drain(): ByteArray {
        if (count == 0) return ByteArray(0)
        val out = buf.array().copyOf(count * 40)
        buf.clear()
        count = 0
        return out
    }

    fun clear() {
        buf.clear()
        count = 0
    }
}

/**
 * Pure Kotlin (ART) interface for classic segment/dot-matrix handheld cores
 * (E0C6200, SPLB32, HT4BIT/HT943/HTG12N0).
 */
interface KotlinClassicCore {
    val clockHz: Long
    val isClockSyncSupported: Boolean

    fun reset()
    fun stepCycles(cycles: Long)
    fun getVram(): ByteArray
    fun setButton(buttonName: String, pressed: Boolean)
    fun drainAudioEvents(wallTimeSec: Double): ByteArray
    fun exportStateBytes(): ByteArray
    fun importStateBytes(stateBytes: ByteArray): Boolean
    fun syncClockNow(month: Int, day: Int, hour24: Int, minute: Int, second: Int, force: Boolean): Pair<Boolean, String>

    /** Optional virtual link hook (CON_V3_IR for SPLB32, CON_DGM for E0C6200). */
    fun setLinkPeer(peer: KotlinClassicCore?) {}
    fun onPeerIrPulse(active: Boolean, cycleHint: Long) {}
    fun onPeerIrBytes(data: ByteArray) {}
    fun onPeerPinState(pinLevel: Int) {}
}

/**
 * Pure Kotlin (ART) interface for 128x128 (or custom-resolution) RGB Color handheld cores:
 *  - S1C33 (TamaEmu: Plus Color, Hexagontchi, iD, iD Melody, iD L, P's + VDP, 4U, 4U+)
 *  - GPBT03 / ARM926 (Nijiiro-Egg: Tamagotchi ON / Meets)
 *  - Sonix Cortex-M3 (Capybara: Tamagotchi Paradise)
 */
interface KotlinColorCore {
    val panelWidth: Int get() = 128
    val panelHeight: Int get() = 128
    val coreTag: String

    fun reset()

    /**
     * Advances emulation by one video frame (~1/60 s), writing ARGB8888 pixels into [outPixels]
     * (size >= panelWidth * panelHeight) and returning packed 40-byte AudioEngine event batches
     * (or empty ByteArray if silent / using [drainPcmAudio]).
     */
    fun stepFrame(
        btnMask: Int,
        rtcMult: Int,
        stayAwake: Boolean,
        wallRelSec: Double,
        outPixels: IntArray
    ): ByteArray

    /**
     * Optional raw 16-bit mono PCM audio (e.g. 44.1 kHz or native sample rate) for cores that
     * synthesize PCM directly (such as Tamagotchi Paradise / ON). Returns null when using event batches.
     */
    fun drainPcmSamples(): Pair<ShortArray, Int>? = null

    fun syncClock(year: Int, month: Int, day: Int, dow: Int, hour24: Int, minute: Int, second: Int)
    fun setNfcTouch(on: Boolean) {}

    /** Tamagotchi Paradise rotary zoom dial delta (+1 clockwise, -1 counter-clockwise) or dial click. */
    fun setDialEvent(delta: Int, pressed: Boolean) {}

    /** Tamagotchi P's Virtual Deco Pierce (VDP) ROM attachment (null to eject). */
    fun attachVdp(vdpBytes: ByteArray?): Boolean = false
    fun hasVdpAttached(): Boolean = false

    /** Virtual peer-to-peer linking (TamaEmu IR / NFC, Paradise UART). */
    fun setLinkPeer(peer: KotlinColorCore?) {}
    fun receiveIrBytes(data: ByteArray) {}
    fun receiveNfcPayload(data: ByteArray) {}
    fun receiveUartBytes(data: ByteArray) {}

    fun exportStateBytes(): ByteArray?
    fun importStateBytes(stateBytes: ByteArray): Boolean
    fun flushSave(savPath: String?): Boolean
    fun destroy() {}
}

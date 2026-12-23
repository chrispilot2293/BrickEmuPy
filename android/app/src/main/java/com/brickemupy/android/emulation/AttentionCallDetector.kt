package com.brickemupy.android.emulation

import android.os.SystemClock
import com.brickemupy.android.renderer.BrickSvgScene

/**
 * Hardware-accurate Tamagotchi / Digimon Attention Icon detector shared by Phone and Wear OS.
 *
 * Triggers ONLY when the device's dedicated Attention / Call status icon in VRAM (the bottom-right
 * status icon on Tamagotchi P1/P2/Angel/Morino/Umino/Mothra/Genjintch/Yasashii/Connection V3/
 * Uratama & Digimon V1-V4) becomes illuminated and remains lit continuously for >= 1.5 s:
 *  - ZERO audio-based triggers (eliminating all false notifications from beeps or idle audio!)
 *  - Rejects LCD self-test / reset / battery-check frames where >= 3 other status icons light up at once
 *  - Fires strictly ONCE per illumination event and will not re-fire until the icon turns OFF for >= 3 s
 */
class AttentionCallDetector(
    private val onAttentionCall: (reason: String) -> Unit
) {
    companion object {
        private const val BOOT_GRACE_MS = 6_000L
        private const val ICON_USER_QUIET_MS = 2_000L
        private const val ICON_HOLD_CONFIRM_MS = 1_500L
        private const val ICON_CLEAR_RESET_MS = 3_000L
        private const val COOLDOWN_MS = 60_000L
    }

    @Volatile private var enabled: Boolean = false
    @Volatile private var iconByte: Int = -1
    @Volatile private var iconBit: Int = -1
    @Volatile private var otherIconCoords: Array<IntArray> = emptyArray()
    @Volatile private var sessionStartMs: Long = 0L
    @Volatile private var lastUserInputMs: Long = 0L
    @Volatile private var lastAlertMs: Long = 0L

    private var iconLitSinceMs: Long = 0L
    private var iconOffSinceMs: Long = 0L
    private var iconAlertFiredForCurrentLit: Boolean = false

    fun setEnabled(enabled: Boolean) {
        this.enabled = enabled
    }

    fun resetForSession(scene: BrickSvgScene?, hasDedicatedAttentionIcon: Boolean = true) {
        val now = SystemClock.uptimeMillis()
        sessionStartMs = now
        lastUserInputMs = now
        iconLitSinceMs = 0L
        iconOffSinceMs = 0L
        iconAlertFiredForCurrentLit = false

        val layout = if (hasDedicatedAttentionIcon) scene?.circularLayout else null
        // Classic virtual pets (Tamagotchi / Digimon) have 3..6 top icons and 3..6 bottom icons,
        // with the dedicated Attention / Call icon strictly in the bottom-right corner.
        val isVirtualPetIconLayout = layout != null &&
            layout.topIcons.size in 3..6 &&
            layout.bottomIcons.size in 3..6

        if (isVirtualPetIconLayout && layout != null) {
            val attnSeg = layout.bottomIcons.last()
            iconByte = attnSeg.ramByte
            iconBit = attnSeg.ramBit
            val others = ArrayList<IntArray>(layout.topIcons.size + layout.bottomIcons.size - 1)
            for (seg in layout.topIcons) {
                others.add(intArrayOf(seg.ramByte, seg.ramBit))
            }
            for (i in 0 until layout.bottomIcons.size - 1) {
                val seg = layout.bottomIcons[i]
                others.add(intArrayOf(seg.ramByte, seg.ramBit))
            }
            otherIconCoords = others.toTypedArray()
        } else {
            iconByte = -1
            iconBit = -1
            otherIconCoords = emptyArray()
        }
    }

    fun onUserInput() {
        lastUserInputMs = SystemClock.uptimeMillis()
    }

    fun onVram(vram: ByteArray) {
        if (!enabled) return
        val b = iconByte
        val bit = iconBit
        if (b < 0 || b >= vram.size || bit !in 0..7) return

        val now = SystemClock.uptimeMillis()
        if (now - sessionStartMs < BOOT_GRACE_MS) return

        val isLit = ((vram[b].toInt() ushr bit) and 1) == 1
        if (isLit) {
            // Guard against all-segments LCD self-test / reset / battery flash frames
            var otherLitCount = 0
            val others = otherIconCoords
            for (i in others.indices) {
                val ob = others[i][0]
                val obit = others[i][1]
                if (ob in vram.indices && ((vram[ob].toInt() ushr obit) and 1) == 1) {
                    otherLitCount++
                    if (otherLitCount >= 3) {
                        iconLitSinceMs = 0L
                        return
                    }
                }
            }

            iconOffSinceMs = 0L
            if (iconLitSinceMs == 0L) {
                iconLitSinceMs = now
            }
            val heldEnough = (now - iconLitSinceMs) >= ICON_HOLD_CONFIRM_MS
            val userQuiet = (now - lastUserInputMs) >= ICON_USER_QUIET_MS
            val cooldownReady = lastAlertMs == 0L || (now - lastAlertMs) >= COOLDOWN_MS
            if (heldEnough && userQuiet && !iconAlertFiredForCurrentLit && cooldownReady) {
                iconAlertFiredForCurrentLit = true
                lastAlertMs = now
                onAttentionCall("Attention icon is illuminated")
            }
        } else {
            iconLitSinceMs = 0L
            if (iconAlertFiredForCurrentLit) {
                if (iconOffSinceMs == 0L) iconOffSinceMs = now
                if (now - iconOffSinceMs >= ICON_CLEAR_RESET_MS) {
                    iconAlertFiredForCurrentLit = false
                    iconOffSinceMs = 0L
                }
            }
        }
    }
}

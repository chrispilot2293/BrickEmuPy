package com.brickemupy.android.emulation

import android.os.SystemClock
import com.brickemupy.android.renderer.BrickSvgScene

/**
 * Hardware-accurate Virtual Pet Attention Call detector shared by Phone and Wear OS.
 *
 * Detects when a Tamagotchi, Digimon, or other virtual pet calls for attention using two
 * complementary signals:
 *  1. Dedicated Attention / Call Icon in VRAM (bottom-right status icon on Tamagotchi P1/P2/Angel/
 *     Morino/Umino/Mothra/Genjintch/Yasashii/Connection V3/Uratama & Digimon V1-V4): triggers when
 *     the icon stays lit continuously for >= 1.1 s while the user isn't actively pressing buttons.
 *  2. Unsolicited Call Beep (universal fallback for Color Series S1C33, Mini 2017, and blinking
 *     calls): triggers when non-silent piezo sound plays after >= 12 s of user inactivity (ignoring
 *     boot chimes during the first 8 s after power-on/reset).
 */
class AttentionCallDetector(
    private val onAttentionCall: (reason: String) -> Unit
) {
    companion object {
        private const val BOOT_GRACE_MS = 8_000L
        private const val ICON_USER_QUIET_MS = 2_500L
        private const val ICON_HOLD_CONFIRM_MS = 1_100L
        private const val ICON_CLEAR_RESET_MS = 2_000L
        private const val AUDIO_IDLE_THRESHOLD_MS = 12_000L
        private const val COOLDOWN_MS = 75_000L
    }

    @Volatile private var enabled: Boolean = false
    @Volatile private var iconByte: Int = -1
    @Volatile private var iconBit: Int = -1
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

        val attnSeg = if (hasDedicatedAttentionIcon) {
            scene?.circularLayout?.bottomIcons?.lastOrNull()
        } else null
        if (attnSeg != null) {
            iconByte = attnSeg.ramByte
            iconBit = attnSeg.ramBit
        } else {
            iconByte = -1
            iconBit = -1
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
            iconOffSinceMs = 0L
            if (iconLitSinceMs == 0L) {
                iconLitSinceMs = now
            }
            val heldEnough = (now - iconLitSinceMs) >= ICON_HOLD_CONFIRM_MS
            val userQuiet = (now - lastUserInputMs) >= ICON_USER_QUIET_MS
            val cooldownReady = (now - lastAlertMs) >= COOLDOWN_MS
            if (heldEnough && userQuiet && !iconAlertFiredForCurrentLit && cooldownReady) {
                iconAlertFiredForCurrentLit = true
                lastAlertMs = now
                onAttentionCall("Attention icon is lit")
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

    /**
     * Checks packed 16-byte AudioEngine batches (little-endian int64 clock + int32 state + int32 pad)
     * for unsolicited audible piezo beeps after user inactivity.
     */
    fun onAudioBatch(packedEvents: ByteArray) {
        if (!enabled || packedEvents.size < 16) return
        val now = SystemClock.uptimeMillis()
        if (now - sessionStartMs < BOOT_GRACE_MS) return
        if (now - lastUserInputMs < AUDIO_IDLE_THRESHOLD_MS) return
        if (now - lastAlertMs < COOLDOWN_MS) return

        // Scan packed 16-byte events for any active tone/level (state != 0)
        var hasAudibleTone = false
        var offset = 0
        while (offset + 12 <= packedEvents.size) {
            val s0 = packedEvents[offset + 8].toInt() and 0xFF
            val s1 = packedEvents[offset + 9].toInt() and 0xFF
            val s2 = packedEvents[offset + 10].toInt() and 0xFF
            val s3 = packedEvents[offset + 11].toInt() and 0xFF
            if ((s0 or s1 or s2 or s3) != 0) {
                hasAudibleTone = true
                break
            }
            offset += 16
        }
        if (hasAudibleTone) {
            lastAlertMs = now
            onAttentionCall("Calling for attention!")
        }
    }
}

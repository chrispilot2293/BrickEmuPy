package com.brickemupy.android.cores.capybara

import kotlin.math.abs

/**
 * Tamagotchi Paradise buzzer & voice-table PCM audio synthesizer matching
 * `capybara/src/emulator/mod.rs` (voice discovery & pitch calculation),
 * `capybara/src/app.rs` (note tracking & stale-note suppression), and
 * `capybara/src/audio.rs` (phase-continuous 44.1 kHz square wave).
 */
class CapybaraAudio {
    private val voiceAddresses = ArrayList<Int>(16)
    private var lastVoiceScanCycles: Long = -1L
    private var soundWasPlaying: Boolean = false
    private var staleNoteHz: Float = 0.0f
    private var staleUntilCycles: Long = 0L

    private var currentNoteHz: Float = 0.0f
    private var noteSinceCycles: Long = 0L

    // Per-frame recorded note segments (parallel primitive arrays, zero allocation)
    private var segFreqs = FloatArray(64)
    private var segCycles = LongArray(64)
    private var segCount: Int = 0

    // Phase-continuous 44.1 kHz PCM output buffer
    private var phase: Float = 0.0f
    private var pcmBuf = ShortArray(4096)
    private var pcmLen: Int = 0
    private var hadSoundLastFrame: Boolean = false

    fun reset(cycles: Long = 0L) {
        voiceAddresses.clear()
        lastVoiceScanCycles = -1L
        soundWasPlaying = false
        staleNoteHz = 0.0f
        staleUntilCycles = 0L
        currentNoteHz = 0.0f
        noteSinceCycles = cycles
        segCount = 0
        phase = 0.0f
        pcmLen = 0
        hadSoundLastFrame = false
    }

    fun clearVoices() {
        voiceAddresses.clear()
        lastVoiceScanCycles = -1L
    }

    /** Hardware CT32B7 PWM buzzer frequency when configured by guest, or null to use SRAM voices. */
    fun noteProgramme(bus: MemoryBus, periph: Peripherals, entrySp: Int, entryPc: Int, hasReport: Boolean): Float? {
        val customVectors = hasReport && (bus.pram.readU32(0) != entrySp || bus.pram.readU32(4) != entryPc)
        val regs = periph.timers.buzzerRegs
        val period = regs[0x24 ushr 2].toLong() and 0xFFFF_FFFFL
        val match0 = regs[0x18 ushr 2].toLong() and 0xFFFF_FFFFL
        val pwmConfigured = period > 0L && match0 > 0L && match0 < period
        return if (pwmConfigured || customVectors || bus.pram.readU32(0x140) == 0x444C_4546) {
            periph.timers.buzzerFrequency()
        } else {
            null
        }
    }

    private fun readSramU8(sram: ByteArray, addr: Int): Int {
        val o = addr - MemoryMap.SRAM_BASE
        return if (o in 0 until sram.size) sram[o].toInt() and 0xFF else 0
    }

    private fun readSramU32(sram: ByteArray, addr: Int): Int {
        val o = addr - MemoryMap.SRAM_BASE
        if (o < 0 || o + 4 > sram.size) return 0
        return (sram[o].toInt() and 0xFF) or
            ((sram[o + 1].toInt() and 0xFF) shl 8) or
            ((sram[o + 2].toInt() and 0xFF) shl 16) or
            ((sram[o + 3].toInt() and 0xFF) shl 24)
    }

    private fun sonEnCoursAddr(edition: CapybaraEdition): Int =
        SON_EN_COURS + if (edition == CapybaraEdition.JADE_FOREST) 8 else 0

    private fun localiserLesVoix(sram: ByteArray) {
        val candidates = ArrayList<Int>(16)
        var o = 0
        val limit = sram.size - 16
        while (o <= limit) {
            val w = (sram[o].toInt() and 0xFF) or
                ((sram[o + 1].toInt() and 0xFF) shl 8) or
                ((sram[o + 2].toInt() and 0xFF) shl 16) or
                ((sram[o + 3].toInt() and 0xFF) shl 24)
            if (w == HORLOGE_VOIX) {
                candidates.add(MemoryMap.SRAM_BASE + o)
            }
            o += 4
        }
        if (candidates.isEmpty()) return

        var bestBase = -1
        var bestCount = 0
        for (i in candidates.indices) {
            val a = candidates[i]
            var count = 0
            for (j in candidates.indices) {
                val b = candidates[j]
                val diff = if (b >= a) b - a else a - b
                if (diff % TAILLE_VOIX == 0) count++
            }
            if (count > bestCount) {
                bestCount = count
                bestBase = a
            }
        }
        if (bestBase >= 0) {
            voiceAddresses.clear()
            for (j in candidates.indices) {
                val b = candidates[j]
                val diff = if (b >= bestBase) b - bestBase else bestBase - b
                if (diff % TAILLE_VOIX == 0) {
                    voiceAddresses.add(b)
                }
            }
        }
    }

    private fun currentSramNote(sram: ByteArray, edition: CapybaraEdition): Float {
        if (readSramU8(sram, sonEnCoursAddr(edition)) == 0) return 0.0f
        for (i in voiceAddresses.indices) {
            val base = voiceAddresses[i]
            if (readSramU32(sram, base) != HORLOGE_VOIX) continue
            if (readSramU8(sram, base + 8) == 0) continue
            val hz = hauteurDeVoix(readSramU32(sram, base + 4))
            if (hz > 0.0f && readSramU32(sram, base + 0x0C) != 0) {
                return hz
            }
        }
        return 0.0f
    }

    private fun evaluateNote(
        cycles: Long,
        bus: MemoryBus,
        periph: Peripherals,
        edition: CapybaraEdition,
        entrySp: Int,
        entryPc: Int,
        hasReport: Boolean
    ): Float {
        val pwm = noteProgramme(bus, periph, entrySp, entryPc, hasReport)
        if (pwm != null) {
            soundWasPlaying = pwm > 0.0f
            staleUntilCycles = 0L
            return pwm
        }

        val sram = bus.sram.data
        val playing = readSramU8(sram, sonEnCoursAddr(edition)) != 0
        if (playing && (!soundWasPlaying ||
                (voiceAddresses.isEmpty() && (lastVoiceScanCycles < 0L || cycles - lastVoiceScanCycles >= VOICE_RESCAN_CYCLES)))
        ) {
            localiserLesVoix(sram)
            lastVoiceScanCycles = cycles
        }
        if (playing && !soundWasPlaying) {
            staleNoteHz = currentSramNote(sram, edition)
            staleUntilCycles = cycles + (SnSysRegisters.CYCLES_PAR_SECONDE / 20L) // 50 ms
        }
        soundWasPlaying = playing

        val note = currentSramNote(sram, edition)
        if (note > 0.0f && cycles < staleUntilCycles) {
            if (abs(note - staleNoteHz) < 0.5f) {
                return 0.0f
            }
            staleUntilCycles = 0L
        }
        return note
    }

    /** Samples the current note after an execution chunk and records frequency transitions. */
    fun sampleAfterChunk(
        cycles: Long,
        bus: MemoryBus,
        periph: Peripherals,
        edition: CapybaraEdition,
        entrySp: Int,
        entryPc: Int,
        hasReport: Boolean
    ) {
        val note = evaluateNote(cycles, bus, periph, edition, entrySp, entryPc, hasReport)
        if (abs(note - currentNoteHz) > 0.5f) {
            val dur = (cycles - noteSinceCycles).coerceAtLeast(0L)
            if (dur > 0L) {
                pushSegment(currentNoteHz, dur)
            }
            currentNoteHz = note
            noteSinceCycles = cycles
        }
    }

    /** Finalizes the frame's note segments and synthesizes 16-bit mono PCM at 44,100 Hz. */
    fun finishFrame(cycles: Long, frameSeconds: Float = 1.0f / 60.0f) {
        val rem = (cycles - noteSinceCycles).coerceAtLeast(0L)
        if (rem > 0L) {
            pushSegment(currentNoteHz, rem)
            noteSinceCycles = cycles
        }

        var anyTone = false
        var totalCycles = 0L
        for (i in 0 until segCount) {
            totalCycles += segCycles[i]
            if (segFreqs[i] > 0.0f) anyTone = true
        }

        if (!anyTone || totalCycles <= 0L) {
            if (hadSoundLastFrame) {
                // Emit a short clean silence frame so AudioTrack doesn't pop on stop
                val silenceSamples = (SAMPLE_RATE * frameSeconds).toInt().coerceAtLeast(1)
                ensurePcmCapacity(silenceSamples)
                for (i in 0 until silenceSamples) {
                    pcmBuf[pcmLen++] = 0
                }
                hadSoundLastFrame = false
            }
            phase = 0.0f
            segCount = 0
            return
        }

        hadSoundLastFrame = true
        val totalSamples = (SAMPLE_RATE * frameSeconds).toInt().coerceAtLeast(1)
        ensurePcmCapacity(totalSamples + segCount)

        var emitted = 0
        for (i in 0 until segCount) {
            val freq = segFreqs[i]
            val cyc = segCycles[i]
            val count = if (i == segCount - 1) {
                (totalSamples - emitted).coerceAtLeast(0)
            } else {
                ((totalSamples.toDouble() * cyc.toDouble()) / totalCycles.toDouble()).toInt()
            }
            if (count <= 0) continue
            if (freq <= 0.0f) {
                for (k in 0 until count) {
                    pcmBuf[pcmLen++] = 0
                }
                phase = 0.0f
            } else {
                val step = freq / SAMPLE_RATE.toFloat()
                for (k in 0 until count) {
                    phase += step
                    if (phase >= 1.0f) phase -= 1.0f
                    pcmBuf[pcmLen++] = if (phase < 0.5f) SQUARE_AMP else (-SQUARE_AMP).toShort()
                }
            }
            emitted += count
        }
        segCount = 0
    }

    /** Drains synthesized 16-bit mono PCM samples and sample rate (44,100 Hz), or null if silent. */
    fun drainPcmSamples(): Pair<ShortArray, Int>? {
        if (pcmLen == 0) return null
        val out = pcmBuf.copyOf(pcmLen)
        pcmLen = 0
        return Pair(out, SAMPLE_RATE)
    }

    private fun pushSegment(freq: Float, cycles: Long) {
        if (segCount >= segFreqs.size) {
            val next = segFreqs.size * 2
            segFreqs = segFreqs.copyOf(next)
            segCycles = segCycles.copyOf(next)
        }
        segFreqs[segCount] = freq
        segCycles[segCount] = cycles
        segCount++
    }

    private fun ensurePcmCapacity(extra: Int) {
        val needed = pcmLen + extra
        if (needed > pcmBuf.size) {
            val nextCap = maxOf(pcmBuf.size * 2, needed)
            // Guard against unbounded growth if drainPcmSamples() is never called
            if (nextCap > MAX_PCM_BUFFER) {
                pcmLen = 0
            } else {
                pcmBuf = pcmBuf.copyOf(nextCap)
            }
        }
    }

    companion object {
        const val SAMPLE_RATE: Int = 44_100
        private const val SQUARE_AMP: Short = 5900 // ~0.18 full scale matching audio.rs
        private const val MAX_PCM_BUFFER: Int = SAMPLE_RATE * 2
        private const val SON_EN_COURS: Int = 0x1801_4284
        private const val TAILLE_VOIX: Int = 0x34
        private const val HORLOGE_VOIX: Int = 0x05B8_D800
        private const val BASE_DE_TEMPS_AUDIO: Float = 750_000.0f
        private const val VOICE_RESCAN_CYCLES: Long = SnSysRegisters.CYCLES_PAR_SECONDE / 2L

        fun hauteurDeVoix(compte: Int): Float {
            if (compte == 0) return 0.0f
            val hz = BASE_DE_TEMPS_AUDIO / (compte.toLong() and 0xFFFF_FFFFL).toFloat()
            return if (hz in 20.0f..12_000.0f) hz else 0.0f
        }
    }
}

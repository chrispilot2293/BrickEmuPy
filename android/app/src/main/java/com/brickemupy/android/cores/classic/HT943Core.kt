package com.brickemupy.android.cores.classic

import com.brickemupy.android.cores.KotlinClassicCore

/**
 * 100% pure-Kotlin (ART) opcode-accurate Holtek 4-bit core family:
 * HT4BIT, HT943 (E23 Plus Mark II 96-in-1 / Brick Game / MameTamagotch / Puyolin),
 * and HTG12N0 (Mickey VGS).
 */
class HT943Core internal constructor(
    private val variant: Variant,
    private val rom: ByteArray,
    soundRom: ByteArray,
    override val clockHz: Long,
    private val timerClockDiv: Int,
    rtcClockDiv: Int,
    private val ppPullupMask: Int,
    private val pmPullupMask: Int,
    private val psPullupMask: Int,
    private val ppWakeupMask: Int,
    private val pmWakeupMask: Int,
    private val psWakeupMask: Int,
    private val soundFreqDiv: Int,
    soundSpeedDiv: IntArray,
    soundEffect: IntArray,
    private val directInputs: Map<String, DirectButtonBinding>,
    matrixInputs: Map<String, MatrixButtonBinding>
) : KotlinClassicCore {

    enum class Variant { HT4BIT, HT943, HTG12N0 }

    override val isClockSyncSupported: Boolean = false

    private val romSize = rom.size
    private val romMask = if (romSize > 0 && (romSize and (romSize - 1)) == 0) romSize - 1 else 0

    // Memory (4-bit nibbles stored as 0..15)
    private val ram = ByteArray(RAM_SIZE)
    private val vram = ByteArray(HTG12N0_VRAM_SIZE)

    // CPU registers
    private var acc = 0
    private val wr = IntArray(5)
    private var pc = 0
    private var stack = 0

    // Flags
    private var ei = 0
    private var cf = 0
    private var tf = 0
    private var ef = 0
    private var halt = 0
    private var resetPin = 0

    // Timer
    private var timerf = 0
    private var tc = 0
    private var timerClockCounter = 0

    // Variant I/O ports & HTG12N0 RTC
    private var pa = 0
    private var pb = 0
    private var portC = 0
    private var pp = ppPullupMask and 0xF
    private var pm = pmPullupMask and 0xF
    private var ps = psPullupMask and 0xF

    private val rtcDiv = (clockHz.toDouble() / SUB_CLOCK.toDouble()) * rtcClockDiv.toDouble()
    private var rtcCounter = 0.0

    // HT4BITsound state
    private val srom = ByteArray(SROM_SIZE)
    private val soundSpeedDiv = soundSpeedDiv.copyOf(16)
    private val soundEffect = soundEffect.copyOf(16)
    private val audioQueue = ClassicAudioQueue(clockHz)
    private var sndClockCounter = 0
    private var sndNoteCounter = 0
    private var sndChannel = 0
    private var sndRepeatCycle = false
    private var sndOn = false
    private var sndCycleCounter = 0L

    // Counters
    private var instrCounter = 0L
    private var totalCycles = 0.0
    private var cycleCarry = 0L

    // Matrix input
    private val matrixInput = MatrixInputController(matrixInputs, PORT_COUNT) { port, mask, level ->
        pinHandler(port, mask, level)
    }

    init {
        val sLen = minOf(soundRom.size, SROM_SIZE)
        if (sLen > 0) System.arraycopy(soundRom, 0, srom, 0, sLen)
        internalReset()
    }

    private fun readRom(addr: Int): Int {
        return if (romMask != 0) {
            rom[addr and romMask].toInt() and 0xFF
        } else {
            val idx = addr % romSize
            rom[if (idx < 0) idx + romSize else idx].toInt() and 0xFF
        }
    }

    private fun internalReset() {
        acc = 0
        wr.fill(0)
        pc = 0
        stack = 0

        ei = 0
        cf = 0
        tf = 0
        ef = 0
        halt = 0
        resetPin = 0

        timerf = 0
        tc = 0
        timerClockCounter = 0
        instrCounter = 0L

        soundSetOff()
        sndRepeatCycle = false

        when (variant) {
            Variant.HT943 -> {
                ram.fill(0xF.toByte())
                pa = 0
                pp = ppPullupMask and 0xF
                ps = psPullupMask and 0xF
                pm = pmPullupMask and 0xF
            }
            Variant.HTG12N0 -> {
                ram.fill(0)
                vram.fill(0)
                rtcCounter = 0.0
                pa = 0
                pb = 0
                portC = 0
                ps = psPullupMask and 0xF
                pm = pmPullupMask and 0xF
            }
            Variant.HT4BIT -> {
                ram.fill(0)
                pa = 0
                pp = ppPullupMask and 0xF
                ps = psPullupMask and 0xF
                pm = pmPullupMask and 0xF
            }
        }
    }

    override fun reset() {
        internalReset()
        cycleCarry = 0L
        audioQueue.clear()
    }

    // --- Sound (HT4BITsound) ---

    private fun soundClock(execCycles: Int) {
        sndCycleCounter += execCycles
        if (sndOn) {
            sndClockCounter -= execCycles
            if (sndClockCounter <= 0) {
                val channelSize = SINGLE_SIZE_CHANNEL_SIZE * (if (sndChannel >= SINGLE_SIZE_CHANNEL_COUNT) 2 else 1)
                if (sndNoteCounter >= channelSize) {
                    sndNoteCounter = 0
                    if (!sndRepeatCycle) {
                        sndOn = false
                        audioQueue.emitStop(SOUND_CHANNEL, totalCycles)
                    }
                } else {
                    val speedIdx = soundSpeedDiv[sndChannel and 0xF] and 0x7F
                    sndClockCounter += LFSR2DIV[speedIdx] * soundFreqDiv * 16
                    val freq = soundGetFreq()
                    if (freq > 0.0) {
                        val isNoise = (soundEffect[sndChannel and 0xF] and 1) != 0
                        audioQueue.emitTone(
                            SOUND_CHANNEL,
                            freq,
                            SQUARENESS_FACTOR,
                            totalCycles,
                            noise = isNoise
                        )
                    } else {
                        audioQueue.emitStop(SOUND_CHANNEL, totalCycles)
                    }
                    sndNoteCounter++
                }
            }
        }
    }

    private fun soundGetFreq(): Double {
        var offset = sndChannel * SINGLE_SIZE_CHANNEL_SIZE
        if (sndChannel > SINGLE_SIZE_CHANNEL_COUNT) {
            offset += (sndChannel - SINGLE_SIZE_CHANNEL_COUNT) * SINGLE_SIZE_CHANNEL_SIZE
        }
        val idx = offset + sndNoteCounter
        if (idx !in 0 until SROM_SIZE) return 0.0
        val note = srom[idx].toInt() and 0xFF
        if (note == 0) return 0.0
        val div = LFSR2DIV[note and 0x7F]
        if (div == 0) return 0.0
        return (clockHz.toDouble() / soundFreqDiv.toDouble() / div.toDouble()) * 2.0
    }

    private fun soundSetOff() {
        sndOn = false
        audioQueue.emitStop(SOUND_CHANNEL, totalCycles)
    }

    private fun soundSetChannel(channel: Int) {
        sndOn = true
        sndNoteCounter = 0
        sndChannel = channel and 0xF
    }

    // --- Memory Access ---

    private fun readRam(rp: Int): Int {
        val index = ((wr[rp + 1] and 0xF) shl 4) or (wr[rp] and 0xF)
        return if (variant == Variant.HTG12N0) {
            when {
                index >= 128 -> vram[index - 128].toInt() and 0xF
                (portC and PC_RAM_BANK1) != 0 -> ram[index + 128].toInt() and 0xF
                else -> ram[index].toInt() and 0xF
            }
        } else {
            ram[index].toInt() and 0xF
        }
    }

    private fun writeRam(rp: Int, value: Int) {
        val v = (value and 0xF).toByte()
        val index = ((wr[rp + 1] and 0xF) shl 4) or (wr[rp] and 0xF)
        if (variant == Variant.HTG12N0) {
            when {
                index >= 128 -> vram[index - 128] = v
                (portC and PC_RAM_BANK1) != 0 -> ram[index + 128] = v
                else -> ram[index] = v
            }
        } else {
            ram[index] = v
        }
    }

    // --- Ports & Inputs ---
    // Note: in HT943 / HTG12N0 configs, direct_input "mask" is the pin index (0..3).

    private fun pinHandler(port: Int, pin: Int, level: Int) {
        if (level >= 0) {
            pinSet(port, pin, if (level != 0) 1 else 0)
        } else {
            pinRelease(port, pin)
        }
    }

    private fun pinSet(port: Int, pin: Int, level: Int) {
        val bit = 1 shl (pin and 3)
        if (variant == Variant.HTG12N0) {
            when (port) {
                PORT_PM -> {
                    pm = ((pm and bit.inv()) or (level shl (pin and 3))) and 0xF
                    if ((pmWakeupMask and bit) != 0) halt = 0
                }
                PORT_PS -> {
                    ps = ((ps and bit.inv()) or (level shl (pin and 3))) and 0xF
                    if ((psWakeupMask and bit) != 0) halt = 0
                }
                PORT_RES -> {
                    internalReset()
                    resetPin = 1
                }
            }
        } else {
            when (port) {
                PORT_PP -> {
                    pp = ((pp and bit.inv()) or (level shl (pin and 3))) and 0xF
                    if (halt != 0 && (ppWakeupMask and bit) != 0 && level == 0) {
                        ef = 1
                        halt = 0
                    }
                }
                PORT_PM -> {
                    pm = ((pm and bit.inv()) or (level shl (pin and 3))) and 0xF
                    if (halt != 0 && (pmWakeupMask and bit) != 0 && level == 0) {
                        ef = 1
                        halt = 0
                    }
                }
                PORT_PS -> {
                    ps = ((ps and bit.inv()) or (level shl (pin and 3))) and 0xF
                    if (halt != 0 && (psWakeupMask and bit) != 0 && level == 0) {
                        ef = 1
                        halt = 0
                    }
                }
                PORT_RES -> {
                    internalReset()
                    resetPin = 1
                }
            }
        }
    }

    private fun pinRelease(port: Int, pin: Int) {
        val bit = 1 shl (pin and 3)
        when (port) {
            PORT_PP -> pp = ((pp and bit.inv()) or (ppPullupMask and bit)) and 0xF
            PORT_PM -> pm = ((pm and bit.inv()) or (pmPullupMask and bit)) and 0xF
            PORT_PS -> ps = ((ps and bit.inv()) or (psPullupMask and bit)) and 0xF
            PORT_RES -> resetPin = 0
        }
    }

    override fun setButton(buttonName: String, pressed: Boolean) {
        val direct = directInputs[buttonName]
        if (direct != null) {
            pinHandler(direct.port, direct.mask, if (pressed) direct.level else -1)
        }
        matrixInput.setButton(buttonName, pressed)
    }

    // --- Execution ---

    private fun interrupt(location: Int) {
        stack = (cf shl 12) or (pc and 0xFFF)
        pc = (pc and 0xF000) or location
    }

    override fun stepCycles(cycles: Long) {
        if (cycles <= 0L) return
        var remaining = cycles - cycleCarry
        val isHtg12n0 = variant == Variant.HTG12N0

        while (remaining > 0L) {
            val execCycles: Int
            if ((halt or resetPin) == 0) {
                if (ei != 0 && stack == 0) {
                    if (ef != 0) {
                        ef = 0
                        interrupt(EXTERNAL_INT_LOCATION)
                    } else if (tf != 0) {
                        tf = 0
                        interrupt(TIMER_INT_LOCATION)
                    }
                }

                val opcode = readRom(pc)
                execCycles = executeOpcode(opcode)
                totalCycles += execCycles.toDouble()

                soundClock(execCycles)

                timerClockCounter -= execCycles
                while (timerClockCounter <= 0) {
                    timerClockCounter += timerClockDiv
                    if (timerf != 0) {
                        tc = (tc + 1) and 0xFF
                        if (tc == 0) tf = 1
                    }
                }
                instrCounter++
            } else {
                execCycles = 8
                totalCycles += 8.0
            }

            if (isHtg12n0) {
                rtcCounter -= execCycles.toDouble()
                while (rtcCounter <= 0.0) {
                    rtcCounter += rtcDiv
                    ef = 1
                    halt = 0
                }
            }

            remaining -= execCycles.toLong()
        }
        cycleCarry = -remaining
    }

    private fun executeOpcode(opcode: Int): Int {
        return when {
            opcode < 0x40 -> executeLow(opcode)
            opcode < 0x50 -> executeMid40(opcode)
            opcode < 0x60 -> { // MOV R1R0, xx
                wr[0] = opcode and 0xF
                wr[1] = readRom(pc + 1) and 0xF
                pc += 2
                8
            }
            opcode < 0x70 -> { // MOV R3R2, xx
                wr[2] = opcode and 0xF
                wr[3] = readRom(pc + 1) and 0xF
                pc += 2
                8
            }
            opcode < 0x80 -> { // MOV A, x
                acc = opcode and 0xF
                pc += 1
                4
            }
            opcode < 0xA0 -> { // JAN n, address
                val al = readRom(pc + 1)
                pc += 2
                val bit = (opcode ushr 3) and 3
                if ((acc and (1 shl bit)) != 0) {
                    pc = (pc and 0xF800) or ((opcode and 7) shl 8) or al
                }
                8
            }
            opcode < 0xA8 -> { // JNZ R0, address
                val al = readRom(pc + 1); pc += 2
                if (wr[0] != 0) pc = (pc and 0xF800) or ((opcode and 7) shl 8) or al
                8
            }
            opcode < 0xB0 -> { // JNZ R1, address
                val al = readRom(pc + 1); pc += 2
                if (wr[1] != 0) pc = (pc and 0xF800) or ((opcode and 7) shl 8) or al
                8
            }
            opcode < 0xB8 -> { // JZ A, address
                val al = readRom(pc + 1); pc += 2
                if (acc == 0) pc = (pc and 0xF800) or ((opcode and 7) shl 8) or al
                8
            }
            opcode < 0xC0 -> { // JNZ A, address
                val al = readRom(pc + 1); pc += 2
                if (acc != 0) pc = (pc and 0xF800) or ((opcode and 7) shl 8) or al
                8
            }
            opcode < 0xC8 -> { // JC address
                val al = readRom(pc + 1); pc += 2
                if (cf != 0) pc = (pc and 0xF800) or ((opcode and 7) shl 8) or al
                8
            }
            opcode < 0xD0 -> { // JNC address
                val al = readRom(pc + 1); pc += 2
                if (cf == 0) pc = (pc and 0xF800) or ((opcode and 7) shl 8) or al
                8
            }
            opcode < 0xD8 -> { // JTMR address
                val al = readRom(pc + 1); pc += 2
                if (tf != 0) {
                    pc = (pc and 0xF800) or ((opcode and 7) shl 8) or al
                    tf = 0
                }
                8
            }
            opcode < 0xE0 -> { // JNZ R4, address
                val al = readRom(pc + 1); pc += 2
                if (wr[4] != 0) pc = (pc and 0xF800) or ((opcode and 7) shl 8) or al
                8
            }
            opcode < 0xF0 -> { // JMP address
                pc = (pc and 0xF000) or ((opcode and 0xF) shl 8) or readRom(pc + 1)
                8
            }
            else -> { // CALL address
                stack = (pc + 2) and 0xFFF
                pc = (pc and 0xF000) or ((opcode and 0xF) shl 8) or readRom(pc + 1)
                8
            }
        }
    }

    private fun executeLow(opcode: Int): Int {
        return when (opcode) {
            0x00 -> { cf = acc and 1; acc = (cf shl 3) or (acc ushr 1); pc += 1; 4 } // RR A
            0x01 -> { cf = (acc ushr 3) and 1; acc = cf or ((acc shl 1) and 0xF); pc += 1; 4 } // RL A
            0x02 -> { val ncf = acc and 1; acc = (cf shl 3) or (acc ushr 1); cf = ncf; pc += 1; 4 } // RRC A
            0x03 -> { val ncf = (acc ushr 3) and 1; acc = cf or ((acc shl 1) and 0xF); cf = ncf; pc += 1; 4 } // RLC A
            0x04 -> { acc = readRam(0); pc += 1; 4 }
            0x05 -> { writeRam(0, acc); pc += 1; 4 }
            0x06 -> { acc = readRam(2); pc += 1; 4 }
            0x07 -> { writeRam(2, acc); pc += 1; 4 }
            0x08 -> { acc += readRam(0) + cf; cf = if (acc > 15) 1 else 0; acc = acc and 0xF; pc += 1; 4 }
            0x09 -> { acc += readRam(0); cf = if (acc > 15) 1 else 0; acc = acc and 0xF; pc += 1; 4 }
            0x0A -> { acc += (readRam(0) xor 0xF) + cf; cf = if (acc > 15) 1 else 0; acc = acc and 0xF; pc += 1; 4 }
            0x0B -> { acc += (readRam(0) xor 0xF) + 1; cf = if (acc > 15) 1 else 0; acc = acc and 0xF; pc += 1; 4 }
            0x0C -> { writeRam(0, (readRam(0) + 1) and 0xF); pc += 1; 4 }
            0x0D -> { writeRam(0, (readRam(0) - 1) and 0xF); pc += 1; 4 }
            0x0E -> { writeRam(2, (readRam(2) + 1) and 0xF); pc += 1; 4 }
            0x0F -> { writeRam(2, (readRam(2) - 1) and 0xF); pc += 1; 4 }
            0x10, 0x12, 0x14, 0x16, 0x18 -> {
                val i = (opcode ushr 1) and 7
                wr[i] = (wr[i] + 1) and 0xF; pc += 1; 4
            }
            0x11, 0x13, 0x15, 0x17, 0x19 -> {
                val i = (opcode ushr 1) and 7
                wr[i] = (wr[i] - 1) and 0xF; pc += 1; 4
            }
            0x1A -> { acc = acc and readRam(0); pc += 1; 4 }
            0x1B -> { acc = acc xor readRam(0); pc += 1; 4 }
            0x1C -> { acc = acc or readRam(0); pc += 1; 4 }
            0x1D -> { writeRam(0, readRam(0) and acc); pc += 1; 4 }
            0x1E -> { writeRam(0, readRam(0) xor acc); pc += 1; 4 }
            0x1F -> { writeRam(0, readRam(0) or acc); pc += 1; 4 }
            0x20, 0x22, 0x24, 0x26, 0x28 -> { wr[(opcode ushr 1) and 7] = acc; pc += 1; 4 }
            0x21, 0x23, 0x25, 0x27, 0x29 -> { acc = wr[(opcode ushr 1) and 7]; pc += 1; 4 }
            0x2A -> { cf = 0; pc += 1; 4 }
            0x2B -> { cf = 1; pc += 1; 4 }
            0x2C -> { ei = 1; pc += 1; 4 }
            0x2D -> { ei = 0; pc += 1; 4 }
            0x2E -> { pc = (pc and 0xF000) or (stack and 0xFFF); stack = 0; 4 } // RET
            0x2F -> { pc = (pc and 0xF000) or (stack and 0xFFF); cf = (stack ushr 12) and 1; stack = 0; 4 } // RETI
            0x30 -> { // OUT PA, A (HT943 / HTG12N0)
                if (variant != Variant.HT4BIT) {
                    pa = acc
                    if (matrixInput.hasBindings()) matrixInput.onPortChanged(PORT_PA, pa)
                }
                pc += 1
                4
            }
            0x31 -> { acc = (acc + 1) and 0xF; pc += 1; 4 }
            0x32 -> { // IN A, PM (HT943 / HTG12N0)
                if (variant != Variant.HT4BIT) acc = pm
                pc += 1
                4
            }
            0x33 -> { // IN A, PS (HT943 / HTG12N0)
                if (variant != Variant.HT4BIT) acc = ps
                pc += 1
                4
            }
            0x34 -> { // IN A, PP (HT943) | OUT PC, A (HTG12N0)
                when (variant) {
                    Variant.HT943 -> acc = pp
                    Variant.HTG12N0 -> {
                        portC = acc
                        if (matrixInput.hasBindings()) matrixInput.onPortChanged(PORT_PC, portC)
                    }
                    Variant.HT4BIT -> {}
                }
                pc += 1
                4
            }
            0x35 -> { // OUT PB, A (HTG12N0)
                if (variant == Variant.HTG12N0) {
                    pb = acc
                    pc = ((pb and 0x3) shl 12) or (pc and 0xFFF)
                    if (matrixInput.hasBindings()) matrixInput.onPortChanged(PORT_PB, pb)
                }
                pc += 1
                4
            }
            0x36 -> { // DAA
                if (acc > 9 || cf != 0) {
                    acc = (acc + 6) and 0xF
                    cf = 1
                }
                pc += 1
                4
            }
            0x37 -> { // HALT
                pc += 2
                halt = 1
                ef = 0
                soundSetOff()
                8
            }
            0x38 -> { timerf = 1; pc += 1; 4 }
            0x39 -> { timerf = 0; pc += 1; 4 }
            0x3A -> { acc = tc and 0xF; pc += 1; 4 }
            0x3B -> { acc = (tc ushr 4) and 0xF; pc += 1; 4 }
            0x3C -> { tc = (tc and 0xF0) or acc; pc += 1; 4 }
            0x3D -> { tc = (tc and 0x0F) or (acc shl 4); pc += 1; 4 }
            0x3E -> { pc += 1; 4 } // NOP
            else -> { acc = (acc - 1) and 0xF; pc += 1; 4 } // 0x3F: DEC A
        }
    }

    private fun executeMid40(opcode: Int): Int {
        return when (opcode) {
            0x40 -> { // ADD A, x
                acc += readRom(pc + 1) and 0xF
                cf = if (acc > 15) 1 else 0
                acc = acc and 0xF
                pc += 2
                8
            }
            0x41 -> { // SUB A, x
                acc += ((readRom(pc + 1) and 0xF) xor 0xF) + 1
                cf = if (acc > 15) 1 else 0
                acc = acc and 0xF
                pc += 2
                8
            }
            0x42 -> { acc = acc and (readRom(pc + 1) and 0xF); pc += 2; 8 }
            0x43 -> { acc = acc xor (readRom(pc + 1) and 0xF); pc += 2; 8 }
            0x44 -> { acc = acc or (readRom(pc + 1) and 0xF); pc += 2; 8 }
            0x45 -> { soundSetChannel(readRom(pc + 1) and 0xF); pc += 2; 8 }
            0x46 -> { wr[4] = readRom(pc + 1) and 0xF; pc += 2; 8 }
            0x47 -> { tc = readRom(pc + 1) and 0xFF; pc += 2; 8 }
            0x48 -> { sndRepeatCycle = false; pc += 1; 4 }
            0x49 -> { sndRepeatCycle = true; pc += 1; 4 }
            0x4A -> { soundSetOff(); pc += 1; 4 }
            0x4B -> { soundSetChannel(acc); pc += 1; 4 }
            0x4C -> { // READ R4A
                pc += 1
                val b = readRom((pc and 0xFF00) or (acc shl 4) or readRam(0))
                acc = b and 0xF
                wr[4] = (b ushr 4) and 0xF
                8
            }
            0x4D -> { // READF R4A
                pc += 1
                val b = readRom((pc and 0xF000) or 0xF00 or (acc shl 4) or readRam(0))
                acc = b and 0xF
                wr[4] = (b ushr 4) and 0xF
                8
            }
            0x4E -> { // READ MR0A
                pc += 1
                val b = readRom((pc and 0xFF00) or (acc shl 4) or wr[4])
                acc = b and 0xF
                writeRam(0, (b ushr 4) and 0xF)
                8
            }
            else -> { // 0x4F: READF MR0A
                pc += 1
                val b = readRom((pc and 0xF000) or 0xF00 or (acc shl 4) or wr[4])
                acc = b and 0xF
                writeRam(0, (b ushr 4) and 0xF)
                8
            }
        }
    }

    // --- Display & Audio ---

    override fun getVram(): ByteArray {
        return if (variant == Variant.HTG12N0) {
            if ((portC and PC_LCD_ON) == 0 || resetPin != 0) EMPTY_VRAM_128.copyOf() else vram.copyOf()
        } else {
            if ((halt or resetPin) != 0) EMPTY_VRAM_256.copyOf() else ram.copyOf()
        }
    }

    override fun drainAudioEvents(wallTimeSec: Double): ByteArray {
        return audioQueue.drainToBatch(wallTimeSec, totalCycles)
    }

    override fun syncClockNow(
        month: Int,
        day: Int,
        hour24: Int,
        minute: Int,
        second: Int,
        force: Boolean
    ): Pair<Boolean, String> {
        return false to "This handheld does not have a syncable real-time clock"
    }

    // --- Binary State Export / Import ("KTHT4B") ---

    override fun exportStateBytes(): ByteArray {
        val w = StateWriter(1024)
        w.putMagic(STATE_MAGIC)
        w.putByte(STATE_VERSION)
        w.putByte(variant.ordinal)

        w.putByte(acc)
        w.putIntArray(wr)
        w.putInt(pc)
        w.putInt(stack)

        w.putByte(ei); w.putByte(cf); w.putByte(tf); w.putByte(ef)
        w.putByte(halt); w.putByte(resetPin)

        w.putByte(timerf); w.putByte(tc); w.putInt(timerClockCounter)

        w.putByte(pa); w.putByte(pb); w.putByte(portC)
        w.putByte(pp); w.putByte(pm); w.putByte(ps)
        w.putDouble(rtcCounter)

        w.putInt(sndClockCounter)
        w.putInt(sndNoteCounter)
        w.putByte(sndChannel)
        w.putBool(sndRepeatCycle)
        w.putBool(sndOn)
        w.putLong(sndCycleCounter)

        w.putLong(instrCounter)
        w.putBytes(ram)
        w.putBytes(vram)

        return w.toByteArray()
    }

    override fun importStateBytes(stateBytes: ByteArray): Boolean {
        return try {
            val r = StateReader(stateBytes)
            if (!r.checkMagic(STATE_MAGIC)) return false
            if (r.getByte() != STATE_VERSION) return false
            if (r.getByte() != variant.ordinal) return false

            val nAcc = r.getByte() and 0xF
            val nWr = IntArray(5)
            if (!r.readIntArrayInto(nWr)) return false
            val nPc = r.getInt() and 0x3FFF
            val nStack = r.getInt() and 0x1FFF

            val nEi = r.getByte() and 1
            val nCf = r.getByte() and 1
            val nTf = r.getByte() and 1
            val nEf = r.getByte() and 1
            val nHalt = r.getByte() and 1
            val nReset = r.getByte() and 1

            val nTimerf = r.getByte() and 1
            val nTc = r.getByte() and 0xFF
            val nTimerCnt = r.getInt()

            val nPa = r.getByte() and 0xF
            val nPb = r.getByte() and 0xF
            val nPortC = r.getByte() and 0xF
            val nPp = r.getByte() and 0xF
            val nPm = r.getByte() and 0xF
            val nPs = r.getByte() and 0xF
            val nRtc = r.getDouble()

            val nSndClk = r.getInt()
            val nSndNote = r.getInt()
            val nSndCh = r.getByte() and 0xF
            val nSndRep = r.getBool()
            val nSndOn = r.getBool()
            val nSndCyc = r.getLong()

            val nInstr = r.getLong()
            val nRam = ByteArray(RAM_SIZE)
            val nVram = ByteArray(HTG12N0_VRAM_SIZE)
            if (!r.readBytesInto(nRam) || !r.readBytesInto(nVram)) return false

            // Apply atomically
            acc = nAcc
            for (i in 0 until 5) wr[i] = nWr[i] and 0xF
            pc = nPc
            stack = nStack
            ei = nEi; cf = nCf; tf = nTf; ef = nEf; halt = nHalt; resetPin = nReset
            timerf = nTimerf; tc = nTc; timerClockCounter = nTimerCnt

            pa = nPa; pb = nPb; portC = nPortC
            pp = nPp; pm = nPm; ps = nPs
            rtcCounter = nRtc

            sndClockCounter = nSndClk
            sndNoteCounter = nSndNote
            sndChannel = nSndCh
            sndRepeatCycle = nSndRep
            sndOn = nSndOn
            sndCycleCounter = nSndCyc

            instrCounter = nInstr
            System.arraycopy(nRam, 0, ram, 0, RAM_SIZE)
            System.arraycopy(nVram, 0, vram, 0, HTG12N0_VRAM_SIZE)

            matrixInput.clearPressed()
            cycleCarry = 0L
            audioQueue.clear()
            true
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val STATE_MAGIC = "KTHT4B"
        private const val STATE_VERSION = 1

        private const val TIMER_INT_LOCATION = 4
        private const val EXTERNAL_INT_LOCATION = 8

        private const val RAM_SIZE = 256
        private const val HTG12N0_VRAM_SIZE = 128
        private const val SUB_CLOCK = 32768
        private const val PC_RAM_BANK1 = 0x01
        private const val PC_LCD_ON = 0x02

        private val EMPTY_VRAM_256 = ByteArray(RAM_SIZE)
        private val EMPTY_VRAM_128 = ByteArray(HTG12N0_VRAM_SIZE)

        private const val SINGLE_SIZE_CHANNEL_SIZE = 32
        private const val SINGLE_SIZE_CHANNEL_COUNT = 12
        private const val SROM_SIZE = SINGLE_SIZE_CHANNEL_SIZE * 20
        private const val SQUARENESS_FACTOR = 5.0
        private const val SOUND_CHANNEL = 0

        private val LFSR2DIV = intArrayOf(
            0, 2, 123, 3, 124, 75, 117, 4, 125, 101, 111, 76, 118, 42, 69, 5,
            126, 66, 63, 102, 112, 86, 36, 77, 119, 21, 95, 43, 70, 25, 105, 6,
            127, 115, 99, 67, 64, 34, 19, 103, 113, 17, 15, 87, 37, 55, 89, 78,
            120, 39, 60, 22, 96, 52, 57, 44, 71, 91, 30, 26, 106, 47, 80, 7,
            1, 122, 74, 116, 100, 110, 41, 68, 65, 62, 85, 35, 20, 94, 24, 104,
            114, 98, 33, 18, 16, 14, 54, 88, 38, 59, 51, 56, 90, 29, 46, 79,
            121, 73, 109, 40, 61, 84, 93, 23, 97, 32, 13, 53, 58, 50, 28, 45,
            72, 108, 83, 92, 31, 12, 49, 27, 107, 82, 11, 48, 81, 10, 9, 8
        )

        internal const val PORT_PA = 0
        internal const val PORT_PB = 1
        internal const val PORT_PC = 2
        internal const val PORT_PP = 3
        internal const val PORT_PM = 4
        internal const val PORT_PS = 5
        internal const val PORT_COUNT = 6
        internal const val PORT_RES = 6

        internal fun portId(name: String): Int = when (name) {
            "PA" -> PORT_PA
            "PB" -> PORT_PB
            "PC" -> PORT_PC
            "PP" -> PORT_PP
            "PM" -> PORT_PM
            "PS" -> PORT_PS
            "RES" -> PORT_RES
            else -> -1
        }
    }
}

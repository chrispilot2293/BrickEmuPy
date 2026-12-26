package com.brickemupy.android.cores.classic

import com.brickemupy.android.cores.KotlinClassicCore
import java.util.Locale

/**
 * 100% pure-Kotlin (ART) opcode-accurate Epson E0C6200 / E0C6S46 core
 * (Tamagotchi P1/P2/Angel/Morino/Umino/Mothra/Genjintch/Yasashii, Digimon V1-V4, etc.).
 */
class E0C6200Core internal constructor(
    rom: ByteArray,
    override val clockHz: Long,
    gameId: String,
    facePath: String,
    pullupExt: IntArray,
    pushpullOverride: IntArray,
    @Suppress("unused") private val p3Dedicated: Int,
    private val directInputs: Map<String, DirectButtonBinding>,
    matrixInputs: Map<String, MatrixButtonBinding>,
    private val conDgmPort: Int,
    private val conDgmMask: Int
) : KotlinClassicCore {

    // Pre-decoded 12-bit ROM opcodes (big-endian 16-bit words)
    private val romWords: IntArray
    private val romWordCount: Int
    private val romWordMask: Int

    // Memory (4-bit nibbles stored as unsigned 0..15 in ByteArray)
    private val ram = ByteArray(RAM_SIZE)
    private val vram = ByteArray(VRAM_SIZE)
    private val vramOutNormal = ByteArray(VRAM_SIZE + 9)

    // CPU registers
    private var a = 0
    private var b = 0
    private var ix = 0
    private var iy = 0
    private var sp = 0
    private var pc = 0x100
    private var npc = 0x100

    // Flags (0 or 1)
    private var cf = 0
    private var zf = 0
    private var df = 0
    private var ifFlag = 0
    private var halt = 0
    private var ifDelay = false
    private var resetPin = 0

    // Ports (indexed by PORT_K0..PORT_P3)
    private val pullupExt = pullupExt.copyOf(PORT_COUNT)
    private val pushpullOverride = pushpullOverride.copyOf(PORT_COUNT)
    private val pdir = IntArray(PORT_COUNT)
    private val pushpull = IntArray(PORT_COUNT)
    private val platch = IntArray(PORT_COUNT)
    private val pullup = IntArray(PORT_COUNT)
    private val portInput0 = IntArray(PORT_COUNT)
    private val portInput1 = IntArray(PORT_COUNT)

    // I/O registers
    private var it = 0
    private var isw = 0
    private var ipt = 0
    private var isio = 0
    private var ik0 = 0
    private var ik1 = 0
    private var eit = 0
    private var eisw = 0
    private var eipt = 0
    private var eisio = 0
    private var eik0 = 0
    private var eik1 = 0
    private var tm = 0
    private var swl = 0
    private var swh = 0
    private var pt = 0
    private var rd = 0
    private var sd = 0
    private var dfk0 = 0xF
    private var ctrlOsc = 0
    private var ctrlLcd = IO_ALOFF
    private var lc = 0
    private var ctrlSvd = IO_SVDDT
    private var ctrlBz1 = 0
    private var ctrlBz2 = 0
    private var ctrlSw = 0
    private var ctrlPt = 0
    private var ptc = 0
    private var sc = 0
    private var hzr = 0
    private var ioc = 0
    private var pup = 0

    // Timing & counters
    private val osc1ClockDiv = clockHz.toDouble() / OSC1_CLOCK.toDouble()
    private var osc1Counter = 0.0
    private var timerCounter = 0.0
    private var ptimerCounter = 0.0
    private var stopwatchCounter = 0.0
    private var instrCounter = 0L
    private var totalCycles = 0.0
    private var cycleCarry = 0.0

    // E0C6200sound state
    private val audioQueue = ClassicAudioQueue(clockHz)
    private var sndOneShotCounter = 0
    private var sndBuzzerFreq = OSC1_CLOCK.toDouble() / BUZZER_FREQ_DIV[0]
    private var sndEnvelopeStep = 7
    private var sndEnvelopeCycle = ENVELOPE_CYCLE_DIV[0]
    private var sndEnvelopeCounter = 0
    private var sndEnvelopeOn = false
    private var sndSoundOn = false

    // Peripherals: matrix input + CON_DGM peer link
    private val matrixInput = MatrixInputController(matrixInputs, PORT_COUNT) { port, mask, level ->
        pinHandler(port, mask, level)
    }
    @Volatile
    private var linkPeer: KotlinClassicCore? = null
    private var lastEmittedPinLevel = -2

    // Clock sync profile
    private enum class ClockProfile { NONE, TAMA_24H, UMINO, CLOCK_12H }
    private val clockProfile: ClockProfile = detectClockProfile(gameId, facePath)
    override val isClockSyncSupported: Boolean = clockProfile != ClockProfile.NONE

    init {
        val wordCount = (rom.size / 2).coerceAtLeast(1)
        romWords = IntArray(wordCount)
        val romLen = rom.size
        for (i in 0 until wordCount) {
            val hi = rom[(i * 2) % romLen].toInt() and 0xFF
            val lo = rom[(i * 2 + 1) % romLen].toInt() and 0xFF
            romWords[i] = ((hi shl 8) or lo) and 0xFFF
        }
        romWordCount = wordCount
        romWordMask = if (wordCount > 0 && (wordCount and (wordCount - 1)) == 0) wordCount - 1 else 0

        initRegisters()
    }

    private fun initRegisters() {
        a = 0
        b = 0
        ix = 0
        iy = 0
        sp = 0
        pc = 0x100
        npc = 0x100

        cf = 0
        zf = 0
        df = 0
        ifFlag = 0
        halt = 0
        ifDelay = false

        ram.fill(0)
        vram.fill(0)

        pdir.fill(0)
        pdir[PORT_R0] = 0xF
        pdir[PORT_R1] = 0xF
        pdir[PORT_R2] = 0xF
        pdir[PORT_R3] = 0xF
        pdir[PORT_R4] = 0xF

        pushpull.fill(0)
        pushpull[PORT_P0] = 0xF
        pushpull[PORT_P1] = 0xF
        pushpull[PORT_P2] = 0xF
        pushpull[PORT_P3] = 0xF
        for (i in 0 until PORT_COUNT) {
            if (pushpullOverride[i] >= 0) {
                pushpull[i] = pushpullOverride[i] and 0xF
            }
        }

        platch.fill(0)

        pullup.fill(0)
        pullup[PORT_P0] = 0xF
        pullup[PORT_P1] = 0xF
        pullup[PORT_P2] = 0xF
        pullup[PORT_P3] = 0xF

        it = 0
        isw = 0
        ipt = 0
        isio = 0
        ik0 = 0
        ik1 = 0
        eit = 0
        eisw = 0
        eipt = 0
        eisio = 0
        eik0 = 0
        eik1 = 0
        tm = 0
        swl = 0
        swh = 0
        pt = 0
        rd = 0
        sd = 0
        dfk0 = 0xF
        ctrlOsc = 0
        ctrlLcd = IO_ALOFF
        lc = 0
        ctrlSvd = IO_SVDDT
        ctrlBz1 = 0
        ctrlBz2 = 0
        ctrlSw = 0
        ctrlPt = 0
        ptc = 0
        sc = 0
        hzr = 0
        ioc = 0
        pup = 0
    }

    private fun internalReset() {
        initRegisters()
        osc1Counter = 0.0
        timerCounter = 0.0
        stopwatchCounter = 0.0
        soundSetBuzzerOff()
        soundSetEnvelopeOff()
        lastEmittedPinLevel = -2
    }

    override fun reset() {
        resetPin = 0
        internalReset()
        audioQueue.clear()
        cycleCarry = 0.0
    }

    // --- Sound (E0C6200sound) ---

    private fun soundClock() {
        if (sndOneShotCounter > 0) {
            sndOneShotCounter--
            if (sndOneShotCounter <= 0) {
                audioQueue.emitStop(SOUND_CHANNEL, totalCycles)
            }
        }
        if (sndEnvelopeCounter > 0) {
            sndEnvelopeCounter--
            if (sndEnvelopeCounter <= 0) {
                if (sndEnvelopeStep > 0) {
                    audioQueue.emitTone(
                        SOUND_CHANNEL,
                        sndBuzzerFreq,
                        (sndEnvelopeStep.toDouble() / 7.0) * SQUARENESS_FACTOR,
                        totalCycles
                    )
                    sndEnvelopeStep--
                }
                sndEnvelopeCounter = sndEnvelopeCycle
            }
        }
    }

    private fun soundSetFreq(value: Int) {
        sndBuzzerFreq = OSC1_CLOCK.toDouble() / BUZZER_FREQ_DIV[value and 7]
        if (sndSoundOn) {
            audioQueue.emitTone(
                SOUND_CHANNEL,
                sndBuzzerFreq,
                (sndEnvelopeStep.toDouble() / 7.0) * SQUARENESS_FACTOR,
                totalCycles
            )
        }
    }

    private fun soundSetEnvelopeOn() {
        sndEnvelopeOn = true
        sndEnvelopeStep = 7
    }

    private fun soundSetEnvelopeOff() {
        sndEnvelopeOn = false
        sndEnvelopeStep = 7
        sndEnvelopeCounter = 0
        audioQueue.emitStop(SOUND_CHANNEL, totalCycles)
    }

    private fun soundSetEnvelopeCycle(cycle: Int) {
        sndEnvelopeCycle = ENVELOPE_CYCLE_DIV[cycle and 1]
    }

    private fun soundResetEnvelope() {
        sndEnvelopeStep = 7
    }

    private fun soundOneShot(duration: Int) {
        if (sndOneShotCounter == 0) {
            sndOneShotCounter = ONE_SHOT_PULSE_WIDTH_DIV[duration and 1]
            if (!sndSoundOn) {
                audioQueue.emitTone(
                    SOUND_CHANNEL,
                    sndBuzzerFreq,
                    (sndEnvelopeStep.toDouble() / 7.0) * SQUARENESS_FACTOR,
                    totalCycles
                )
            }
        }
    }

    private fun soundSetBuzzerOn() {
        sndSoundOn = true
        sndOneShotCounter = 0
        audioQueue.emitTone(
            SOUND_CHANNEL,
            sndBuzzerFreq,
            (sndEnvelopeStep.toDouble() / 7.0) * SQUARENESS_FACTOR,
            totalCycles
        )
        if (sndEnvelopeOn) {
            sndEnvelopeCounter = sndEnvelopeCycle
        }
    }

    private fun soundSetBuzzerOff() {
        sndSoundOn = false
        sndEnvelopeCounter = 0
        sndOneShotCounter = 0
        audioQueue.emitStop(SOUND_CHANNEL, totalCycles)
    }

    // --- Ports & Peripherals ---

    private fun portRead(port: Int): Int {
        val dir = pdir[port]
        val pu = pullupExt[port] or pullup[port]
        return (((dir.inv()) and (portInput1[port] or (pu and portInput0[port].inv()))) or
            (dir and platch[port] and (pu or pushpull[port]))) and 0xF
    }

    private fun emitPort(port: Int) {
        if (matrixInput.hasBindings()) {
            matrixInput.onPortChanged(port, portRead(port))
        }
        if (port == conDgmPort && conDgmMask != 0) {
            val peer = linkPeer
            if (peer != null) {
                val driven = if ((pdir[port] and conDgmMask) == 0) {
                    -1
                } else {
                    if ((platch[port] and conDgmMask) != 0) 1 else 0
                }
                if (driven != lastEmittedPinLevel) {
                    lastEmittedPinLevel = driven
                    peer.onPeerPinState(driven)
                }
            }
        }
    }

    private fun pinHandler(port: Int, mask: Int, level: Int) {
        if (port == PORT_RES) {
            if (level == -1) {
                resetPin = 0
            } else {
                internalReset()
                resetPin = 1
            }
            return
        }
        if (port !in 0 until PORT_COUNT) return
        val m = mask and 0xF
        val prevState = portRead(port) and m
        portInput0[port] = portInput0[port] and m.inv()
        portInput1[port] = portInput1[port] and m.inv()
        if (level == 0) {
            portInput0[port] = portInput0[port] or m
        } else if (level == 1) {
            portInput1[port] = portInput1[port] or m
        }

        if (port == PORT_K0) {
            val newState = portRead(port) and m
            if ((prevState and eik0) != (newState and eik0)) {
                if ((dfk0 and m) != newState) {
                    ik0 = ik0 or IO_IK0
                    if ((m and 0x8) != 0) {
                        processPtimer()
                    }
                }
            }
        } else if (port == PORT_K1) {
            val newState = portRead(port) and m
            if ((prevState and eik1) != (newState and eik1)) {
                if (m != newState) {
                    ik1 = ik1 or IO_IK1
                }
            }
        }
    }

    override fun setButton(buttonName: String, pressed: Boolean) {
        val direct = directInputs[buttonName]
        if (direct != null) {
            pinHandler(direct.port, direct.mask, if (pressed) direct.level else -1)
        }
        matrixInput.setButton(buttonName, pressed)
    }

    override fun setLinkPeer(peer: KotlinClassicCore?) {
        val old = linkPeer
        if (old !== peer) {
            if (peer == null && conDgmPort in 0 until PORT_COUNT && conDgmMask != 0) {
                // Release our pin input from previous peer cleanly
                pinHandler(conDgmPort, conDgmMask, -1)
            }
            linkPeer = peer
            lastEmittedPinLevel = -2
        }
    }

    override fun onPeerPinState(pinLevel: Int) {
        if (conDgmPort in 0 until PORT_COUNT && conDgmMask != 0) {
            val normalized = when {
                pinLevel < 0 -> -1
                pinLevel == 0 -> 0
                else -> 1
            }
            pinHandler(conDgmPort, conDgmMask, normalized)
        }
    }

    // --- Memory & I/O ---

    private fun getIo(addr: Int): Int = when (addr) {
        0xF00 -> { val r = it; it = 0; r }
        0xF01 -> { val r = isw; isw = 0; r }
        0xF02 -> { val r = ipt; ipt = 0; r }
        0xF03 -> { val r = isio; isio = 0; r }
        0xF04 -> { val r = ik0; ik0 = 0; r }
        0xF05 -> { val r = ik1; ik1 = 0; r }
        0xF10 -> eit
        0xF11 -> eisw
        0xF12 -> eipt
        0xF13 -> eisio
        0xF14 -> eik0
        0xF15 -> eik1
        0xF20 -> tm and 0xF
        0xF21 -> (tm ushr 4) and 0xF
        0xF22 -> swl and 0xF
        0xF23 -> swh and 0xF
        0xF24 -> pt and 0xF
        0xF25 -> (pt ushr 4) and 0xF
        0xF26 -> rd and 0xF
        0xF27 -> (rd ushr 4) and 0xF
        0xF30 -> sd and 0xF
        0xF31 -> (sd ushr 4) and 0xF
        0xF40 -> portRead(PORT_K0)
        0xF41 -> dfk0
        0xF42 -> portRead(PORT_K1)
        0xF50 -> platch[PORT_R0]
        0xF51 -> platch[PORT_R1]
        0xF52 -> platch[PORT_R2]
        0xF53 -> platch[PORT_R3]
        0xF54 -> platch[PORT_R4]
        0xF60 -> portRead(PORT_P0)
        0xF61 -> portRead(PORT_P1)
        0xF62 -> portRead(PORT_P2)
        0xF63 -> portRead(PORT_P3)
        0xF70 -> ctrlOsc
        0xF71 -> ctrlLcd
        0xF72 -> lc
        0xF73 -> 0
        0xF74 -> ctrlBz1
        0xF75 -> (ctrlBz2 and (IO_ENVRT or IO_ENVON)) or (if (sndOneShotCounter > 0) IO_BZSHOT else 0)
        0xF77 -> ctrlSw and IO_SWRUN
        0xF78 -> ctrlPt and IO_PTRUN
        0xF79 -> ptc
        0xF7D -> ioc
        0xF7E -> pup
        else -> 0
    }

    private fun setIo(addr: Int, value: Int) {
        val v = value and 0xF
        when (addr) {
            0xF10 -> eit = v
            0xF11 -> eisw = v and 0x3
            0xF12 -> eipt = v and 0x1
            0xF13 -> eisio = v and 0x1
            0xF14 -> eik0 = v
            0xF15 -> eik1 = v
            0xF26 -> rd = (rd and 0xF0) or v
            0xF27 -> rd = (rd and 0x0F) or (v shl 4)
            0xF30 -> sd = (sd and 0xF0) or v
            0xF31 -> sd = (sd and 0x0F) or (v shl 4)
            0xF41 -> dfk0 = v
            0xF50 -> { platch[PORT_R0] = v; emitPort(PORT_R0) }
            0xF51 -> { platch[PORT_R1] = v; emitPort(PORT_R1) }
            0xF52 -> { platch[PORT_R2] = v; emitPort(PORT_R2) }
            0xF53 -> { platch[PORT_R3] = v; emitPort(PORT_R3) }
            0xF54 -> {
                platch[PORT_R4] = v
                if ((v and IO_R43) != 0) soundSetBuzzerOff() else soundSetBuzzerOn()
                emitPort(PORT_R4)
            }
            0xF60 -> { platch[PORT_P0] = v; emitPort(PORT_P0) }
            0xF61 -> { platch[PORT_P1] = v; emitPort(PORT_P1) }
            0xF62 -> { platch[PORT_P2] = v; emitPort(PORT_P2) }
            0xF63 -> { platch[PORT_P3] = v; emitPort(PORT_P3) }
            0xF70 -> ctrlOsc = v
            0xF71 -> ctrlLcd = v
            0xF72 -> lc = v
            0xF74 -> {
                ctrlBz1 = v
                soundSetFreq(ctrlBz1 and IO_BZFQ)
            }
            0xF75 -> {
                ctrlBz2 = v and (IO_ENVRT or IO_ENVON)
                soundSetEnvelopeCycle(if ((v and IO_ENVRT) != 0) 1 else 0)
                if ((v and IO_BZSHOT) != 0) {
                    soundOneShot(if ((ctrlBz1 and IO_SHOTPW) != 0) 1 else 0)
                }
                if ((v and IO_ENVON) != 0) {
                    soundSetEnvelopeOn()
                } else {
                    soundSetEnvelopeOff()
                }
                if ((v and IO_ENVRST) != 0) {
                    soundResetEnvelope()
                }
            }
            0xF76 -> {
                if ((v and IO_TMRST) != 0) tm = 0
            }
            0xF77 -> {
                if ((v and IO_SWRST) != 0) { swl = 0; swh = 0 }
                ctrlSw = v and IO_SWRUN
            }
            0xF78 -> {
                if ((v and IO_PTRST) != 0) pt = rd
                ctrlPt = v and IO_PTRUN
            }
            0xF79 -> ptc = v
            0xF7D -> {
                ioc = v
                pdir[PORT_P0] = if ((v and IO_IOC0) != 0) 0xF else 0
                pdir[PORT_P1] = if ((v and IO_IOC1) != 0) 0xF else 0
                pdir[PORT_P2] = if ((v and IO_IOC2) != 0) 0xF else 0
                pdir[PORT_P3] = if ((v and IO_IOC3) != 0) 0xF else 0
                emitPort(PORT_P0)
                emitPort(PORT_P1)
                emitPort(PORT_P2)
                emitPort(PORT_P3)
            }
            0xF7E -> {
                pup = v
                pullup[PORT_P0] = if ((v and IO_PUP0) == 0) 0xF else 0
                pullup[PORT_P1] = if ((v and IO_PUP1) == 0) 0xF else 0
                pullup[PORT_P2] = if ((v and IO_PUP2) == 0) 0xF else 0
                pullup[PORT_P3] = if ((v and IO_PUP3) == 0) 0xF else 0
                emitPort(PORT_P0)
                emitPort(PORT_P1)
                emitPort(PORT_P2)
                emitPort(PORT_P3)
            }
        }
    }

    private fun getMem(addr: Int): Int {
        return when {
            addr < RAM_SIZE -> ram[addr].toInt() and 0xF
            addr in VRAM_PART1_OFFSET until (VRAM_PART1_OFFSET + VRAM_PART_SIZE) ->
                vram[addr - VRAM_PART1_OFFSET].toInt() and 0xF
            addr in VRAM_PART2_OFFSET until (VRAM_PART2_OFFSET + VRAM_PART_SIZE) ->
                vram[addr - VRAM_PART2_OFFSET + VRAM_PART_SIZE].toInt() and 0xF
            addr in IORAM_OFFSET until (IORAM_OFFSET + IORAM_SIZE) -> getIo(addr)
            else -> 0
        }
    }

    private fun setMem(addr: Int, value: Int) {
        val v = value and 0xF
        when {
            addr < RAM_SIZE -> ram[addr] = v.toByte()
            addr in VRAM_PART1_OFFSET until (VRAM_PART1_OFFSET + VRAM_PART_SIZE) ->
                vram[addr - VRAM_PART1_OFFSET] = v.toByte()
            addr in VRAM_PART2_OFFSET until (VRAM_PART2_OFFSET + VRAM_PART_SIZE) ->
                vram[addr - VRAM_PART2_OFFSET + VRAM_PART_SIZE] = v.toByte()
            addr in IORAM_OFFSET until (IORAM_OFFSET + IORAM_SIZE) -> setIo(addr, v)
        }
    }

    private fun getReg(idx: Int): Int = when (idx) {
        0 -> a
        1 -> b
        2 -> getMem(ix)
        else -> getMem(iy)
    }

    private fun setReg(idx: Int, value: Int) {
        val v = value and 0xF
        when (idx) {
            0 -> a = v
            1 -> b = v
            2 -> setMem(ix, v)
            else -> setMem(iy, v)
        }
    }

    // --- Timers & Interrupts ---

    private fun processPtimer() {
        pt = (pt - 1) and 0xFF
        if (pt == 0) {
            pt = rd
            ipt = ipt or IO_IPT
        }
        if ((ptc and IO_PTCOUT) != 0) {
            platch[PORT_R3] = platch[PORT_R3] xor IO_R33
        }
    }

    private fun processStopwatch() {
        if ((ctrlSw and IO_SWRUN) != 0) {
            swl = (swl + 1) % 10
            if (swl == 0) {
                swh = (swh + 1) % 10
                isw = isw or IO_ISW1
                if (swh == 0) {
                    isw = isw or IO_ISW0
                }
            }
        }
    }

    private fun processTimer() {
        val newTm = (tm + 1) and 0xFF
        if ((newTm and IO_TM2) < (tm and IO_TM2)) it = it or IO_IT32
        if (((newTm ushr 4) and IO_TM4) < ((tm ushr 4) and IO_TM4)) it = it or IO_IT8
        if (((newTm ushr 4) and IO_TM6) < ((tm ushr 4) and IO_TM6)) it = it or IO_IT2
        if (((newTm ushr 4) and IO_TM7) < ((tm ushr 4) and IO_TM7)) it = it or IO_IT1
        tm = newTm
    }

    private fun clockOsc1() {
        soundClock()

        val ptcSel = ptc and IO_PTC
        if (ptcSel > 1) {
            ptimerCounter -= 1.0
            if (ptimerCounter <= 0.0) {
                ptimerCounter += PTIMER_CLOCK_DIV[ptcSel]
                processPtimer()
            }
        }

        stopwatchCounter -= 1.0
        if (stopwatchCounter <= 0.0) {
            stopwatchCounter += STOPWATCH_CLOCK_DIV
            processStopwatch()
        }

        timerCounter -= 1.0
        if (timerCounter <= 0.0) {
            timerCounter += TIMER_CLOCK_DIV
            processTimer()
        }
    }

    private fun interrupt(vector: Int): Int {
        setMem((sp - 1) and 0xFF, (pc ushr 8) and 0xF)
        setMem((sp - 2) and 0xFF, (pc ushr 4) and 0xF)
        sp = (sp - 3) and 0xFF
        setMem(sp, pc and 0xF)
        ifFlag = 0
        halt = 0
        pc = (npc and 0x1000) or 0x0100 or vector
        npc = pc
        return 13
    }

    // --- Execution ---

    override fun stepCycles(cycles: Long) {
        if (cycles <= 0L) return
        var remaining = cycles.toDouble() - cycleCarry
        val words = romWords
        val wMask = romWordMask
        val wCount = romWordCount

        while (remaining > 0.0) {
            var execCycles = 7
            if (resetPin == 0) {
                if (halt == 0) {
                    ifDelay = false
                    val opcode = if (wMask != 0) words[pc and wMask] else words[pc % wCount]
                    execCycles = executeOpcode(opcode)
                    instrCounter++
                }

                if (ifFlag != 0 && !ifDelay) {
                    execCycles += when {
                        (ipt and eipt) != 0 -> interrupt(0xC)
                        (isio and eisio) != 0 -> interrupt(0xA)
                        ik1 != 0 -> interrupt(0x8)
                        ik0 != 0 -> interrupt(0x6)
                        (isw and eisw) != 0 -> interrupt(0x4)
                        (it and eit) != 0 -> interrupt(0x2)
                        else -> 0
                    }
                }

                val scaledCycles = if ((ctrlOsc and IO_CLKCHG) == 0) {
                    execCycles.toDouble() * osc1ClockDiv
                } else {
                    execCycles.toDouble()
                }

                totalCycles += scaledCycles
                osc1Counter -= scaledCycles
                while (osc1Counter <= 0.0) {
                    osc1Counter += osc1ClockDiv
                    clockOsc1()
                }
                remaining -= scaledCycles
            } else {
                totalCycles += 7.0
                remaining -= 7.0
            }
        }
        cycleCarry = -remaining
    }

    private fun advancePc() {
        pc = (pc and 0x1000) or ((pc + 1) and 0xFFF)
        npc = pc
    }

    private fun executeOpcode(opcode: Int): Int {
        return when (opcode ushr 8) {
            0x0 -> { // JP s
                pc = (npc and 0x1F00) or (opcode and 0xFF)
                5
            }
            0x1 -> { // RETD l
                val b0 = ram[sp].toInt() and 0xF
                val b1 = ram[(sp + 1) and 0xFF].toInt() and 0xF
                val b2 = ram[(sp + 2) and 0xFF].toInt() and 0xF
                pc = (pc and 0x1000) or (b2 shl 8) or (b1 shl 4) or b0
                npc = pc
                sp = (sp + 3) and 0xFF
                setMem(ix, opcode and 0xF)
                setMem((ix and 0xF00) or ((ix + 1) and 0xFF), (opcode ushr 4) and 0xF)
                ix = (ix and 0xF00) or ((ix + 2) and 0xFF)
                12
            }
            0x2 -> { // JP C, s
                if (cf != 0) pc = (npc and 0x1F00) or (opcode and 0xFF) else advancePc()
                5
            }
            0x3 -> { // JP NC, s
                if (cf == 0) pc = (npc and 0x1F00) or (opcode and 0xFF) else advancePc()
                5
            }
            0x4 -> { // CALL s
                val ret = pc + 1
                setMem((sp - 1) and 0xFF, (ret ushr 8) and 0xF)
                setMem((sp - 2) and 0xFF, (ret ushr 4) and 0xF)
                sp = (sp - 3) and 0xFF
                setMem(sp, ret and 0xF)
                pc = (pc and 0x1000) or (npc and 0x0F00) or (opcode and 0xFF)
                7
            }
            0x5 -> { // CALZ s
                val ret = pc + 1
                setMem((sp - 1) and 0xFF, (ret ushr 8) and 0xF)
                setMem((sp - 2) and 0xFF, (ret ushr 4) and 0xF)
                sp = (sp - 3) and 0xFF
                setMem(sp, ret and 0xF)
                pc = (pc and 0x1000) or (opcode and 0xFF)
                npc = pc
                7
            }
            0x6 -> { // JP Z, s
                if (zf != 0) pc = (npc and 0x1F00) or (opcode and 0xFF) else advancePc()
                5
            }
            0x7 -> { // JP NZ, s
                if (zf == 0) pc = (npc and 0x1F00) or (opcode and 0xFF) else advancePc()
                5
            }
            0x8 -> { // LD Y, y
                iy = (iy and 0xF00) or (opcode and 0xFF)
                advancePc()
                5
            }
            0x9 -> { // LBPX MX, l
                setMem(ix, opcode and 0xF)
                setMem((ix and 0xF00) or ((ix + 1) and 0xFF), (opcode ushr 4) and 0xF)
                ix = (ix and 0xF00) or ((ix + 2) and 0xFF)
                advancePc()
                5
            }
            0xA -> executeGroupA(opcode)
            0xB -> { // LD X, x
                ix = (ix and 0xF00) or (opcode and 0xFF)
                advancePc()
                5
            }
            0xC -> executeGroupC(opcode)
            0xD -> executeGroupD(opcode)
            0xE -> executeGroupE(opcode)
            else -> executeGroupF(opcode)
        }
    }

    private fun executeGroupA(opcode: Int): Int {
        when ((opcode ushr 4) and 0xF) {
            0x0 -> { // ADC XH, i
                val xh = ((ix ushr 4) and 0xF) + (opcode and 0xF) + cf
                zf = if ((xh and 0xF) == 0) 1 else 0
                cf = if (xh > 15) 1 else 0
                ix = (ix and 0xF0F) or ((xh shl 4) and 0x0F0)
            }
            0x1 -> { // ADC XL, i
                val xl = (ix and 0xF) + (opcode and 0xF) + cf
                zf = if ((xl and 0xF) == 0) 1 else 0
                cf = if (xl > 15) 1 else 0
                ix = (ix and 0xFF0) or (xl and 0xF)
            }
            0x2 -> { // ADC YH, i
                val yh = ((iy ushr 4) and 0xF) + (opcode and 0xF) + cf
                zf = if ((yh and 0xF) == 0) 1 else 0
                cf = if (yh > 15) 1 else 0
                iy = (iy and 0xF0F) or ((yh shl 4) and 0x0F0)
            }
            0x3 -> { // ADC YL, i
                val yl = (iy and 0xF) + (opcode and 0xF) + cf
                zf = if ((yl and 0xF) == 0) 1 else 0
                cf = if (yl > 15) 1 else 0
                iy = (iy and 0xFF0) or (yl and 0xF)
            }
            0x4 -> { // CP XH, i
                val cp = ((ix ushr 4) and 0xF) - (opcode and 0xF)
                zf = if (cp == 0) 1 else 0
                cf = if (cp < 0) 1 else 0
            }
            0x5 -> { // CP XL, i
                val cp = (ix and 0xF) - (opcode and 0xF)
                zf = if (cp == 0) 1 else 0
                cf = if (cp < 0) 1 else 0
            }
            0x6 -> { // CP YH, i
                val cp = ((iy ushr 4) and 0xF) - (opcode and 0xF)
                zf = if (cp == 0) 1 else 0
                cf = if (cp < 0) 1 else 0
            }
            0x7 -> { // CP YL, i
                val cp = (iy and 0xF) - (opcode and 0xF)
                zf = if (cp == 0) 1 else 0
                cf = if (cp < 0) 1 else 0
            }
            0x8 -> { // ADD r, q
                val r = (opcode ushr 2) and 3
                val q = opcode and 3
                var res = getReg(r) + getReg(q)
                cf = if (res > 15) 1 else 0
                if (df != 0 && res > 9) { res += 6; cf = 1 }
                zf = if ((res and 0xF) == 0) 1 else 0
                setReg(r, res and 0xF)
            }
            0x9 -> { // ADC r, q
                val r = (opcode ushr 2) and 3
                val q = opcode and 3
                var res = getReg(r) + getReg(q) + cf
                cf = if (res > 15) 1 else 0
                if (df != 0 && res > 9) { res += 6; cf = 1 }
                zf = if ((res and 0xF) == 0) 1 else 0
                setReg(r, res and 0xF)
            }
            0xA -> { // SUB r, q
                val r = (opcode ushr 2) and 3
                val q = opcode and 3
                var res = getReg(r) - getReg(q)
                cf = if (res < 0) 1 else 0
                if (df != 0 && res < 0) res += 10
                zf = if ((res and 0xF) == 0) 1 else 0
                setReg(r, res and 0xF)
            }
            0xB -> { // SBC r, q
                val r = (opcode ushr 2) and 3
                val q = opcode and 3
                var res = getReg(r) - getReg(q) - cf
                cf = if (res < 0) 1 else 0
                if (df != 0 && res < 0) res += 10
                zf = if ((res and 0xF) == 0) 1 else 0
                setReg(r, res and 0xF)
            }
            0xC -> { // AND r, q
                val r = (opcode ushr 2) and 3
                val q = opcode and 3
                val res = getReg(r) and getReg(q)
                zf = if (res == 0) 1 else 0
                setReg(r, res)
            }
            0xD -> { // OR r, q
                val r = (opcode ushr 2) and 3
                val q = opcode and 3
                val res = getReg(r) or getReg(q)
                zf = if (res == 0) 1 else 0
                setReg(r, res)
            }
            0xE -> { // XOR r, q
                val r = (opcode ushr 2) and 3
                val q = opcode and 3
                val res = getReg(r) xor getReg(q)
                zf = if (res == 0) 1 else 0
                setReg(r, res)
            }
            else -> { // 0xF: RLC r
                val r = opcode and 3
                val res = (getReg(r) shl 1) + cf
                cf = if (res > 15) 1 else 0
                setReg(r, res and 0xF)
            }
        }
        advancePc()
        return 7
    }

    private fun executeGroupC(opcode: Int): Int {
        val r = (opcode ushr 4) and 3
        val imm = opcode and 0xF
        when ((opcode ushr 6) and 3) {
            0 -> { // ADD r, i
                var res = getReg(r) + imm
                cf = if (res > 15) 1 else 0
                if (df != 0 && res > 9) { res += 6; cf = 1 }
                zf = if ((res and 0xF) == 0) 1 else 0
                setReg(r, res and 0xF)
            }
            1 -> { // ADC r, i
                var res = getReg(r) + imm + cf
                cf = if (res > 15) 1 else 0
                if (df != 0 && res > 9) { res += 6; cf = 1 }
                zf = if ((res and 0xF) == 0) 1 else 0
                setReg(r, res and 0xF)
            }
            2 -> { // AND r, i
                val res = getReg(r) and imm
                zf = if (res == 0) 1 else 0
                setReg(r, res)
            }
            else -> { // OR r, i
                val res = getReg(r) or imm
                zf = if (res == 0) 1 else 0
                setReg(r, res)
            }
        }
        advancePc()
        return 7
    }

    private fun executeGroupD(opcode: Int): Int {
        val r = (opcode ushr 4) and 3
        val imm = opcode and 0xF
        when ((opcode ushr 6) and 3) {
            0 -> { // XOR r, i
                val res = getReg(r) xor imm
                zf = if (res == 0) 1 else 0
                setReg(r, res)
            }
            1 -> { // SBC r, i
                var res = getReg(r) - imm - cf
                cf = if (res < 0) 1 else 0
                if (df != 0 && cf != 0) res += 10
                zf = if ((res and 0xF) == 0) 1 else 0
                setReg(r, res and 0xF)
            }
            2 -> { // FAN r, i
                zf = if ((getReg(r) and imm) == 0) 1 else 0
            }
            else -> { // CP r, i
                val cp = getReg(r) - imm
                zf = if (cp == 0) 1 else 0
                cf = if (cp < 0) 1 else 0
            }
        }
        advancePc()
        return 7
    }

    private fun executeGroupE(opcode: Int): Int {
        val low = opcode and 0xFF
        when {
            low < 0x40 -> { // LD r, i
                setReg((opcode ushr 4) and 3, opcode and 0xF)
                advancePc()
            }
            low < 0x60 -> { // PSET p
                ifDelay = true
                npc = (opcode shl 8) and 0x1F00
                pc = (pc and 0x1000) or ((pc + 1) and 0xFFF)
            }
            low < 0x70 -> { // LDPX MX, i
                setMem(ix, opcode and 0xF)
                ix = (ix and 0xF00) or ((ix + 1) and 0xFF)
                advancePc()
            }
            low < 0x80 -> { // LDPY MY, i
                setMem(iy, opcode and 0xF)
                iy = (iy and 0xF00) or ((iy + 1) and 0xFF)
                advancePc()
            }
            low < 0xC0 -> {
                val r = opcode and 3
                when ((opcode ushr 2) and 0xF) {
                    0x0 -> { ix = (getReg(r) shl 8) or (ix and 0x0FF); advancePc() }
                    0x1 -> { ix = (getReg(r) shl 4) or (ix and 0xF0F); advancePc() }
                    0x2 -> { ix = getReg(r) or (ix and 0xFF0); advancePc() }
                    0x3 -> { // RRC r
                        val res = getReg(r) + (cf shl 4)
                        cf = res and 1
                        setReg(r, res ushr 1)
                        advancePc()
                    }
                    0x4 -> { iy = (getReg(r) shl 8) or (iy and 0x0FF); advancePc() }
                    0x5 -> { iy = (getReg(r) shl 4) or (iy and 0xF0F); advancePc() }
                    0x6 -> { iy = getReg(r) or (iy and 0xFF0); advancePc() }
                    0x8 -> { setReg(r, (ix ushr 8) and 0xF); advancePc() }
                    0x9 -> { setReg(r, (ix ushr 4) and 0xF); advancePc() }
                    0xA -> { setReg(r, ix and 0xF); advancePc() }
                    0xC -> { setReg(r, (iy ushr 8) and 0xF); advancePc() }
                    0xD -> { setReg(r, (iy ushr 4) and 0xF); advancePc() }
                    0xE -> { setReg(r, iy and 0xF); advancePc() }
                    else -> { /* dummy */ }
                }
            }
            low < 0xD0 -> { // LD r, q
                setReg((opcode ushr 2) and 3, getReg(opcode and 3))
                advancePc()
            }
            low < 0xE0 -> { /* dummy */ }
            low < 0xF0 -> { // LDPX r, q
                setReg((opcode ushr 2) and 3, getReg(opcode and 3))
                ix = (ix and 0xF00) or ((ix + 1) and 0xFF)
                advancePc()
            }
            else -> { // LDPY r, q
                setReg((opcode ushr 2) and 3, getReg(opcode and 3))
                iy = (iy and 0xF00) or ((iy + 1) and 0xFF)
                advancePc()
            }
        }
        return 5
    }

    private fun executeGroupF(opcode: Int): Int {
        return when ((opcode ushr 4) and 0xF) {
            0x0 -> { // CP r, q
                val cp = getReg((opcode ushr 2) and 3) - getReg(opcode and 3)
                zf = if (cp == 0) 1 else 0
                cf = if (cp < 0) 1 else 0
                advancePc()
                7
            }
            0x1 -> { // FAN r, q
                zf = if ((getReg((opcode ushr 2) and 3) and getReg(opcode and 3)) == 0) 1 else 0
                advancePc()
                7
            }
            0x2 -> {
                val sub = opcode and 0xF
                if (sub in 0x8..0xB) { // ACPX MX, r
                    var res = getMem(ix) + getReg(opcode and 3) + cf
                    cf = if (res > 15) 1 else 0
                    if (df != 0 && res > 9) { res += 6; cf = 1 }
                    zf = if ((res and 0xF) == 0) 1 else 0
                    setMem(ix, res and 0xF)
                    ix = (ix and 0xF00) or ((ix + 1) and 0xFF)
                    advancePc()
                    7
                } else if (sub in 0xC..0xF) { // ACPY MY, r
                    var res = getMem(iy) + getReg(opcode and 3) + cf
                    cf = if (res > 15) 1 else 0
                    if (df != 0 && res > 9) { res += 6; cf = 1 }
                    zf = if ((res and 0xF) == 0) 1 else 0
                    setMem(iy, res and 0xF)
                    iy = (iy and 0xF00) or ((iy + 1) and 0xFF)
                    advancePc()
                    7
                } else 5
            }
            0x3 -> {
                val sub = opcode and 0xF
                if (sub in 0x8..0xB) { // SCPX MX, r
                    var res = getMem(ix) - getReg(opcode and 3) - cf
                    cf = if (res < 0) 1 else 0
                    if (df != 0 && res < 0) res += 10
                    zf = if ((res and 0xF) == 0) 1 else 0
                    setMem(ix, res and 0xF)
                    ix = (ix and 0xF00) or ((ix + 1) and 0xFF)
                    advancePc()
                    7
                } else if (sub in 0xC..0xF) { // SCPY MY, r
                    var res = getMem(iy) - getReg(opcode and 3) - cf
                    cf = if (res < 0) 1 else 0
                    if (df != 0 && res < 0) res += 10
                    zf = if ((res and 0xF) == 0) 1 else 0
                    setMem(iy, res and 0xF)
                    iy = (iy and 0xF00) or ((iy + 1) and 0xFF)
                    advancePc()
                    7
                } else 5
            }
            0x4 -> { // SET F, i
                cf = cf or (opcode and 1)
                zf = zf or ((opcode ushr 1) and 1)
                df = df or ((opcode ushr 2) and 1)
                val newIf = (opcode ushr 3) and 1
                ifDelay = (newIf != 0 && ifFlag == 0)
                ifFlag = ifFlag or newIf
                advancePc()
                7
            }
            0x5 -> { // RST F, i
                cf = cf and (opcode and 1)
                zf = zf and ((opcode ushr 1) and 1)
                df = df and ((opcode ushr 2) and 1)
                ifFlag = ifFlag and ((opcode ushr 3) and 1)
                advancePc()
                7
            }
            0x6 -> { // INC Mn
                val mn = opcode and 0xF
                val res = getMem(mn) + 1
                zf = if (res == 16) 1 else 0
                cf = if (res > 15) 1 else 0
                setMem(mn, res and 0xF)
                advancePc()
                7
            }
            0x7 -> { // DEC Mn
                val mn = opcode and 0xF
                val res = getMem(mn) - 1
                zf = if (res == 0) 1 else 0
                cf = if (res < 0) 1 else 0
                setMem(mn, res and 0xF)
                advancePc()
                7
            }
            0x8 -> { setMem(opcode and 0xF, a); advancePc(); 5 }
            0x9 -> { setMem(opcode and 0xF, b); advancePc(); 5 }
            0xA -> { a = getMem(opcode and 0xF); advancePc(); 5 }
            0xB -> { b = getMem(opcode and 0xF); advancePc(); 5 }
            0xC -> {
                when (val sub = opcode and 0xF) {
                    0, 1, 2, 3 -> { sp = (sp - 1) and 0xFF; setMem(sp, getReg(sub)); advancePc() }
                    4 -> { sp = (sp - 1) and 0xFF; setMem(sp, (ix ushr 8) and 0xF); advancePc() }
                    5 -> { sp = (sp - 1) and 0xFF; setMem(sp, (ix ushr 4) and 0xF); advancePc() }
                    6 -> { sp = (sp - 1) and 0xFF; setMem(sp, ix and 0xF); advancePc() }
                    7 -> { sp = (sp - 1) and 0xFF; setMem(sp, (iy ushr 8) and 0xF); advancePc() }
                    8 -> { sp = (sp - 1) and 0xFF; setMem(sp, (iy ushr 4) and 0xF); advancePc() }
                    9 -> { sp = (sp - 1) and 0xFF; setMem(sp, iy and 0xF); advancePc() }
                    0xA -> {
                        sp = (sp - 1) and 0xFF
                        setMem(sp, (ifFlag shl 3) or (df shl 2) or (zf shl 1) or cf)
                        advancePc()
                    }
                    0xB -> { sp = (sp - 1) and 0xFF; advancePc() }
                }
                5
            }
            0xD -> {
                when (val sub = opcode and 0xF) {
                    0, 1, 2, 3 -> { setReg(sub, getMem(sp)); sp = (sp + 1) and 0xFF; advancePc(); 5 }
                    4 -> { ix = (getMem(sp) shl 8) or (ix and 0x0FF); sp = (sp + 1) and 0xFF; advancePc(); 5 }
                    5 -> { ix = (getMem(sp) shl 4) or (ix and 0xF0F); sp = (sp + 1) and 0xFF; advancePc(); 5 }
                    6 -> { ix = getMem(sp) or (ix and 0xFF0); sp = (sp + 1) and 0xFF; advancePc(); 5 }
                    7 -> { iy = (getMem(sp) shl 8) or (iy and 0x0FF); sp = (sp + 1) and 0xFF; advancePc(); 5 }
                    8 -> { iy = (getMem(sp) shl 4) or (iy and 0xF0F); sp = (sp + 1) and 0xFF; advancePc(); 5 }
                    9 -> { iy = getMem(sp) or (iy and 0xFF0); sp = (sp + 1) and 0xFF; advancePc(); 5 }
                    0xA -> {
                        val f = getMem(sp)
                        cf = f and 1
                        zf = (f ushr 1) and 1
                        df = (f ushr 2) and 1
                        val newIf = (f ushr 3) and 1
                        ifDelay = (newIf != 0 && ifFlag == 0)
                        ifFlag = newIf
                        sp = (sp + 1) and 0xFF
                        advancePc()
                        5
                    }
                    0xB -> { sp = (sp + 1) and 0xFF; advancePc(); 5 }
                    0xE -> { // RETS
                        val lo = getMem(sp)
                        val mid = getMem((sp + 1) and 0xFF)
                        val hi = getMem((sp + 2) and 0xFF)
                        pc = (pc and 0x1000) or lo or (mid shl 4) or (hi shl 8)
                        sp = (sp + 3) and 0xFF
                        advancePc()
                        12
                    }
                    0xF -> { // RET
                        val lo = getMem(sp)
                        val mid = getMem((sp + 1) and 0xFF)
                        val hi = getMem((sp + 2) and 0xFF)
                        pc = (pc and 0x1000) or lo or (mid shl 4) or (hi shl 8)
                        npc = pc
                        sp = (sp + 3) and 0xFF
                        7
                    }
                    else -> 5
                }
            }
            0xE -> {
                val sub = opcode and 0xF
                when {
                    sub < 4 -> { sp = (getReg(sub) shl 4) or (sp and 0x0F); advancePc() }
                    sub < 8 -> { setReg(sub and 3, (sp ushr 4) and 0xF); advancePc() }
                    sub == 8 -> { pc = (npc and 0x1F00) or (b shl 4) or a }
                }
                5
            }
            else -> { // 0xF
                val sub = opcode and 0xF
                when {
                    sub < 4 -> { sp = getReg(sub) or (sp and 0xF0); advancePc(); 5 }
                    sub < 8 -> { setReg(sub and 3, sp and 0x0F); advancePc(); 5 }
                    sub == 8 -> { halt = 1; advancePc(); 5 }
                    sub == 0xB -> { advancePc(); 5 }
                    sub == 0xF -> { advancePc(); 7 }
                    else -> 5
                }
            }
        }
    }

    // --- Display & Audio ---

    override fun getVram(): ByteArray {
        if (((ctrlLcd and IO_ALOFF) != 0) || resetPin != 0) {
            return EMPTY_VRAM.copyOf()
        }
        if ((ctrlLcd and IO_ALON) != 0) {
            return FULL_VRAM.copyOf()
        }
        System.arraycopy(vram, 0, vramOutNormal, 0, VRAM_SIZE)
        vramOutNormal[VRAM_SIZE + 0] = platch[PORT_P0].toByte()
        vramOutNormal[VRAM_SIZE + 1] = platch[PORT_P1].toByte()
        vramOutNormal[VRAM_SIZE + 2] = platch[PORT_P2].toByte()
        vramOutNormal[VRAM_SIZE + 3] = platch[PORT_P3].toByte()
        vramOutNormal[VRAM_SIZE + 4] = portRead(PORT_R0).toByte()
        vramOutNormal[VRAM_SIZE + 5] = portRead(PORT_R1).toByte()
        vramOutNormal[VRAM_SIZE + 6] = portRead(PORT_R2).toByte()
        vramOutNormal[VRAM_SIZE + 7] = portRead(PORT_R3).toByte()
        vramOutNormal[VRAM_SIZE + 8] = portRead(PORT_R4).toByte()
        return vramOutNormal.copyOf()
    }

    override fun drainAudioEvents(wallTimeSec: Double): ByteArray {
        return audioQueue.drainToBatch(wallTimeSec, totalCycles)
    }

    // --- Clock Sync (exact match to clock_sync.py) ---

    private fun readClockSeconds(): Int? {
        return when (clockProfile) {
            ClockProfile.TAMA_24H -> {
                val s1 = ram[0x10].toInt() and 0xF
                val s10 = ram[0x11].toInt() and 0xF
                val m1 = ram[0x12].toInt() and 0xF
                val m10 = ram[0x13].toInt() and 0xF
                val hLo = ram[0x14].toInt() and 0xF
                val hHi = ram[0x15].toInt() and 0xF
                if (hHi > 1) return null
                val hr = hLo + (hHi shl 4)
                if (s1 > 9 || s10 > 5 || m1 > 9 || m10 > 5 || hr > 23) null else s10 * 10 + s1
            }
            ClockProfile.UMINO -> {
                val pm = ram[0x10].toInt() and 0xF
                val s1 = ram[0x11].toInt() and 0xF
                val s10 = ram[0x12].toInt() and 0xF
                val m1 = ram[0x13].toInt() and 0xF
                val m10 = ram[0x14].toInt() and 0xF
                val h12_1 = ram[0x15].toInt() and 0xF
                val h12_10 = ram[0x16].toInt() and 0xF
                val h24_1 = ram[0x17].toInt() and 0xF
                val h24_10 = ram[0x18].toInt() and 0xF
                if (s1 > 9 || s10 > 5 || m1 > 9 || m10 > 5 || pm > 1) return null
                if (h12_1 > 9 || h12_10 > 1 || h24_1 > 9 || h24_10 > 2) return null
                val h12 = h12_1 + 10 * h12_10
                val h24 = h24_1 + 10 * h24_10
                if (h24 > 23 || h12 < 1 || h12 > 12 || (h12 % 12) != (h24 % 12) || pm != (if (h24 >= 12) 1 else 0)) {
                    null
                } else {
                    s10 * 10 + s1
                }
            }
            ClockProfile.CLOCK_12H -> {
                val s1 = ram[0x1A].toInt() and 0xF
                val s10 = ram[0x1B].toInt() and 0xF
                val m1 = ram[0x1C].toInt() and 0xF
                val m10 = ram[0x1D].toInt() and 0xF
                val hr = ram[0x1E].toInt() and 0xF
                val pm = ram[0x1F].toInt() and 0xF
                if (s1 > 9 || s10 > 5 || m1 > 9 || m10 > 5 || hr < 1 || hr > 12 || pm > 1) null else s10 * 10 + s1
            }
            ClockProfile.NONE -> null
        }
    }

    override fun syncClockNow(
        month: Int,
        day: Int,
        hour24: Int,
        minute: Int,
        second: Int,
        force: Boolean
    ): Pair<Boolean, String> {
        if (!isClockSyncSupported) {
            return false to "This handheld does not have a syncable real-time clock"
        }
        val wasUnset = readClockSeconds() == null
        if (!force && wasUnset) {
            return false to "Start the clock in-game first, then tap Sync again"
        }

        val h24 = ((hour24 % 24) + 24) % 24
        val min = ((minute % 60) + 60) % 60
        val sec = ((second % 60) + 60) % 60
        val h12 = if (h24 % 12 == 0) 12 else h24 % 12
        val isPm = if (h24 >= 12) 1 else 0
        val ampm = if (isPm != 0) "PM" else "AM"
        val setupHint = if (wasUnset) " (confirm clock once in-game if still on setup screen)" else ""

        when (clockProfile) {
            ClockProfile.TAMA_24H -> {
                ram[0x10] = (sec % 10).toByte()
                ram[0x11] = (sec / 10).toByte()
                ram[0x12] = (min % 10).toByte()
                ram[0x13] = (min / 10).toByte()
                ram[0x14] = (h24 and 0xF).toByte()
                ram[0x15] = ((h24 ushr 4) and 0xF).toByte()
            }
            ClockProfile.UMINO -> {
                ram[0x10] = isPm.toByte()
                ram[0x11] = (sec % 10).toByte()
                ram[0x12] = (sec / 10).toByte()
                ram[0x13] = (min % 10).toByte()
                ram[0x14] = (min / 10).toByte()
                ram[0x15] = (h12 % 10).toByte()
                ram[0x16] = (h12 / 10).toByte()
                ram[0x17] = (h24 % 10).toByte()
                ram[0x18] = (h24 / 10).toByte()
            }
            ClockProfile.CLOCK_12H -> {
                ram[0x1A] = (sec % 10).toByte()
                ram[0x1B] = (sec / 10).toByte()
                ram[0x1C] = (min % 10).toByte()
                ram[0x1D] = (min / 10).toByte()
                ram[0x1E] = h12.toByte()
                ram[0x1F] = isPm.toByte()
            }
            ClockProfile.NONE -> return false to "Unsupported clock profile"
        }

        return true to String.format(Locale.US, "Synced clock to %d:%02d %s%s", h12, min, ampm, setupHint)
    }

    // --- Binary State Export / Import ("KTE0C1") ---

    override fun exportStateBytes(): ByteArray {
        val w = StateWriter(2048)
        w.putMagic(STATE_MAGIC)
        w.putByte(STATE_VERSION)

        w.putInt(a); w.putInt(b); w.putInt(ix); w.putInt(iy); w.putInt(sp)
        w.putInt(pc); w.putInt(npc)
        w.putByte(cf); w.putByte(zf); w.putByte(df); w.putByte(ifFlag)
        w.putByte(halt); w.putBool(ifDelay); w.putByte(resetPin)

        w.putBytes(ram)
        w.putBytes(vram)

        w.putIntArray(pdir)
        w.putIntArray(pushpull)
        w.putIntArray(platch)
        w.putIntArray(pullup)

        w.putInt(it); w.putInt(isw); w.putInt(ipt); w.putInt(isio); w.putInt(ik0); w.putInt(ik1)
        w.putInt(eit); w.putInt(eisw); w.putInt(eipt); w.putInt(eisio); w.putInt(eik0); w.putInt(eik1)
        w.putInt(tm); w.putInt(swl); w.putInt(swh); w.putInt(pt); w.putInt(rd); w.putInt(sd)
        w.putInt(dfk0); w.putInt(ctrlOsc); w.putInt(ctrlLcd); w.putInt(lc); w.putInt(ctrlSvd)
        w.putInt(ctrlBz1); w.putInt(ctrlBz2); w.putInt(ctrlSw); w.putInt(ctrlPt); w.putInt(ptc)
        w.putInt(sc); w.putInt(hzr); w.putInt(ioc); w.putInt(pup)

        w.putDouble(osc1Counter)
        w.putDouble(timerCounter)
        w.putDouble(ptimerCounter)
        w.putDouble(stopwatchCounter)
        w.putLong(instrCounter)

        w.putInt(sndOneShotCounter)
        w.putDouble(sndBuzzerFreq)
        w.putInt(sndEnvelopeStep)
        w.putInt(sndEnvelopeCycle)
        w.putInt(sndEnvelopeCounter)
        w.putBool(sndEnvelopeOn)
        w.putBool(sndSoundOn)

        return w.toByteArray()
    }

    override fun importStateBytes(stateBytes: ByteArray): Boolean {
        return try {
            val r = StateReader(stateBytes)
            if (!r.checkMagic(STATE_MAGIC)) return false
            if (r.getByte() != STATE_VERSION) return false

            val nA = r.getInt() and 0xF
            val nB = r.getInt() and 0xF
            val nIx = r.getInt() and 0xFFF
            val nIy = r.getInt() and 0xFFF
            val nSp = r.getInt() and 0xFF
            val nPc = r.getInt() and 0x1FFF
            val nNpc = r.getInt() and 0x1FFF
            val nCf = r.getByte() and 1
            val nZf = r.getByte() and 1
            val nDf = r.getByte() and 1
            val nIf = r.getByte() and 1
            val nHalt = r.getByte() and 1
            val nIfDelay = r.getBool()
            val nReset = r.getByte() and 1

            val nRam = ByteArray(RAM_SIZE)
            val nVram = ByteArray(VRAM_SIZE)
            if (!r.readBytesInto(nRam) || !r.readBytesInto(nVram)) return false

            val nPdir = IntArray(PORT_COUNT)
            val nPushpull = IntArray(PORT_COUNT)
            val nPlatch = IntArray(PORT_COUNT)
            val nPullup = IntArray(PORT_COUNT)
            if (!r.readIntArrayInto(nPdir) ||
                !r.readIntArrayInto(nPushpull) ||
                !r.readIntArrayInto(nPlatch) ||
                !r.readIntArrayInto(nPullup)
            ) return false

            val nIt = r.getInt(); val nIsw = r.getInt(); val nIpt = r.getInt()
            val nIsio = r.getInt(); val nIk0 = r.getInt(); val nIk1 = r.getInt()
            val nEit = r.getInt(); val nEisw = r.getInt(); val nEipt = r.getInt()
            val nEisio = r.getInt(); val nEik0 = r.getInt(); val nEik1 = r.getInt()
            val nTm = r.getInt(); val nSwl = r.getInt(); val nSwh = r.getInt()
            val nPt = r.getInt(); val nRd = r.getInt(); val nSd = r.getInt()
            val nDfk0 = r.getInt(); val nCtrlOsc = r.getInt(); val nCtrlLcd = r.getInt()
            val nLc = r.getInt(); val nCtrlSvd = r.getInt()
            val nCtrlBz1 = r.getInt(); val nCtrlBz2 = r.getInt(); val nCtrlSw = r.getInt()
            val nCtrlPt = r.getInt(); val nPtc = r.getInt()
            val nSc = r.getInt(); val nHzr = r.getInt(); val nIoc = r.getInt(); val nPup = r.getInt()

            val nOsc1 = r.getDouble()
            val nTimer = r.getDouble()
            val nPtimer = r.getDouble()
            val nSw = r.getDouble()
            val nInstr = r.getLong()

            val nSndOneShot = r.getInt()
            val nSndFreq = r.getDouble()
            val nSndEnvStep = r.getInt()
            val nSndEnvCycle = r.getInt()
            val nSndEnvCounter = r.getInt()
            val nSndEnvOn = r.getBool()
            val nSndOn = r.getBool()

            // Apply atomically
            a = nA; b = nB; ix = nIx; iy = nIy; sp = nSp; pc = nPc; npc = nNpc
            cf = nCf; zf = nZf; df = nDf; ifFlag = nIf
            halt = nHalt; ifDelay = nIfDelay; resetPin = nReset

            System.arraycopy(nRam, 0, ram, 0, RAM_SIZE)
            System.arraycopy(nVram, 0, vram, 0, VRAM_SIZE)
            System.arraycopy(nPdir, 0, pdir, 0, PORT_COUNT)
            System.arraycopy(nPushpull, 0, pushpull, 0, PORT_COUNT)
            System.arraycopy(nPlatch, 0, platch, 0, PORT_COUNT)
            System.arraycopy(nPullup, 0, pullup, 0, PORT_COUNT)
            portInput0.fill(0)
            portInput1.fill(0)
            matrixInput.clearPressed()

            it = nIt and 0xF; isw = nIsw and 0xF; ipt = nIpt and 0xF
            isio = nIsio and 0xF; ik0 = nIk0 and 0xF; ik1 = nIk1 and 0xF
            eit = nEit and 0xF; eisw = nEisw and 0x3; eipt = nEipt and 0x1
            eisio = nEisio and 0x1; eik0 = nEik0 and 0xF; eik1 = nEik1 and 0xF
            tm = nTm and 0xFF; swl = nSwl % 10; swh = nSwh % 10
            pt = nPt and 0xFF; rd = nRd and 0xFF; sd = nSd and 0xFF
            dfk0 = nDfk0 and 0xF; ctrlOsc = nCtrlOsc and 0xF; ctrlLcd = nCtrlLcd and 0xF
            lc = nLc and 0xF; ctrlSvd = nCtrlSvd and 0xF
            ctrlBz1 = nCtrlBz1 and 0xF; ctrlBz2 = nCtrlBz2 and 0xF; ctrlSw = nCtrlSw and IO_SWRUN
            ctrlPt = nCtrlPt and IO_PTRUN; ptc = nPtc and 0xF
            sc = nSc and 0xF; hzr = nHzr and 0xF; ioc = nIoc and 0xF; pup = nPup and 0xF

            osc1Counter = nOsc1; timerCounter = nTimer; ptimerCounter = nPtimer
            stopwatchCounter = nSw; instrCounter = nInstr

            sndOneShotCounter = nSndOneShot
            sndBuzzerFreq = nSndFreq
            sndEnvelopeStep = nSndEnvStep
            sndEnvelopeCycle = nSndEnvCycle
            sndEnvelopeCounter = nSndEnvCounter
            sndEnvelopeOn = nSndEnvOn
            sndSoundOn = nSndOn

            cycleCarry = 0.0
            lastEmittedPinLevel = -2
            audioQueue.clear()
            true
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val STATE_MAGIC = "KTE0C1"
        private const val STATE_VERSION = 1

        private const val OSC1_CLOCK = 32768
        private const val TIMER_CLOCK_DIV = OSC1_CLOCK / 256.0
        private const val STOPWATCH_CLOCK_DIV = OSC1_CLOCK / 100.0
        private val PTIMER_CLOCK_DIV = doubleArrayOf(
            0.0, 0.0,
            OSC1_CLOCK / 256.0, OSC1_CLOCK / 512.0,
            OSC1_CLOCK / 1024.0, OSC1_CLOCK / 2048.0,
            OSC1_CLOCK / 4096.0, OSC1_CLOCK / 8192.0
        )

        private val BUZZER_FREQ_DIV = doubleArrayOf(8.0, 10.0, 12.0, 14.0, 16.0, 20.0, 24.0, 28.0)
        private const val SOUND_CLOCK_DIV = 128
        private val ONE_SHOT_PULSE_WIDTH_DIV = intArrayOf(8 * SOUND_CLOCK_DIV, 16 * SOUND_CLOCK_DIV)
        private val ENVELOPE_CYCLE_DIV = intArrayOf(16 * SOUND_CLOCK_DIV, 32 * SOUND_CLOCK_DIV)
        private const val SQUARENESS_FACTOR = 5.0
        private const val SOUND_CHANNEL = 0

        private const val RAM_SIZE = 0x300
        private const val VRAM_SIZE = 0x0A0
        private const val VRAM_PART1_OFFSET = 0xE00
        private const val VRAM_PART2_OFFSET = 0xE80
        private const val VRAM_PART_SIZE = 0x050
        private const val IORAM_OFFSET = 0xF00
        private const val IORAM_SIZE = 0x07F

        private val EMPTY_VRAM = ByteArray(VRAM_SIZE)
        private val FULL_VRAM = ByteArray(VRAM_SIZE) { 1 }

        private const val IO_IT1 = 8
        private const val IO_IT2 = 4
        private const val IO_IT8 = 2
        private const val IO_IT32 = 1
        private const val IO_ISW0 = 2
        private const val IO_ISW1 = 1
        private const val IO_IPT = 1
        private const val IO_IK0 = 1
        private const val IO_IK1 = 1

        private const val IO_TM2 = 4
        private const val IO_TM4 = 1
        private const val IO_TM6 = 4
        private const val IO_TM7 = 8

        private const val IO_R33 = 8
        private const val IO_R43 = 8

        private const val IO_CLKCHG = 8
        private const val IO_ALOFF = 8
        private const val IO_ALON = 4
        private const val IO_SVDDT = 8

        private const val IO_SHOTPW = 8
        private const val IO_BZFQ = 7
        private const val IO_BZSHOT = 8
        private const val IO_ENVRST = 4
        private const val IO_ENVRT = 2
        private const val IO_ENVON = 1

        private const val IO_TMRST = 2
        private const val IO_SWRST = 2
        private const val IO_SWRUN = 1
        private const val IO_PTRST = 2
        private const val IO_PTRUN = 1
        private const val IO_PTCOUT = 8
        private const val IO_PTC = 7

        private const val IO_IOC3 = 8
        private const val IO_IOC2 = 4
        private const val IO_IOC1 = 2
        private const val IO_IOC0 = 1

        private const val IO_PUP3 = 8
        private const val IO_PUP2 = 4
        private const val IO_PUP1 = 2
        private const val IO_PUP0 = 1

        internal const val PORT_K0 = 0
        internal const val PORT_K1 = 1
        internal const val PORT_R0 = 2
        internal const val PORT_R1 = 3
        internal const val PORT_R2 = 4
        internal const val PORT_R3 = 5
        internal const val PORT_R4 = 6
        internal const val PORT_P0 = 7
        internal const val PORT_P1 = 8
        internal const val PORT_P2 = 9
        internal const val PORT_P3 = 10
        internal const val PORT_COUNT = 11
        internal const val PORT_RES = 11

        internal fun portId(name: String): Int = when (name) {
            "K0" -> PORT_K0
            "K1" -> PORT_K1
            "R0" -> PORT_R0
            "R1" -> PORT_R1
            "R2" -> PORT_R2
            "R3" -> PORT_R3
            "R4" -> PORT_R4
            "P0" -> PORT_P0
            "P1" -> PORT_P1
            "P2" -> PORT_P2
            "P3" -> PORT_P3
            "RES" -> PORT_RES
            else -> -1
        }

        private val TAMA_24H_IDS = setOf(
            "49236f71-6338-4284-8aa0-93e250739d38", // TamagotchiP1
            "5864af73-ddd9-4dcd-a5e7-2fa64a4a6c5a", // TamagotchiP1J
            "caf3dcea-a286-493e-a7bb-0072c2cbdc26", // TamagotchiP2
            "d7b4a30e-29a3-4d4b-ab6a-dcdd66fc01e8", // TamagotchiAngel
            "3a513c02-f598-419e-bd5a-2ff0f6a23f98"  // TamagotchiMorino
        )

        private val UMINO_IDS = setOf(
            "099fee90-a419-4595-8618-694806fb1721"  // TamagotchiUmino
        )

        private val CLOCK_12H_IDS = setOf(
            "f2875365-d5e8-499b-8267-a25a505b04bb", // DigimonV1ES
            "cb3dff80-38c4-40c2-9132-87e16da202b1", // DigimonV1JA
            "71872598-4762-488e-aea0-300b22861333", // DigimonV1JB
            "afcccb86-1210-4526-be21-40d4f248717f", // DigimonV2J
            "b1b9c7c7-c2fb-4a99-8756-d8788f4b7972", // DigimonV3J
            "39848e41-839f-4d86-838e-6bb2c8680fa0", // DigimonV4J
            "36991475-506f-4b27-b3e1-f90f4374df75", // TamagotchiMothra
            "26aef5d0-ed06-4c3e-be88-cfbd62da37b3", // TamagotchiGenjintch
            "fbdd6952-910b-41fc-b93d-55315ed4aa14"  // TamagotchiYasashii
        )

        private fun detectClockProfile(gameId: String, facePath: String): ClockProfile {
            val face = facePath.lowercase(Locale.US)
            if (gameId in UMINO_IDS || "umino" in face || "ocean" in face) {
                return ClockProfile.UMINO
            }
            if (gameId in CLOCK_12H_IDS ||
                "digimon" in face ||
                "mothra" in face ||
                "genjin" in face ||
                "yasashii" in face
            ) {
                return ClockProfile.CLOCK_12H
            }
            if (gameId in TAMA_24H_IDS || "tamagotchi" in face) {
                return ClockProfile.TAMA_24H
            }
            return ClockProfile.NONE
        }
    }
}

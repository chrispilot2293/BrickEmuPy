package com.brickemupy.android.cores.classic

import com.brickemupy.android.cores.KotlinClassicCore
import java.io.File
import java.util.Locale

/**
 * 100% pure-Kotlin (ART) opcode-accurate Sunplus SPLB32A (6502-derived) core
 * (Tamagotchi Connection V3 EU/US, Tamagotchi Uratama / Entama).
 */
class SPLB32Core internal constructor(
    private val rom: ByteArray,
    override val clockHz: Long,
    gameId: String,
    facePath: String,
    pullupExt: IntArray,
    private val directInputs: Map<String, DirectButtonBinding>,
    matrixInputs: Map<String, MatrixButtonBinding>,
    private val eepromConfig: EepromConfig?,
    private val irConfig: IrConfig?
) : KotlinClassicCore {

    internal data class EepromConfig(
        val path: String?,
        val size: Int,
        val hwAddress: Int,
        val hwMask: Int,
        val port: Int,
        val sdaMask: Int,
        val sclMask: Int
    )

    internal data class IrConfig(
        val receiverPort: Int,
        val receiverMask: Int,
        val receiverEnableMask: Int,
        val transmitterPort: Int,
        val transmitterMask: Int
    )

    private val romSize = rom.size
    private val romMask = if (romSize > 0 && (romSize and (romSize - 1)) == 0) romSize - 1 else 0

    // Memory
    private val ram = ByteArray(RAM_SIZE)
    private val dpram = ByteArray(DPRAM_SIZE)

    // CPU registers (unsigned values held in Int: 0..255 / 0..65535)
    private var pc = 0
    private var a = 0
    private var x = 0
    private var y = 0
    private var sp = 0

    // Processor status flags (0 or 1)
    private var nf = 0
    private var vf = 0
    private var bf = 0
    private var df = 0
    private var ifFlag = 0
    private var zf = 0
    private var cf = 0

    private var cpuEnbl = 1
    private var cpuDiv = SFR_CPU_CTRL_DEFAULT
    private var clk32768Enable = 0x80
    private var romBank = 0

    // Interrupts & wakeup
    private var intCtrl = 0
    private var ireq = 0
    private var nmiCtrl = 0
    private var nmiReq = 0
    private var wakeupCtrl = 0
    private var wakeupReq = 0

    // Timers
    private val subClockDiv = clockHz.toDouble() / SUB_CLOCK.toDouble()
    private val t1khzStep = subClockDiv * (SUB_CLOCK / 1024).toDouble()
    private var timeBase = 0
    private var timerCtrl = 0
    private var tm0Counter = 0.0
    private var tm1Counter = 0.0
    private var t1khzCounter = 0.0
    private var t1khz = 0
    private var tm0 = 0.0
    private var tm0Reload = 0
    private var tm1 = 0.0
    private var tm1Reload = 0

    // Vectors
    private var addrReset = 0
    private var addrIrq = 0
    private var addrNmi = 0

    // Ports (PA=0, PB=1, PC=2, PD=3)
    private val pullupExt = pullupExt.copyOf(PORT_COUNT)
    private val pdir = IntArray(PORT_COUNT)
    private val attr = IntArray(PORT_COUNT)
    private val platch = IntArray(PORT_COUNT)
    private val portInput0 = IntArray(PORT_COUNT)
    private val portInput1 = IntArray(PORT_COUNT)

    // Misc SFRs
    private var audioCh0Ctrl = 0
    private var audioCh0Data = 0
    private var audioCh1Ctrl = 0
    private var audioCh1Data = 0
    private var byteMirror = 0
    private var nibbleSwap = 0
    private var lcdCtrl1 = 0

    // Audio (SPLB32sound)
    private val audioQueue = ClassicAudioQueue(clockHz, initialCapacity = 512)
    private val sndEnvelope = DoubleArray(2)
    private val sndToggleState = IntArray(2) { 1 }

    // Execution counters
    private var instrCounter = 0L
    private var totalCycles = 0.0
    private var cycleCarry = 0.0

    // Matrix input
    private val matrixInput = MatrixInputController(matrixInputs, PORT_COUNT) { port, mask, level ->
        pinHandler(port, mask, level)
    }

    // HT24LCXX I2C EEPROM state
    private val eepromMem: ByteArray = if (eepromConfig != null) ByteArray(eepromConfig.size) else ByteArray(0)
    private var eepromState = EE_IDLE
    private var eepromBitCount = 0
    private var eepromCurrAddr = 0
    private var eepromScl = 1
    private var eepromSda = 1
    private var eepromAckPhase = false
    private var eepromRxByte = 0
    private var eepromTxByte = 0
    private var eepromDirty = false

    // CON_V3_IR peer linking state (exact cycle-accurate port of peripherals/CON_V3_IR.py)
    @Volatile
    private var linkPeer: KotlinClassicCore? = null
    private var irPrevTxPin = 0
    private var irTxBurstCycles = 0.0
    private var irTxSpaceCycles = 0.0
    private var irTxByte = 0
    private var irTxBitCount = 0
    private var irRxStep = IR_RX_IDLE
    private var irRxBurstCycles = 0.0
    private var irRxSpaceCycles = 0.0
    private var irRxByte = 0
    private var irRxBitCount = 0
    private val irRxQueue = java.util.concurrent.ConcurrentLinkedQueue<Int>()

    // Clock sync profile (V3 EU/US vs Uratama)
    private val isUratama: Boolean = detectUratama(gameId, facePath)
    override val isClockSyncSupported: Boolean = true

    init {
        loadEepromFromDisk()
        reset()
        // Match CON_V3_IR.__init__: initialize receiver pin low
        if (irConfig != null) {
            pinHandler(irConfig.receiverPort, irConfig.receiverMask, 0)
        }
    }

    // --- ROM Helpers ---

    private fun readRomRaw(idx: Int): Int {
        return if (romMask != 0) {
            rom[idx and romMask].toInt() and 0xFF
        } else {
            rom[idx % romSize].toInt() and 0xFF
        }
    }

    private fun readRomWordLsb(addr: Int): Int {
        val lo = readRomRaw(addr)
        val hi = readRomRaw(addr + 1)
        return lo or (hi shl 8)
    }

    // --- Reset ---

    override fun reset() {
        tm0Counter = 0.0
        tm1Counter = 0.0
        t1khzCounter = 0.0
        t1khz = 0
        tm0 = 0.0
        tm0Reload = 0
        tm1 = 0.0
        tm1Reload = 0

        a = 0
        x = 0
        y = 0
        sp = 0
        setPs(0x04)

        cpuEnbl = 1
        ram.fill(0)
        dpram.fill(0)

        romBank = 0
        wakeupCtrl = 0
        wakeupReq = 0
        timeBase = 0
        timerCtrl = 0
        cpuDiv = SFR_CPU_CTRL_DEFAULT
        clk32768Enable = 0x80

        pdir.fill(0)
        attr.fill(0)
        platch.fill(0)

        intCtrl = 0
        ireq = 0
        nmiCtrl = 0
        nmiReq = 0
        audioCh0Ctrl = 0
        audioCh0Data = 0
        audioCh1Ctrl = 0
        audioCh1Data = 0
        byteMirror = 0
        nibbleSwap = 0
        lcdCtrl1 = 0

        sndEnvelope[0] = 0.0
        sndEnvelope[1] = 0.0
        sndToggleState[0] = 1
        sndToggleState[1] = 1
        audioQueue.clear()

        resetIrState()
        cycleCarry = 0.0

        addrReset = readRomWordLsb(VADDR_RESET)
        addrIrq = readRomWordLsb(VADDR_IRQ)
        addrNmi = readRomWordLsb(VADDR_NMI)
        pc = addrReset
    }

    private fun resetIrState() {
        irPrevTxPin = 0
        irTxBurstCycles = 0.0
        irTxSpaceCycles = 0.0
        irTxByte = 0
        irTxBitCount = 0
        irRxStep = IR_RX_IDLE
        irRxBurstCycles = 0.0
        irRxSpaceCycles = 0.0
        irRxByte = 0
        irRxBitCount = 0
        irRxQueue.clear()
    }

    // --- Sound (SPLB32sound) ---

    private fun soundSetData(channel: Int, ctrl: Int, data: Int) {
        val d = data and 0xFF
        if ((ctrl and SFR_AUDIO_CTRL_TONE_MODE) != 0) {
            sndEnvelope[channel] = d.toDouble() / 255.0
            if (d == 0) {
                audioQueue.emitStop(channel, totalCycles)
            }
        } else {
            if (d != 0) {
                val amp = (d.toDouble() / 128.0) - 1.0
                audioQueue.emitTone(channel, 0.0, amp, totalCycles)
            } else {
                audioQueue.emitStop(channel, totalCycles)
            }
        }
    }

    private fun soundToggle(channel: Int) {
        val env = sndEnvelope[channel]
        if (env != 0.0) {
            sndToggleState[channel] = -sndToggleState[channel]
            audioQueue.emitTone(channel, 0.0, sndToggleState[channel] * env, totalCycles)
        }
    }

    // --- Ports & Peripherals ---

    private fun portRead(port: Int): Int {
        val dir = pdir[port]
        val pu = pullupExt[port]
        return (((dir.inv()) and (portInput1[port] or (pu and portInput0[port].inv()))) or
            (dir and platch[port] and (pu or attr[port].inv()))) and 0xFF
    }

    private fun emitPort(port: Int) {
        val valMask = portRead(port)
        if (matrixInput.hasBindings()) {
            matrixInput.onPortChanged(port, valMask)
        }
        val ee = eepromConfig
        if (ee != null && port == ee.port) {
            handleEepromPort(ee, valMask)
        }
        val ir = irConfig
        if (ir != null && port == ir.transmitterPort) {
            handleIrTxPort(ir, valMask)
        }
    }

    private fun pinHandler(port: Int, mask: Int, level: Int) {
        if (port == PORT_RES) {
            if (level == 0) reset()
            return
        }
        if (port !in 0 until PORT_COUNT) return
        val m = mask and 0xFF
        val prevPort = portRead(port)
        portInput0[port] = portInput0[port] and m.inv()
        portInput1[port] = portInput1[port] and m.inv()
        if (level == 0) {
            portInput0[port] = portInput0[port] or m
        } else if (level == 1) {
            portInput1[port] = portInput1[port] or m
        }

        if (port == PORT_PC && (m and 0x02) != 0) {
            if ((prevPort and 0x10) > (portRead(port) and 0x10)) {
                ireq = ireq or SFR_INT_CTRL_EXT
            }
        }
        if (port == PORT_PA) {
            if ((portRead(port) and m) != 0) {
                wakeupReq = wakeupReq or SFR_WAKEUP_CTRL_EXT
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

    // --- HT24LCXX I2C EEPROM ---

    private fun loadEepromFromDisk() {
        val ee = eepromConfig ?: return
        val path = ee.path ?: return
        try {
            val f = File(path)
            if (f.isFile && f.canRead()) {
                val raw = f.readBytes()
                val n = minOf(raw.size, eepromMem.size)
                System.arraycopy(raw, 0, eepromMem, 0, n)
            }
        } catch (_: Exception) {
        }
    }

    private fun flushEepromToDisk() {
        val ee = eepromConfig ?: return
        val path = ee.path ?: return
        if (eepromMem.isEmpty()) return
        try {
            val f = File(path)
            f.parentFile?.let { if (!it.exists()) it.mkdirs() }
            f.writeBytes(eepromMem)
            eepromDirty = false
        } catch (_: Exception) {
        }
    }

    private fun handleEepromPort(ee: EepromConfig, mask: Int) {
        val prevScl = eepromScl
        val prevSda = eepromSda
        eepromScl = mask and ee.sclMask
        eepromSda = mask and ee.sdaMask

        if (eepromScl != 0 && (prevScl != eepromScl || prevSda != eepromSda)) {
            if (prevSda > eepromSda) {
                // I2C START
                eepromState = EE_ADDR_BYTE
                eepromBitCount = 0
                eepromAckPhase = false
                pinHandler(ee.port, ee.sdaMask, -1)
            } else if (prevSda < eepromSda) {
                // I2C STOP
                eepromState = EE_IDLE
                eepromAckPhase = false
                if (eepromDirty) {
                    flushEepromToDisk()
                }
            } else if (eepromAckPhase) {
                // SCL rise during ACK phase
                pinHandler(ee.port, ee.sdaMask, 0)
                eepromAckPhase = false
            } else if (eepromState == EE_READ_DATA) {
                if (eepromBitCount < 8) {
                    val bit = (eepromTxByte ushr (7 - eepromBitCount)) and 1
                    pinHandler(ee.port, ee.sdaMask, if (bit != 0) -1 else 0)
                    eepromBitCount++
                } else {
                    eepromCurrAddr = (eepromCurrAddr + 1) % ee.size
                    eepromTxByte = eepromMem[eepromCurrAddr].toInt() and 0xFF
                    eepromBitCount = 0
                }
            } else {
                pinHandler(ee.port, ee.sdaMask, -1)
                eepromRxByte = ((eepromRxByte shl 1) or (if (eepromSda != 0) 1 else 0)) and 0xFF
                eepromBitCount++
                if (eepromBitCount == 8) {
                    val rx = eepromRxByte
                    eepromBitCount = 0
                    when (eepromState) {
                        EE_ADDR_BYTE -> {
                            if ((rx and ee.hwMask) == ee.hwAddress) {
                                eepromAckPhase = true
                                val page = ((rx and ee.hwMask.inv()) ushr 1) * EE_PAGE_SIZE
                                eepromCurrAddr = (page + (eepromCurrAddr % EE_PAGE_SIZE)) % ee.size
                                if ((rx and 1) != 0) {
                                    eepromState = EE_READ_DATA
                                    eepromTxByte = eepromMem[eepromCurrAddr].toInt() and 0xFF
                                } else {
                                    eepromState = EE_WORD_ADDR
                                }
                            } else {
                                eepromState = EE_IDLE
                            }
                        }
                        EE_WORD_ADDR -> {
                            eepromAckPhase = true
                            val base = eepromCurrAddr - (eepromCurrAddr % EE_PAGE_SIZE)
                            eepromCurrAddr = (base + rx) % ee.size
                            eepromState = EE_WRITE_DATA
                        }
                        EE_WRITE_DATA -> {
                            eepromAckPhase = true
                            val addr = eepromCurrAddr
                            eepromMem[addr] = rx.toByte()
                            eepromDirty = true
                            val wBase = addr - (addr % EE_WRITE_PAGE_SIZE)
                            eepromCurrAddr = (wBase + ((addr + 1) % EE_WRITE_PAGE_SIZE)) % ee.size
                        }
                    }
                }
            }
        }
    }

    // --- CON_V3_IR Peer Link (exact port of peripherals/CON_V3_IR.py) ---

    private fun handleIrTxPort(ir: IrConfig, mask: Int) {
        if (irPrevTxPin == mask) return
        irPrevTxPin = mask
        if ((mask and ir.transmitterMask) != 0) {
            if (irTxSpaceCycles < IR_BURST_PULSE_THRESHOLD_CYCLES) {
                irTxBurstCycles += irTxSpaceCycles
            } else {
                if (irTxBurstCycles < IR_BURST_END_CYCLES) {
                    irTxByte = irTxByte ushr 1
                    if (irTxSpaceCycles > IR_SPACE_BIT_THRESHOLD_CYCLES) {
                        irTxByte = irTxByte or 0x80
                    }
                    irTxBitCount++
                    if (irTxBitCount == 8) {
                        linkPeer?.onPeerIrBytes(byteArrayOf((irTxByte and 0xFF).toByte()))
                        irTxBitCount = 0
                    }
                } else {
                    irTxBitCount = 0
                }
                irTxBurstCycles = 0.0
            }
            irTxSpaceCycles = 0.0
        }
    }

    override fun setLinkPeer(peer: KotlinClassicCore?) {
        val old = linkPeer
        if (old !== peer) {
            linkPeer = peer
            resetIrState()
            if (irConfig != null) {
                pinHandler(irConfig.receiverPort, irConfig.receiverMask, 0)
            }
        }
    }

    override fun onPeerIrBytes(data: ByteArray) {
        if (irConfig == null || data.isEmpty()) return
        for (b in data) {
            irRxQueue.add(b.toInt() and 0xFF)
        }
    }

    override fun onPeerIrPulse(active: Boolean, cycleHint: Long) {
        // Legacy pin-pulse fallback no longer used; packetized onPeerIrBytes handles CON_V3_IR cleanly.
    }

    // --- Memory & SFRs ---

    private fun readSfr(addr: Int): Int = when (addr) {
        0x00 -> (romBank ushr 15) and 0x0F
        0x01 -> ireq
        0x04 -> cpuDiv
        0x08 -> portRead(PORT_PA)
        0x09 -> portRead(PORT_PD)
        0x0A -> portRead(PORT_PB)
        0x0B -> portRead(PORT_PC)
        0x0C -> t1khz and 0xFF
        0x0F -> timerCtrl
        0x10 -> tm0.toInt() and 0xFF
        0x11 -> (tm0.toInt() ushr 8) and 0xFF
        0x12 -> audioCh0Ctrl
        0x13 -> 0
        0x14 -> tm1.toInt() and 0xFF
        0x15 -> (tm1.toInt() ushr 8) and 0xFF
        0x16 -> audioCh1Ctrl
        0x17 -> audioCh1Data
        0x18 -> wakeupReq
        0x24 -> lcdCtrl1
        0x27 -> 0
        0x38 -> nmiReq or (nmiCtrl and 0x80)
        0x3E -> byteMirror
        0x3F -> nibbleSwap
        else -> 0
    }

    private fun writeSfr(addr: Int, value: Int) {
        val v = value and 0xFF
        when (addr) {
            0x00 -> romBank = (v and 0x0F) shl 15
            0x01 -> { intCtrl = v; ireq = 0 }
            0x02 -> ireq = ireq and v.inv()
            0x04 -> {
                if ((v and 0x7) == 0x7) cpuEnbl = 0 else cpuDiv = v and 0x7
            }
            0x06 -> { attr[PORT_PA] = v; emitPort(PORT_PA) }
            0x07 -> { pdir[PORT_PA] = v; emitPort(PORT_PA) }
            0x08 -> { platch[PORT_PA] = v; emitPort(PORT_PA) }
            0x09 -> { platch[PORT_PD] = v and SFR_IO_PORTD_MASK; emitPort(PORT_PD) }
            0x0A -> { platch[PORT_PB] = v; emitPort(PORT_PB) }
            0x0B -> { platch[PORT_PC] = v; emitPort(PORT_PC) }
            0x0C -> timeBase = v
            0x0E -> clk32768Enable = v and SFR_CLK32768_ENABLE
            0x0F -> timerCtrl = v
            0x10 -> tm0Reload = (tm0Reload and 0xFF00) or v
            0x11 -> {
                tm0Reload = (tm0Reload and 0x00FF) or (v shl 8)
                tm0 = tm0Reload.toDouble()
            }
            0x12 -> audioCh0Ctrl = v
            0x13 -> {
                audioCh0Data = v
                soundSetData(0, audioCh0Ctrl, v)
            }
            0x14 -> tm1Reload = (tm1Reload and 0xFF00) or v
            0x15 -> {
                tm1Reload = (tm1Reload and 0x00FF) or (v shl 8)
                tm1 = tm1Reload.toDouble()
            }
            0x16 -> audioCh1Ctrl = v
            0x17 -> {
                audioCh1Data = v
                soundSetData(1, audioCh1Ctrl, v)
            }
            0x18 -> {
                wakeupCtrl = v
                wakeupReq = wakeupReq and v
            }
            0x24 -> lcdCtrl1 = v
            0x28 -> {
                attr[PORT_PB] = expandPortB(v)
                emitPort(PORT_PB)
            }
            0x29 -> {
                pdir[PORT_PB] = expandPortB(v)
                emitPort(PORT_PB)
            }
            0x2A -> { attr[PORT_PC] = v; emitPort(PORT_PC) }
            0x2B -> { pdir[PORT_PC] = v; emitPort(PORT_PC) }
            0x2C -> { attr[PORT_PD] = v and SFR_IO_PORTD_MASK; emitPort(PORT_PD) }
            0x2D -> { pdir[PORT_PD] = v and SFR_IO_PORTD_MASK; emitPort(PORT_PD) }
            0x38 -> {
                nmiCtrl = v
                nmiReq = nmiReq and v
            }
            0x3E -> {
                var b = ((v and 0xF0) ushr 4) or ((v and 0x0F) shl 4)
                b = ((b and 0xCC) ushr 2) or ((b and 0x33) shl 2)
                byteMirror = ((b and 0xAA) ushr 1) or ((b and 0x55) shl 1)
            }
            0x3F -> {
                nibbleSwap = ((v and 0x0F) shl 4) or ((v and 0xF0) ushr 4)
            }
        }
    }

    private fun expandPortB(v: Int): Int {
        return (((v and 0x1) * 0x3) or
            ((v and 0x2) * 0x6) or
            ((v and 0x4) * 0xC) or
            ((v and 0x8) * 0x18)) and 0xFF
    }

    private fun writeMem(addr: Int, value: Int) {
        val v = value and 0xFF
        when {
            addr in CPU_RAM_OFFSET until (CPU_RAM_OFFSET + RAM_SIZE) ->
                ram[addr - CPU_RAM_OFFSET] = v.toByte()
            addr in DPRAM_OFFSET until (DPRAM_OFFSET + DPRAM_SIZE) ->
                dpram[addr - DPRAM_OFFSET] = v.toByte()
            addr < SFR_SIZE -> writeSfr(addr, v)
        }
    }

    private fun readMem(addr: Int): Int {
        return when {
            addr >= 0xC000 -> readRomRaw(addr and 0x7FFF)
            addr >= 0x4000 -> readRomRaw((addr and 0x7FFF) or romBank)
            addr in CPU_RAM_OFFSET until (CPU_RAM_OFFSET + RAM_SIZE) ->
                ram[addr - CPU_RAM_OFFSET].toInt() and 0xFF
            addr >= DPRAM_OFFSET -> dpram[addr - DPRAM_OFFSET].toInt() and 0xFF
            addr < SFR_SIZE -> readSfr(addr)
            else -> 0
        }
    }

    // --- Status & Interrupts ---

    private fun getPs(): Int {
        return (nf shl 7) or
            (vf shl 6) or
            (bf shl 4) or
            (df shl 3) or
            (ifFlag shl 2) or
            (zf shl 1) or
            cf
    }

    private fun setPs(ps: Int) {
        nf = (ps ushr 7) and 1
        vf = (ps ushr 6) and 1
        bf = (ps ushr 4) and 1
        df = (ps ushr 3) and 1
        ifFlag = (ps ushr 2) and 1
        zf = (ps ushr 1) and 1
        cf = ps and 1
    }

    private fun triggerIrq() {
        writeMem(sp or STACK_PAGE, (pc ushr 8) and 0xFF)
        sp = (sp - 1) and 0xFF
        writeMem(sp or STACK_PAGE, pc and 0xFF)
        sp = (sp - 1) and 0xFF
        writeMem(sp or STACK_PAGE, getPs())
        sp = (sp - 1) and 0xFF
        ifFlag = 1
        pc = addrIrq
    }

    private fun triggerNmi() {
        if ((nmiCtrl and SFR_NMI_CTRL_ENABLE) != 0 && cpuEnbl != 0) {
            writeMem(sp or STACK_PAGE, (pc ushr 8) and 0xFF)
            sp = (sp - 1) and 0xFF
            writeMem(sp or STACK_PAGE, pc and 0xFF)
            sp = (sp - 1) and 0xFF
            writeMem(sp or STACK_PAGE, getPs())
            sp = (sp - 1) and 0xFF
            pc = addrNmi
        }
    }

    // --- Timers ---

    private fun timersClock(execCycles: Double) {
        val tctrl = timerCtrl
        val tm0Mode = tctrl and SFR_TIMER_CTRL_TM0_MASK
        if (tm0Mode != 0) {
            var cnt = tm0Counter - execCycles
            if (cnt <= 0.0) {
                var t = tm0
                if (tm0Mode == SFR_TIMER_CTRL_TM0_SYS) {
                    cnt = 1.0
                    t += execCycles
                } else if (tm0Mode == SFR_TIMER_CTRL_TM0_32K) {
                    val step = subClockDiv
                    while (cnt <= 0.0) {
                        cnt += step
                        t += 1.0
                    }
                }
                if (t > 65535.0) {
                    val reloadSpan = (0x10000 - tm0Reload).coerceAtLeast(1).toDouble()
                    val ch0En = ((audioCh0Ctrl and SFR_AUDIO_CTRL_TM0_OVFLW) != 0) &&
                        ((audioCh0Ctrl and SFR_AUDIO_CTRL_TONE_MODE) != 0)
                    val ch1En = ((audioCh1Ctrl and SFR_AUDIO_CTRL_TM0_OVFLW) != 0) &&
                        ((audioCh1Ctrl and SFR_AUDIO_CTRL_TONE_MODE) != 0)
                    while (t > 65535.0) {
                        t -= reloadSpan
                        ireq = ireq or SFR_INT_CTRL_TIMER0
                        wakeupReq = wakeupReq or SFR_WAKEUP_CTRL_TIMER0
                        if (ch0En) soundToggle(0)
                        if (ch1En) soundToggle(1)
                    }
                }
                tm0 = t
            }
            tm0Counter = cnt
        }

        val tm1Mode = tctrl and SFR_TIMER_CTRL_TM1_MASK
        if (tm1Mode != 0) {
            var cnt = tm1Counter - execCycles
            if (cnt <= 0.0) {
                var t = tm1
                if (tm1Mode == SFR_TIMER_CTRL_TM1_SYS) {
                    cnt = 1.0
                    t += execCycles
                } else if (tm1Mode == SFR_TIMER_CTRL_TM1_32K) {
                    val step = subClockDiv
                    while (cnt <= 0.0) {
                        cnt += step
                        t += 1.0
                    }
                }
                if (t > 65535.0) {
                    val reloadSpan = (0x10000 - tm1Reload).coerceAtLeast(1).toDouble()
                    val nmiEn = (nmiCtrl and SFR_NMI_CTRL_TIMER1) != 0
                    val ch0En = ((audioCh0Ctrl and SFR_AUDIO_CTRL_TM1_OVFLW) != 0) &&
                        ((audioCh0Ctrl and SFR_AUDIO_CTRL_TONE_MODE) != 0)
                    val ch1En = ((audioCh1Ctrl and SFR_AUDIO_CTRL_TM1_OVFLW) != 0) &&
                        ((audioCh1Ctrl and SFR_AUDIO_CTRL_TONE_MODE) != 0)
                    while (t > 65535.0) {
                        t -= reloadSpan
                        ireq = ireq or SFR_INT_CTRL_TIMER1
                        wakeupReq = wakeupReq or SFR_WAKEUP_CTRL_TIMER1
                        nmiReq = nmiReq or SFR_NMI_CTRL_TIMER1
                        if (nmiEn) triggerNmi()
                        if (ch0En) soundToggle(0)
                        if (ch1En) soundToggle(1)
                    }
                }
                tm1 = t
            }
            tm1Counter = cnt
        }

        var t1kCnt = t1khzCounter - execCycles
        if (t1kCnt <= 0.0) {
            val step = t1khzStep
            var t1k = t1khz
            val tb = timeBase
            val hMask = SFR_TIMEBASE_H_TBL[tb and SFR_TIMEBASE_H_MASK]
            val lMask = SFR_TIMEBASE_L_TBL[(tb and SFR_TIMEBASE_L_MASK) ushr SFR_TIMEBASE_L_SHIFT]
            while (t1kCnt <= 0.0) {
                t1kCnt += step
                t1k = (t1k + 1) and 0xFFFF
                if ((t1k and hMask) == 0) {
                    ireq = ireq or SFR_INT_CTRL_TIME_BASEH
                    wakeupReq = wakeupReq or SFR_WAKEUP_CTRL_TIME_BASEH
                }
                if ((t1k and lMask) == 0) {
                    ireq = ireq or SFR_INT_CTRL_TIME_BASEL
                    wakeupReq = wakeupReq or SFR_WAKEUP_CTRL_TIME_BASEL
                }
            }
            t1khz = t1k
        }
        t1khzCounter = t1kCnt
    }

    private fun irClock(execCycles: Double) {
        val ir = irConfig ?: return
        irTxSpaceCycles += execCycles
        if (irRxStep == IR_RX_IDLE) {
            val next = irRxQueue.poll() ?: return
            pinHandler(ir.receiverPort, ir.receiverMask, 0)
            irRxByte = next
            irRxBitCount = 0
            irRxBurstCycles = -IR_BURST_AGC_CYCLES
            irRxSpaceCycles = -IR_SPACE_AGC_CYCLES
            irRxStep = IR_RX_TRANSMIT
            return
        }
        irRxBurstCycles += execCycles
        if (irRxBurstCycles >= 0.0) {
            pinHandler(ir.receiverPort, ir.receiverMask, 1)
            irRxSpaceCycles += execCycles
            if (irRxStep == IR_RX_STOP) {
                irRxStep = IR_RX_IDLE
            } else if (irRxSpaceCycles >= 0.0) {
                pinHandler(ir.receiverPort, ir.receiverMask, 0)
                if (irRxBitCount == 8) {
                    irRxBitCount = 0
                    val next = irRxQueue.poll()
                    if (next != null) {
                        irRxByte = next
                    } else {
                        irRxBurstCycles = -IR_BURST_END_CYCLES
                        irRxStep = IR_RX_STOP
                        return
                    }
                }
                irRxBurstCycles = -IR_BURST_BIT_CYCLES
                irRxSpaceCycles = if ((irRxByte and 0x01) != 0) -IR_SPACE_BIT1_CYCLES else -IR_SPACE_BIT0_CYCLES
                irRxByte = irRxByte ushr 1
                irRxBitCount++
            }
        }
    }

    // --- Execution ---

    override fun stepCycles(cycles: Long) {
        if (cycles <= 0L) return
        var remaining = cycles.toDouble() - cycleCarry
        val subDiv = subClockDiv
        val hasIr = irConfig != null

        while (remaining > 0.0) {
            if (cpuEnbl != 0) {
                val curPc = pc
                val opcode = when {
                    curPc >= 0xC000 -> readRomRaw(curPc and 0x7FFF)
                    curPc >= 0x4000 -> readRomRaw((curPc and 0x7FFF) or romBank)
                    else -> readMem(curPc)
                }
                pc = (curPc + 1) and 0xFFFF
                val execCycles = (executeOpcode(opcode) shl cpuDiv).toDouble()
                totalCycles += execCycles
                remaining -= execCycles
                instrCounter++

                if ((timerCtrl and 0x63) == 0) {
                    val t1kCnt = t1khzCounter - execCycles
                    if (t1kCnt > 0.0) {
                        t1khzCounter = t1kCnt
                    } else {
                        timersClock(execCycles)
                    }
                } else {
                    timersClock(execCycles)
                }

                if (hasIr) {
                    irClock(execCycles)
                }

                if (ifFlag == 0 && (ireq and intCtrl) != 0) {
                    triggerIrq()
                }
            } else {
                if ((wakeupCtrl and wakeupReq) != 0) {
                    cpuEnbl = 1
                    cpuDiv = SFR_CPU_CTRL_DEFAULT
                    totalCycles += subDiv
                    remaining -= subDiv
                    if (clk32768Enable != 0) timersClock(subDiv)
                    if (hasIr) irClock(subDiv)
                } else if (clk32768Enable != 0) {
                    val tctrl = timerCtrl
                    var nextDue = t1khzCounter
                    if ((tctrl and 0x60) != 0 && tm0Counter < nextDue) nextDue = tm0Counter
                    if ((tctrl and 0x03) != 0 && tm1Counter < nextDue) nextDue = tm1Counter
                    if (hasIr && (irRxStep != IR_RX_IDLE || !irRxQueue.isEmpty())) {
                        nextDue = subDiv
                    }

                    var step = subDiv
                    if (nextDue > subDiv * 2.0 && remaining > subDiv * 2.0) {
                        val cap = minOf(nextDue, remaining)
                        val steps = ((cap - 1.0) / subDiv).toLong()
                        if (steps > 1L) step = subDiv * steps.toDouble()
                    }
                    totalCycles += step
                    remaining -= step
                    timersClock(step)
                    if (hasIr) irClock(step)
                    if ((wakeupCtrl and wakeupReq) != 0) {
                        cpuEnbl = 1
                        cpuDiv = SFR_CPU_CTRL_DEFAULT
                    }
                } else {
                    totalCycles += subDiv
                    remaining -= subDiv
                    if (hasIr) irClock(subDiv)
                }
            }
        }
        cycleCarry = -remaining
    }

    // --- ALU & Addressing Helpers ---

    private fun readAbsAddr(): Int {
        val lo = readMem(pc)
        val hi = readMem((pc + 1) and 0xFFFF)
        return lo or (hi shl 8)
    }

    private fun readIndXAddr(): Int {
        val zp = readMem(pc) + x
        return readMem(zp and 0xFF) or (readMem((zp + 1) and 0xFF) shl 8)
    }

    private fun readIndYBase(): Int {
        val zp = readMem(pc)
        return readMem(zp) or (readMem((zp + 1) and 0xFF) shl 8)
    }

    private fun adc(operand: Int) {
        val oldA = a
        var nv = oldA + operand + cf
        if (df != 0 && ((oldA and 0x0F) + (operand and 0x0F) + cf > 9)) {
            nv += 6
        }
        vf = (((oldA xor operand).inv() and (oldA xor nv)) ushr 7) and 1
        nf = (nv and 0x80) ushr 7
        if (df != 0 && nv > 0x99) {
            nv += 0x60
        }
        zf = if ((nv and 0xFF) == 0) 1 else 0
        cf = if (nv > 255) 1 else 0
        a = nv and 0xFF
    }

    private fun sbc(operand: Int) {
        val oldA = a
        val borrow = if (cf == 0) 1 else 0
        var nv = oldA - operand - borrow
        if (df != 0) {
            if ((oldA and 0x0F) - (operand and 0x0F) - borrow < 0) {
                nv -= 6
            }
            if (nv < 0) {
                nv -= 0x60
            }
        }
        vf = (((oldA xor operand) and (oldA xor nv)) ushr 7) and 1
        nf = (nv and 0x80) ushr 7
        zf = if ((nv and 0xFF) == 0) 1 else 0
        cf = if (nv >= 0) 1 else 0
        a = nv and 0xFF
    }

    private fun setNz(v: Int) {
        nf = (v ushr 7) and 1
        zf = if (v == 0) 1 else 0
    }

    private fun cmpReg(reg: Int, operand: Int) {
        val diff = reg - operand
        nf = (diff and 0x80) ushr 7
        zf = if (diff == 0) 1 else 0
        cf = if (diff >= 0) 1 else 0
    }

    private fun branch(cond: Boolean): Int {
        if (cond) {
            val rel = readMem(pc)
            val prevPc = (pc + 1) and 0xFFFF
            val signedRel = if ((rel and 0x80) != 0) rel - 256 else rel
            pc = (prevPc + signedRel) and 0xFFFF
            return if ((pc xor prevPc) > 255) 4 else 3
        }
        pc = (pc + 1) and 0xFFFF
        return 2
    }

    // --- 256-Opcode 6502/SPLB32 Decoder ---

    private fun executeOpcode(opcode: Int): Int {
        return when (opcode) {
            0x00 -> { bf = 1; triggerIrq(); 7 } // BRK
            0x01 -> { val addr = readIndXAddr(); a = a or readMem(addr); pc = (pc + 1) and 0xFFFF; setNz(a); 6 }
            0x05 -> { a = a or readMem(readMem(pc)); pc = (pc + 1) and 0xFFFF; setNz(a); 3 }
            0x06 -> {
                val zp = readMem(pc); val nv = readMem(zp) shl 1
                writeMem(zp, nv and 0xFF); pc = (pc + 1) and 0xFFFF
                nf = (nv and 0x80) ushr 7; zf = if ((nv and 0xFF) == 0) 1 else 0; cf = if (nv > 0xFF) 1 else 0; 5
            }
            0x08 -> { writeMem(sp or STACK_PAGE, getPs()); sp = (sp - 1) and 0xFF; 3 } // PHP
            0x09 -> { a = a or readMem(pc); pc = (pc + 1) and 0xFFFF; setNz(a); 2 }
            0x0A -> {
                val nv = a shl 1; a = nv and 0xFF
                nf = (nv and 0x80) ushr 7; zf = if (a == 0) 1 else 0; cf = (nv ushr 8) and 1; 2
            }
            0x0D -> { val addr = readAbsAddr(); a = a or readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(a); 4 }
            0x0E -> {
                val addr = readAbsAddr(); val nv = readMem(addr) shl 1
                writeMem(addr, nv and 0xFF); pc = (pc + 2) and 0xFFFF
                nf = (nv and 0x80) ushr 7; zf = if ((nv and 0xFF) == 0) 1 else 0; cf = if (nv > 0xFF) 1 else 0; 6
            }
            0x10 -> branch(nf == 0) // BPL
            0x11 -> {
                val base = readIndYBase(); val addr = (base + y) and 0xFFFF
                a = a or readMem(addr); pc = (pc + 1) and 0xFFFF; setNz(a)
                if ((base xor addr) > 255) 6 else 5
            }
            0x15 -> { val addr = (readMem(pc) + x) and 0xFF; a = a or readMem(addr); pc = (pc + 1) and 0xFFFF; setNz(a); 3 }
            0x16 -> {
                val addr = (readMem(pc) + x) and 0xFF; val nv = readMem(addr) shl 1
                writeMem(addr, nv and 0xFF); pc = (pc + 1) and 0xFFFF
                nf = (nv and 0x80) ushr 7; zf = if ((nv and 0xFF) == 0) 1 else 0; cf = if (nv > 0xFF) 1 else 0; 6
            }
            0x18 -> { cf = 0; 2 } // CLC
            0x19 -> {
                val base = readAbsAddr(); val addr = (base + y) and 0xFFFF
                a = a or readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(a)
                if ((base xor addr) > 255) 5 else 4
            }
            0x1D -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                a = a or readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(a)
                if ((base xor addr) > 255) 5 else 4
            }
            0x1E -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                val nv = readMem(addr) shl 1; writeMem(addr, nv and 0xFF); pc = (pc + 2) and 0xFFFF
                nf = (nv and 0x80) ushr 7; zf = if ((nv and 0xFF) == 0) 1 else 0; cf = if (nv > 0xFF) 1 else 0
                if ((base xor addr) > 255) 7 else 6
            }
            0x20 -> { // JSR abs
                val retPc = (pc + 1) and 0xFFFF
                writeMem(sp or STACK_PAGE, (retPc ushr 8) and 0xFF); sp = (sp - 1) and 0xFF
                writeMem(sp or STACK_PAGE, retPc and 0xFF); sp = (sp - 1) and 0xFF
                pc = readMem(pc) or (readMem(retPc) shl 8)
                6
            }
            0x21 -> { val addr = readIndXAddr(); a = a and readMem(addr); pc = (pc + 1) and 0xFFFF; setNz(a); 6 }
            0x24 -> {
                val m = readMem(readMem(pc)); pc = (pc + 1) and 0xFFFF
                nf = (m ushr 7) and 1; vf = (m ushr 6) and 1; zf = if ((a and m) == 0) 1 else 0; 3
            }
            0x25 -> { a = a and readMem(readMem(pc)); pc = (pc + 1) and 0xFFFF; setNz(a); 3 }
            0x26 -> {
                val zp = readMem(pc); pc = (pc + 1) and 0xFFFF
                val nv = (readMem(zp) shl 1) or cf; writeMem(zp, nv and 0xFF)
                nf = (nv and 0x80) ushr 7; zf = if ((nv and 0xFF) == 0) 1 else 0; cf = if (nv > 0xFF) 1 else 0; 5
            }
            0x28 -> { sp = (sp + 1) and 0xFF; setPs(readMem(sp or STACK_PAGE)); 4 } // PLP
            0x29 -> { a = a and readMem(pc); pc = (pc + 1) and 0xFFFF; setNz(a); 2 }
            0x2A -> {
                val nv = (a shl 1) or cf; a = nv and 0xFF
                nf = (nv and 0x80) ushr 7; zf = if (a == 0) 1 else 0; cf = if (nv > 0xFF) 1 else 0; 2
            }
            0x2C -> {
                val m = readMem(readAbsAddr()); pc = (pc + 2) and 0xFFFF
                nf = (m ushr 7) and 1; vf = (m ushr 6) and 1; zf = if ((a and m) == 0) 1 else 0; 4
            }
            0x2D -> { val addr = readAbsAddr(); a = a and readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(a); 4 }
            0x2E -> {
                val addr = readAbsAddr(); val nv = (readMem(addr) shl 1) or cf
                writeMem(addr, nv and 0xFF); pc = (pc + 2) and 0xFFFF
                nf = (nv and 0x80) ushr 7; zf = if ((nv and 0xFF) == 0) 1 else 0; cf = if (nv > 0xFF) 1 else 0; 5
            }
            0x30 -> branch(nf != 0) // BMI
            0x31 -> {
                val base = readIndYBase(); val addr = (base + y) and 0xFFFF
                a = a and readMem(addr); pc = (pc + 1) and 0xFFFF; setNz(a)
                if ((base xor addr) > 255) 6 else 5
            }
            0x35 -> { val addr = (readMem(pc) + x) and 0xFF; a = a and readMem(addr); pc = (pc + 1) and 0xFFFF; setNz(a); 6 }
            0x36 -> {
                val addr = (readMem(pc) + x) and 0xFF; val nv = (readMem(addr) shl 1) or cf
                writeMem(addr, nv and 0xFF); pc = (pc + 1) and 0xFFFF
                nf = (nv and 0x80) ushr 7; zf = if ((nv and 0xFF) == 0) 1 else 0; cf = if (nv > 0xFF) 1 else 0; 6
            }
            0x38 -> { cf = 1; 2 } // SEC
            0x39 -> {
                val addr = (readAbsAddr() + y) and 0xFFFF
                a = a and readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(a); 4
            }
            0x3D -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                a = a and readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(a)
                if ((base xor addr) > 255) 5 else 4
            }
            0x3E -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                val nv = (readMem(addr) shl 1) or cf; writeMem(addr, nv and 0xFF); pc = (pc + 2) and 0xFFFF
                nf = (nv and 0x80) ushr 7; zf = if ((nv and 0xFF) == 0) 1 else 0; cf = if (nv > 0xFF) 1 else 0
                if ((base xor addr) > 255) 7 else 6
            }
            0x40 -> { // RTI
                sp = (sp + 1) and 0xFF; setPs(readMem(sp or STACK_PAGE))
                sp = (sp + 1) and 0xFF; val lo = readMem(sp or STACK_PAGE)
                sp = (sp + 1) and 0xFF; val hi = readMem(sp or STACK_PAGE)
                pc = lo or (hi shl 8); 6
            }
            0x41 -> { val addr = readIndXAddr(); a = a xor readMem(addr); pc = (pc + 1) and 0xFFFF; setNz(a); 4 }
            0x45 -> { a = a xor readMem(readMem(pc)); pc = (pc + 1) and 0xFFFF; setNz(a); 3 }
            0x46 -> {
                val zp = readMem(pc); val prev = readMem(zp)
                writeMem(zp, prev ushr 1); pc = (pc + 1) and 0xFFFF
                nf = 0; zf = if ((prev and 0xFE) == 0) 1 else 0; cf = prev and 1; 5
            }
            0x48 -> { writeMem(sp or STACK_PAGE, a); sp = (sp - 1) and 0xFF; 3 } // PHA
            0x49 -> { a = a xor readMem(pc); pc = (pc + 1) and 0xFFFF; setNz(a); 2 }
            0x4A -> {
                val prev = a; a = prev ushr 1
                nf = 0; zf = if ((prev and 0xFE) == 0) 1 else 0; cf = prev and 1; 2
            }
            0x4C -> { pc = readAbsAddr(); 3 } // JMP abs
            0x4D -> { val addr = readAbsAddr(); a = a xor readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(a); 4 }
            0x4E -> {
                val addr = readAbsAddr(); val prev = readMem(addr)
                writeMem(addr, prev ushr 1); pc = (pc + 2) and 0xFFFF
                nf = 0; zf = if ((prev and 0xFE) == 0) 1 else 0; cf = prev and 1; 6
            }
            0x50 -> branch(vf == 0) // BVC
            0x51 -> {
                val base = readIndYBase(); val addr = (base + y) and 0xFFFF
                a = a xor readMem(addr); pc = (pc + 1) and 0xFFFF; setNz(a)
                if ((base xor addr) > 255) 6 else 5
            }
            0x55 -> { val addr = (readMem(pc) + x) and 0xFF; a = a xor readMem(addr); pc = (pc + 1) and 0xFFFF; setNz(a); 4 }
            0x56 -> {
                val addr = (readMem(pc) + x) and 0xFF; val prev = readMem(addr)
                writeMem(addr, prev ushr 1); pc = (pc + 1) and 0xFFFF
                nf = 0; zf = if ((prev and 0xFE) == 0) 1 else 0; cf = prev and 1; 6
            }
            0x58 -> { ifFlag = 0; 2 } // CLI
            0x59 -> {
                val base = readAbsAddr(); val addr = (base + y) and 0xFFFF
                a = a xor readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(a)
                if ((base xor addr) > 255) 5 else 4
            }
            0x5D -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                a = a xor readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(a)
                if ((base xor addr) > 255) 5 else 4
            }
            0x5E -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                val prev = readMem(addr); writeMem(addr, prev ushr 1); pc = (pc + 2) and 0xFFFF
                nf = 0; zf = if ((prev and 0xFE) == 0) 1 else 0; cf = prev and 1
                if ((base xor addr) > 255) 7 else 6
            }
            0x60 -> { // RTS
                sp = (sp + 1) and 0xFF; val lo = readMem(sp or STACK_PAGE)
                sp = (sp + 1) and 0xFF; val hi = readMem(sp or STACK_PAGE)
                pc = ((lo or (hi shl 8)) + 1) and 0xFFFF; 6
            }
            0x61 -> { adc(readMem(readIndXAddr())); pc = (pc + 1) and 0xFFFF; 6 }
            0x65 -> { adc(readMem(readMem(pc))); pc = (pc + 1) and 0xFFFF; 3 }
            0x66 -> {
                val zp = readMem(pc); pc = (pc + 1) and 0xFFFF
                val prev = readMem(zp); writeMem(zp, (prev ushr 1) or (cf shl 7))
                nf = cf; zf = if (((prev and 0xFE) or cf) == 0) 1 else 0; cf = prev and 1; 5
            }
            0x68 -> { sp = (sp + 1) and 0xFF; a = readMem(sp or STACK_PAGE); setNz(a); 4 } // PLA
            0x69 -> { adc(readMem(pc)); pc = (pc + 1) and 0xFFFF; 2 }
            0x6A -> {
                val prev = a; a = (prev ushr 1) or (cf shl 7)
                nf = cf; zf = if (((prev and 0xFE) or cf) == 0) 1 else 0; cf = prev and 1; 2
            }
            0x6C -> { // JMP (ind)
                val ptr = readAbsAddr()
                val lo = readMem(ptr)
                val hi = readMem((ptr + 1) and 0xFFFF)
                pc = lo or (hi shl 8); 6
            }
            0x6D -> { adc(readMem(readAbsAddr())); pc = (pc + 2) and 0xFFFF; 4 }
            0x6E -> {
                val addr = readAbsAddr(); val prev = readMem(addr)
                writeMem(addr, (prev ushr 1) or (cf shl 7)); pc = (pc + 2) and 0xFFFF
                nf = cf; zf = if (((prev and 0xFE) or cf) == 0) 1 else 0; cf = prev and 1; 6
            }
            0x70 -> branch(vf != 0) // BVS
            0x71 -> {
                val base = readIndYBase(); val addr = (base + y) and 0xFFFF
                adc(readMem(addr)); pc = (pc + 1) and 0xFFFF
                if ((base xor addr) > 255) 6 else 5
            }
            0x75 -> { adc(readMem((readMem(pc) + x) and 0xFF)); pc = (pc + 1) and 0xFFFF; 5 }
            0x76 -> {
                val addr = (readMem(pc) + x) and 0xFF; val prev = readMem(addr)
                writeMem(addr, (prev ushr 1) or (cf shl 7)); pc = (pc + 1) and 0xFFFF
                nf = cf; zf = if (((prev and 0xFE) or cf) == 0) 1 else 0; cf = prev and 1; 6
            }
            0x78 -> { ifFlag = 1; 2 } // SEI
            0x79 -> {
                val base = readAbsAddr(); val addr = (base + y) and 0xFFFF
                adc(readMem(addr)); pc = (pc + 2) and 0xFFFF
                if ((base xor addr) > 255) 5 else 4
            }
            0x7D -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                adc(readMem(addr)); pc = (pc + 2) and 0xFFFF
                if ((base xor addr) > 255) 5 else 4
            }
            0x7E -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                val prev = readMem(addr); writeMem(addr, (prev ushr 1) or (cf shl 7)); pc = (pc + 2) and 0xFFFF
                nf = cf; zf = if (((prev and 0xFE) or cf) == 0) 1 else 0; cf = prev and 1
                if ((base xor addr) > 255) 7 else 6
            }
            0x81 -> { writeMem(readIndXAddr(), a); pc = (pc + 1) and 0xFFFF; 6 }
            0x84 -> { writeMem(readMem(pc), y); pc = (pc + 1) and 0xFFFF; 3 }
            0x85 -> { writeMem(readMem(pc), a); pc = (pc + 1) and 0xFFFF; 3 }
            0x86 -> { writeMem(readMem(pc), x); pc = (pc + 1) and 0xFFFF; 3 }
            0x88 -> { y = (y - 1) and 0xFF; setNz(y); 2 } // DEY
            0x8A -> { a = x; setNz(a); 2 } // TXA
            0x8C -> { writeMem(readAbsAddr(), y); pc = (pc + 2) and 0xFFFF; 4 }
            0x8D -> { writeMem(readAbsAddr(), a); pc = (pc + 2) and 0xFFFF; 4 }
            0x8E -> { writeMem(readAbsAddr(), x); pc = (pc + 2) and 0xFFFF; 4 }
            0x90 -> branch(cf == 0) // BCC
            0x91 -> {
                val addr = (readIndYBase() + y) and 0xFFFF
                writeMem(addr, a); pc = (pc + 1) and 0xFFFF; 6
            }
            0x94 -> { writeMem((readMem(pc) + x) and 0xFF, y); pc = (pc + 1) and 0xFFFF; 4 }
            0x95 -> { writeMem((readMem(pc) + x) and 0xFF, a); pc = (pc + 1) and 0xFFFF; 4 }
            0x96 -> { writeMem((readMem(pc) + y) and 0xFF, x); pc = (pc + 1) and 0xFFFF; 4 }
            0x98 -> { a = y; setNz(a); 2 } // TYA
            0x99 -> { writeMem((readAbsAddr() + y) and 0xFFFF, a); pc = (pc + 2) and 0xFFFF; 5 }
            0x9A -> { sp = x; 2 } // TXS
            0x9D -> { writeMem((readAbsAddr() + x) and 0xFFFF, a); pc = (pc + 2) and 0xFFFF; 5 }
            0xA0 -> { y = readMem(pc); pc = (pc + 1) and 0xFFFF; setNz(y); 2 }
            0xA1 -> { a = readMem(readIndXAddr()); pc = (pc + 1) and 0xFFFF; setNz(a); 6 }
            0xA2 -> { x = readMem(pc); pc = (pc + 1) and 0xFFFF; setNz(x); 2 }
            0xA4 -> { y = readMem(readMem(pc)); pc = (pc + 1) and 0xFFFF; setNz(y); 3 }
            0xA5 -> { a = readMem(readMem(pc)); pc = (pc + 1) and 0xFFFF; setNz(a); 3 }
            0xA6 -> { x = readMem(readMem(pc)); pc = (pc + 1) and 0xFFFF; setNz(x); 3 }
            0xA8 -> { y = a; setNz(y); 2 } // TAY
            0xA9 -> { a = readMem(pc); pc = (pc + 1) and 0xFFFF; setNz(a); 2 }
            0xAA -> { x = a; setNz(x); 2 } // TAX
            0xAC -> { y = readMem(readAbsAddr()); pc = (pc + 2) and 0xFFFF; setNz(y); 4 }
            0xAD -> { a = readMem(readAbsAddr()); pc = (pc + 2) and 0xFFFF; setNz(a); 4 }
            0xAE -> { x = readMem(readAbsAddr()); pc = (pc + 2) and 0xFFFF; setNz(x); 4 }
            0xB0 -> branch(cf != 0) // BCS
            0xB1 -> {
                val base = readIndYBase(); val addr = (base + y) and 0xFFFF
                a = readMem(addr); pc = (pc + 1) and 0xFFFF; setNz(a)
                if ((base xor addr) > 255) 6 else 5
            }
            0xB4 -> { y = readMem((readMem(pc) + x) and 0xFF); pc = (pc + 1) and 0xFFFF; setNz(y); 4 }
            0xB5 -> { a = readMem((readMem(pc) + x) and 0xFF); pc = (pc + 1) and 0xFFFF; setNz(a); 4 }
            0xB6 -> { x = readMem((readMem(pc) + y) and 0xFF); pc = (pc + 1) and 0xFFFF; setNz(x); 4 }
            0xB8 -> { vf = 0; 2 } // CLV
            0xB9 -> {
                val base = readAbsAddr(); val addr = (base + y) and 0xFFFF
                a = readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(a)
                if ((base xor addr) > 255) 5 else 4
            }
            0xBA -> { x = sp; setNz(x); 2 } // TSX
            0xBC -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                y = readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(y)
                if ((base xor addr) > 255) 5 else 4
            }
            0xBD -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                a = readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(a)
                if ((base xor addr) > 255) 5 else 4
            }
            0xBE -> {
                val base = readAbsAddr(); val addr = (base + y) and 0xFFFF
                x = readMem(addr); pc = (pc + 2) and 0xFFFF; setNz(x)
                if ((base xor addr) > 255) 5 else 4
            }
            0xC0 -> { cmpReg(y, readMem(pc)); pc = (pc + 1) and 0xFFFF; 2 }
            0xC1 -> { cmpReg(a, readMem(readIndXAddr())); pc = (pc + 1) and 0xFFFF; 6 }
            0xC4 -> { cmpReg(y, readMem(readMem(pc))); pc = (pc + 1) and 0xFFFF; 3 }
            0xC5 -> { cmpReg(a, readMem(readMem(pc))); pc = (pc + 1) and 0xFFFF; 3 }
            0xC6 -> {
                val zp = readMem(pc); pc = (pc + 1) and 0xFFFF
                val nv = (readMem(zp) - 1) and 0xFF; writeMem(zp, nv); setNz(nv); 5
            }
            0xC8 -> { y = (y + 1) and 0xFF; setNz(y); 2 } // INY
            0xC9 -> { cmpReg(a, readMem(pc)); pc = (pc + 1) and 0xFFFF; 2 }
            0xCA -> { x = (x - 1) and 0xFF; setNz(x); 2 } // DEX
            0xCC -> { cmpReg(y, readMem(readAbsAddr())); pc = (pc + 2) and 0xFFFF; 3 }
            0xCD -> { cmpReg(a, readMem(readAbsAddr())); pc = (pc + 2) and 0xFFFF; 4 }
            0xCE -> {
                val addr = readAbsAddr(); val nv = (readMem(addr) - 1) and 0xFF
                writeMem(addr, nv); pc = (pc + 2) and 0xFFFF; setNz(nv); 5
            }
            0xD0 -> branch(zf == 0) // BNE
            0xD1 -> {
                val base = readIndYBase(); val addr = (base + y) and 0xFFFF
                cmpReg(a, readMem(addr)); pc = (pc + 1) and 0xFFFF
                if ((base xor addr) > 255) 6 else 5
            }
            0xD5 -> { cmpReg(a, readMem((readMem(pc) + x) and 0xFF)); pc = (pc + 1) and 0xFFFF; 4 }
            0xD6 -> {
                val addr = (readMem(pc) + x) and 0xFF; val nv = (readMem(addr) - 1) and 0xFF
                writeMem(addr, nv); pc = (pc + 1) and 0xFFFF; setNz(nv); 6
            }
            0xD8 -> { df = 0; 2 } // CLD
            0xD9 -> {
                val base = readAbsAddr(); val addr = (base + y) and 0xFFFF
                cmpReg(a, readMem(addr)); pc = (pc + 2) and 0xFFFF
                if ((base xor addr) > 255) 5 else 4
            }
            0xDD -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                cmpReg(a, readMem(addr)); pc = (pc + 2) and 0xFFFF
                if ((base xor addr) > 255) 5 else 4
            }
            0xDE -> {
                val addr = (readAbsAddr() + x) and 0xFFFF; val nv = (readMem(addr) - 1) and 0xFF
                writeMem(addr, nv); pc = (pc + 2) and 0xFFFF; setNz(nv); 7
            }
            0xE0 -> { cmpReg(x, readMem(pc)); pc = (pc + 1) and 0xFFFF; 2 }
            0xE1 -> { sbc(readMem(readIndXAddr())); pc = (pc + 1) and 0xFFFF; 6 }
            0xE4 -> { cmpReg(x, readMem(readMem(pc))); pc = (pc + 1) and 0xFFFF; 3 }
            0xE5 -> { sbc(readMem(readMem(pc))); pc = (pc + 1) and 0xFFFF; 3 }
            0xE6 -> {
                val zp = readMem(pc); pc = (pc + 1) and 0xFFFF
                val nv = (readMem(zp) + 1) and 0xFF; writeMem(zp, nv); setNz(nv); 5
            }
            0xE8 -> { x = (x + 1) and 0xFF; setNz(x); 2 } // INX
            0xE9 -> { sbc(readMem(pc)); pc = (pc + 1) and 0xFFFF; 2 }
            0xEA -> 2 // NOP
            0xEC -> { cmpReg(x, readMem(readAbsAddr())); pc = (pc + 2) and 0xFFFF; 4 }
            0xED -> { sbc(readMem(readAbsAddr())); pc = (pc + 2) and 0xFFFF; 4 }
            0xEE -> {
                val addr = readAbsAddr(); val nv = (readMem(addr) + 1) and 0xFF
                writeMem(addr, nv); pc = (pc + 2) and 0xFFFF; setNz(nv); 6
            }
            0xF0 -> branch(zf != 0) // BEQ
            0xF1 -> {
                val base = readIndYBase(); val addr = (base + y) and 0xFFFF
                sbc(readMem(addr)); pc = (pc + 1) and 0xFFFF
                if ((base xor addr) > 255) 5 else 4
            }
            0xF5 -> { sbc(readMem((readMem(pc) + x) and 0xFF)); pc = (pc + 1) and 0xFFFF; 4 }
            0xF6 -> {
                val addr = (readMem(pc) + x) and 0xFF; val nv = (readMem(addr) + 1) and 0xFF
                writeMem(addr, nv); pc = (pc + 1) and 0xFFFF; setNz(nv); 6
            }
            0xF8 -> { df = 1; 2 } // SED
            0xF9 -> {
                val base = readAbsAddr(); val addr = (base + y) and 0xFFFF
                sbc(readMem(addr)); pc = (pc + 2) and 0xFFFF
                if ((base xor addr) > 255) 5 else 4
            }
            0xFD -> {
                val base = readAbsAddr(); val addr = (base + x) and 0xFFFF
                sbc(readMem(addr)); pc = (pc + 2) and 0xFFFF
                if ((base xor addr) > 255) 5 else 4
            }
            0xFE -> {
                val addr = (readAbsAddr() + x) and 0xFFFF; val nv = (readMem(addr) + 1) and 0xFF
                writeMem(addr, nv); pc = (pc + 2) and 0xFFFF; setNz(nv); 7
            }
            else -> 2
        }
    }

    // --- Display & Audio ---

    override fun getVram(): ByteArray {
        if (clk32768Enable != 0) {
            if ((lcdCtrl1 and SFR_LCD_CTRL1_STATE) == SFR_LCD_CTRL1_ENBL) {
                return dpram.copyOf()
            }
            if ((lcdCtrl1 and SFR_LCD_CTRL1_ALL_ON) != 0) {
                return FULL_DPRAM.copyOf()
            }
        }
        return EMPTY_DPRAM.copyOf()
    }

    override fun drainAudioEvents(wallTimeSec: Double): ByteArray {
        return audioQueue.drainToBatch(wallTimeSec, totalCycles)
    }

    // --- Clock Sync (exact match to clock_sync.py for V3 & Uratama) ---

    private fun readClockSeconds(): Int? {
        val base = if (isUratama) 0x80 else 0x81
        val off = base - CPU_RAM_OFFSET
        val s1 = ram[off + 0].toInt() and 0xFF
        val s10 = ram[off + 1].toInt() and 0xFF
        val m1 = ram[off + 2].toInt() and 0xFF
        val m10 = ram[off + 3].toInt() and 0xFF
        val hr = ram[off + 4].toInt() and 0xFF
        val pm = ram[off + 5].toInt() and 0xFF
        if (s1 > 9 || s10 > 5 || m1 > 9 || m10 > 5 || hr < 1 || hr > 12 || pm > 1) return null
        return s10 * 10 + s1
    }

    override fun syncClockNow(
        month: Int,
        day: Int,
        hour24: Int,
        minute: Int,
        second: Int,
        force: Boolean
    ): Pair<Boolean, String> {
        val wasUnset = readClockSeconds() == null
        if (!force && wasUnset) {
            return false to "Start the clock in-game first, then tap Sync again"
        }

        val h24 = ((hour24 % 24) + 24) % 24
        val min = ((minute % 60) + 60) % 60
        val sec = ((second % 60) + 60) % 60
        val mon = month.coerceIn(1, 12)
        val d = day.coerceIn(1, 31)

        val h12 = if (h24 % 12 == 0) 12 else h24 % 12
        val isPm = if (h24 >= 12) 1 else 0
        val ampm = if (isPm != 0) "PM" else "AM"
        val setupHint = if (wasUnset) " (confirm clock once in-game if still on setup screen)" else ""

        val tOff = (if (isUratama) 0x80 else 0x81) - CPU_RAM_OFFSET
        val dOff = (if (isUratama) 0x140 else 0x13D) - CPU_RAM_OFFSET

        ram[tOff + 0] = (sec % 10).toByte()
        ram[tOff + 1] = (sec / 10).toByte()
        ram[tOff + 2] = (min % 10).toByte()
        ram[tOff + 3] = (min / 10).toByte()
        ram[tOff + 4] = h12.toByte()
        ram[tOff + 5] = isPm.toByte()
        ram[dOff + 0] = (d % 10).toByte()
        ram[dOff + 1] = (d / 10).toByte()
        ram[dOff + 2] = mon.toByte()

        return true to String.format(
            Locale.US,
            "Synced clock & date to %d:%02d %s (%d/%d)%s",
            h12, min, ampm, mon, d, setupHint
        )
    }

    // --- Binary State Export / Import ("KTSPL32") ---

    override fun exportStateBytes(): ByteArray {
        if (eepromDirty) flushEepromToDisk()

        val w = StateWriter(4096)
        w.putMagic(STATE_MAGIC)
        w.putByte(STATE_VERSION)

        w.putInt(pc); w.putInt(a); w.putInt(x); w.putInt(y); w.putInt(sp)
        w.putByte(getPs())
        w.putByte(cpuEnbl); w.putByte(cpuDiv); w.putByte(clk32768Enable)
        w.putInt(romBank)

        w.putByte(intCtrl); w.putByte(ireq); w.putByte(nmiCtrl); w.putByte(nmiReq)
        w.putByte(wakeupCtrl); w.putByte(wakeupReq)

        w.putByte(timeBase); w.putByte(timerCtrl)
        w.putDouble(tm0Counter); w.putDouble(tm1Counter); w.putDouble(t1khzCounter)
        w.putInt(t1khz)
        w.putDouble(tm0); w.putInt(tm0Reload)
        w.putDouble(tm1); w.putInt(tm1Reload)

        w.putIntArray(pdir)
        w.putIntArray(attr)
        w.putIntArray(platch)

        w.putByte(audioCh0Ctrl); w.putByte(audioCh0Data)
        w.putByte(audioCh1Ctrl); w.putByte(audioCh1Data)
        w.putByte(byteMirror); w.putByte(nibbleSwap); w.putByte(lcdCtrl1)

        w.putDoubleArray(sndEnvelope)
        w.putIntArray(sndToggleState)
        w.putLong(instrCounter)

        w.putBytes(ram)
        w.putBytes(dpram)

        // HT24LCXX EEPROM state + contents
        w.putInt(eepromMem.size)
        if (eepromMem.isNotEmpty()) {
            w.putBytes(eepromMem)
            w.putInt(eepromState)
            w.putInt(eepromBitCount)
            w.putInt(eepromCurrAddr)
            w.putInt(eepromScl)
            w.putInt(eepromSda)
            w.putBool(eepromAckPhase)
            w.putInt(eepromRxByte)
            w.putInt(eepromTxByte)
        }

        return w.toByteArray()
    }

    override fun importStateBytes(stateBytes: ByteArray): Boolean {
        return try {
            val r = StateReader(stateBytes)
            if (!r.checkMagic(STATE_MAGIC)) return false
            if (r.getByte() != STATE_VERSION) return false

            val nPc = r.getInt() and 0xFFFF
            val nA = r.getInt() and 0xFF
            val nX = r.getInt() and 0xFF
            val nY = r.getInt() and 0xFF
            val nSp = r.getInt() and 0xFF
            val nPs = r.getByte()
            val nCpuEnbl = r.getByte() and 1
            val nCpuDiv = r.getByte() and 7
            val nClk32k = r.getByte() and SFR_CLK32768_ENABLE
            val nRomBank = r.getInt() and 0x78000

            val nIntCtrl = r.getByte(); val nIreq = r.getByte()
            val nNmiCtrl = r.getByte(); val nNmiReq = r.getByte()
            val nWakeCtrl = r.getByte(); val nWakeReq = r.getByte()

            val nTimeBase = r.getByte(); val nTimerCtrl = r.getByte()
            val nTm0Cnt = r.getDouble(); val nTm1Cnt = r.getDouble(); val nT1kCnt = r.getDouble()
            val nT1k = r.getInt() and 0xFFFF
            val nTm0 = r.getDouble(); val nTm0Reload = r.getInt() and 0xFFFF
            val nTm1 = r.getDouble(); val nTm1Reload = r.getInt() and 0xFFFF

            val nPdir = IntArray(PORT_COUNT)
            val nAttr = IntArray(PORT_COUNT)
            val nPlatch = IntArray(PORT_COUNT)
            if (!r.readIntArrayInto(nPdir) ||
                !r.readIntArrayInto(nAttr) ||
                !r.readIntArrayInto(nPlatch)
            ) return false

            val nCh0Ctrl = r.getByte(); val nCh0Data = r.getByte()
            val nCh1Ctrl = r.getByte(); val nCh1Data = r.getByte()
            val nMirror = r.getByte(); val nNibble = r.getByte(); val nLcd = r.getByte()

            val nEnv = DoubleArray(2)
            val nTog = IntArray(2)
            if (!r.readDoubleArrayInto(nEnv) || !r.readIntArrayInto(nTog)) return false
            val nInstr = r.getLong()

            val nRam = ByteArray(RAM_SIZE)
            val nDpram = ByteArray(DPRAM_SIZE)
            if (!r.readBytesInto(nRam) || !r.readBytesInto(nDpram)) return false

            val eeSize = r.getInt()
            var nEeMem: ByteArray? = null
            var nEeState = EE_IDLE
            var nEeBit = 0
            var nEeAddr = 0
            var nEeScl = 1
            var nEeSda = 1
            var nEeAck = false
            var nEeRx = 0
            var nEeTx = 0
            if (eeSize > 0) {
                if (eeSize > 1 shl 20) return false
                val tmp = ByteArray(eeSize)
                if (!r.readBytesInto(tmp)) return false
                nEeMem = tmp
                nEeState = r.getInt()
                nEeBit = r.getInt()
                nEeAddr = r.getInt()
                nEeScl = r.getInt()
                nEeSda = r.getInt()
                nEeAck = r.getBool()
                nEeRx = r.getInt() and 0xFF
                nEeTx = r.getInt() and 0xFF
            }

            // Apply atomically
            pc = nPc; a = nA; x = nX; y = nY; sp = nSp
            setPs(nPs)
            cpuEnbl = nCpuEnbl; cpuDiv = nCpuDiv; clk32768Enable = nClk32k
            romBank = nRomBank

            intCtrl = nIntCtrl; ireq = nIreq; nmiCtrl = nNmiCtrl; nmiReq = nNmiReq
            wakeupCtrl = nWakeCtrl; wakeupReq = nWakeReq

            timeBase = nTimeBase; timerCtrl = nTimerCtrl
            tm0Counter = nTm0Cnt; tm1Counter = nTm1Cnt; t1khzCounter = nT1kCnt
            t1khz = nT1k; tm0 = nTm0; tm0Reload = nTm0Reload; tm1 = nTm1; tm1Reload = nTm1Reload

            System.arraycopy(nPdir, 0, pdir, 0, PORT_COUNT)
            System.arraycopy(nAttr, 0, attr, 0, PORT_COUNT)
            System.arraycopy(nPlatch, 0, platch, 0, PORT_COUNT)
            portInput0.fill(0)
            portInput1.fill(0)
            matrixInput.clearPressed()
            if (irConfig != null) {
                pinHandler(irConfig.receiverPort, irConfig.receiverMask, 0)
            }

            audioCh0Ctrl = nCh0Ctrl; audioCh0Data = nCh0Data
            audioCh1Ctrl = nCh1Ctrl; audioCh1Data = nCh1Data
            byteMirror = nMirror; nibbleSwap = nNibble; lcdCtrl1 = nLcd

            sndEnvelope[0] = nEnv[0]; sndEnvelope[1] = nEnv[1]
            sndToggleState[0] = if (nTog[0] >= 0) 1 else -1
            sndToggleState[1] = if (nTog[1] >= 0) 1 else -1
            instrCounter = nInstr

            System.arraycopy(nRam, 0, ram, 0, RAM_SIZE)
            System.arraycopy(nDpram, 0, dpram, 0, DPRAM_SIZE)

            if (nEeMem != null && eepromMem.isNotEmpty()) {
                val copyLen = minOf(nEeMem.size, eepromMem.size)
                System.arraycopy(nEeMem, 0, eepromMem, 0, copyLen)
                eepromState = nEeState
                eepromBitCount = nEeBit
                eepromCurrAddr = if (eepromMem.isNotEmpty()) nEeAddr % eepromMem.size else 0
                eepromScl = nEeScl
                eepromSda = nEeSda
                eepromAckPhase = nEeAck
                eepromRxByte = nEeRx
                eepromTxByte = nEeTx
                eepromDirty = true
                flushEepromToDisk()
            }

            resetIrState()
            cycleCarry = 0.0
            audioQueue.clear()
            true
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private const val STATE_MAGIC = "KTSPL32"
        private const val STATE_VERSION = 1

        private const val SUB_CLOCK = 32768
        private const val STACK_PAGE = 0x100

        private const val VADDR_NMI = 0x7FFA
        private const val VADDR_RESET = 0x7FFC
        private const val VADDR_IRQ = 0x7FFE

        private const val SFR_IO_PORTD_MASK = 0x3F

        private const val SFR_TIMER_CTRL_TM0_MASK = 0x60
        private const val SFR_TIMER_CTRL_TM0_SYS = 0x20
        private const val SFR_TIMER_CTRL_TM0_32K = 0x40
        private const val SFR_TIMER_CTRL_TM1_MASK = 0x03
        private const val SFR_TIMER_CTRL_TM1_SYS = 0x01
        private const val SFR_TIMER_CTRL_TM1_32K = 0x02

        private const val SFR_WAKEUP_CTRL_EXT = 0x01
        private const val SFR_WAKEUP_CTRL_TIME_BASEL = 0x02
        private const val SFR_WAKEUP_CTRL_TIMER0 = 0x04
        private const val SFR_WAKEUP_CTRL_TIME_BASEH = 0x08
        private const val SFR_WAKEUP_CTRL_TIMER1 = 0x10

        private const val SFR_INT_CTRL_EXT = 0x01
        private const val SFR_INT_CTRL_TIME_BASEL = 0x04
        private const val SFR_INT_CTRL_TIME_BASEH = 0x08
        private const val SFR_INT_CTRL_TIMER0 = 0x10
        private const val SFR_INT_CTRL_TIMER1 = 0x20

        private const val SFR_NMI_CTRL_TIMER1 = 0x02
        private const val SFR_NMI_CTRL_ENABLE = 0x80

        private const val SFR_TIMEBASE_L_MASK = 0x0C
        private const val SFR_TIMEBASE_L_SHIFT = 2
        private const val SFR_TIMEBASE_H_MASK = 0x03

        private val SFR_TIMEBASE_H_TBL = intArrayOf(0x07, 0x01, 0x03, 0x00)
        private val SFR_TIMEBASE_L_TBL = intArrayOf(0x1FF, 0x7F, 0xFF, 0x3F)

        private const val SFR_AUDIO_CTRL_TONE_MODE = 0x40
        private const val SFR_AUDIO_CTRL_TM0_OVFLW = 0x08
        private const val SFR_AUDIO_CTRL_TM1_OVFLW = 0x10

        private const val SFR_CLK32768_ENABLE = 0x80
        private const val SFR_CPU_CTRL_DEFAULT = 0x02

        private const val SFR_LCD_CTRL1_STATE = 0x0D
        private const val SFR_LCD_CTRL1_ENBL = 0x01
        private const val SFR_LCD_CTRL1_ALL_ON = 0x04

        private const val SFR_SIZE = 0x40
        private const val CPU_RAM_OFFSET = 0x40
        private const val RAM_SIZE = 0x4C0
        private const val DPRAM_OFFSET = 0x3E00
        private const val DPRAM_SIZE = 0x200

        private val EMPTY_DPRAM = ByteArray(DPRAM_SIZE)
        private val FULL_DPRAM = ByteArray(DPRAM_SIZE) { 0xFF.toByte() }

        // HT24LCXX constants
        private const val EE_PAGE_SIZE = 256
        private const val EE_WRITE_PAGE_SIZE = 16
        private const val EE_IDLE = 0
        private const val EE_ADDR_BYTE = 1
        private const val EE_WORD_ADDR = 2
        private const val EE_WRITE_DATA = 3
        private const val EE_READ_DATA = 4

        // CON_V3_IR exact timing constants from peripherals/CON_V3_IR.py (4.096 MHz SPLB32)
        private const val IR_RX_IDLE = 0
        private const val IR_RX_TRANSMIT = 1
        private const val IR_RX_STOP = 2
        private const val IR_BURST_AGC_CYCLES = 38232.0
        private const val IR_SPACE_AGC_CYCLES = 9908.0
        private const val IR_BURST_BIT_CYCLES = 1768.0
        private const val IR_SPACE_BIT0_CYCLES = 3088.0
        private const val IR_SPACE_BIT1_CYCLES = 5508.0
        private const val IR_BURST_END_CYCLES = 4680.0
        private const val IR_BURST_PULSE_THRESHOLD_CYCLES = 109.0
        private const val IR_SPACE_BIT_THRESHOLD_CYCLES = 4298.0

        internal const val PORT_PA = 0
        internal const val PORT_PB = 1
        internal const val PORT_PC = 2
        internal const val PORT_PD = 3
        internal const val PORT_COUNT = 4
        internal const val PORT_RES = 4

        internal fun portId(name: String): Int = when (name) {
            "PA" -> PORT_PA
            "PB" -> PORT_PB
            "PC" -> PORT_PC
            "PD" -> PORT_PD
            "RES" -> PORT_RES
            else -> -1
        }

        private val URATAMA_IDS = setOf(
            "89fe2277-319d-41a1-b7c7-b568a8e64727" // TamagotchiUratama_v16.0
        )

        private fun detectUratama(gameId: String, facePath: String): Boolean {
            if (gameId in URATAMA_IDS) return true
            val face = facePath.lowercase(Locale.US)
            return "uratama" in face || "entama" in face
        }
    }
}

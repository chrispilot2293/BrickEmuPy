package com.brickemupy.android.cores.capybara

import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.ArrayDeque

/**
 * Display controller (128x128 RGB565 LCD + SPI panel stream + DMA frame target) matching
 * `capybara/src/emulator/peripherals/display.rs`.
 */
class DisplayController {
    var ctrl: Int = 0x01
    var fbBaseAddr: Int = 0x1800_8000
    var width: Int = LCD_WIDTH
    var height: Int = LCD_HEIGHT
    var vram: IntArray = IntArray(LCD_WIDTH * LCD_HEIGHT) { 0x1084 }
    var isEnabled: Boolean = true
    var dirty: Boolean = true
    var trames: Long = 0L
    var myLab: Boolean = false

    // Direct SPI panel stream state (used by homebrew & My Lab)
    var streamCommand: Int = 0
    private val streamParams = IntArray(4)
    private var streamParamCount: Int = 0
    private var colStart: Int = 0
    private var colEnd: Int = 0
    private var rowStart: Int = 0
    private var rowEnd: Int = 0
    private var streamX: Int = 0
    private var streamY: Int = 0
    private var hasHighByte: Boolean = false
    private var highByte: Int = 0

    fun reset(forMyLab: Boolean = false) {
        ctrl = 0x01
        fbBaseAddr = 0x1800_8000
        myLab = forMyLab
        width = if (forMyLab) 160 else LCD_WIDTH
        height = LCD_HEIGHT
        vram = IntArray(width * height) { if (forMyLab) 0 else 0x1084 }
        isEnabled = true
        dirty = true
        trames = 0L
        streamCommand = 0
        streamParamCount = 0
        colStart = 0; colEnd = 0
        rowStart = 0; rowEnd = 0
        streamX = 0; streamY = 0
        hasHighByte = false
        highByte = 0
    }

    fun resize(w: Int, h: Int) {
        if (w in 1..512 && h in 1..512) {
            width = w
            height = h
            vram = IntArray(w * h)
            dirty = true
        }
    }

    fun readReg(offset: Int): Int {
        return when (offset) {
            0x00 -> ctrl
            0x04 -> fbBaseAddr
            0x08 -> (width and 0xFFFF) or ((height and 0xFFFF) shl 16)
            else -> 0
        }
    }

    fun writeReg(offset: Int, value: Int) {
        when (offset) {
            0x00 -> {
                ctrl = value
                isEnabled = (value and 1) != 0
            }
            0x04 -> fbBaseAddr = value
            0x08 -> resize(value and 0xFFFF, value ushr 16)
        }
    }

    fun writeVramPixel(x: Int, y: Int, rgb565: Int) {
        if (x in 0 until width && y in 0 until height) {
            val idx = y * width + x
            if (idx < vram.size) {
                vram[idx] = rgb565 and 0xFFFF
                dirty = true
            }
        }
    }

    fun writePanelByte(data: Boolean, byteVal: Int) {
        val b = byteVal and 0xFF
        if (!data) {
            streamCommand = b
            streamParamCount = 0
            hasHighByte = false
            when (b) {
                0x2C -> {
                    streamX = colStart
                    streamY = rowStart
                }
                0x28, 0x10 -> isEnabled = false
                0x29 -> isEnabled = true
            }
            return
        }
        when (streamCommand) {
            0x2A, 0x2B -> {
                if (streamParamCount >= 4) return
                streamParams[streamParamCount++] = b
                if (streamParamCount == 4) {
                    val start = (streamParams[0] shl 8) or streamParams[1]
                    val end = (streamParams[2] shl 8) or streamParams[3]
                    if (streamCommand == 0x2A) {
                        colStart = start; colEnd = end
                    } else {
                        rowStart = start; rowEnd = end
                    }
                }
            }
            0x2C -> {
                if (hasHighByte) {
                    hasHighByte = false
                    writePanelPixel((highByte shl 8) or b)
                } else {
                    highByte = b
                    hasHighByte = true
                }
            }
        }
    }

    private fun writePanelPixel(pixel: Int) {
        val x = streamX
        val y = streamY
        if (myLab) {
            val col = (width - 1) - y
            if (col >= 0) {
                writeVramPixel(col, x, pixel)
            }
        } else if (x >= 2 && y >= 1) {
            writeVramPixel(x - 2, y - 1, pixel)
        }
        if (x >= colEnd) {
            streamX = colStart
            if (y >= rowEnd) {
                streamY = rowStart
                trames++
            } else {
                streamY = (y + 1).coerceAtMost(0xFFFF)
            }
        } else {
            streamX = (x + 1).coerceAtMost(0xFFFF)
        }
    }

    fun recevoirTrame(pixels: IntArray, count: Int) {
        if (myLab && streamCommand == 0x2C) {
            for (i in 0 until count) {
                writePanelPixel(pixels[i])
            }
            return
        }
        val n = minOf(count, vram.size)
        System.arraycopy(pixels, 0, vram, 0, n)
        dirty = true
        trames++
    }

    fun renderArgb8888(outPixels: IntArray) {
        val count = minOf(vram.size, outPixels.size)
        if (!isEnabled) {
            val black = 0xFF00_0000.toInt()
            for (i in 0 until count) outPixels[i] = black
            return
        }
        for (i in 0 until count) {
            val raw = vram[i]
            val r = (((raw ushr 11) and 0x1F) * 255) / 31
            val g = (((raw ushr 5) and 0x3F) * 255) / 63
            val b = ((raw and 0x1F) * 255) / 31
            outPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(ctrl)
        out.writeInt(fbBaseAddr)
        out.writeInt(width)
        out.writeInt(height)
        out.writeBoolean(isEnabled)
        out.writeBoolean(dirty)
        out.writeLong(trames)
        out.writeBoolean(myLab)
        out.writeInt(streamCommand)
        out.writeInt(streamParamCount)
        for (i in 0 until 4) out.writeInt(streamParams[i])
        out.writeInt(colStart); out.writeInt(colEnd)
        out.writeInt(rowStart); out.writeInt(rowEnd)
        out.writeInt(streamX); out.writeInt(streamY)
        out.writeBoolean(hasHighByte); out.writeInt(highByte)
        out.writeInt(vram.size)
        for (i in vram.indices) out.writeShort(vram[i])
    }

    fun readState(inp: DataInputStream) {
        ctrl = inp.readInt()
        fbBaseAddr = inp.readInt()
        width = inp.readInt()
        height = inp.readInt()
        isEnabled = inp.readBoolean()
        dirty = inp.readBoolean()
        trames = inp.readLong()
        myLab = inp.readBoolean()
        streamCommand = inp.readInt()
        streamParamCount = inp.readInt()
        for (i in 0 until 4) streamParams[i] = inp.readInt()
        colStart = inp.readInt(); colEnd = inp.readInt()
        rowStart = inp.readInt(); rowEnd = inp.readInt()
        streamX = inp.readInt(); streamY = inp.readInt()
        hasHighByte = inp.readBoolean(); highByte = inp.readInt()
        val len = inp.readInt()
        if (vram.size != len) vram = IntArray(len)
        for (i in 0 until len) vram[i] = inp.readUnsignedShort()
        dirty = true
    }

    companion object {
        const val LCD_WIDTH: Int = 128
        const val LCD_HEIGHT: Int = 128
        const val PANNEAU_DONNEES: Int = 0x4000_E01C
    }
}

/** Legacy GPIO controller at 0x4003_1000 (`capybara/src/emulator/peripherals/gpio.rs`). */
class GpioController {
    var pinData: Int = -1
    var btnA: Boolean = false
    var btnB: Boolean = false
    var btnC: Boolean = false
    var dialCounter: Int = 0

    fun readReg(offset: Int): Int {
        return when (offset) {
            0x00 -> {
                var data = -1
                if (btnA) data = data and (1 shl 0).inv()
                if (btnB) data = data and (1 shl 1).inv()
                if (btnC) data = data and (1 shl 2).inv()
                data
            }
            0x04 -> dialCounter
            else -> 0
        }
    }

    fun writeReg(offset: Int, value: Int) {
        if (offset == 0x04) dialCounter = value
    }

    fun stepDial(delta: Int) {
        dialCounter += delta
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(pinData)
        out.writeBoolean(btnA)
        out.writeBoolean(btnB)
        out.writeBoolean(btnC)
        out.writeInt(dialCounter)
    }

    fun readState(inp: DataInputStream) {
        pinData = inp.readInt()
        btnA = inp.readBoolean()
        btnB = inp.readBoolean()
        btnC = inp.readBoolean()
        dialCounter = inp.readInt()
    }
}

/**
 * GPIO Port 0..2 at 0x4001_8000 / 0x4001_9000 / 0x4001_A000 (`capybara/src/emulator/peripherals/gpio_port.rs`).
 * Port 0 holds buttons (P0.8 dial click, P0.9 A, P0.10 C, P0.11 B) & LCD control.
 * Port 1 carries LCD TE VSync on P1.10 (60 Hz, IRQ 27).
 * Port 2 carries the rotary zoom dial quadrature encoder (P2.0, P2.1).
 */
class GpioPort(
    var hasPeriodique: Boolean = false,
    var periodiquePin: Int = 0,
    var periodiqueDemi: Long = 0L
) {
    var entrees: Int = -1
    var sorties: Int = -1
    var direction: Int = 0
    var mode: Int = 0
    var irqEnable: Int = 0
    var irqStatus: Int = 0
    var cycles: Long = 0L

    fun readReg(offset: Int): Int {
        return when (offset) {
            DATA -> (sorties and direction) or (entrees and direction.inv())
            DIRECTION -> direction
            MODE -> mode
            IRQ_ENABLE -> irqEnable
            IRQ_STATUS -> irqStatus
            else -> 0
        }
    }

    fun writeReg(offset: Int, value: Int) {
        when (offset) {
            DATA -> sorties = value
            DIRECTION -> direction = value
            MODE -> mode = value
            IRQ_ENABLE -> irqEnable = value
            IRQ_CLEAR -> irqStatus = irqStatus and value.inv()
        }
    }

    fun tick(elapsedCycles: Int): Boolean {
        if (!hasPeriodique) return false
        cycles += elapsedCycles.toLong()
        val period = maxOf(periodiqueDemi * 2L, 1L)
        if (cycles >= period) {
            cycles %= period
        }
        val high = cycles < periodiqueDemi
        val mask = 1 shl periodiquePin
        val wasHigh = (entrees and mask) != 0
        entrees = if (high) (entrees or mask) else (entrees and mask.inv())
        if (high && !wasHigh && (irqEnable and mask) != 0) {
            irqStatus = irqStatus or mask
            return true
        }
        return false
    }

    fun appuyer(pin: Int) {
        entrees = entrees and (1 shl pin).inv()
    }

    fun relacher(pin: Int) {
        entrees = entrees or (1 shl pin)
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(entrees)
        out.writeInt(sorties)
        out.writeInt(direction)
        out.writeInt(mode)
        out.writeBoolean(hasPeriodique)
        out.writeInt(periodiquePin)
        out.writeLong(periodiqueDemi)
        out.writeInt(irqEnable)
        out.writeInt(irqStatus)
        out.writeLong(cycles)
    }

    fun readState(inp: DataInputStream) {
        entrees = inp.readInt()
        sorties = inp.readInt()
        direction = inp.readInt()
        mode = inp.readInt()
        hasPeriodique = inp.readBoolean()
        periodiquePin = inp.readInt()
        periodiqueDemi = inp.readLong()
        irqEnable = inp.readInt()
        irqStatus = inp.readInt()
        cycles = inp.readLong()
    }

    companion object {
        const val DATA: Int = 0x00
        const val DIRECTION: Int = 0x04
        const val MODE: Int = 0x08
        const val IRQ_ENABLE: Int = 0x18
        const val IRQ_STATUS: Int = 0x1C
        const val IRQ_CLEAR: Int = 0x20
        const val TE_PIN: Int = 10
        const val PORT1_IRQ: Int = 27
        const val TE_DEMI_PERIODE: Long = 800_000L

        fun port1(): GpioPort = GpioPort(true, TE_PIN, TE_DEMI_PERIODE)

        fun handles(offset: Int): Boolean =
            offset == DATA || offset == DIRECTION || offset == MODE ||
                offset == IRQ_ENABLE || offset == IRQ_STATUS || offset == IRQ_CLEAR
    }
}

/** CT32B Timers + CT32B7 hardware PWM buzzer (`capybara/src/emulator/peripherals/timers.rs`). */
class Timers {
    var timer0Count: Int = 0
    var timer0Reload: Int = 1000
    var timer0Ctrl: Int = 0
    var wdtCount: Int = 0
    var wdtEnabled: Boolean = false
    val buzzerRegs = IntArray(16)

    fun readBuzzerReg(offset: Int): Int {
        if (offset == 0 && (buzzerRegs[0] and 2) != 0) {
            buzzerRegs[0] = buzzerRegs[0] and 2.inv()
            buzzerRegs[0x08 ushr 2] = 0
        }
        return buzzerRegs[offset ushr 2]
    }

    fun writeBuzzerReg(offset: Int, value: Int) {
        if (offset == 0 && (value and 2) != 0) {
            buzzerRegs[0] = value and 2.inv()
            buzzerRegs[0x08 ushr 2] = 0
        } else {
            buzzerRegs[offset ushr 2] = value
        }
    }

    fun buzzerFrequency(): Float {
        val period = buzzerRegs[0x24 ushr 2].toLong() and 0xFFFF_FFFFL
        val match0 = buzzerRegs[0x18 ushr 2].toLong() and 0xFFFF_FFFFL
        if ((buzzerRegs[0] and 3) != 1 || buzzerRegs[0x34 ushr 2] == 0 ||
            period == 0L || match0 == 0L || match0 >= period
        ) {
            return 0.0f
        }
        val prescale = buzzerRegs[0x0C ushr 2].toLong() and 0xFFFF_FFFFL
        return (72_000_000.0 / (prescale.toDouble() + 1.0) / period.toDouble()).toFloat()
    }

    fun readReg(offset: Int): Int {
        return when (offset) {
            0x00 -> timer0Count
            0x04 -> timer0Reload
            0x08 -> timer0Ctrl
            0x10 -> wdtCount
            else -> 0
        }
    }

    fun writeReg(offset: Int, value: Int) {
        when (offset) {
            0x00 -> timer0Count = value
            0x04 -> timer0Reload = value
            0x08 -> timer0Ctrl = value
            0x10 -> {
                wdtCount = value
                wdtEnabled = value != 0
            }
        }
    }

    fun tick(cycles: Int): Boolean {
        if ((timer0Ctrl and 1) != 0) {
            val cntL = timer0Count.toLong() and 0xFFFF_FFFFL
            val cycL = cycles.toLong() and 0xFFFF_FFFFL
            if (cntL <= cycL) {
                timer0Count = timer0Reload
                return true
            } else {
                timer0Count = (cntL - cycL).toInt()
            }
        }
        return false
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(timer0Count)
        out.writeInt(timer0Reload)
        out.writeInt(timer0Ctrl)
        out.writeInt(wdtCount)
        out.writeBoolean(wdtEnabled)
        for (i in 0 until 16) out.writeInt(buzzerRegs[i])
    }

    fun readState(inp: DataInputStream) {
        timer0Count = inp.readInt()
        timer0Reload = inp.readInt()
        timer0Ctrl = inp.readInt()
        wdtCount = inp.readInt()
        wdtEnabled = inp.readBoolean()
        for (i in 0 until 16) buzzerRegs[i] = inp.readInt()
    }
}

/**
 * SN_SYS0 system / PLL / RTC / deep-sleep alarm block (`capybara/src/emulator/peripherals/snsys.rs`).
 */
class SnSysRegisters {
    val regs = HashMap<Int, Int>()
    var pllLocked: Boolean = false
    var secondes: Int = 0
    var reste: Long = 0L
    var reveilDemande: Boolean = false
    var powerDownRequested: Boolean = false

    fun powerDownActive(): Boolean = powerDownRequested || ((readReg(0x300) and 1) != 0)

    fun clearPowerDown() {
        powerDownRequested = false
        val v = regs[0x300]
        if (v != null) {
            regs[0x300] = v and 1.inv()
        }
    }

    fun readReg(offset: Int): Int {
        return when (offset) {
            0x08 -> if (pllLocked) (0x10 or 0x40) else 0
            0x0C -> {
                val v = regs[0x0C] ?: 0
                (v and 0x70.inv()) or ((v and 0x07) shl 4)
            }
            COMPTEUR_SECONDES -> secondes
            else -> regs[offset] ?: 0
        }
    }

    fun writeReg(offset: Int, value: Int) {
        if (offset == CONTROLE_RTC && (value and RTC_ACTIF) == 0) {
            secondes = 0
            reste = 0L
        }
        if (offset == 0x300) {
            powerDownRequested = (value and 1) != 0
        }
        if (offset == 0x04 && value == 0xA55A_0000.toInt()) {
            pllLocked = true
        }
        if (offset == COMPTEUR_SECONDES) {
            secondes = value
            reste = 0L
        }
        regs[offset] = value
    }

    fun tick(cycles: Int) {
        val rtcCtrl = regs[CONTROLE_RTC]
        if (rtcCtrl != null && (rtcCtrl and RTC_ACTIF) == 0) {
            return
        }
        val avant = secondes
        reste += cycles.toLong()
        while (reste >= CYCLES_PAR_SECONDE) {
            reste -= CYCLES_PAR_SECONDE
            secondes += 1
        }
        if (secondes == avant) return
        val echeance = regs[ALARME] ?: 0
        if (echeance != 0) {
            val avantU = avant.toLong() and 0xFFFF_FFFFL
            val secU = secondes.toLong() and 0xFFFF_FFFFL
            val echU = echeance.toLong() and 0xFFFF_FFFFL
            if (avantU <= echU && secU > echU) {
                declencherReveil()
            }
        }
    }

    fun registresSorted(): List<Pair<Int, Int>> =
        regs.entries.sortedBy { it.key }.map { it.key to it.value }

    fun poserRegistres(paires: List<Pair<Int, Int>>) {
        for ((offset, value) in paires) {
            regs[offset] = value
        }
    }

    fun declencherReveil() {
        val secU = secondes.toLong() and 0xFFFF_FFFFL
        val curEch = regs[ALARME] ?: 0
        val echU = curEch.toLong() and 0xFFFF_FFFFL
        if (echU >= secU) {
            regs[ALARME] = if (secU == 0L) 0 else (secU - 1L).toInt()
        }
        val statut = regs[STATUT_ALARME] ?: 0
        regs[STATUT_ALARME] = (statut and ALARME_ARMEE.inv()) or ALARME_ECHUE
        reveilDemande = true
    }

    fun writeState(out: DataOutputStream) {
        out.writeBoolean(pllLocked)
        out.writeInt(secondes)
        out.writeLong(reste)
        out.writeBoolean(reveilDemande)
        out.writeBoolean(powerDownRequested)
        val sorted = registresSorted()
        out.writeInt(sorted.size)
        for ((k, v) in sorted) {
            out.writeInt(k)
            out.writeInt(v)
        }
    }

    fun readState(inp: DataInputStream) {
        pllLocked = inp.readBoolean()
        secondes = inp.readInt()
        reste = inp.readLong()
        reveilDemande = inp.readBoolean()
        powerDownRequested = inp.readBoolean()
        regs.clear()
        val count = inp.readInt()
        for (i in 0 until count) {
            val k = inp.readInt()
            val v = inp.readInt()
            regs[k] = v
        }
    }

    companion object {
        const val CYCLES_PAR_SECONDE: Long = 96_000_000L
        const val COMPTEUR_SECONDES: Int = 0x304
        const val CONTROLE_RTC: Int = 0x200
        const val RTC_ACTIF: Int = 1 shl 7
        const val ALARME: Int = 0x230
        const val STATUT_ALARME: Int = 0x234
        const val ALARME_ECHUE: Int = 0xA00
        const val ALARME_ARMEE: Int = 0x100
    }
}

/** Power Management Unit at 0x4000_1000 (`capybara/src/emulator/peripherals/pmu.rs`). */
class PmuController {
    var ctrl: Int = 0
    var status: Int = 0
    var wakeupEn: Int = 0x50
    var latchP0: Int = 0
    var latchP1: Int = 0
    var latchP2: Int = 0
    var deepSleepActive: Boolean = false

    fun readReg(offset: Int): Int {
        return when (offset) {
            0x00 -> ctrl
            0x04 -> status
            0x08 -> wakeupEn
            0x0C -> latchP0
            0x10 -> latchP1
            0x14 -> latchP2
            else -> 0
        }
    }

    fun writeReg(offset: Int, value: Int) {
        when (offset) {
            0x00 -> {
                ctrl = value
                if ((value and 0x03) != 0) {
                    deepSleepActive = true
                }
            }
            0x04 -> status = status and value.inv()
            0x08 -> wakeupEn = value
            0x0C -> latchP0 = value
            0x10 -> latchP1 = value
            0x14 -> latchP2 = value
        }
    }

    fun declencherReveilBroche() {
        status = status or FLAG_WAKEUP_PIN or FLAG_WAKEUP_INT
        deepSleepActive = false
    }

    fun declencherReveilRtc() {
        status = status or FLAG_RTC or FLAG_WAKEUP_INT
        deepSleepActive = false
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(ctrl)
        out.writeInt(status)
        out.writeInt(wakeupEn)
        out.writeInt(latchP0)
        out.writeInt(latchP1)
        out.writeInt(latchP2)
        out.writeBoolean(deepSleepActive)
    }

    fun readState(inp: DataInputStream) {
        ctrl = inp.readInt()
        status = inp.readInt()
        wakeupEn = inp.readInt()
        latchP0 = inp.readInt()
        latchP1 = inp.readInt()
        latchP2 = inp.readInt()
        deepSleepActive = inp.readBoolean()
    }

    companion object {
        const val FLAG_RTC: Int = 1 shl 4
        const val FLAG_WAKEUP_PIN: Int = 1 shl 6
        const val FLAG_WAKEUP_INT: Int = 1 shl 7

        fun handles(offset: Int): Boolean =
            offset == 0x00 || offset == 0x04 || offset == 0x08 ||
                offset == 0x0C || offset == 0x10 || offset == 0x14
    }
}

data class FlashTransfer(
    val flashOffset: Int,
    val memAddr: Int,
    val len: Int,
    val versMemoire: Boolean
)

data class FlashErase(
    val offset: Int,
    val len: Int
)

/** SPI NOR Flash Controller at 0x4002_2000 (`capybara/src/emulator/peripherals/flashctl.rs`). */
class FlashController {
    var ctrl: Int = 0
    var command: Int = 0
    var index: Int = 0
    var reponse: Int = MX25L12835F_REMS
    var registre: Int = REGISTRE_AU_REPOS
    var valeurAEcrire: Int = 0
    var dmaMemAddr: Int = 0
    var dmaLen: Int = 0
    var dmaFlashAddr: Int = 0
    var dmaCtrl: Int = 0
    var addrh: Int = 0
    var addrl: Int = 0
    var effacement: FlashErase? = null

    fun readReg(offset: Int): Int {
        return when (offset) {
            CTRL -> ctrl
            COMMAND -> 0
            ADDRH -> addrh
            ADDRL -> addrl
            INDEX -> index
            DATA -> registre
            ID_JEDEC -> reponse
            ID_ETENDU -> 0
            DMA_MEM -> dmaMemAddr
            DMA_LEN -> dmaLen
            DMA_CTRL -> dmaCtrl and DMA_START.inv()
            DMA_FLASH -> dmaFlashAddr
            else -> 0
        }
    }

    fun writeReg(offset: Int, value: Int): FlashTransfer? {
        when (offset) {
            CTRL -> ctrl = value
            COMMAND -> {
                command = value
                if ((value and CMD_ECRIRE_REGISTRE) != 0) {
                    registre = valeurAEcrire
                }
                val adresse = ((((addrh and 0x7F) shl 16) or (addrl and 0xFFFF)) shl 1) and 0x00FF_FFFF
                when {
                    (value and CMD_EFFACER_SECTEUR) != 0 ->
                        effacement = FlashErase(adresse and 0xFFF.inv(), 4096)
                    (value and CMD_EFFACER_BLOC) != 0 ->
                        effacement = FlashErase(adresse and 0xFFFF.inv(), 65536)
                    (value and CMD_EFFACER_PUCE) != 0 ->
                        effacement = FlashErase(0, 16 * 1024 * 1024)
                }
            }
            ADDRH -> addrh = value
            ADDRL -> addrl = value
            INDEX -> {
                index = value
                valeurAEcrire = value
            }
            DMA_MEM -> dmaMemAddr = value
            DMA_LEN -> dmaLen = value
            DMA_FLASH -> dmaFlashAddr = value
            DMA_CTRL -> {
                dmaCtrl = value
                if ((value and DMA_START) != 0) {
                    return FlashTransfer(
                        flashOffset = dmaFlashAddr and 0x00FF_FFFF,
                        memAddr = dmaMemAddr,
                        len = dmaLen,
                        versMemoire = (value and DMA_VERS_MEMOIRE) != 0
                    )
                }
            }
        }
        return null
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(ctrl)
        out.writeInt(command)
        out.writeInt(index)
        out.writeInt(reponse)
        out.writeInt(registre)
        out.writeInt(valeurAEcrire)
        out.writeInt(dmaMemAddr)
        out.writeInt(dmaLen)
        out.writeInt(dmaFlashAddr)
        out.writeInt(dmaCtrl)
        out.writeInt(addrh)
        out.writeInt(addrl)
    }

    fun readState(inp: DataInputStream) {
        ctrl = inp.readInt()
        command = inp.readInt()
        index = inp.readInt()
        reponse = inp.readInt()
        registre = inp.readInt()
        valeurAEcrire = inp.readInt()
        dmaMemAddr = inp.readInt()
        dmaLen = inp.readInt()
        dmaFlashAddr = inp.readInt()
        dmaCtrl = inp.readInt()
        addrh = inp.readInt()
        addrl = inp.readInt()
        effacement = null
    }

    companion object {
        const val CTRL: Int = 0x000
        const val COMMAND: Int = 0x004
        const val ADDRH: Int = 0x008
        const val ADDRL: Int = 0x00C
        const val INDEX: Int = 0x010
        const val DATA: Int = 0x014
        const val ID_JEDEC: Int = 0x018
        const val ID_ETENDU: Int = 0x01C
        const val DMA_MEM: Int = 0x100
        const val DMA_LEN: Int = 0x104
        const val DMA_CTRL: Int = 0x108
        const val DMA_FLASH: Int = 0x10C
        const val DMA_START: Int = 0x1
        const val DMA_VERS_MEMOIRE: Int = 0x2
        const val MX25L12835F_REMS: Int = 0x0000_C217
        const val CMD_ECRIRE_REGISTRE: Int = 1 shl 11
        const val CMD_EFFACER_PUCE: Int = 1 shl 8
        const val CMD_EFFACER_BLOC: Int = 1 shl 9
        const val CMD_EFFACER_SECTEUR: Int = 1 shl 10
        const val REGISTRE_AU_REPOS: Int = 0x40
    }
}

/** SPI0 Controller state (`capybara/src/emulator/peripherals/spi.rs`). */
class SpiController {
    var ctrl: Int = 0
    var clkdiv: Int = 2
    var stat: Int = 0x05
    var ie: Int = 0
    var ris: Int = 0
    var totalOctetsEmis: Long = 0L

    fun writeState(out: DataOutputStream) {
        out.writeInt(ctrl); out.writeInt(clkdiv); out.writeInt(stat)
        out.writeInt(ie); out.writeInt(ris); out.writeLong(totalOctetsEmis)
    }

    fun readState(inp: DataInputStream) {
        ctrl = inp.readInt(); clkdiv = inp.readInt(); stat = inp.readInt()
        ie = inp.readInt(); ris = inp.readInt(); totalOctetsEmis = inp.readLong()
    }
}

class DmaChannel {
    var ctrl: Int = 0
    var config: Int = 0
    var source: Int = 0
    var destination: Int = 0
    var reserve: Int = 0
    var compte: Int = 0
}

data class DmaTransfer(
    val canal: Int,
    val source: Int,
    val destination: Int,
    val unites: Int
)

/** 2-channel DMA controller at 0x4000_F000 (`capybara/src/emulator/peripherals/dma.rs`). */
class DmaController {
    val canaux = Array(NB_CANAUX) { DmaChannel() }
    var status: Int = 0
    var commande: Int = 0
    var irqALever: Boolean = false

    fun readReg(offset: Int): Int {
        when (offset) {
            STATUS -> return status
            COMMANDE -> return commande
            ACQUIT -> return 0
        }
        val idx = channelIndex(offset)
        if (idx < 0) return 0
        val reg = (offset - CANAL0) % PAS_CANAL
        val c = canaux[idx]
        return when (reg) {
            CTRL -> c.ctrl and DEPART.inv()
            CONFIG -> c.config
            SOURCE -> c.source
            DESTINATION -> c.destination
            RESERVE -> c.reserve
            COMPTE -> c.compte
            else -> 0
        }
    }

    fun writeReg(offset: Int, value: Int): DmaTransfer? {
        when (offset) {
            STATUS -> return null
            ACQUIT -> {
                status = status and value.inv()
                return null
            }
            COMMANDE -> {
                commande = value
                return null
            }
        }
        val idx = channelIndex(offset)
        if (idx < 0) return null
        val reg = (offset - CANAL0) % PAS_CANAL
        val c = canaux[idx]
        when (reg) {
            CTRL -> {
                c.ctrl = value
                if ((value and DEPART) != 0) {
                    status = status or (1 shl idx)
                    return DmaTransfer(
                        canal = idx,
                        source = c.source,
                        destination = c.destination,
                        unites = c.compte and MASQUE_COMPTE
                    )
                }
            }
            CONFIG -> c.config = value
            SOURCE -> c.source = value
            DESTINATION -> c.destination = value
            RESERVE -> c.reserve = value
            COMPTE -> c.compte = value
        }
        return null
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(status)
        out.writeInt(commande)
        out.writeBoolean(irqALever)
        for (c in canaux) {
            out.writeInt(c.ctrl); out.writeInt(c.config); out.writeInt(c.source)
            out.writeInt(c.destination); out.writeInt(c.reserve); out.writeInt(c.compte)
        }
    }

    fun readState(inp: DataInputStream) {
        status = inp.readInt()
        commande = inp.readInt()
        irqALever = inp.readBoolean()
        for (c in canaux) {
            c.ctrl = inp.readInt(); c.config = inp.readInt(); c.source = inp.readInt()
            c.destination = inp.readInt(); c.reserve = inp.readInt(); c.compte = inp.readInt()
        }
    }

    companion object {
        const val NB_CANAUX: Int = 2
        const val CANAL0: Int = 0x100
        const val PAS_CANAL: Int = 0x20
        const val STATUS: Int = 0x00
        const val ACQUIT: Int = 0x08
        const val COMMANDE: Int = 0x10
        const val CTRL: Int = 0x00
        const val CONFIG: Int = 0x04
        const val SOURCE: Int = 0x08
        const val DESTINATION: Int = 0x0C
        const val RESERVE: Int = 0x10
        const val COMPTE: Int = 0x14
        const val DEPART: Int = 0x1
        const val MASQUE_COMPTE: Int = 0x003F_FFFF
        const val LARGEUR_UNITE: Int = 2
        const val IRQ: Int = 58

        private fun channelIndex(offset: Int): Int {
            if (offset < CANAL0) return -1
            val idx = (offset - CANAL0) / PAS_CANAL
            return if (idx in 0 until NB_CANAUX) idx else -1
        }

        fun handles(offset: Int): Boolean {
            if (offset == STATUS || offset == ACQUIT || offset == COMMANDE) return true
            val idx = channelIndex(offset)
            return idx >= 0 && ((offset - CANAL0) % PAS_CANAL) <= COMPTE
        }
    }
}

data class ChecksumGeneralise(
    val largeur: Int,
    val initUns: Boolean,
    val xorUns: Boolean,
    val additionneur: Boolean,
    val polynome32: Int
)

data class ChecksumCalc(
    val source: Int,
    val length: Int,
    val polynome: Int,
    val generalise: ChecksumGeneralise?
)

/** Hardware CRC / checksum accelerator at 0x4003_8000 (`capybara/src/emulator/peripherals/crc.rs`). */
class ChecksumUnit {
    var ctrl: Int = 0
    var source: Int = 0
    var length: Int = 0
    var config: Int = 0
    var polynome: Int = POLY_ARC_REFLECHI
    var resultat: Int = 0
    var modeA: Int = 0
    var modeB: Int = 0
    var calculs: Long = 0L

    fun readReg(offset: Int): Int {
        return when (offset) {
            CTRL -> ctrl
            SOURCE -> source
            LENGTH -> length
            MODE_A -> modeA
            MODE_B -> modeB
            CONFIG -> config
            POLY -> polynome
            RESULT -> resultat
            else -> 0
        }
    }

    fun writeReg(offset: Int, value: Int): ChecksumCalc? {
        when (offset) {
            SOURCE -> source = value
            LENGTH -> length = value
            MODE_A -> modeA = value
            MODE_B -> modeB = value
            CONFIG -> config = value
            POLY -> polynome = value
            CTRL -> {
                val avant = ctrl
                ctrl = (value and CTRL_OK.inv()) or (avant and CTRL_OK)
                if ((value and CTRL_START) != 0 && (avant and CTRL_START) == 0) {
                    ctrl = ctrl and CTRL_OK.inv()
                    if (length != 0) {
                        calculs++
                        val ordre = (config ushr 4) and 0x1F
                        val g = ChecksumGeneralise(
                            largeur = ordre + 1,
                            initUns = (config and 1) != 0,
                            xorUns = (config and 2) != 0,
                            additionneur = (value and CTRL_MODE) != 0,
                            polynome32 = polynome
                        )
                        ctrl = ctrl or CTRL_OK
                        return ChecksumCalc(source, length, polynome and 0xFFFF, g)
                    }
                    ctrl = ctrl or CTRL_OK
                }
            }
        }
        return null
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(ctrl); out.writeInt(source); out.writeInt(length)
        out.writeInt(config); out.writeInt(polynome); out.writeInt(resultat)
        out.writeInt(modeA); out.writeInt(modeB); out.writeLong(calculs)
    }

    fun readState(inp: DataInputStream) {
        ctrl = inp.readInt(); source = inp.readInt(); length = inp.readInt()
        config = inp.readInt(); polynome = inp.readInt(); resultat = inp.readInt()
        modeA = inp.readInt(); modeB = inp.readInt(); calculs = inp.readLong()
    }

    companion object {
        const val CTRL: Int = 0x00
        const val SOURCE: Int = 0x04
        const val LENGTH: Int = 0x08
        const val MODE_A: Int = 0x0C
        const val MODE_B: Int = 0x10
        const val CONFIG: Int = 0x14
        const val POLY: Int = 0x18
        const val RESULT: Int = 0x1C
        const val CTRL_MODE: Int = 0x01
        const val CTRL_START: Int = 0x10
        const val CTRL_OK: Int = 1 shl 9
        const val POLY_ARC_REFLECHI: Int = 0xA001
    }
}

class CryptoAesOp(
    val source: Int,
    val destination: Int,
    val longueur: Int,
    val cle: IntArray
) {
    fun cleOctets(): ByteArray {
        val octets = ByteArray(32)
        for (i in 0 until 8) {
            SonixLoadTable.wr32Le(octets, i * 4, cle[i])
        }
        octets.reverse()
        return octets
    }

    fun taille(): Int {
        val l = (longueur.toLong() and 0xFFFF_FFFFL) + 16L
        return minOf(l, Int.MAX_VALUE.toLong()).toInt() and -16
    }
}

/** Hardware AES engine at 0x4002_9000 (`capybara/src/emulator/peripherals/crypto.rs`). */
class CryptoController {
    var ctrl: Int = 0
    var status: Int = 0
    var source: Int = 0
    var destination: Int = 0
    var longueur: Int = 0
    val cle = IntArray(8)
    var blocs: Long = 0L

    fun readReg(offset: Int): Int {
        return when (offset) {
            CTRL -> ctrl and CTRL_DEPART.inv()
            STATUS -> status
            SOURCE -> source
            DESTINATION -> destination
            LONGUEUR -> longueur
            else -> {
                val ki = CLE_OFFSETS.indexOf(offset)
                if (ki >= 0) cle[ki]
                else {
                    val ri = RECOPIE_OFFSETS.indexOf(offset)
                    if (ri >= 0) cle[ri] else 0
                }
            }
        }
    }

    fun writeReg(offset: Int, value: Int): CryptoAesOp? {
        when (offset) {
            CTRL -> {
                ctrl = value
                if ((value and CTRL_DEPART) != 0) {
                    status = CTRL_DEPART
                    return CryptoAesOp(source, destination, longueur, cle.copyOf())
                }
            }
            SOURCE -> source = value
            DESTINATION -> destination = value
            LONGUEUR -> longueur = value
            else -> {
                val ki = CLE_OFFSETS.indexOf(offset)
                if (ki >= 0) cle[ki] = value
            }
        }
        return null
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(ctrl); out.writeInt(status); out.writeInt(source)
        out.writeInt(destination); out.writeInt(longueur)
        for (i in 0 until 8) out.writeInt(cle[i])
        out.writeLong(blocs)
    }

    fun readState(inp: DataInputStream) {
        ctrl = inp.readInt(); status = inp.readInt(); source = inp.readInt()
        destination = inp.readInt(); longueur = inp.readInt()
        for (i in 0 until 8) cle[i] = inp.readInt()
        blocs = inp.readLong()
    }

    companion object {
        const val CTRL: Int = 0x00
        const val STATUS: Int = 0x04
        const val SOURCE: Int = 0x10
        const val DESTINATION: Int = 0x14
        const val LONGUEUR: Int = 0x18
        const val CTRL_DEPART: Int = 1
        private val CLE_OFFSETS = intArrayOf(0x1C, 0x20, 0x24, 0x28, 0x40, 0x44, 0x80, 0x84)
        private val RECOPIE_OFFSETS = intArrayOf(0x2C, 0x30, 0x34, 0x38, 0x88, 0x8C, 0x90, 0x94)

        fun transformerBloc(aes: CapybaraAes, entree: ByteArray): ByteArray {
            val bloc = entree.copyOf(16)
            bloc.reverse()
            val sortie = aes.encryptBlock(bloc)
            sortie.reverse()
            return sortie
        }
    }
}

/** XIP cached window controller at 0x4002_F000 (`capybara/src/emulator/peripherals/xip.rs`). */
class XipController {
    var ctrl: Int = 0
    var base: Int = DEFAULT_BASE

    fun flashOffset(windowOffset: Int): Int = (base and 0x00FF_FFFF) + windowOffset
    fun isEnabled(): Boolean = ctrl != 0

    fun readReg(offset: Int): Int = when (offset) {
        CTRL -> ctrl
        BASE -> base
        else -> 0
    }

    fun writeReg(offset: Int, value: Int) {
        when (offset) {
            CTRL -> ctrl = value
            BASE -> base = value
        }
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(ctrl); out.writeInt(base)
    }

    fun readState(inp: DataInputStream) {
        ctrl = inp.readInt(); base = inp.readInt()
    }

    companion object {
        const val CTRL: Int = 0x00
        const val BASE: Int = 0x04
        const val DEFAULT_BASE: Int = 0x6000_0000
    }
}

/** SAR ADC at 0x4000_A000 (`capybara/src/emulator/peripherals/adc.rs`). */
class SarAdc {
    var channel: Int = 0
    var converted: Boolean = false
    var valeur: Int = PILE_PLEINE

    fun readReg(offset: Int): Int = when (offset) {
        CHANNEL -> channel
        STATUS -> if (converted) (STATUS_DONE or (valeur and 0x0FFF)) else 0
        else -> 0
    }

    fun writeReg(offset: Int, value: Int) {
        if (offset == CHANNEL) {
            channel = value
            converted = true
        }
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(channel); out.writeBoolean(converted); out.writeInt(valeur)
    }

    fun readState(inp: DataInputStream) {
        channel = inp.readInt(); converted = inp.readBoolean(); valeur = inp.readInt()
    }

    companion object {
        const val CHANNEL: Int = 0x00
        const val STATUS: Int = 0x14
        const val STATUS_DONE: Int = 1 shl 6
        const val PILE_PLEINE: Int = 0x0C00

        fun handles(offset: Int): Boolean = offset == CHANNEL || offset == STATUS
    }
}

/** Battery voltage ADC at 0x4003_A000, IRQ 9 (`capybara/src/emulator/peripherals/adc_pile.rs`). */
class AdcPile {
    var ctrl: Int = 0
    var commande: Int = 0
    var echantillon: Int = PILE_PLEINE
    var irqALever: Boolean = false
    var enMarche: Boolean = false
    var cycles: Long = 0L

    fun readReg(offset: Int): Int = when (offset) {
        CTRL -> ctrl
        COMMANDE -> commande and DEPART.inv()
        RESULTAT -> (echantillon and 0x3FF) shl DECALAGE_RESULTAT
        else -> 0
    }

    fun tick(elapsedCycles: Int): Boolean {
        if (!enMarche) return false
        cycles += elapsedCycles.toLong()
        if (cycles < DUREE_CONVERSION) return false
        cycles -= DUREE_CONVERSION
        return true
    }

    fun writeReg(offset: Int, value: Int) {
        when (offset) {
            CTRL -> ctrl = value
            COMMANDE -> {
                commande = value
                if ((value and DEPART) != 0) {
                    enMarche = true
                    cycles = 0L
                    irqALever = true
                }
            }
        }
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(ctrl); out.writeInt(commande); out.writeInt(echantillon)
        out.writeBoolean(irqALever); out.writeBoolean(enMarche); out.writeLong(cycles)
    }

    fun readState(inp: DataInputStream) {
        ctrl = inp.readInt(); commande = inp.readInt(); echantillon = inp.readInt()
        irqALever = inp.readBoolean(); enMarche = inp.readBoolean(); cycles = inp.readLong()
    }

    companion object {
        const val CTRL: Int = 0x00
        const val COMMANDE: Int = 0x04
        const val RESULTAT: Int = 0x08
        const val DEPART: Int = 0x1
        const val DECALAGE_RESULTAT: Int = 6
        const val IRQ: Int = 9
        const val DUREE_CONVERSION: Long = 20_000L
        const val PILE_PLEINE: Int = 0x03FF

        fun handles(offset: Int): Boolean = offset == CTRL || offset == COMMANDE || offset == RESULTAT
    }
}

/** Fuse registers at 0x4500_0030..0x4500_003F (`capybara/src/emulator/peripherals/fuses.rs`). */
class FuseRegisters {
    var deviceKey: Int? = null
    var feuse0: Int = 0
    var feuse1: Int = 0

    fun readReg(offset: Int): Int = when (offset) {
        0x30 -> feuse0
        0x34 -> feuse1
        0x38 -> (deviceKey ?: 0) and 0xFFFF_0000.toInt()
        0x3C -> deviceKey ?: 0
        else -> 0
    }

    fun writeReg(offset: Int, value: Int) {
        // Fuses are read-only OTP
    }

    fun writeState(out: DataOutputStream) {
        out.writeBoolean(deviceKey != null)
        out.writeInt(deviceKey ?: 0)
        out.writeInt(feuse0)
        out.writeInt(feuse1)
    }

    fun readState(inp: DataInputStream) {
        val hasKey = inp.readBoolean()
        val k = inp.readInt()
        deviceKey = if (hasKey) k else null
        feuse0 = inp.readInt()
        feuse1 = inp.readInt()
    }
}

/** SYSCTRL0 at 0x4000_4000 (`capybara/src/emulator/peripherals/sys.rs`). */
class SysRegisters {
    var oscCtrl: Int = 0
    var pinctrl: Int = 0
    var clkCtrl: Int = 1

    fun readReg(offset: Int): Int = when (offset) {
        0x00 -> oscCtrl
        0x20 -> pinctrl
        0x24 -> clkCtrl
        else -> 0
    }

    fun writeReg(offset: Int, value: Int): Boolean {
        var romHiddenChanged = false
        when (offset) {
            0x00 -> {
                if ((value and 0x08) != 0 && (oscCtrl and 0x08) == 0) {
                    romHiddenChanged = true
                }
                oscCtrl = oscCtrl or (value and 0x08)
            }
            0x20 -> pinctrl = value
            0x24 -> clkCtrl = value
        }
        return romHiddenChanged
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(oscCtrl); out.writeInt(pinctrl); out.writeInt(clkCtrl)
    }

    fun readState(inp: DataInputStream) {
        oscCtrl = inp.readInt(); pinctrl = inp.readInt(); clkCtrl = inp.readInt()
    }
}

/** Optional periodic system tick IRQ (`capybara/src/emulator/peripherals/tic.rs`). */
class TicSysteme {
    var irq: Int = 0
    var periode: Long = 0L
    var cycles: Long = 0L

    fun tick(elapsedCycles: Int): Int {
        if (periode <= 0L) return -1
        cycles += elapsedCycles.toLong()
        if (cycles < periode) return -1
        cycles -= periode
        return irq
    }

    fun writeState(out: DataOutputStream) {
        out.writeInt(irq); out.writeLong(periode); out.writeLong(cycles)
    }

    fun readState(inp: DataInputStream) {
        irq = inp.readInt(); periode = inp.readLong(); cycles = inp.readLong()
    }
}

/** USB controller state (`capybara/src/emulator/peripherals/usb.rs`). */
class UsbController {
    var ctrl: Int = 0
    var intEn: Int = 0
    var intStat: Int = 0
    var devAddr: Int = 0
    var ep0Csr: Int = 0
    var ep1Csr: Int = 0
    var estConnecte: Boolean = false

    fun writeState(out: DataOutputStream) {
        out.writeInt(ctrl); out.writeInt(intEn); out.writeInt(intStat)
        out.writeInt(devAddr); out.writeInt(ep0Csr); out.writeInt(ep1Csr)
        out.writeBoolean(estConnecte)
    }

    fun readState(inp: DataInputStream) {
        ctrl = inp.readInt(); intEn = inp.readInt(); intStat = inp.readInt()
        devAddr = inp.readInt(); ep0Csr = inp.readInt(); ep1Csr = inp.readInt()
        estConnecte = inp.readBoolean()
    }
}

/**
 * UART1 serial controller at 0x4000_B000 (IRQ 37) with 16-byte hardware FIFOs and virtual
 * peer-to-peer line buffers (`capybara/src/emulator/peripherals/uart.rs`).
 */
class UartController {
    var dll: Int = 26
    var dlm: Int = 0
    var ier: Int = 0
    var fcr: Int = 0x01
    var lcr: Int = 0x03
    var scr: Int = 0
    var abctrl: Int = 0
    var fdr: Int = 0x100
    var ctrl: Int = 0xC1
    var hden: Int = 0

    private val txFifo = ArrayDeque<Byte>(UART_FIFO_DEPTH)
    private val txOut = ArrayDeque<Byte>()
    private val rxFifo = ArrayDeque<Byte>(UART_FIFO_DEPTH)
    private val rxIn = ArrayDeque<Byte>()

    var irqPending: Boolean = false
    var txPerdus: Long = 0L
    var rxJetes: Long = 0L
    private var txPhase: Long = 0L
    private var rxPhase: Long = 0L

    fun lsr(): Int {
        val rxEmpty = rxFifo.isEmpty()
        val rxFull = rxFifo.size >= UART_FIFO_DEPTH
        val txArrete = (ctrl and 0x81) != 0x81
        val txEmpty = txArrete || txFifo.isEmpty()
        val txFull = !txArrete && txFifo.size >= UART_FIFO_DEPTH

        var v = 0
        if (!rxEmpty) v = v or (1 shl 0) // RDR
        if (!txFull) v = v or (1 shl 5) // THRE
        if (txEmpty) {
            v = v or (1 shl 6) // TEMT
            v = v or (1 shl 9) // TX_EMPTY
        }
        if (txFull) v = v or (1 shl 10) // TX_FULL
        if (rxEmpty) v = v or (1 shl 11) // RX_EMPTY
        if (rxFull) v = v or (1 shl 12) // RX_FULL
        return v
    }

    fun readReg(offset: Int): Int {
        val dlab = (lcr and 0x80) != 0
        return when (offset) {
            0x00 -> if (dlab) {
                dll and 0xFF
            } else {
                val b = if (rxFifo.isNotEmpty()) (rxFifo.removeFirst().toInt() and 0xFF) else 0
                evaluerIrq()
                b
            }
            0x04 -> if (dlab) (dlm and 0xFF) else ier
            0x08 -> iir()
            0x0C -> lcr
            0x14 -> lsr()
            0x1C -> scr
            0x20 -> abctrl
            0x28 -> fdr
            0x30 -> ctrl
            0x34 -> hden
            else -> 0
        }
    }

    fun writeReg(offset: Int, value: Int) {
        val dlab = (lcr and 0x80) != 0
        when (offset) {
            0x00 -> if (dlab) {
                dll = value and 0xFF
                reinitialiserCadence()
            } else {
                ecrireOctet(value and 0xFF)
            }
            0x04 -> if (dlab) {
                dlm = value and 0xFF
                reinitialiserCadence()
            } else {
                ier = value and 0x317
            }
            0x08 -> {
                if ((value and 0x02) != 0) {
                    rxJetes += rxFifo.size.toLong()
                    rxFifo.clear()
                    rxPhase = 0L
                }
                if ((value and 0x04) != 0) {
                    txFifo.clear()
                    txPhase = 0L
                }
                fcr = value and 0x06.inv()
            }
            0x0C -> {
                lcr = value and 0xFF
                reinitialiserCadence()
            }
            0x1C -> scr = value
            0x20 -> abctrl = value and 0x07
            0x28 -> {
                fdr = value and 0x1FF
                reinitialiserCadence()
            }
            0x30 -> ctrl = value and 0xC1
            0x34 -> hden = value and 0x01
        }
        evaluerIrq()
    }

    private fun ecrireOctet(octet: Int) {
        if (txFifo.size < UART_FIFO_DEPTH) {
            txFifo.addLast(octet.toByte())
        } else {
            txPerdus++
        }
    }

    /** Inject incoming peer/host UART bytes into the RX line buffer. */
    fun injectRxBytes(bytes: ByteArray) {
        for (b in bytes) {
            rxIn.addLast(b)
        }
    }

    /** Drain outgoing bytes transmitted over the UART line to send to a linked peer. */
    fun drainHost(): ByteArray {
        if (txOut.isEmpty()) return ByteArray(0)
        val out = ByteArray(txOut.size)
        var i = 0
        while (txOut.isNotEmpty()) {
            out[i++] = txOut.removeFirst()
        }
        return out
    }

    fun hasTxOut(): Boolean = txOut.isNotEmpty()

    fun tick(cycles: Int, sysClock: Int) {
        val baud = baudRate(sysClock)
        if (baud <= 0L || sysClock <= 0) {
            evaluerIrq()
            return
        }
        val seuil = sysClock.toLong() * bitsParOctet().toLong()
        val credit = cycles.toLong() * baud

        val txActif = (ctrl and 0x81) == 0x81
        if (txFifo.isEmpty() || !txActif) {
            txPhase = 0L
        } else {
            txPhase += credit
            while (txPhase >= seuil) {
                if (txFifo.isEmpty()) {
                    txPhase = 0L
                    break
                }
                val b = txFifo.removeFirst()
                txOut.addLast(b)
                if (txOut.size > MAX_LINE_QUEUE) {
                    txOut.removeFirst()
                }
                txPhase -= seuil
            }
        }

        val rxActif = (ctrl and 0x41) == 0x41
        if (rxIn.isEmpty() || !rxActif) {
            rxPhase = 0L
        } else {
            while (rxFifo.size < UART_FIFO_DEPTH && rxIn.isNotEmpty()) {
                rxFifo.addLast(rxIn.removeFirst())
            }
            rxPhase = 0L
        }

        evaluerIrq()
    }

    fun reinitialiser() {
        txFifo.clear()
        rxFifo.clear()
        txPhase = 0L
        rxPhase = 0L
        evaluerIrq()
    }

    fun viderLaLigne() {
        txOut.clear()
        rxIn.clear()
        rxFifo.clear()
        txPhase = 0L
        rxPhase = 0L
        evaluerIrq()
    }

    fun iir(): Int {
        var v = etatFilesIir()
        v = when {
            (ier and 0x04) != 0 && (lsr() and 0x9E) != 0 -> v or 0x06 // RLS
            rdaActive() -> v or 0x04 // RDA
            (ier and 0x10) != 0 && txFifo.isEmpty() -> v or 0x0E // TEMT
            (ier and 0x02) != 0 && txFifo.size < UART_FIFO_DEPTH -> v or 0x02 // THRE
            else -> v or 0x01
        }
        return v
    }

    private fun etatFilesIir(): Int {
        var v = if ((fcr and 0x01) != 0) 0xC0 else 0
        if (txFifo.isEmpty()) v = v or (1 shl 11)
        if (txFifo.size >= UART_FIFO_DEPTH) v = v or (1 shl 12)
        if (rxFifo.isEmpty()) v = v or (1 shl 13)
        if (rxFifo.size >= UART_FIFO_DEPTH) v = v or (1 shl 14)
        return v
    }

    private fun rdaActive(): Boolean {
        if ((ier and 0x01) == 0) return false
        val seuil = when ((fcr ushr 6) and 0x03) {
            0 -> 1
            1 -> 4
            2 -> 8
            else -> 14
        }
        return rxFifo.size >= seuil
    }

    private fun evaluerIrq() {
        val rls = (ier and 0x04) != 0 && (lsr() and 0x9E) != 0
        val thre = (ier and 0x02) != 0 && txFifo.size < UART_FIFO_DEPTH
        val temt = (ier and 0x10) != 0 && txFifo.isEmpty()
        irqPending = rls || rdaActive() || thre || temt
    }

    private fun reinitialiserCadence() {
        txPhase = 0L
        rxPhase = 0L
    }

    private fun bitsParOctet(): Int {
        val donnees = 5 + (lcr and 0x03)
        val parite = (lcr ushr 3) and 1
        val arret = if ((lcr and 0x04) != 0) 2 else 1
        return 1 + donnees + parite + arret
    }

    fun baudRate(sysClock: Int): Long {
        val divisor = (((dlm and 0xFF) shl 8) or (dll and 0xFF)).toLong()
        if (divisor == 0L) return 0L
        val oversampling = if ((fdr and 0x100) != 0) 8L else 16L
        val div = (fdr and 0x0F).toLong()
        val mul = ((fdr ushr 4) and 0x0F).toLong()
        return if (mul == 0L) {
            sysClock.toLong() / (oversampling * divisor)
        } else {
            (sysClock.toLong() * mul) / (oversampling * divisor * (mul + div))
        }
    }

    fun writeState(out: DataOutputStream) {
        out.writeByte(dll); out.writeByte(dlm)
        out.writeInt(ier); out.writeInt(fcr); out.writeInt(lcr); out.writeInt(scr)
        out.writeInt(abctrl); out.writeInt(fdr); out.writeInt(ctrl); out.writeInt(hden)
        out.writeBoolean(irqPending); out.writeLong(txPerdus); out.writeLong(rxJetes)
        out.writeLong(txPhase); out.writeLong(rxPhase)
        writeByteDeque(out, txFifo)
        writeByteDeque(out, rxFifo)
    }

    fun readState(inp: DataInputStream) {
        dll = inp.readUnsignedByte(); dlm = inp.readUnsignedByte()
        ier = inp.readInt(); fcr = inp.readInt(); lcr = inp.readInt(); scr = inp.readInt()
        abctrl = inp.readInt(); fdr = inp.readInt(); ctrl = inp.readInt(); hden = inp.readInt()
        irqPending = inp.readBoolean(); txPerdus = inp.readLong(); rxJetes = inp.readLong()
        txPhase = inp.readLong(); rxPhase = inp.readLong()
        readByteDeque(inp, txFifo)
        readByteDeque(inp, rxFifo)
        txOut.clear()
        rxIn.clear()
    }

    private fun writeByteDeque(out: DataOutputStream, q: ArrayDeque<Byte>) {
        out.writeInt(q.size)
        for (b in q) out.writeByte(b.toInt())
    }

    private fun readByteDeque(inp: DataInputStream, q: ArrayDeque<Byte>) {
        q.clear()
        val n = inp.readInt()
        for (i in 0 until n) q.addLast(inp.readByte())
    }

    companion object {
        const val UART_FIFO_DEPTH: Int = 16
        private const val MAX_LINE_QUEUE: Int = 16 * 1024

        fun handles(offset: Int): Boolean =
            offset == 0x00 || offset == 0x04 || offset == 0x08 || offset == 0x0C ||
                offset == 0x14 || offset == 0x1C || offset == 0x20 || offset == 0x28 ||
                offset == 0x30 || offset == 0x34
    }
}

/** Container holding all Sonix SNC73410 peripherals matching `capybara/src/emulator/peripherals/mod.rs`. */
class Peripherals {
    val sys = SysRegisters()
    val fuses = FuseRegisters()
    val snsys = SnSysRegisters()
    val display = DisplayController()
    val gpio = GpioController()
    val uart = UartController()
    val timers = Timers()
    val xip = XipController()
    val adc = arrayOf(SarAdc(), SarAdc())
    val flashctl = FlashController()
    val crc = ChecksumUnit()
    val crypto = CryptoController()
    val adcPile = AdcPile()
    val tic = TicSysteme()
    val dma = DmaController()
    val port0 = GpioPort()
    val port1 = GpioPort.port1()
    val port2 = GpioPort()
    val spi0 = SpiController()
    val pmu = PmuController()
    val usb = UsbController()

    fun writeState(out: DataOutputStream) {
        sys.writeState(out)
        fuses.writeState(out)
        snsys.writeState(out)
        display.writeState(out)
        gpio.writeState(out)
        uart.writeState(out)
        timers.writeState(out)
        xip.writeState(out)
        adc[0].writeState(out)
        adc[1].writeState(out)
        flashctl.writeState(out)
        crc.writeState(out)
        crypto.writeState(out)
        adcPile.writeState(out)
        tic.writeState(out)
        dma.writeState(out)
        port0.writeState(out)
        port1.writeState(out)
        port2.writeState(out)
        spi0.writeState(out)
        pmu.writeState(out)
        usb.writeState(out)
    }

    fun readState(inp: DataInputStream) {
        sys.readState(inp)
        fuses.readState(inp)
        snsys.readState(inp)
        display.readState(inp)
        gpio.readState(inp)
        uart.readState(inp)
        timers.readState(inp)
        xip.readState(inp)
        adc[0].readState(inp)
        adc[1].readState(inp)
        flashctl.readState(inp)
        crc.readState(inp)
        crypto.readState(inp)
        adcPile.readState(inp)
        tic.readState(inp)
        dma.readState(inp)
        port0.readState(inp)
        port1.readState(inp)
        port2.readState(inp)
        spi0.readState(inp)
        pmu.readState(inp)
        usb.readState(inp)
    }
}

package com.brickemupy.android.cores.s1c33

/**
 * S1C33 memory bus & AMD/JEDEC NOR flash controller (KH29LV320DT / MX29LV640 class),
 * faithfully ported from `tamaemu/mem.c`.
 *
 * Uses `val off = addr - base; off >= 0 && off < size` which is mathematically identical to
 * C's unsigned `(uint32_t)(addr - base) < size` for all region sizes in `1..0x7FFFFFFF`.
 */
class S1C33Mem(
    private val s: S1C33State,
    private val periph: S1C33Periph
) {
    companion object {
        private const val FLASH_BUSY_READS = 3
    }

    private val dev = s.dev
    private val romBase = dev.romBase
    private val romSize = dev.romSize
    private val romMask = romSize - 1
    private val a0ramBase = dev.a0ramBase
    private val a0ramSize = dev.a0ramSize
    private val ioBase = dev.ioBase
    private val ioSize = dev.ioSize
    private val ivramBase = dev.ivramBase
    private val ivramSize = dev.ivramSize
    private val dstramBase = dev.dstramBase
    private val dstramSize = dev.dstramSize
    private val lcdCmdAddr = dev.lcdCmdAddr
    private val lcdDataAddr = dev.lcdDataAddr
    private val irModeFlag = dev.irModeFlag

    private val rom = s.rom
    private val a0ram = s.a0ram
    private val ivram = s.ivram
    private val dstram = s.dstram
    private val lcd = s.lcd

    // ---- AMD/JEDEC NOR Flash State Machine ----

    private fun flashEraseSector(off: Int) {
        val base: Int
        val size: Int
        if (dev.flashTopBoot) {
            if (off >= romSize - 0x10000) {
                base = off and 0x1FFF.inv()
                size = 0x2000
            } else {
                base = off and 0xFFFF.inv()
                size = 0x10000
            }
        } else if (off < 0x10000) {
            base = off and 0x1FFF.inv()
            size = 0x2000
        } else {
            base = off and 0xFFFF.inv()
            size = 0x10000
        }
        val end = (base + size).coerceAtMost(romSize)
        for (i in base until end) rom[i] = 0xFF.toByte()
        s.flashErases++
        s.flashDirty = true
        s.flashBusy = FLASH_BUSY_READS
        s.flashOpData = 0xFFFF
        s.flashToggle = false
    }

    private fun flashStatus(): Int {
        s.flashToggle = !s.flashToggle
        var st = 0
        if (((s.flashOpData ushr 7) and 1) == 0) st = st or 0x80
        if (s.flashToggle) st = st or 0x40
        s.flashBusy--
        if (s.flashBusy <= 0) s.flashBusy = 0
        return st
    }

    private fun flashWrite(a: Int, v: Int, size: Int) {
        val off = a - romBase
        val d = v and 0xFF
        if (s.flashState == 3) {
            var finalVal = 0
            for (i in 0 until size) {
                val idx = (off + i) and romMask
                val nb = (rom[idx].toInt() and 0xFF) and ((v ushr (8 * i)) and 0xFF)
                rom[idx] = nb.toByte()
                finalVal = finalVal or (nb shl (8 * i))
            }
            s.flashPrograms++
            s.flashDirty = true
            s.flashState = 0
            s.flashBusy = FLASH_BUSY_READS
            s.flashOpData = if (size >= 2) (finalVal and 0xFFFF) else (0xFF00 or (finalVal and 0xFF))
            s.flashToggle = false
            return
        }
        if (d == 0xF0) {
            s.flashState = 0
            s.flashAutoselect = false
            return
        }
        when (s.flashState) {
            0 -> if (d == 0xAA) s.flashState = 1
            1 -> s.flashState = if (d == 0x55) 2 else 0
            2 -> when (d) {
                0xA0 -> s.flashState = 3
                0x80 -> s.flashState = 4
                0x90 -> {
                    s.flashAutoselect = true
                    s.flashState = 0
                }
                else -> s.flashState = 0
            }
            4 -> s.flashState = if (d == 0xAA) 5 else 0
            5 -> s.flashState = if (d == 0x55) 6 else 0
            6 -> {
                if (d == 0x30) {
                    flashEraseSector(off)
                } else if (d == 0x10) {
                    rom.fill(0xFF.toByte())
                    s.flashDirty = true
                }
                s.flashState = 0
            }
            else -> s.flashState = 0
        }
    }

    private fun flashRead8(a: Int): Int {
        if (s.flashBusy != 0) return flashStatus() and 0xFF
        if (s.flashAutoselect) {
            val w = (a - romBase) ushr 1
            return if ((w and 0xFF) == 0) {
                if ((a and 1) != 0) 0x00 else 0x01 // mfr 0x0001
            } else {
                if ((a and 1) != 0) 0x22 else 0xF6 // dev 0x22F6 (29LV320DT)
            }
        }
        return rom[a - romBase].toInt() and 0xFF
    }

    // ---- 8 / 16 / 32-bit Reads & Writes ----

    fun read8(a: Int): Int {
        val romOff = a - romBase
        if (romOff >= 0 && romOff < romSize) {
            if (s.flashBusy != 0 || s.flashAutoselect) return flashRead8(a)
            return rom[romOff].toInt() and 0xFF
        }
        val a0Off = a - a0ramBase
        if (a0Off >= 0 && a0Off < a0ramSize) return a0ram[a0Off].toInt() and 0xFF
        val ioOff = a - ioBase
        if (ioOff >= 0 && ioOff < ioSize) {
            s.lastIoRead = a
            return periph.read8(a)
        }
        val ivOff = a - ivramBase
        if (ivOff >= 0 && ivOff < ivramSize) return ivram[ivOff].toInt() and 0xFF
        val dsOff = a - dstramBase
        if (dsOff >= 0 && dsOff < dstramSize) return dstram[dsOff].toInt() and 0xFF
        if (a == lcdCmdAddr || a == lcdDataAddr) {
            s.lastIoRead = a
            return lcd.readData(a)
        }
        s.lastIoRead = a
        return 0
    }

    fun write8(a: Int, vRaw: Int) {
        val v = vRaw and 0xFF
        val a0Off = a - a0ramBase
        if (a0Off >= 0 && a0Off < a0ramSize) {
            if (irModeFlag != 0 && a == irModeFlag) {
                val old = a0ram[a0Off].toInt() and 0xFF
                if (v != 0 && old == 0) periph.irSessionBegin()
            }
            a0ram[a0Off] = v.toByte()
            return
        }
        if (a == lcdCmdAddr) {
            s.lcdWrites++
            lcd.writeCmd(v)
            return
        }
        if (a == lcdDataAddr) {
            s.lcdWrites++
            lcd.writeData(v)
            return
        }
        val ioOff = a - ioBase
        if (ioOff >= 0 && ioOff < ioSize) {
            s.ioWrites++
            periph.write8(a, v)
            return
        }
        val ivOff = a - ivramBase
        if (ivOff >= 0 && ivOff < ivramSize) {
            ivram[ivOff] = v.toByte()
            return
        }
        val dsOff = a - dstramBase
        if (dsOff >= 0 && dsOff < dstramSize) {
            dstram[dsOff] = v.toByte()
            return
        }
        val romOff = a - romBase
        if (romOff >= 0 && romOff < romSize) {
            flashWrite(a, v, 1)
        }
    }

    fun read16(a: Int): Int {
        val romOff = a - romBase
        if (romOff >= 0 && romOff < romSize - 1) {
            if (s.flashBusy != 0) return flashStatus() and 0xFFFF
            if (s.flashAutoselect) return flashRead8(a) or (flashRead8(a + 1) shl 8)
            return (rom[romOff].toInt() and 0xFF) or ((rom[romOff + 1].toInt() and 0xFF) shl 8)
        }
        val a0Off = a - a0ramBase
        if (a0Off >= 0 && a0Off < a0ramSize - 1) {
            return (a0ram[a0Off].toInt() and 0xFF) or ((a0ram[a0Off + 1].toInt() and 0xFF) shl 8)
        }
        return read8(a) or (read8(a + 1) shl 8)
    }

    fun read32(a: Int): Int {
        val romOff = a - romBase
        if (romOff >= 0 && romOff < romSize - 3) {
            if (s.flashBusy != 0 || s.flashAutoselect) {
                return read16(a) or (read16(a + 2) shl 16)
            }
            return (rom[romOff].toInt() and 0xFF) or
                ((rom[romOff + 1].toInt() and 0xFF) shl 8) or
                ((rom[romOff + 2].toInt() and 0xFF) shl 16) or
                ((rom[romOff + 3].toInt() and 0xFF) shl 24)
        }
        val a0Off = a - a0ramBase
        if (a0Off >= 0 && a0Off < a0ramSize - 3) {
            return (a0ram[a0Off].toInt() and 0xFF) or
                ((a0ram[a0Off + 1].toInt() and 0xFF) shl 8) or
                ((a0ram[a0Off + 2].toInt() and 0xFF) shl 16) or
                ((a0ram[a0Off + 3].toInt() and 0xFF) shl 24)
        }
        val ioOff = a - ioBase
        if (ioOff >= 0 && ioOff < ioSize - 3) {
            s.lastIoRead = a
            return periph.read32(a)
        }
        return read16(a) or (read16(a + 2) shl 16)
    }

    fun write16(a: Int, vRaw: Int) {
        val v = vRaw and 0xFFFF
        val a0Off = a - a0ramBase
        if (a0Off >= 0 && a0Off < a0ramSize - 1) {
            a0ram[a0Off] = v.toByte()
            a0ram[a0Off + 1] = (v ushr 8).toByte()
            return
        }
        val romOff = a - romBase
        if (romOff >= 0 && romOff < romSize - 1) {
            flashWrite(a, v, 2)
            return
        }
        write8(a, v and 0xFF)
        write8(a + 1, (v ushr 8) and 0xFF)
    }

    fun write32(a: Int, v: Int) {
        val a0Off = a - a0ramBase
        if (a0Off >= 0 && a0Off < a0ramSize - 3) {
            a0ram[a0Off] = v.toByte()
            a0ram[a0Off + 1] = (v ushr 8).toByte()
            a0ram[a0Off + 2] = (v ushr 16).toByte()
            a0ram[a0Off + 3] = (v ushr 24).toByte()
            return
        }
        val ioOff = a - ioBase
        if (ioOff >= 0 && ioOff < ioSize - 3) {
            s.ioWrites++
            periph.write32(a, v)
            return
        }
        val romOff = a - romBase
        if (romOff >= 0 && romOff < romSize - 3) {
            flashWrite(a, v and 0xFFFF, 2)
            flashWrite(a + 2, (v ushr 16) and 0xFFFF, 2)
            return
        }
        write16(a, v and 0xFFFF)
        write16(a + 2, (v ushr 16) and 0xFFFF)
    }
}

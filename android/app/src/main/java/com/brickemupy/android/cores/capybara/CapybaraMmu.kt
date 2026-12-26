package com.brickemupy.android.cores.capybara

import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * Sonix SNC7340 / SNC73410 memory map constants matching `capybara/src/emulator/mmu/mod.rs`.
 */
object MemoryMap {
    const val PRAM_BASE: Int = 0x0000_0000
    const val PRAM_END: Int = 0x0000_FFFF
    const val ROM_BASE: Int = 0x0800_0000
    const val ROM_END: Int = 0x0800_FFFF
    const val ICACHE_BASE: Int = 0x1000_0000
    const val ICACHE_END: Int = 0x100F_FFFF
    const val SRAM_BASE: Int = 0x1800_0000
    const val SRAM_END: Int = 0x1801_FFFF
    const val MAILBOX_BASE: Int = 0x2000_0000
    const val MAILBOX_END: Int = 0x2000_0FFF
    const val FLASH_BASE: Int = 0x6000_0000
    const val FLASH_END: Int = 0x6FFF_FFFF

    const val SRAM_SIZE: Int = 128 * 1024
    const val MAILBOX_SIZE: Int = 4 * 1024
    const val PAGE_FLASH: Int = 0x1000

    const val BITBAND_SRAM_SRC: Int = 0x2000_0000
    const val BITBAND_SRAM_ALIAS: Int = 0x2200_0000
    const val BITBAND_PERIPH_SRC: Int = 0x4000_0000
    const val BITBAND_PERIPH_ALIAS: Int = 0x4200_0000

    // Peripheral page bases
    const val PERIPH_PMU: Int = 0x4000_1000
    const val PERIPH_SYSCTRL0: Int = 0x4000_4000
    const val PERIPH_BUZZER_USB: Int = 0x4000_7000
    const val PERIPH_UART0: Int = 0x4000_A000
    const val PERIPH_UART1: Int = 0x4000_B000
    const val PERIPH_SPI0: Int = 0x4000_E000
    const val PERIPH_DMA: Int = 0x4000_F000
    const val PERIPH_GPIO_PORT0: Int = 0x4001_8000
    const val PERIPH_GPIO_PORT1: Int = 0x4001_9000
    const val PERIPH_GPIO_PORT2: Int = 0x4001_A000
    const val PERIPH_FLASH_CTL: Int = 0x4002_2000
    const val PERIPH_CRYPTO: Int = 0x4002_9000
    const val PERIPH_XIP_CTRL: Int = 0x4002_F000
    const val PERIPH_GPIO0: Int = 0x4003_1000
    const val PERIPH_CHECKSUM: Int = 0x4003_8000
    const val PERIPH_WDT: Int = 0x4003_A000
    const val PERIPH_TIMERS: Int = 0x4004_0000
    const val PERIPH_TIMERS_LAST: Int = 0x4004_6000
    const val PERIPH_FUSES: Int = 0x4500_0000

    fun isBitbandAlias(addr: Int): Boolean {
        val top = addr ushr 25
        return top == 0x11 || top == 0x21
    }

    /** Returns target byte address for a bit-band alias address. */
    fun bitbandTargetByte(addr: Int): Int {
        return if ((addr ushr 25) == 0x11) {
            BITBAND_SRAM_SRC + ((addr - BITBAND_SRAM_ALIAS) ushr 5)
        } else {
            BITBAND_PERIPH_SRC + ((addr - BITBAND_PERIPH_ALIAS) ushr 5)
        }
    }

    /** Returns bit index (0..7) for a bit-band alias address. */
    fun bitbandTargetBit(addr: Int): Int = (addr and 31) ushr 2
}

/** 64 KB Sonix Boot ROM (`capybara/src/emulator/mmu/rom.rs`). */
class BootRom {
    val data = ByteArray(64 * 1024)
    var isHidden: Boolean = false

    init {
        reset()
    }

    fun reset() {
        data.fill(0)
        isHidden = false
        // Default Cortex-M vector table: SP = 0x20010000, Reset = 0x08000041
        SonixLoadTable.wr32Le(data, 0, 0x2001_0000)
        SonixLoadTable.wr32Le(data, 4, 0x0800_0041)
        // Reset handler at 0x40: NOP; MOVS r0, #1; B .
        data[0x40] = 0x00; data[0x41] = 0xBF.toByte()
        data[0x42] = 0x01; data[0x43] = 0x20
        data[0x44] = 0xFE.toByte(); data[0x45] = 0xE7.toByte()
    }

    fun loadBinary(bytes: ByteArray) {
        val len = minOf(bytes.size, data.size)
        System.arraycopy(bytes, 0, data, 0, len)
    }

    fun readU8(offset: Int): Int {
        if (isHidden && offset in 0x8000..0xBFFF) {
            return data[offset and 0x3FFF].toInt() and 0xFF
        }
        return if (offset in 0 until data.size) data[offset].toInt() and 0xFF else 0
    }
}

/** 64 KB Program RAM mapped at 0x0000_0000 (`capybara/src/emulator/mmu/pram.rs`). */
class Pram {
    val data = ByteArray(PRAM_SIZE)
    var loaded: Boolean = false

    fun load(bytes: ByteArray, srcOffset: Int = 0, length: Int = bytes.size - srcOffset) {
        val len = minOf(length, data.size)
        System.arraycopy(bytes, srcOffset, data, 0, len)
        if (len < data.size) {
            data.fill(0, len, data.size)
        }
        loaded = true
    }

    fun clear() {
        data.fill(0)
        loaded = false
    }

    fun readU8(offset: Int): Int =
        if (offset in 0 until data.size) data[offset].toInt() and 0xFF else 0

    fun writeU8(offset: Int, value: Int) {
        if (offset in 0 until data.size) {
            data[offset] = value.toByte()
        }
    }

    fun readU32(offset: Int): Int {
        if (offset < 0 || offset + 4 > data.size) return 0
        return (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or
            ((data[offset + 3].toInt() and 0xFF) shl 24)
    }

    companion object {
        const val PRAM_SIZE: Int = 64 * 1024
    }
}

/** 128 KB AHB SRAM + 4 KB shared mailbox RAM (`capybara/src/emulator/mmu/sram.rs`). */
class InternalSram {
    val data = ByteArray(MemoryMap.SRAM_SIZE)
    val mailbox = ByteArray(MemoryMap.MAILBOX_SIZE)

    fun readU8(offset: Int): Int =
        if (offset in 0 until data.size) data[offset].toInt() and 0xFF else 0

    fun writeU8(offset: Int, value: Int) {
        if (offset in 0 until data.size) data[offset] = value.toByte()
    }

    fun readMailboxU8(offset: Int): Int =
        if (offset in 0 until mailbox.size) mailbox[offset].toInt() and 0xFF else 0

    fun writeMailboxU8(offset: Int, value: Int) {
        if (offset in 0 until mailbox.size) mailbox[offset] = value.toByte()
    }
}

/**
 * 16 MB SPI NOR Flash with 4 KB dirty-page tracking and baseline reference for snapshots & `.sav`
 * persistence (`capybara/src/emulator/mmu/flash.rs`).
 */
class SpiFlash(val size: Int = DEFAULT_SIZE) {
    val data = ByteArray(size) { 0xFF.toByte() }
    var reference = ByteArray(0)
    val pageCount: Int = (size + MemoryMap.PAGE_FLASH - 1) / MemoryMap.PAGE_FLASH
    val dirtyPages = BooleanArray(pageCount)
    var revision: Long = 0L

    fun loadBinary(offset: Int, bytes: ByteArray) {
        if (offset < 0 || offset >= size) return
        val copyLen = minOf(bytes.size, size - offset)
        System.arraycopy(bytes, 0, data, offset, copyLen)
    }

    fun readU8(offset: Int): Int =
        if (offset in 0 until size) data[offset].toInt() and 0xFF else 0xFF

    fun readU16(offset: Int): Int =
        readU8(offset) or (readU8(offset + 1) shl 8)

    fun readU32(offset: Int): Int =
        readU8(offset) or (readU8(offset + 1) shl 8) or (readU8(offset + 2) shl 16) or (readU8(offset + 3) shl 24)

    fun writeU8(offset: Int, value: Int) {
        if (offset in 0 until size) {
            val b = value.toByte()
            if (data[offset] != b) {
                revision++
            }
            data[offset] = b
            dirtyPages[offset ushr 12] = true
        }
    }

    fun markPageDirty(page: Int) {
        if (page in 0 until pageCount) {
            dirtyPages[page] = true
        }
    }

    fun dirtyPageIndices(): IntArray {
        var count = 0
        for (i in 0 until pageCount) if (dirtyPages[i]) count++
        val out = IntArray(count)
        var idx = 0
        for (i in 0 until pageCount) if (dirtyPages[i]) out[idx++] = i
        return out
    }

    fun revertToReference() {
        if (reference.size != data.size) return
        for (page in 0 until pageCount) {
            if (!dirtyPages[page]) continue
            val start = page shl 12
            val end = minOf(start + MemoryMap.PAGE_FLASH, data.size)
            if (start < end) {
                System.arraycopy(reference, start, data, start, end - start)
            }
            dirtyPages[page] = false
        }
        revision++
    }

    fun freezeReference() {
        reference = data.copyOf()
        dirtyPages.fill(false)
    }

    companion object {
        const val DEFAULT_SIZE: Int = 16 * 1024 * 1024
    }
}

/**
 * Full Sonix Cortex-M3 MemoryBus with bit-band aliases, XIP window, DMA, FlashCtl, CRC, Crypto,
 * and fast zero-allocation instruction fetch (`capybara/src/emulator/mmu/mod.rs`).
 */
class MemoryBus {
    var currentPc: Int = 0
    val flash = SpiFlash()
    val pram = Pram()
    val sram = InternalSram()
    val bootRom = BootRom()

    // Reusable scratch buffer for DMA panel frame transfers (avoids 60 Hz allocations)
    private var dmaFrameScratch = IntArray(160 * 128)
    // Reusable scratch Nvic for internal DMA/CRC/Crypto bus operations (never touches CPU NVIC)
    private val internalNvic = Nvic()

    /**
     * Fetches two consecutive 16-bit halfwords at [addr] from PRAM or XIP window in one lookup.
     * Returns `(w2 << 16) | w1` as non-negative `Long`, or `-1L` if outside PRAM/XIP.
     */
    fun fetchPairPacked(addr: Int, periph: Peripherals): Long {
        if ((addr ushr 16) == 0) {
            if (addr + 3 < pram.data.size) {
                val d = pram.data
                val b0 = d[addr].toLong() and 0xFFL
                val b1 = d[addr + 1].toLong() and 0xFFL
                val b2 = d[addr + 2].toLong() and 0xFFL
                val b3 = d[addr + 3].toLong() and 0xFFL
                return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
            }
            return -1L
        }
        if ((addr ushr 20) == 0x100) {
            val o = periph.xip.flashOffset(addr - MemoryMap.ICACHE_BASE)
            if (o >= 0 && o + 3 < flash.data.size) {
                val d = flash.data
                val b0 = d[o].toLong() and 0xFFL
                val b1 = d[o + 1].toLong() and 0xFFL
                val b2 = d[o + 2].toLong() and 0xFFL
                val b3 = d[o + 3].toLong() and 0xFFL
                return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
            }
            return -1L
        }
        return -1L
    }

    fun readU8(addr: Int, periph: Peripherals, nvic: Nvic): Int {
        // Fast path: SRAM and PRAM
        if (addr >= MemoryMap.SRAM_BASE && addr <= MemoryMap.SRAM_END) {
            return sram.data[addr - MemoryMap.SRAM_BASE].toInt() and 0xFF
        }
        if ((addr ushr 16) == 0) {
            return pram.data[addr].toInt() and 0xFF
        }
        val aligned = addr and -4
        if (MemoryMap.isBitbandAlias(aligned)) {
            if ((addr and 3) != 0) return 0
            val target = MemoryMap.bitbandTargetByte(aligned)
            val bit = MemoryMap.bitbandTargetBit(aligned)
            return (readU8(target, periph, nvic) ushr bit) and 1
        }
        return when {
            (addr ushr 16) == 0x0800 -> bootRom.readU8(addr - MemoryMap.ROM_BASE)
            (addr ushr 20) == 0x100 -> {
                val off = periph.xip.flashOffset(addr - MemoryMap.ICACHE_BASE)
                flash.readU8(off)
            }
            (addr ushr 12) == 0x20000 -> sram.readMailboxU8(addr - MemoryMap.MAILBOX_BASE)
            (addr ushr 28) == 4 -> {
                val v = readMmioU32(aligned, periph)
                (v ushr ((addr and 3) shl 3)) and 0xFF
            }
            (addr ushr 28) == 6 -> flash.readU8(addr - MemoryMap.FLASH_BASE)
            (addr ushr 12) == 0xE000E -> {
                val v = nvic.readReg(aligned)
                (v ushr ((addr and 3) shl 3)) and 0xFF
            }
            else -> 0
        }
    }

    fun writeU8(addr: Int, value: Int, periph: Peripherals, nvic: Nvic) {
        val aligned = addr and -4
        if (MemoryMap.isBitbandAlias(aligned)) {
            if ((addr and 3) != 0) return
            val target = MemoryMap.bitbandTargetByte(aligned)
            val bit = MemoryMap.bitbandTargetBit(aligned)
            var b = readU8(target, periph, nvic)
            b = if ((value and 1) != 0) (b or (1 shl bit)) else (b and (1 shl bit).inv())
            writeU8(target, b, periph, nvic)
            return
        }
        when {
            (addr ushr 16) == 0 -> pram.writeU8(addr, value)
            (addr ushr 20) == 0x100 -> {
                val off = periph.xip.flashOffset(addr - MemoryMap.ICACHE_BASE)
                flash.writeU8(off, value)
            }
            addr >= MemoryMap.SRAM_BASE && addr <= MemoryMap.SRAM_END -> {
                sram.data[addr - MemoryMap.SRAM_BASE] = value.toByte()
            }
            (addr ushr 12) == 0x20000 -> sram.writeMailboxU8(addr - MemoryMap.MAILBOX_BASE, value)
            (addr ushr 28) == 4 -> {
                // UART1 shares 0x4000_B000 between RBR (read) and THR (write): avoid RMW pop!
                if (aligned == MemoryMap.PERIPH_UART1) {
                    if (addr == MemoryMap.PERIPH_UART1) {
                        writeMmioU32(aligned, value and 0xFF, periph)
                    }
                    return
                }
                val shift = (addr and 3) shl 3
                var current = readMmioU32(aligned, periph)
                current = (current and (0xFF shl shift).inv()) or ((value and 0xFF) shl shift)
                writeMmioU32(aligned, current, periph)
            }
            (addr ushr 28) == 6 -> flash.writeU8(addr - MemoryMap.FLASH_BASE, value)
            (addr ushr 12) == 0xE000E -> {
                val shift = (addr and 3) shl 3
                var current = nvic.readReg(aligned)
                current = (current and (0xFF shl shift).inv()) or ((value and 0xFF) shl shift)
                nvic.writeReg(aligned, current)
            }
        }
    }

    fun readU16(addr: Int, periph: Peripherals, nvic: Nvic): Int {
        if ((addr ushr 16) == 0 && addr + 1 < pram.data.size) {
            val d = pram.data
            return (d[addr].toInt() and 0xFF) or ((d[addr + 1].toInt() and 0xFF) shl 8)
        }
        if ((addr ushr 20) == 0x100) {
            val o = periph.xip.flashOffset(addr - MemoryMap.ICACHE_BASE)
            if (o >= 0 && o + 1 < flash.data.size) {
                val d = flash.data
                return (d[o].toInt() and 0xFF) or ((d[o + 1].toInt() and 0xFF) shl 8)
            }
        }
        if (addr >= MemoryMap.SRAM_BASE && addr < MemoryMap.SRAM_END) {
            val i = addr - MemoryMap.SRAM_BASE
            val d = sram.data
            return (d[i].toInt() and 0xFF) or ((d[i + 1].toInt() and 0xFF) shl 8)
        }
        if (MemoryMap.isBitbandAlias(addr)) {
            return readU32(addr and -4, periph, nvic) and 0xFFFF
        }
        if ((addr ushr 28) == 4) {
            val v = readMmioU32(addr and -4, periph)
            return (v ushr ((addr and 3) shl 3)) and 0xFFFF
        }
        val b0 = readU8(addr, periph, nvic)
        val b1 = readU8(addr + 1, periph, nvic)
        return b0 or (b1 shl 8)
    }

    fun writeU16(addr: Int, value: Int, periph: Peripherals, nvic: Nvic) {
        if (addr >= MemoryMap.SRAM_BASE && addr < MemoryMap.SRAM_END) {
            val i = addr - MemoryMap.SRAM_BASE
            sram.data[i] = (value and 0xFF).toByte()
            sram.data[i + 1] = ((value ushr 8) and 0xFF).toByte()
            return
        }
        if ((addr and -4) == MemoryMap.PERIPH_UART1) {
            if (addr == MemoryMap.PERIPH_UART1) {
                writeMmioU32(MemoryMap.PERIPH_UART1, value and 0xFFFF, periph)
            }
            return
        }
        writeU8(addr, value and 0xFF, periph, nvic)
        writeU8(addr + 1, (value ushr 8) and 0xFF, periph, nvic)
    }

    fun readU32(addr: Int, periph: Peripherals, nvic: Nvic): Int {
        if (addr >= MemoryMap.SRAM_BASE && addr <= MemoryMap.SRAM_END - 3) {
            val i = addr - MemoryMap.SRAM_BASE
            val d = sram.data
            return (d[i].toInt() and 0xFF) or
                ((d[i + 1].toInt() and 0xFF) shl 8) or
                ((d[i + 2].toInt() and 0xFF) shl 16) or
                ((d[i + 3].toInt() and 0xFF) shl 24)
        }
        if ((addr ushr 16) == 0 && addr + 3 < pram.data.size) {
            val d = pram.data
            return (d[addr].toInt() and 0xFF) or
                ((d[addr + 1].toInt() and 0xFF) shl 8) or
                ((d[addr + 2].toInt() and 0xFF) shl 16) or
                ((d[addr + 3].toInt() and 0xFF) shl 24)
        }
        if (MemoryMap.isBitbandAlias(addr)) {
            val target = MemoryMap.bitbandTargetByte(addr)
            val bit = MemoryMap.bitbandTargetBit(addr)
            return (readU8(target, periph, nvic) ushr bit) and 1
        }
        if ((addr ushr 28) == 4) {
            return readMmioU32(addr and -4, periph)
        }
        if ((addr ushr 12) == 0xE000E) {
            return nvic.readReg(addr and -4)
        }
        val b0 = readU8(addr, periph, nvic)
        val b1 = readU8(addr + 1, periph, nvic)
        val b2 = readU8(addr + 2, periph, nvic)
        val b3 = readU8(addr + 3, periph, nvic)
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    fun writeU32(addr: Int, value: Int, periph: Peripherals, nvic: Nvic) {
        if (addr >= MemoryMap.SRAM_BASE && addr <= MemoryMap.SRAM_END - 3) {
            val i = addr - MemoryMap.SRAM_BASE
            val d = sram.data
            d[i] = (value and 0xFF).toByte()
            d[i + 1] = ((value ushr 8) and 0xFF).toByte()
            d[i + 2] = ((value ushr 16) and 0xFF).toByte()
            d[i + 3] = ((value ushr 24) and 0xFF).toByte()
            return
        }
        if (MemoryMap.isBitbandAlias(addr)) {
            val target = MemoryMap.bitbandTargetByte(addr)
            val bit = MemoryMap.bitbandTargetBit(addr)
            var b = readU8(target, periph, nvic)
            b = if ((value and 1) != 0) (b or (1 shl bit)) else (b and (1 shl bit).inv())
            writeU8(target, b, periph, nvic)
            return
        }
        when {
            (addr ushr 28) == 4 -> writeMmioU32(addr, value, periph)
            (addr ushr 12) == 0xE000E -> nvic.writeReg(addr, value)
            else -> {
                writeU8(addr, value and 0xFF, periph, nvic)
                writeU8(addr + 1, (value ushr 8) and 0xFF, periph, nvic)
                writeU8(addr + 2, (value ushr 16) and 0xFF, periph, nvic)
                writeU8(addr + 3, (value ushr 24) and 0xFF, periph, nvic)
            }
        }
    }

    private fun readMmioU32(addr: Int, p: Peripherals): Int {
        val page = addr and 0xFFF.inv()
        val off = addr and 0xFFF
        return when {
            page == MemoryMap.PERIPH_BUZZER_USB && off < 0x40 -> p.timers.readBuzzerReg(off)
            page == MemoryMap.PERIPH_CHECKSUM -> p.crc.readReg(off)
            page == MemoryMap.PERIPH_UART0 && SarAdc.handles(off) -> p.adc[0].readReg(off)
            page == MemoryMap.PERIPH_UART1 && UartController.handles(off) -> p.uart.readReg(off)
            page == MemoryMap.PERIPH_PMU && PmuController.handles(off) -> p.pmu.readReg(off)
            page == MemoryMap.PERIPH_GPIO0 -> p.gpio.readReg(off)
            page == MemoryMap.PERIPH_SYSCTRL0 -> p.sys.readReg(off)
            page == MemoryMap.PERIPH_FUSES && off in 0x30..0x3F -> p.fuses.readReg(off)
            page == MemoryMap.PERIPH_WDT && AdcPile.handles(off) -> p.adcPile.readReg(off)
            page == MemoryMap.PERIPH_DMA && DmaController.handles(off) -> p.dma.readReg(off)
            page == MemoryMap.PERIPH_GPIO_PORT0 && GpioPort.handles(off) -> p.port0.readReg(off)
            page == MemoryMap.PERIPH_GPIO_PORT1 && GpioPort.handles(off) -> p.port1.readReg(off)
            page == MemoryMap.PERIPH_GPIO_PORT2 && GpioPort.handles(off) -> p.port2.readReg(off)
            page == MemoryMap.PERIPH_FLASH_CTL -> p.flashctl.readReg(off)
            page == MemoryMap.PERIPH_CRYPTO -> p.crypto.readReg(off)
            page == MemoryMap.PERIPH_XIP_CTRL -> p.xip.readReg(off)
            page == MemoryMap.PERIPH_FUSES -> p.snsys.readReg(off)
            page in MemoryMap.PERIPH_TIMERS..MemoryMap.PERIPH_TIMERS_LAST -> p.timers.readReg(off)
            else -> 0
        }
    }

    private fun writeMmioU32(addr: Int, value: Int, p: Peripherals) {
        val page = addr and 0xFFF.inv()
        val off = addr and 0xFFF
        when {
            page == MemoryMap.PERIPH_BUZZER_USB && off < 0x40 -> p.timers.writeBuzzerReg(off, value)
            page == MemoryMap.PERIPH_SPI0 && off == 0x1C -> {
                val dataMode = (p.port0.readReg(0) and (1 shl 5)) != 0
                p.display.writePanelByte(dataMode, value and 0xFF)
            }
            page == MemoryMap.PERIPH_CHECKSUM -> {
                val calc = p.crc.writeReg(off, value)
                if (calc != null) executeChecksum(calc, p)
            }
            page == MemoryMap.PERIPH_UART0 && SarAdc.handles(off) -> p.adc[0].writeReg(off, value)
            page == MemoryMap.PERIPH_UART1 && UartController.handles(off) -> p.uart.writeReg(off, value)
            page == MemoryMap.PERIPH_PMU && PmuController.handles(off) -> p.pmu.writeReg(off, value)
            page == MemoryMap.PERIPH_GPIO0 -> p.gpio.writeReg(off, value)
            page == MemoryMap.PERIPH_SYSCTRL0 -> {
                if (p.sys.writeReg(off, value)) {
                    bootRom.isHidden = true
                }
            }
            page == MemoryMap.PERIPH_FUSES && off in 0x30..0x3F -> p.fuses.writeReg(off, value)
            page == MemoryMap.PERIPH_FLASH_CTL -> {
                val transfer = p.flashctl.writeReg(off, value)
                if (transfer != null) executeFlashTransfer(transfer, p)
                val erase = p.flashctl.effacement
                if (erase != null) {
                    p.flashctl.effacement = null
                    executeFlashErase(erase)
                }
            }
            page == MemoryMap.PERIPH_WDT && AdcPile.handles(off) -> p.adcPile.writeReg(off, value)
            page == MemoryMap.PERIPH_DMA && DmaController.handles(off) -> {
                val transfer = p.dma.writeReg(off, value)
                if (transfer != null) executeDmaTransfer(transfer, p)
            }
            page == MemoryMap.PERIPH_GPIO_PORT0 && GpioPort.handles(off) -> p.port0.writeReg(off, value)
            page == MemoryMap.PERIPH_GPIO_PORT1 && GpioPort.handles(off) -> p.port1.writeReg(off, value)
            page == MemoryMap.PERIPH_GPIO_PORT2 && GpioPort.handles(off) -> p.port2.writeReg(off, value)
            page == MemoryMap.PERIPH_CRYPTO -> {
                val op = p.crypto.writeReg(off, value)
                if (op != null) executeCryptoAes(op, p)
            }
            page == MemoryMap.PERIPH_XIP_CTRL -> p.xip.writeReg(off, value)
            page == MemoryMap.PERIPH_FUSES -> p.snsys.writeReg(off, value)
            page in MemoryMap.PERIPH_TIMERS..MemoryMap.PERIPH_TIMERS_LAST -> p.timers.writeReg(off, value)
        }
    }

    private fun writeByteRaw(addr: Int, value: Int) {
        when {
            (addr ushr 16) == 0 -> pram.writeU8(addr, value)
            addr >= MemoryMap.SRAM_BASE && addr <= MemoryMap.SRAM_END ->
                sram.data[addr - MemoryMap.SRAM_BASE] = value.toByte()
            (addr ushr 12) == 0x20000 ->
                sram.writeMailboxU8(addr - MemoryMap.MAILBOX_BASE, value)
        }
    }

    private fun executeFlashTransfer(t: FlashTransfer, p: Peripherals) {
        val len = t.len.toLong() and 0xFFFF_FFFFL
        if (len == 0L || len > (1L shl 20)) return
        val count = len.toInt()
        if (t.versMemoire) {
            for (i in 0 until count) {
                val b = flash.readU8(t.flashOffset + i)
                writeByteRaw(t.memAddr + i, b)
            }
        } else {
            for (i in 0 until count) {
                val b = readU8(t.memAddr + i, p, internalNvic)
                val dest = t.flashOffset + i
                // NOR flash programming can only clear bits (1 -> 0)
                val prev = flash.readU8(dest)
                flash.writeU8(dest, prev and b)
            }
        }
    }

    private fun executeFlashErase(e: FlashErase) {
        val start = minOf(e.offset.toLong() and 0xFFFF_FFFFL, flash.size.toLong()).toInt()
        val end = minOf((e.offset.toLong() and 0xFFFF_FFFFL) + (e.len.toLong() and 0xFFFF_FFFFL), flash.size.toLong()).toInt()
        for (o in start until end) {
            flash.writeU8(o, 0xFF)
        }
    }

    private fun executeDmaTransfer(t: DmaTransfer, p: Peripherals) {
        val unitsL = t.unites.toLong() and 0xFFFF_FFFFL
        if (unitsL == 0L || unitsL > (1L shl 20)) {
            p.dma.irqALever = true
            return
        }
        val units = unitsL.toInt()
        val srcIsPeriph = (t.source ushr 28) == 4
        val dstIsPeriph = (t.destination ushr 28) == 4
        val srcStep = if (srcIsPeriph) 0 else DmaController.LARGEUR_UNITE
        val dstStep = if (dstIsPeriph) 0 else DmaController.LARGEUR_UNITE
        val toPanel = t.destination == DisplayController.PANNEAU_DONNEES

        if (toPanel && dmaFrameScratch.size < units) {
            dmaFrameScratch = IntArray(units)
        }

        if (toPanel && srcStep == DmaController.LARGEUR_UNITE) {
            // Fast path: direct SRAM -> LCD frame burst
            if (t.source >= MemoryMap.SRAM_BASE && (t.source + units * 2 - 1) <= MemoryMap.SRAM_END) {
                val sramOff = t.source - MemoryMap.SRAM_BASE
                val d = sram.data
                for (i in 0 until units) {
                    val idx = sramOff + (i shl 1)
                    dmaFrameScratch[i] = (d[idx].toInt() and 0xFF) or ((d[idx + 1].toInt() and 0xFF) shl 8)
                }
            } else {
                for (i in 0 until units) {
                    dmaFrameScratch[i] = readU16(t.source + i * srcStep, p, internalNvic)
                }
            }
        } else {
            for (i in 0 until units) {
                val src = t.source + i * srcStep
                val dst = t.destination + i * dstStep
                val unit = readU16(src, p, internalNvic)
                if (toPanel) dmaFrameScratch[i] = unit
                writeU16(dst, unit, p, internalNvic)
            }
        }

        if (toPanel) {
            p.display.recevoirTrame(dmaFrameScratch, units)
        }
        p.dma.canaux[t.canal].ctrl = p.dma.canaux[t.canal].ctrl and DmaController.DEPART.inv()
        p.dma.irqALever = true
    }

    private fun executeChecksum(c: ChecksumCalc, p: Peripherals) {
        val lenL = c.length.toLong() and 0xFFFF_FFFFL
        if (lenL > (1L shl 20)) return
        val len = lenL.toInt()
        val g = c.generalise
        p.crc.resultat = if (g != null) {
            if (g.additionneur) {
                var sum = 0
                for (i in 0 until len) {
                    sum += readU8(c.source + i, p, internalNvic)
                }
                sum
            } else {
                val width = g.largeur.coerceIn(1, 32)
                val mask = if (width == 32) -1 else ((1 shl width) - 1)
                val poly = g.polynome32 and mask
                var crc = if (g.initUns) mask else 0
                for (i in 0 until len) {
                    crc = crc xor readU8(c.source + i, p, internalNvic)
                    for (bit in 0 until 8) {
                        crc = if ((crc and 1) != 0) ((crc ushr 1) xor poly) else (crc ushr 1)
                    }
                    crc = crc and mask
                }
                if (g.xorUns) crc = crc xor mask
                crc
            }
        } else {
            var crc = 0
            val poly = c.polynome and 0xFFFF
            for (i in 0 until len) {
                crc = crc xor readU8(c.source + i, p, internalNvic)
                for (bit in 0 until 8) {
                    crc = if ((crc and 1) != 0) ((crc ushr 1) xor poly) else (crc ushr 1)
                }
            }
            crc and 0xFFFF
        }
    }

    private fun executeCryptoAes(op: CryptoAesOp, p: Peripherals) {
        val maxLen = 1 shl 20
        val size = minOf(op.taille(), maxLen) and -16
        val aes = CapybaraAes(op.cleOctets())
        val block = ByteArray(16)
        var base = 0
        while (base < size) {
            for (i in 0 until 16) {
                block[i] = readU8(op.source + base + i, p, internalNvic).toByte()
            }
            val out = CryptoController.transformerBloc(aes, block)
            for (i in 0 until 16) {
                writeU8(op.destination + base + i, out[i].toInt() and 0xFF, p, internalNvic)
            }
            p.crypto.blocs++
            base += 16
        }
        p.crypto.status = 0
    }

    fun writeState(out: DataOutputStream) {
        out.writeBoolean(bootRom.isHidden)
        out.writeBoolean(pram.loaded)
        out.writeInt(pram.data.size)
        out.write(pram.data)
        out.writeInt(sram.data.size)
        out.write(sram.data)
        out.writeInt(sram.mailbox.size)
        out.write(sram.mailbox)

        val dirty = flash.dirtyPageIndices()
        out.writeInt(dirty.size)
        for (page in dirty) {
            val start = page shl 12
            val len = minOf(MemoryMap.PAGE_FLASH, flash.size - start)
            out.writeInt(page)
            out.writeInt(len)
            out.write(flash.data, start, len)
        }
    }

    fun readState(inp: DataInputStream) {
        bootRom.isHidden = inp.readBoolean()
        pram.loaded = inp.readBoolean()
        val pramLen = inp.readInt()
        if (pramLen == pram.data.size) {
            inp.readFully(pram.data)
        } else {
            val tmp = ByteArray(pramLen)
            inp.readFully(tmp)
            System.arraycopy(tmp, 0, pram.data, 0, minOf(pramLen, pram.data.size))
        }
        val sramLen = inp.readInt()
        if (sramLen == sram.data.size) {
            inp.readFully(sram.data)
        } else {
            val tmp = ByteArray(sramLen)
            inp.readFully(tmp)
            System.arraycopy(tmp, 0, sram.data, 0, minOf(sramLen, sram.data.size))
        }
        val mbLen = inp.readInt()
        if (mbLen == sram.mailbox.size) {
            inp.readFully(sram.mailbox)
        } else {
            val tmp = ByteArray(mbLen)
            inp.readFully(tmp)
            System.arraycopy(tmp, 0, sram.mailbox, 0, minOf(mbLen, sram.mailbox.size))
        }

        // Restore any previously dirty pages back to reference before applying snapshot pages
        flash.revertToReference()
        val dirtyCount = inp.readInt()
        for (i in 0 until dirtyCount) {
            val page = inp.readInt()
            val len = inp.readInt()
            val start = page shl 12
            if (start >= 0 && start + len <= flash.size) {
                inp.readFully(flash.data, start, len)
                flash.markPageDirty(page)
            } else {
                val skip = ByteArray(len)
                inp.readFully(skip)
            }
        }
        flash.revision++
    }
}

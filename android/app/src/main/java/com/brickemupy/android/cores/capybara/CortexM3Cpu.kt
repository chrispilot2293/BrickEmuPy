package com.brickemupy.android.cores.capybara

import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * ARM Cortex-M3 register file (R0-R12, MSP/PSP, LR, PC, xPSR, PRIMASK, BASEPRI, FAULTMASK,
 * CONTROL, ITSTATE, Thread/Handler mode) matching `capybara/src/emulator/cpu/registers.rs`.
 */
class Registers {
    val r = IntArray(13)
    var msp: Int = 0x2001_0000
    var psp: Int = 0x2001_0000
    var lr: Int = -1
    var pc: Int = 0
    var xpsr: Int = 0x0100_0000 // Thumb bit set by default
    var primask: Int = 0
    var basepri: Int = 0
    var faultmask: Int = 0
    var control: Int = 0
    /** ITSTATE: [7:4] current condition, [3:0] IT block mask. */
    var itstate: Int = 0
    var isHandlerMode: Boolean = false

    // Allocation-free scratch fields for ALU carry/overflow results.
    var tmpCarry: Boolean = false
    var tmpOverflow: Boolean = false

    fun reset() {
        r.fill(0)
        msp = 0x2001_0000
        psp = 0x2001_0000
        lr = -1
        pc = 0
        xpsr = 0x0100_0000
        primask = 0
        basepri = 0
        faultmask = 0
        control = 0
        itstate = 0
        isHandlerMode = false
        tmpCarry = false
        tmpOverflow = false
    }

    fun usePsp(): Boolean = !isHandlerMode && (control and 0x02) != 0

    fun getSp(): Int = if (usePsp()) psp else msp

    fun setSp(value: Int) {
        if (usePsp()) psp = value else msp = value
    }

    fun getReg(reg: Int): Int {
        return when {
            reg in 0..12 -> r[reg]
            reg == 13 -> getSp()
            reg == 14 -> lr
            reg == 15 -> pc
            else -> 0
        }
    }

    fun setReg(reg: Int, value: Int) {
        when {
            reg in 0..12 -> r[reg] = value
            reg == 13 -> setSp(value)
            reg == 14 -> lr = value
            reg == 15 -> pc = value and -2
        }
    }

    fun flagN(): Boolean = (xpsr and 0x8000_0000.toInt()) != 0
    fun flagZ(): Boolean = (xpsr and 0x4000_0000) != 0
    fun flagC(): Boolean = (xpsr and 0x2000_0000) != 0
    fun flagV(): Boolean = (xpsr and 0x1000_0000) != 0

    fun setFlagN(v: Boolean) {
        xpsr = if (v) (xpsr or 0x8000_0000.toInt()) else (xpsr and 0x7FFF_FFFF)
    }

    fun setFlagZ(v: Boolean) {
        xpsr = if (v) (xpsr or 0x4000_0000) else (xpsr and 0x4000_0000.inv())
    }

    fun setFlagC(v: Boolean) {
        xpsr = if (v) (xpsr or 0x2000_0000) else (xpsr and 0x2000_0000.inv())
    }

    fun setFlagV(v: Boolean) {
        xpsr = if (v) (xpsr or 0x1000_0000) else (xpsr and 0x1000_0000.inv())
    }

    fun setNz(value: Int) {
        var x = xpsr and 0x3FFF_FFFF
        if (value < 0) x = x or 0x8000_0000.toInt()
        if (value == 0) x = x or 0x4000_0000
        xpsr = x
    }

    fun writeState(out: DataOutputStream) {
        for (i in 0 until 13) out.writeInt(r[i])
        out.writeInt(msp)
        out.writeInt(psp)
        out.writeInt(lr)
        out.writeInt(pc)
        out.writeInt(xpsr)
        out.writeInt(primask)
        out.writeInt(basepri)
        out.writeInt(faultmask)
        out.writeInt(control)
        out.writeByte(itstate)
        out.writeBoolean(isHandlerMode)
    }

    fun readState(inp: DataInputStream) {
        for (i in 0 until 13) r[i] = inp.readInt()
        msp = inp.readInt()
        psp = inp.readInt()
        lr = inp.readInt()
        pc = inp.readInt()
        xpsr = inp.readInt()
        primask = inp.readInt()
        basepri = inp.readInt()
        faultmask = inp.readInt()
        control = inp.readInt()
        itstate = inp.readUnsignedByte()
        isHandlerMode = inp.readBoolean()
    }
}

/**
 * ARM Cortex-M3 CPU core matching `capybara/src/emulator/cpu/mod.rs`.
 */
class CortexM3Cpu {
    val regs = Registers()
    val nvic = Nvic()
    var cycles: Long = 0L
    var isHalted: Boolean = false
    private var cyclesEnAttente: Int = 0

    fun reset(bus: MemoryBus, periph: Peripherals) {
        regs.reset()
        nvic.reset()
        periph.snsys.clearPowerDown()
        cycles = 0L
        isHalted = false
        cyclesEnAttente = 0

        val sp = bus.readU32(nvic.vtor, periph, nvic)
        val pc = bus.readU32(nvic.vtor + 4, periph, nvic)
        regs.msp = sp
        regs.pc = pc and -2
    }

    fun step(bus: MemoryBus, periph: Peripherals): Int {
        if (nvic.resetRequested) {
            val savedCycles = cycles
            nvic.reset()
            reset(bus, periph)
            cycles = savedCycles + 1L
            periph.uart.reinitialiser()
            periph.timers.buzzerRegs.fill(0)
            return 1
        }
        if (isHalted) {
            return StepCode.HALT
        }

        val pc = regs.pc

        // Exception return: PC in 0xFFFF_FFF0..0xFFFF_FFFF
        if ((pc and 0xFFFF_FFF0.toInt()) == 0xFFFF_FFF0.toInt()) {
            if (regs.isHandlerMode) {
                exceptionReturn(bus, periph)
                return 1
            }
            isHalted = true
            return StepCode.HALT
        }
        if (pc == 0) {
            isHalted = true
            return StepCode.HALT
        }

        // Pending exceptions (Thread mode, PRIMASK == 0)
        if (nvic.enAttente && !regs.isHandlerMode && regs.primask == 0) {
            if (nvic.systickPending) {
                nvic.systickPending = false
                enterException(Nvic.SYSTICK_EXCEPTION, bus, periph)
                return 1
            }
            val irq = nvic.getHighestPendingIrq()
            if (irq >= 0) {
                enterException(irq + 16, bus, periph)
                return 1
            }
            nvic.enAttente = false
        }

        bus.currentPc = pc
        val packed = bus.fetchPairPacked(pc, periph)
        val w1: Int
        val w2Read: Int
        if (packed >= 0L) {
            w1 = (packed and 0xFFFFL).toInt()
            w2Read = ((packed ushr 16) and 0xFFFFL).toInt()
        } else {
            w1 = bus.readU16(pc, periph, nvic)
            w2Read = if (isThumb32(w1)) bus.readU16(pc + 2, periph, nvic) else 0
        }

        val is32 = isThumb32(w1)
        val w2 = if (is32) {
            regs.pc = pc + 4
            w2Read
        } else {
            regs.pc = pc + 2
            0
        }

        // IT block handling
        val inItBlock = (regs.itstate and 0x0F) != 0
        if (inItBlock) {
            val cond = (regs.itstate ushr 4) and 0xF
            val taken = Thumb16.evalCondition(cond, regs)
            advanceItstate()
            if (!taken) {
                finishExecution(1, periph)
                return 1
            }
        }

        val savedFlags = regs.xpsr and 0xF000_0000.toInt()
        val result = if (is32) {
            Thumb32.execute(w1, w2, regs, bus, periph, nvic)
        } else {
            Thumb16.execute(w1, regs, bus, periph, nvic)
        }

        // Narrow arithmetic/logical instructions have implicit SetFlags = !InITBlock().
        // CMP, CMN, and TST still update flags explicitly.
        if (inItBlock && !is32) {
            val implicitFlags = w1 < 0x2000 ||
                (w1 in 0x2000 until 0x4000 && (w1 and 0xF800) != 0x2800) ||
                ((w1 and 0xFC00) == 0x4000 && run {
                    val op = (w1 ushr 6) and 15
                    op != 8 && op != 10 && op != 11
                })
            if (implicitFlags) {
                regs.xpsr = (regs.xpsr and 0x0FFF_FFFF) or savedFlags
            }
        }

        return when {
            result >= 0 -> {
                finishExecution(result, periph)
                result
            }
            result == StepCode.HALT -> {
                isHalted = true
                StepCode.HALT
            }
            else -> result
        }
    }

    fun finishExecution(cyc: Int, periph: Peripherals) {
        cycles += cyc.toLong()
        if (periph.dma.irqALever) {
            periph.dma.irqALever = false
            nvic.requestIrq(DmaController.IRQ)
        }
        cyclesEnAttente += cyc
        if (cyclesEnAttente >= GRAIN_PERIPHERIQUES) {
            val elapsed = cyclesEnAttente
            cyclesEnAttente = 0
            entretenirPeripheriques(elapsed, periph)
        }
    }

    /**
     * Fast-forwards cycle counter and peripherals during recognized busy-waits (TE poll / deep sleep WFI)
     * without interpreting individual instructions, stopping immediately on any wakeup/IRQ/exit condition.
     */
    fun laisserPasserLeTemps(
        periph: Peripherals,
        plafond: Int,
        attendre: (Peripherals) -> Boolean
    ): Int {
        var ecoules = 0
        while (ecoules < plafond) {
            if (isHalted ||
                nvic.resetRequested ||
                regs.itstate != 0 ||
                periph.snsys.reveilDemande ||
                periph.dma.irqALever ||
                (nvic.enAttente && !regs.isHandlerMode && regs.primask == 0) ||
                !attendre(periph)
            ) {
                break
            }
            val rem = plafond - ecoules
            val toGrain = (GRAIN_PERIPHERIQUES - cyclesEnAttente).coerceAtLeast(1)
            val pas = if (toGrain < rem) toGrain else rem
            finishExecution(pas, periph)
            ecoules += pas
        }
        return ecoules
    }

    private fun entretenirPeripheriques(ecoules: Int, periph: Peripherals) {
        nvic.tickSystick(ecoules)
        if (periph.port1.tick(ecoules)) {
            nvic.requestIrq(GpioPort.PORT1_IRQ)
        }
        val ticIrq = periph.tic.tick(ecoules)
        if (ticIrq >= 0) {
            nvic.requestIrq(ticIrq)
        }
        val adcTick = periph.adcPile.tick(ecoules)
        if (periph.adcPile.irqALever || adcTick) {
            periph.adcPile.irqALever = false
            nvic.requestIrq(AdcPile.IRQ)
        }
        if (periph.timers.tick(ecoules)) {
            nvic.requestIrq(16)
        }
        periph.uart.tick(ecoules, SnSysRegisters.CYCLES_PAR_SECONDE.toInt())
        if (periph.uart.irqPending) {
            nvic.requestIrq(37)
        }
        periph.snsys.tick(ecoules)
    }

    private fun advanceItstate() {
        if ((regs.itstate and 0x07) == 0) {
            regs.itstate = 0
        } else {
            val low = (regs.itstate and 0x1F) shl 1
            regs.itstate = (regs.itstate and 0xE0) or (low and 0x1F)
        }
    }

    private fun enterException(exceptionNum: Int, bus: MemoryBus, periph: Peripherals) {
        var sp = regs.getSp()
        val it = regs.itstate
        val stackedXpsr = (regs.xpsr and 0x0600_FC00.inv()) or
            ((it and 0x3) shl 25) or
            (((it ushr 2) and 0x3F) shl 10)

        // Stack frame (pushed in reverse: xPSR, PC, LR, R12, R3, R2, R1, R0)
        sp -= 4; bus.writeU32(sp, stackedXpsr, periph, nvic)
        sp -= 4; bus.writeU32(sp, regs.pc, periph, nvic)
        sp -= 4; bus.writeU32(sp, regs.lr, periph, nvic)
        sp -= 4; bus.writeU32(sp, regs.getReg(12), periph, nvic)
        sp -= 4; bus.writeU32(sp, regs.getReg(3), periph, nvic)
        sp -= 4; bus.writeU32(sp, regs.getReg(2), periph, nvic)
        sp -= 4; bus.writeU32(sp, regs.getReg(1), periph, nvic)
        sp -= 4; bus.writeU32(sp, regs.getReg(0), periph, nvic)
        regs.setSp(sp)

        regs.lr = 0xFFFF_FFF9.toInt() // Return to Thread mode with MSP
        regs.isHandlerMode = true
        regs.itstate = 0

        val handlerAddr = bus.readU32(nvic.vtor + (exceptionNum shl 2), periph, nvic)
        regs.pc = handlerAddr and -2
        if (exceptionNum >= 16) {
            nvic.acknowledgeIrq(exceptionNum - 16)
        }
    }

    private fun exceptionReturn(bus: MemoryBus, periph: Peripherals) {
        var sp = regs.getSp()
        val r0 = bus.readU32(sp, periph, nvic); sp += 4
        val r1 = bus.readU32(sp, periph, nvic); sp += 4
        val r2 = bus.readU32(sp, periph, nvic); sp += 4
        val r3 = bus.readU32(sp, periph, nvic); sp += 4
        val r12 = bus.readU32(sp, periph, nvic); sp += 4
        val lr = bus.readU32(sp, periph, nvic); sp += 4
        val ret = bus.readU32(sp, periph, nvic); sp += 4
        val xpsr = bus.readU32(sp, periph, nvic); sp += 4

        regs.setReg(0, r0)
        regs.setReg(1, r1)
        regs.setReg(2, r2)
        regs.setReg(3, r3)
        regs.setReg(12, r12)
        regs.lr = lr
        regs.xpsr = xpsr
        regs.itstate = (((xpsr ushr 25) and 0x3) or (((xpsr ushr 10) and 0x3F) shl 2)) and 0xFF
        regs.isHandlerMode = false
        regs.setSp(sp)
        regs.pc = ret and -2
    }

    fun writeState(out: DataOutputStream) {
        regs.writeState(out)
        nvic.writeState(out)
        out.writeLong(cycles)
        out.writeBoolean(isHalted)
        out.writeInt(cyclesEnAttente)
    }

    fun readState(inp: DataInputStream) {
        regs.readState(inp)
        nvic.readState(inp)
        cycles = inp.readLong()
        isHalted = inp.readBoolean()
        cyclesEnAttente = inp.readInt()
    }

    companion object {
        const val GRAIN_PERIPHERIQUES: Int = 256

        fun isThumb32(w: Int): Boolean {
            val top = w and 0xF800
            return top == 0xE800 || top == 0xF000 || top == 0xF800
        }
    }
}

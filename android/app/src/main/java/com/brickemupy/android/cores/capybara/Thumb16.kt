package com.brickemupy.android.cores.capybara

/**
 * Allocation-free step result encoding for [CortexM3Cpu.step], [Thumb16.execute], and [Thumb32.execute].
 *  - `>= 0` : Ok(cycles)
 *  - `-1`   : Breakpoint
 *  - `-2`   : Halt
 *  - `<= -0x10000` : Undefined(opcode = -(code + 0x10000))
 */
object StepCode {
    const val BREAKPOINT: Int = -1
    const val HALT: Int = -2

    fun undefined(opcode: Int): Int = -0x10000 - (opcode and 0xFFFF)
    fun isOk(code: Int): Boolean = code >= 0
    fun isUndefined(code: Int): Boolean = code <= -0x10000
    fun undefinedOpcode(code: Int): Int = (-code) - 0x10000
}

/**
 * ARMv7-M Thumb-16 instruction executor matching `capybara/src/emulator/cpu/thumb16.rs`.
 */
object Thumb16 {

    fun execute(
        w: Int,
        regs: Registers,
        bus: MemoryBus,
        periph: Peripherals,
        nvic: Nvic
    ): Int {
        return when (w ushr 12) {
            0x0, 0x1 -> execShiftOrAddSub(w, regs)
            0x2, 0x3 -> execImm8(w, regs)
            0x4 -> {
                val top = w and 0x0C00
                when (top) {
                    0x0000 -> execAlu(w, regs)
                    0x0400 -> execHighReg(w, regs)
                    else -> {
                        // PC-relative LDR: 0100 1 rd imm8
                        val rd = (w ushr 8) and 0x7
                        val imm = (w and 0xFF) shl 2
                        val addr = ((regs.pc + 2) and -4) + imm
                        val value = bus.readU32(addr, periph, nvic)
                        regs.setReg(rd, value)
                        2
                    }
                }
            }
            0x5 -> execLdrStrReg(w, regs, bus, periph, nvic)
            0x6, 0x7 -> execLdrStrImm(w, regs, bus, periph, nvic)
            0x8 -> execLdrStrHalf(w, regs, bus, periph, nvic)
            0x9 -> {
                // SP-relative LDR / STR: 1001 op rd imm8
                val isLdr = (w and 0x0800) != 0
                val rd = (w ushr 8) and 0x7
                val imm = (w and 0xFF) shl 2
                val addr = regs.getSp() + imm
                if (isLdr) {
                    regs.setReg(rd, bus.readU32(addr, periph, nvic))
                } else {
                    bus.writeU32(addr, regs.getReg(rd), periph, nvic)
                }
                2
            }
            0xA -> {
                // ADR / ADD Rd, SP, #imm8: 1010 op rd imm8
                val isSp = (w and 0x0800) != 0
                val rd = (w ushr 8) and 0x7
                val imm = (w and 0xFF) shl 2
                val base = if (isSp) regs.getSp() else ((regs.pc + 2) and -4)
                regs.setReg(rd, base + imm)
                1
            }
            0xB -> {
                val hi = w and 0xFF00
                if (hi == 0xBF00) {
                    if ((w and 0x000F) != 0) {
                        regs.itstate = w and 0xFF
                    }
                    // NOP, WFI, WFE, SEV have no side effect here.
                    return 1
                }
                if (hi == 0xBE00) {
                    return StepCode.BREAKPOINT
                }
                execMisc(w, regs, bus, periph, nvic)
            }
            0xC -> execLdmStm(w, regs, bus, periph, nvic)
            0xD -> {
                // Conditional branch: 1101 cond imm8
                val cond = (w ushr 8) and 0xF
                if (cond >= 0xE) {
                    return StepCode.undefined(w)
                }
                val imm8 = (w and 0xFF).toByte().toInt()
                if (evalCondition(cond, regs)) {
                    regs.pc = regs.pc + 2 + (imm8 shl 1)
                    return 2
                }
                1
            }
            0xE -> {
                if ((w and 0x0800) == 0) {
                    var imm11 = w and 0x07FF
                    if ((imm11 and 0x0400) != 0) {
                        imm11 = imm11 or 0x07FF.inv()
                    }
                    regs.pc = regs.pc + 2 + (imm11 shl 1)
                    2
                } else {
                    StepCode.undefined(w)
                }
            }
            else -> StepCode.undefined(w)
        }
    }

    private fun execShiftOrAddSub(w: Int, regs: Registers): Int {
        val op = (w ushr 11) and 0x3
        if (op == 3) {
            return execAddSub(w, regs)
        }
        val imm5 = (w ushr 6) and 0x1F
        val rm = (w ushr 3) and 0x7
        val rd = w and 0x7
        val rmVal = regs.getReg(rm)

        val res = when (op) {
            0 -> {
                // LSL
                if (imm5 == 0) {
                    rmVal
                } else {
                    regs.setFlagC((rmVal and (1 shl (32 - imm5))) != 0)
                    rmVal shl imm5
                }
            }
            1 -> {
                // LSR
                val shift = if (imm5 == 0) 32 else imm5
                regs.setFlagC((rmVal and (1 shl (shift - 1))) != 0)
                if (shift >= 32) 0 else (rmVal ushr shift)
            }
            else -> {
                // ASR
                val shift = if (imm5 == 0) 32 else imm5
                regs.setFlagC((rmVal and (1 shl (shift - 1))) != 0)
                if (shift >= 32) {
                    if (rmVal < 0) -1 else 0
                } else {
                    rmVal shr shift
                }
            }
        }
        regs.setReg(rd, res)
        regs.setNz(res)
        return 1
    }

    private fun execImm8(w: Int, regs: Registers): Int {
        val op = (w ushr 11) and 0x3
        val rd = (w ushr 8) and 0x7
        val imm8 = w and 0xFF
        val imm8L = imm8.toLong()

        when (op) {
            0 -> {
                // MOVS rd, #imm8
                regs.setReg(rd, imm8)
                regs.setNz(imm8)
            }
            1 -> {
                // CMP rn, #imm8
                val rnVal = regs.getReg(rd)
                val res = rnVal - imm8
                val borrow = (rnVal.toLong() and 0xFFFF_FFFFL) < imm8L
                regs.setNz(res)
                regs.setFlagC(!borrow)
                regs.setFlagV((((rnVal xor imm8) and (rnVal xor res)) < 0))
            }
            2 -> {
                // ADDS rd, #imm8
                val rdVal = regs.getReg(rd)
                val sum = (rdVal.toLong() and 0xFFFF_FFFFL) + imm8L
                val res = sum.toInt()
                regs.setReg(rd, res)
                regs.setNz(res)
                regs.setFlagC((sum ushr 32) != 0L)
                regs.setFlagV((((rdVal xor imm8).inv() and (rdVal xor res)) < 0))
            }
            3 -> {
                // SUBS rd, #imm8
                val rdVal = regs.getReg(rd)
                val res = rdVal - imm8
                val borrow = (rdVal.toLong() and 0xFFFF_FFFFL) < imm8L
                regs.setReg(rd, res)
                regs.setNz(res)
                regs.setFlagC(!borrow)
                regs.setFlagV((((rdVal xor imm8) and (rdVal xor res)) < 0))
            }
        }
        return 1
    }

    private fun execAddSub(w: Int, regs: Registers): Int {
        val isSub = (w and 0x0200) != 0
        val isImm = (w and 0x0400) != 0
        val rn = (w ushr 3) and 0x7
        val rd = w and 0x7
        val val1 = regs.getReg(rn)
        val val2 = if (isImm) {
            (w ushr 6) and 0x7
        } else {
            regs.getReg((w ushr 6) and 0x7)
        }

        val v1L = val1.toLong() and 0xFFFF_FFFFL
        val v2L = val2.toLong() and 0xFFFF_FFFFL
        if (isSub) {
            val res = val1 - val2
            regs.setReg(rd, res)
            regs.setNz(res)
            regs.setFlagC(v1L >= v2L)
            regs.setFlagV((((val1 xor val2) and (val1 xor res)) < 0))
        } else {
            val sum = v1L + v2L
            val res = sum.toInt()
            regs.setReg(rd, res)
            regs.setNz(res)
            regs.setFlagC((sum ushr 32) != 0L)
            regs.setFlagV((((val1 xor val2).inv() and (val1 xor res)) < 0))
        }
        return 1
    }

    private fun execAlu(w: Int, regs: Registers): Int {
        val op = (w ushr 6) and 0xF
        val rm = (w ushr 3) and 0x7
        val rdn = w and 0x7
        val valM = regs.getReg(rm)
        val valDn = regs.getReg(rdn)
        val carryIn = regs.flagC()

        var cOut = carryIn
        var vOut = regs.flagV()
        var writesBack = true

        val res = when (op) {
            0 -> valDn and valM // AND
            1 -> valDn xor valM // EOR
            2 -> {
                val r = shiftByReg(valDn, valM and 0xFF, 0, carryIn, regs)
                cOut = regs.tmpCarry
                r
            }
            3 -> {
                val r = shiftByReg(valDn, valM and 0xFF, 1, carryIn, regs)
                cOut = regs.tmpCarry
                r
            }
            4 -> {
                val r = shiftByReg(valDn, valM and 0xFF, 2, carryIn, regs)
                cOut = regs.tmpCarry
                r
            }
            5 -> {
                val r = Thumb32.addWithCarry(valDn, valM, carryIn, regs)
                cOut = regs.tmpCarry
                vOut = regs.tmpOverflow
                r
            }
            6 -> {
                val r = Thumb32.addWithCarry(valDn, valM.inv(), carryIn, regs)
                cOut = regs.tmpCarry
                vOut = regs.tmpOverflow
                r
            }
            7 -> {
                val r = shiftByReg(valDn, valM and 0xFF, 3, carryIn, regs)
                cOut = regs.tmpCarry
                r
            }
            8 -> {
                writesBack = false
                valDn and valM // TST
            }
            9 -> {
                // RSB rd, rm, #0 (NEG)
                val r = Thumb32.addWithCarry(valM.inv(), 0, true, regs)
                cOut = regs.tmpCarry
                vOut = regs.tmpOverflow
                r
            }
            10 -> {
                // CMP
                writesBack = false
                val r = Thumb32.addWithCarry(valDn, valM.inv(), true, regs)
                cOut = regs.tmpCarry
                vOut = regs.tmpOverflow
                r
            }
            11 -> {
                // CMN
                writesBack = false
                val r = Thumb32.addWithCarry(valDn, valM, false, regs)
                cOut = regs.tmpCarry
                vOut = regs.tmpOverflow
                r
            }
            12 -> valDn or valM // ORR
            13 -> valDn * valM // MUL
            14 -> valDn and valM.inv() // BIC
            else -> valM.inv() // MVN
        }

        if (writesBack) {
            regs.setReg(rdn, res)
        }
        regs.setNz(res)
        regs.setFlagC(cOut)
        regs.setFlagV(vOut)
        return 1
    }

    private fun execHighReg(w: Int, regs: Registers): Int {
        val op = (w ushr 8) and 0x3
        val h1 = (w ushr 7) and 1
        val h2 = (w ushr 6) and 1
        val rm = ((w ushr 3) and 0x7) or (h2 shl 3)
        val rdn = (w and 0x7) or (h1 shl 3)

        val valM = if (rm == 15) regs.pc + 2 else regs.getReg(rm)

        when (op) {
            0 -> {
                val valDn = if (rdn == 15) regs.pc + 2 else regs.getReg(rdn)
                regs.setReg(rdn, valDn + valM)
            }
            1 -> {
                val valDn = if (rdn == 15) regs.pc + 2 else regs.getReg(rdn)
                val res = valDn - valM
                val borrow = (valDn.toLong() and 0xFFFF_FFFFL) < (valM.toLong() and 0xFFFF_FFFFL)
                regs.setNz(res)
                regs.setFlagC(!borrow)
                regs.setFlagV((((valDn xor valM) and (valDn xor res)) < 0))
            }
            2 -> {
                regs.setReg(rdn, valM)
            }
            3 -> {
                val isBlx = (w and 0x0080) != 0
                if (isBlx) {
                    regs.lr = regs.pc or 1
                }
                regs.pc = valM and -2
                return 2
            }
        }
        return 1
    }

    private fun execLdrStrReg(
        w: Int,
        regs: Registers,
        bus: MemoryBus,
        periph: Peripherals,
        nvic: Nvic
    ): Int {
        val op = (w ushr 9) and 0x7
        val rm = (w ushr 6) and 0x7
        val rn = (w ushr 3) and 0x7
        val rd = w and 0x7
        val addr = regs.getReg(rn) + regs.getReg(rm)

        when (op) {
            0 -> bus.writeU32(addr, regs.getReg(rd), periph, nvic) // STR
            1 -> bus.writeU16(addr, regs.getReg(rd) and 0xFFFF, periph, nvic) // STRH
            2 -> bus.writeU8(addr, regs.getReg(rd) and 0xFF, periph, nvic) // STRB
            3 -> regs.setReg(rd, bus.readU8(addr, periph, nvic).toByte().toInt()) // LDRSB
            4 -> regs.setReg(rd, bus.readU32(addr, periph, nvic)) // LDR
            5 -> regs.setReg(rd, bus.readU16(addr, periph, nvic)) // LDRH
            6 -> regs.setReg(rd, bus.readU8(addr, periph, nvic)) // LDRB
            7 -> regs.setReg(rd, bus.readU16(addr, periph, nvic).toShort().toInt()) // LDRSH
        }
        return 2
    }

    private fun execLdrStrImm(
        w: Int,
        regs: Registers,
        bus: MemoryBus,
        periph: Peripherals,
        nvic: Nvic
    ): Int {
        val isByte = (w and 0x1000) != 0
        val isLdr = (w and 0x0800) != 0
        val imm5 = (w ushr 6) and 0x1F
        val rn = (w ushr 3) and 0x7
        val rd = w and 0x7
        val imm = if (isByte) imm5 else (imm5 shl 2)
        val addr = regs.getReg(rn) + imm

        if (isByte) {
            if (isLdr) {
                regs.setReg(rd, bus.readU8(addr, periph, nvic))
            } else {
                bus.writeU8(addr, regs.getReg(rd) and 0xFF, periph, nvic)
            }
        } else if (isLdr) {
            regs.setReg(rd, bus.readU32(addr, periph, nvic))
        } else {
            bus.writeU32(addr, regs.getReg(rd), periph, nvic)
        }
        return 2
    }

    private fun execLdrStrHalf(
        w: Int,
        regs: Registers,
        bus: MemoryBus,
        periph: Peripherals,
        nvic: Nvic
    ): Int {
        val isLdr = (w and 0x0800) != 0
        val imm5 = ((w ushr 6) and 0x1F) shl 1
        val rn = (w ushr 3) and 0x7
        val rd = w and 0x7
        val addr = regs.getReg(rn) + imm5

        if (isLdr) {
            regs.setReg(rd, bus.readU16(addr, periph, nvic))
        } else {
            bus.writeU16(addr, regs.getReg(rd) and 0xFFFF, periph, nvic)
        }
        return 2
    }

    private fun execMisc(
        w: Int,
        regs: Registers,
        bus: MemoryBus,
        periph: Peripherals,
        nvic: Nvic
    ): Int {
        // Adjust SP: 1011 0000 s imm7
        if ((w and 0xFF00) == 0xB000) {
            val isSub = (w and 0x0080) != 0
            val imm = (w and 0x007F) shl 2
            val sp = regs.getSp()
            regs.setSp(if (isSub) sp - imm else sp + imm)
            return 1
        }

        // CBZ / CBNZ: 1011 op 0 i 1 imm5 rn
        if ((w and 0xF500) == 0xB100) {
            val isCbnz = (w and 0x0800) != 0
            val i = (w ushr 9) and 1
            val imm5 = (w ushr 3) and 0x1F
            val rn = w and 0x7
            val imm = (i shl 6) or (imm5 shl 1)
            val value = regs.getReg(rn)
            if ((isCbnz && value != 0) || (!isCbnz && value == 0)) {
                regs.pc = regs.pc + 2 + imm
                return 2
            }
            return 1
        }

        // SXTH / SXTB / UXTH / UXTB: 1011 0010 op rm rd
        if ((w and 0xFF00) == 0xB200) {
            val op = (w ushr 6) and 3
            val rm = (w ushr 3) and 7
            val rd = w and 7
            val rmVal = regs.getReg(rm)
            val res = when (op) {
                0 -> rmVal.toShort().toInt()
                1 -> rmVal.toByte().toInt()
                2 -> rmVal and 0xFFFF
                else -> rmVal and 0xFF
            }
            regs.setReg(rd, res)
            return 1
        }

        // REV / REV16 / REVSH: 1011 1010 op rm rd
        if ((w and 0xFF00) == 0xBA00) {
            val op = (w ushr 6) and 3
            val rm = (w ushr 3) and 7
            val rd = w and 7
            val rmVal = regs.getReg(rm)
            val res = when (op) {
                0 -> Integer.reverseBytes(rmVal)
                1 -> ((rmVal and 0x00FF_00FF) shl 8) or ((rmVal and 0xFF00_FF00.toInt()) ushr 8)
                3 -> (((rmVal and 0xFF) shl 8) or ((rmVal ushr 8) and 0xFF)).toShort().toInt()
                else -> return StepCode.undefined(w)
            }
            regs.setReg(rd, res)
            return 1
        }

        // CPSID / CPSIE: 1011 0110 011 x
        if ((w and 0xFFE0) == 0xB660) {
            val isDisable = (w and 0x0010) != 0
            regs.primask = if (isDisable) 1 else 0
            return 1
        }

        // PUSH: 1011 010 m reg_list
        if ((w and 0xFE00) == 0xB400) {
            val hasLr = (w and 0x0100) != 0
            val list = w and 0xFF
            var sp = regs.getSp()

            if (hasLr) {
                sp -= 4
                bus.writeU32(sp, regs.lr, periph, nvic)
            }
            for (i in 7 downTo 0) {
                if ((list and (1 shl i)) != 0) {
                    sp -= 4
                    bus.writeU32(sp, regs.getReg(i), periph, nvic)
                }
            }
            regs.setSp(sp)
            return 2
        }

        // POP: 1011 110 p reg_list
        if ((w and 0xFE00) == 0xBC00) {
            val hasPc = (w and 0x0100) != 0
            val list = w and 0xFF
            var sp = regs.getSp()

            for (i in 0 until 8) {
                if ((list and (1 shl i)) != 0) {
                    regs.setReg(i, bus.readU32(sp, periph, nvic))
                    sp += 4
                }
            }
            if (hasPc) {
                val pcVal = bus.readU32(sp, periph, nvic)
                regs.pc = pcVal and -2
                sp += 4
            }
            regs.setSp(sp)
            return 2
        }

        return StepCode.undefined(w)
    }

    private fun execLdmStm(
        w: Int,
        regs: Registers,
        bus: MemoryBus,
        periph: Peripherals,
        nvic: Nvic
    ): Int {
        val isLdm = (w and 0x0800) != 0
        val rn = (w ushr 8) and 0x7
        val list = w and 0xFF
        var addr = regs.getReg(rn)

        for (i in 0 until 8) {
            if ((list and (1 shl i)) != 0) {
                if (isLdm) {
                    regs.setReg(i, bus.readU32(addr, periph, nvic))
                } else {
                    bus.writeU32(addr, regs.getReg(i), periph, nvic)
                }
                addr += 4
            }
        }
        if (!isLdm || (list and (1 shl rn)) == 0) {
            regs.setReg(rn, addr)
        }
        return 2
    }

    fun evalCondition(cond: Int, regs: Registers): Boolean {
        return when (cond) {
            0 -> regs.flagZ()
            1 -> !regs.flagZ()
            2 -> regs.flagC()
            3 -> !regs.flagC()
            4 -> regs.flagN()
            5 -> !regs.flagN()
            6 -> regs.flagV()
            7 -> !regs.flagV()
            8 -> regs.flagC() && !regs.flagZ()
            9 -> !regs.flagC() || regs.flagZ()
            10 -> regs.flagN() == regs.flagV()
            11 -> regs.flagN() != regs.flagV()
            12 -> !regs.flagZ() && (regs.flagN() == regs.flagV())
            13 -> regs.flagZ() || (regs.flagN() != regs.flagV())
            else -> true
        }
    }

    private fun shiftByReg(
        value: Int,
        amount: Int,
        type: Int,
        carryIn: Boolean,
        regs: Registers
    ): Int {
        if (amount == 0) {
            regs.tmpCarry = carryIn
            return value
        }
        return when (type) {
            0 -> when {
                amount < 32 -> {
                    regs.tmpCarry = ((value ushr (32 - amount)) and 1) != 0
                    value shl amount
                }
                amount == 32 -> {
                    regs.tmpCarry = (value and 1) != 0
                    0
                }
                else -> {
                    regs.tmpCarry = false
                    0
                }
            }
            1 -> when {
                amount < 32 -> {
                    regs.tmpCarry = ((value ushr (amount - 1)) and 1) != 0
                    value ushr amount
                }
                amount == 32 -> {
                    regs.tmpCarry = (value ushr 31) != 0
                    0
                }
                else -> {
                    regs.tmpCarry = false
                    0
                }
            }
            2 -> {
                if (amount < 32) {
                    regs.tmpCarry = ((value ushr (amount - 1)) and 1) != 0
                    value shr amount
                } else {
                    regs.tmpCarry = value < 0
                    value shr 31
                }
            }
            else -> {
                val n = amount and 31
                if (n == 0) {
                    regs.tmpCarry = (value ushr 31) != 0
                    value
                } else {
                    val v = Integer.rotateRight(value, n)
                    regs.tmpCarry = (v ushr 31) != 0
                    v
                }
            }
        }
    }
}

package com.brickemupy.android.cores.capybara

/**
 * ARMv7-M Thumb-32 instruction executor matching `capybara/src/emulator/cpu/thumb32.rs`.
 * Allocation-free hot path using scratch fields on [Registers].
 */
object Thumb32 {

    fun execute(
        w1: Int,
        w2: Int,
        regs: Registers,
        bus: MemoryBus,
        periph: Peripherals,
        nvic: Nvic
    ): Int {
        // Fast dispatch on high byte of w1
        when (w1 ushr 8) {
            0xF8, 0xF9 -> return execTransfer(w1, w2, regs, bus, periph, nvic)
            0xE8, 0xE9 -> return execMultipleAccess(w1, w2, regs, bus, periph, nvic)
            0xEA, 0xEB -> return execDataProcessing(w1, w2, regs, imm = false)
        }

        // 1. BL / BLX: 1111 0 s imm10 | 11 j1 1 j2 imm11
        if ((w1 and 0xF800) == 0xF000 && (w2 and 0xD000) == 0xD000) {
            val s = (w1 ushr 10) and 1
            val imm10 = w1 and 0x03FF
            val j1 = (w2 ushr 13) and 1
            val j2 = (w2 ushr 11) and 1
            val imm11 = w2 and 0x07FF

            val i1 = (j1 xor s).inv() and 1
            val i2 = (j2 xor s).inv() and 1

            var imm25 = (s shl 24) or (i1 shl 23) or (i2 shl 22) or (imm10 shl 12) or (imm11 shl 1)
            if ((imm25 and 0x0100_0000) != 0) {
                imm25 = imm25 or 0xFE00_0000.toInt()
            }
            regs.lr = regs.pc or 1
            regs.pc = regs.pc + imm25
            return 3
        }

        // 1b. Unconditional B.W (T4): w2[15:14]=10, w2[12]=1
        if ((w1 and 0xF800) == 0xF000 && (w2 and 0xD000) == 0x9000) {
            val s = (w1 ushr 10) and 1
            val imm10 = w1 and 0x03FF
            val j1 = (w2 ushr 13) and 1
            val j2 = (w2 ushr 11) and 1
            val imm11 = w2 and 0x07FF
            val i1 = (j1 xor s).inv() and 1
            val i2 = (j2 xor s).inv() and 1
            var imm25 = (s shl 24) or (i1 shl 23) or (i2 shl 22) or (imm10 shl 12) or (imm11 shl 1)
            if ((imm25 and 0x0100_0000) != 0) {
                imm25 = imm25 or 0xFE00_0000.toInt()
            }
            regs.pc = regs.pc + imm25
            return 3
        }

        // 1c. Conditional B<cond>.W (T3): w2[15:14]=10, w2[12]=0
        if ((w1 and 0xF800) == 0xF000 && (w2 and 0xD000) == 0x8000) {
            val cond = (w1 ushr 6) and 0xF
            if (cond < 0xE) {
                if (!Thumb16.evalCondition(cond, regs)) {
                    return 1
                }
                val s = (w1 ushr 10) and 1
                val imm6 = w1 and 0x3F
                val j1 = (w2 ushr 13) and 1
                val j2 = (w2 ushr 11) and 1
                val imm11 = w2 and 0x07FF
                var imm21 = (s shl 20) or (j2 shl 19) or (j1 shl 18) or (imm6 shl 12) or (imm11 shl 1)
                if ((imm21 and 0x0010_0000) != 0) {
                    imm21 = imm21 or 0xFFE0_0000.toInt()
                }
                regs.pc = regs.pc + imm21
                return 3
            }
        }

        // 2. MOVW / MOVT
        val w1Fbf0 = w1 and 0xFBF0
        if (w1Fbf0 == 0xF240 || w1Fbf0 == 0xF2C0) {
            val isMovt = (w1 and 0x0080) != 0
            val rd = (w2 ushr 8) and 0xF
            val imm4 = w1 and 0xF
            val i = (w1 ushr 10) and 1
            val imm3 = (w2 ushr 12) and 7
            val imm8 = w2 and 0xFF
            val imm16 = (imm4 shl 12) or (i shl 11) or (imm3 shl 8) or imm8

            if (isMovt) {
                val current = regs.getReg(rd)
                regs.setReg(rd, (current and 0x0000_FFFF) or (imm16 shl 16))
            } else {
                regs.setReg(rd, imm16)
            }
            return 1
        }

        // 2a. Memory barriers and hint instructions (DSB, DMB, ISB, CLREX, NOP.W, YIELD, WFE, WFI, SEV)
        if ((w1 == 0xF3BF && (w2 and 0xFF00) == 0x8F00) ||
            (w1 == 0xF3AF && (w2 and 0xFF00) == 0x8000)
        ) {
            return 1
        }

        // 2b. ADDW / SUBW / ADR.W
        if (w1Fbf0 == 0xF200 || w1Fbf0 == 0xF2A0) {
            val isSub = w1Fbf0 == 0xF2A0
            val rn = w1 and 0xF
            val rd = (w2 ushr 8) and 0xF
            val i = (w1 ushr 10) and 1
            val imm3 = (w2 ushr 12) and 7
            val imm8 = w2 and 0xFF
            val imm12 = (i shl 11) or (imm3 shl 8) or imm8

            val base = if (rn == 0xF) (regs.pc and -4) else regs.getReg(rn)
            regs.setReg(rd, if (isSub) base - imm12 else base + imm12)
            return 1
        }

        // 3. Multiply, long multiply, and divide: 1111 1011 xxxx
        val w1Ff80 = w1 and 0xFF80
        if (w1Ff80 == 0xFB00 || w1Ff80 == 0xFB80) {
            val rn = w1 and 0xF
            val rm = w2 and 0xF
            val rdHi = (w2 ushr 8) and 0xF
            val rdLo = (w2 ushr 12) and 0xF
            val op2 = (w2 ushr 4) and 0xF

            val n = regs.getReg(rn)
            val m = regs.getReg(rm)

            when (w1 and 0xFFF0) {
                0xFB00 -> {
                    val prod = n * m
                    val res = when {
                        rdLo == 0xF -> prod
                        op2 == 0 -> regs.getReg(rdLo) + prod
                        op2 == 1 -> regs.getReg(rdLo) - prod
                        else -> return StepCode.undefined(w1)
                    }
                    regs.setReg(rdHi, res)
                    return 1
                }
                0xFB80 -> if (op2 == 0) {
                    // SMULL
                    val p = n.toLong() * m.toLong()
                    regs.setReg(rdLo, p.toInt())
                    regs.setReg(rdHi, (p ushr 32).toInt())
                    return 2
                }
                0xFB90 -> if (op2 == 0xF) {
                    // SDIV
                    val res = when {
                        m == 0 -> 0
                        n == Int.MIN_VALUE && m == -1 -> Int.MIN_VALUE
                        else -> n / m
                    }
                    regs.setReg(rdHi, res)
                    return 2
                }
                0xFBA0 -> if (op2 == 0) {
                    // UMULL
                    val p = (n.toLong() and 0xFFFF_FFFFL) * (m.toLong() and 0xFFFF_FFFFL)
                    regs.setReg(rdLo, p.toInt())
                    regs.setReg(rdHi, (p ushr 32).toInt())
                    return 2
                }
                0xFBB0 -> if (op2 == 0xF) {
                    // UDIV
                    val res = if (m == 0) 0 else ((n.toLong() and 0xFFFF_FFFFL) / (m.toLong() and 0xFFFF_FFFFL)).toInt()
                    regs.setReg(rdHi, res)
                    return 2
                }
                0xFBC0 -> if (op2 == 0) {
                    // SMLAL
                    val acc = ((regs.getReg(rdHi).toLong() and 0xFFFF_FFFFL) shl 32) or
                        (regs.getReg(rdLo).toLong() and 0xFFFF_FFFFL)
                    val r = acc + (n.toLong() * m.toLong())
                    regs.setReg(rdLo, r.toInt())
                    regs.setReg(rdHi, (r ushr 32).toInt())
                    return 2
                }
                0xFBE0 -> if (op2 == 0) {
                    // UMLAL
                    val acc = ((regs.getReg(rdHi).toLong() and 0xFFFF_FFFFL) shl 32) or
                        (regs.getReg(rdLo).toLong() and 0xFFFF_FFFFL)
                    val r = acc + ((n.toLong() and 0xFFFF_FFFFL) * (m.toLong() and 0xFFFF_FFFFL))
                    regs.setReg(rdLo, r.toInt())
                    regs.setReg(rdHi, (r ushr 32).toInt())
                    return 2
                }
            }
        }

        // 4. Bitfields: SBFX, BFI, BFC, UBFX
        if (w1Fbf0 == 0xF340 || w1Fbf0 == 0xF360 || w1Fbf0 == 0xF3C0) {
            val rn = w1 and 0xF
            val rd = (w2 ushr 8) and 0xF
            val lsb = (((w2 ushr 12) and 7) shl 2) or ((w2 ushr 6) and 3)

            if ((w1 and 0x00F0) == 0x0060) {
                val msb = w2 and 0x1F
                if (msb < lsb) {
                    return StepCode.undefined(w1)
                }
                val width = msb - lsb + 1
                val mask = (((1L shl width) - 1L) shl lsb).toInt()
                val current = regs.getReg(rd)
                val inserted = if (rn == 0xF) 0 else (regs.getReg(rn) shl lsb)
                regs.setReg(rd, (current and mask.inv()) or (inserted and mask))
                return 1
            }

            val width = (w2 and 0x1F) + 1
            val mask = ((1L shl width) - 1L).toInt()
            var res = (regs.getReg(rn) ushr lsb) and mask
            if ((w1 and 0x00F0) == 0x0040) {
                // SBFX
                if (width < 32 && (res and (1 shl (width - 1))) != 0) {
                    res = res or mask.inv()
                }
            }
            regs.setReg(rd, res)
            return 1
        }

        // 4b. Register shifts: LSL.W, LSR.W, ASR.W, ROR.W
        if (w1Ff80 == 0xFA00 && (w2 and 0xF0F0) == 0xF000) {
            val rn = w1 and 0xF
            val rm = w2 and 0xF
            val rd = (w2 ushr 8) and 0xF
            val setFlags = (w1 and 0x0010) != 0
            val value = regs.getReg(rn)
            val amount = regs.getReg(rm) and 0xFF

            val res = when ((w1 ushr 5) and 3) {
                0 -> shiftLsl(value, amount, regs.flagC(), regs)
                1 -> shiftLsr(value, amount, regs.flagC(), regs)
                2 -> shiftAsr(value, amount, regs.flagC(), regs)
                else -> shiftRor(value, amount, regs.flagC(), regs)
            }
            regs.setReg(rd, res)
            if (setFlags) {
                regs.setNz(res)
                regs.setFlagC(regs.tmpCarry)
            }
            return 1
        }

        // 4c. Sign/zero extend with optional add: SXTH, UXTH, SXTB, UXTB, SXTAH, UXTAH, SXTAB, UXTAB
        if (w1Ff80 == 0xFA00 && (w2 and 0xF080) == 0xF080) {
            val rn = w1 and 0xF
            val rm = w2 and 0xF
            val rd = (w2 ushr 8) and 0xF
            val rotation = ((w2 ushr 4) and 3) shl 3
            val rotated = Integer.rotateRight(regs.getReg(rm), rotation)

            val extended = when (w1 and 0x00F0) {
                0x00 -> rotated.toShort().toInt() // SXTH
                0x10 -> rotated and 0xFFFF // UXTH
                0x40 -> rotated.toByte().toInt() // SXTB
                0x50 -> rotated and 0xFF // UXTB
                else -> return StepCode.undefined(w1)
            }
            val res = if (rn == 0xF) extended else (regs.getReg(rn) + extended)
            regs.setReg(rd, res)
            return 1
        }

        // 4d. REV.W, REV16.W, RBIT, REVSH.W
        if ((w1 and 0xFFF0) == 0xFA90 && (w2 and 0xF0C0) == 0xF080) {
            val rm = w1 and 0xF
            val rd = (w2 ushr 8) and 0xF
            val op = (w2 ushr 4) and 3
            val value = regs.getReg(rm)
            val res = when (op) {
                0 -> Integer.reverseBytes(value)
                1 -> ((value and 0x00FF_00FF) shl 8) or ((value and 0xFF00_FF00.toInt()) ushr 8)
                2 -> Integer.reverse(value)
                else -> (((value and 0xFF) shl 8) or ((value ushr 8) and 0xFF)).toShort().toInt()
            }
            regs.setReg(rd, res)
            return 1
        }

        // 5. CLZ
        if ((w1 and 0xFFF0) == 0xFAB0 && (w2 and 0xF0F0) == 0xF080) {
            val rm = w1 and 0xF
            val rd = (w2 ushr 8) and 0xF
            regs.setReg(rd, Integer.numberOfLeadingZeros(regs.getReg(rm)))
            return 1
        }

        // 6. Data processing (modified immediate): 1111 0 i 0 oooo S nnnn, w2[15]=0
        if ((w1 and 0xFA00) == 0xF000 && (w2 and 0x8000) == 0) {
            return execDataProcessing(w1, w2, regs, imm = true)
        }

        // 9. Data Barriers
        if ((w1 and 0xFFF0) == 0xF3B0 && (w2 and 0xFFF0) == 0x8F40) {
            return 1
        }

        // 10. MSR
        if ((w1 and 0xFFF0) == 0xF380 && (w2 and 0xF000) == 0x8000) {
            val rn = w1 and 0xF
            val sysm = w2 and 0xFF
            val value = regs.getReg(rn)
            when (sysm) {
                in 0..3 -> regs.xpsr = (regs.xpsr and 0x07FF_FFFF) or (value and 0xF800_0000.toInt())
                8 -> regs.msp = value and -4
                9 -> regs.psp = value and -4
                16 -> regs.primask = value and 1
                17, 18 -> regs.basepri = value and 0xFF
                19 -> regs.faultmask = value and 1
                20 -> regs.control = value and 3
            }
            return 2
        }

        // 11. MRS
        if (w1 == 0xF3EF && (w2 and 0xF000) == 0x8000) {
            val rd = (w2 ushr 8) and 0xF
            val sysm = w2 and 0xFF
            val value = when (sysm) {
                0 -> regs.xpsr and 0xF800_0000.toInt()
                1 -> regs.xpsr and (0xF800_0000.toInt() or 0x1FF)
                2 -> regs.xpsr and (0xF800_0000.toInt() or 0x0100_0000)
                3, 7 -> regs.xpsr
                5 -> regs.xpsr and 0x1FF
                6 -> regs.xpsr and 0x0100_0000
                8 -> regs.msp
                9 -> regs.psp
                16 -> regs.primask
                17, 18 -> regs.basepri
                19 -> regs.faultmask
                20 -> regs.control
                else -> 0
            }
            regs.setReg(rd, value)
            return 2
        }

        return StepCode.undefined(w1)
    }

    private fun execDataProcessing(w1: Int, w2: Int, regs: Registers, imm: Boolean): Int {
        val sFlag = (w1 and 0x0010) != 0
        val rn = w1 and 0xF
        val rd = (w2 ushr 8) and 0xF
        val op = (w1 ushr 5) and 0xF
        val valN = if (rn == 0xF) 0 else regs.getReg(rn)
        val carryIn = regs.flagC()

        val valOp2 = if (imm) {
            val i = (w1 ushr 10) and 1
            val imm3 = (w2 ushr 12) and 7
            val imm8 = w2 and 0xFF
            thumbExpandImmC((i shl 11) or (imm3 shl 8) or imm8, carryIn, regs)
        } else {
            val rm = w2 and 0xF
            val imm3 = (w2 ushr 12) and 0x7
            val imm2 = (w2 ushr 6) and 0x3
            val type = (w2 ushr 4) and 0x3
            shiftC(regs.getReg(rm), (imm3 shl 2) or imm2, type, carryIn, regs)
        }

        var cOut = regs.tmpCarry
        var vOut = regs.flagV()
        val res = when (op) {
            0 -> valN and valOp2 // AND / TST
            1 -> valN and valOp2.inv() // BIC
            2 -> valN or valOp2 // ORR / MOV
            3 -> valN or valOp2.inv() // ORN / MVN
            4 -> valN xor valOp2 // EOR / TEQ
            8 -> {
                val r = addWithCarry(valN, valOp2, false, regs)
                cOut = regs.tmpCarry
                vOut = regs.tmpOverflow
                r
            }
            10 -> {
                val r = addWithCarry(valN, valOp2, carryIn, regs)
                cOut = regs.tmpCarry
                vOut = regs.tmpOverflow
                r
            }
            11 -> {
                val r = addWithCarry(valN, valOp2.inv(), carryIn, regs)
                cOut = regs.tmpCarry
                vOut = regs.tmpOverflow
                r
            }
            13 -> {
                val r = addWithCarry(valN, valOp2.inv(), true, regs)
                cOut = regs.tmpCarry
                vOut = regs.tmpOverflow
                r
            }
            14 -> {
                val r = addWithCarry(valN.inv(), valOp2, true, regs)
                cOut = regs.tmpCarry
                vOut = regs.tmpOverflow
                r
            }
            else -> return StepCode.undefined(w1)
        }

        if (!(rd == 0xF && (op == 0 || op == 4 || op == 8 || op == 13))) {
            regs.setReg(rd, res)
        }
        if (sFlag) {
            regs.setNz(res)
            regs.setFlagC(cOut)
            regs.setFlagV(vOut)
        }
        return 1
    }

    private fun execTransfer(
        w1: Int,
        w2: Int,
        regs: Registers,
        bus: MemoryBus,
        periph: Peripherals,
        nvic: Nvic
    ): Int {
        val top = w1 and 0xFE00
        if (top == 0xF800 || top == 0xF900) {
            val isLdr = (w1 and 0x0010) != 0
            val size = (w1 ushr 5) and 3
            val isSigned = (w1 and 0x0100) != 0
            val rn = w1 and 0xF
            val rd = (w2 ushr 12) and 0xF

            if (size == 3 || (!isLdr && (isSigned || rn == 0xF)) || (isLdr && isSigned && size == 2)) {
                return StepCode.undefined(w1)
            }
            // PLD / PLI hints
            if (isLdr && rd == 0xF && size < 2) {
                return 1
            }

            var hasWb = false
            var wbReg = 0
            var wbVal = 0

            val addr = if (rn == 0xF && isLdr) {
                val base = regs.pc and -4
                val offset = w2 and 0x0FFF
                if ((w1 and 0x0080) != 0) base + offset else base - offset
            } else if ((w1 and 0x0080) != 0) {
                val imm12 = w2 and 0x0FFF
                val base = if (rn == 0xF) (regs.pc and -4) else regs.getReg(rn)
                base + imm12
            } else if ((w2 and 0x0800) != 0) {
                val preIndex = (w2 and 0x0400) != 0
                val add = (w2 and 0x0200) != 0
                val writeBase = (w2 and 0x0100) != 0
                val imm8 = w2 and 0xFF
                val base = if (rn == 0xF) (regs.pc and -4) else regs.getReg(rn)
                val offsetAddr = if (add) base + imm8 else base - imm8
                if (writeBase && rn != 0xF) {
                    hasWb = true
                    wbReg = rn
                    wbVal = offsetAddr
                }
                if (preIndex) offsetAddr else base
            } else {
                val rm = w2 and 0xF
                val shift = (w2 ushr 4) and 3
                val base = if (rn == 0xF) (regs.pc and -4) else regs.getReg(rn)
                base + (regs.getReg(rm) shl shift)
            }

            if (isLdr) {
                val value = when (size) {
                    0 -> if (isSigned) bus.readU8(addr, periph, nvic).toByte().toInt()
                    else bus.readU8(addr, periph, nvic)
                    1 -> if (isSigned) bus.readU16(addr, periph, nvic).toShort().toInt()
                    else bus.readU16(addr, periph, nvic)
                    else -> bus.readU32(addr, periph, nvic)
                }
                regs.setReg(rd, value)
            } else {
                val value = regs.getReg(rd)
                when (size) {
                    0 -> bus.writeU8(addr, value and 0xFF, periph, nvic)
                    1 -> bus.writeU16(addr, value and 0xFFFF, periph, nvic)
                    else -> bus.writeU32(addr, value, periph, nvic)
                }
            }
            if (hasWb) {
                regs.setReg(wbReg, wbVal)
            }
            return 2
        }
        return StepCode.undefined(w1)
    }

    private fun execMultipleAccess(
        w1: Int,
        w2: Int,
        regs: Registers,
        bus: MemoryBus,
        periph: Peripherals,
        nvic: Nvic
    ): Int {
        // 7b. Table branch TBB / TBH
        if ((w1 and 0xFFF0) == 0xE8D0 && (w2 and 0xFFE0) == 0xF000) {
            val isTbh = (w2 and 0x0010) != 0
            val rn = w1 and 0xF
            val rm = w2 and 0xF
            val base = if (rn == 0xF) regs.pc else regs.getReg(rn)
            val rmVal = regs.getReg(rm)
            val table = if (isTbh) base + (rmVal shl 1) else base + rmVal
            val offset = if (isTbh) bus.readU16(table, periph, nvic) else bus.readU8(table, periph, nvic)
            regs.pc = regs.pc + (offset shl 1)
            return 2
        }

        // 7c. LDRD / STRD immediate
        if ((w1 and 0xFE40) == 0xE840) {
            val p = (w1 ushr 8) and 1
            val u = (w1 ushr 7) and 1
            val wb = (w1 ushr 5) and 1
            val isLoad = ((w1 ushr 4) and 1) != 0
            if (p != 0 || wb != 0) {
                val rn = w1 and 0xF
                val rt = (w2 ushr 12) and 0xF
                val rt2 = (w2 ushr 8) and 0xF
                val imm = (w2 and 0xFF) shl 2

                val base = if (rn == 0xF) (regs.pc and -4) else regs.getReg(rn)
                val offset = if (u != 0) base + imm else base - imm
                val addr = if (p != 0) offset else base

                if (isLoad) {
                    val a = bus.readU32(addr, periph, nvic)
                    val b = bus.readU32(addr + 4, periph, nvic)
                    regs.setReg(rt, a)
                    regs.setReg(rt2, b)
                } else {
                    val a = regs.getReg(rt)
                    val b = regs.getReg(rt2)
                    bus.writeU32(addr, a, periph, nvic)
                    bus.writeU32(addr + 4, b, periph, nvic)
                }
                if (wb != 0 && rn != 0xF) {
                    regs.setReg(rn, offset)
                }
                return 3
            }
        }

        // 8. 32-bit LDM / STM (IA / DB)
        val mm = (w1 ushr 7) and 3
        if ((w1 and 0xFE40) == 0xE800 && (mm == 1 || mm == 2)) {
            val decrementBefore = mm == 2
            val isLdm = (w1 and 0x0010) != 0
            val writeback = (w1 and 0x0020) != 0
            val rn = w1 and 0xF
            val regList = w2 and 0xFFFF
            val count = Integer.bitCount(regList)
            val base = regs.getReg(rn)
            val start = if (decrementBefore) base - (count shl 2) else base

            var addr = start
            for (i in 0 until 16) {
                if ((regList and (1 shl i)) == 0) continue
                if (isLdm) {
                    val v = bus.readU32(addr, periph, nvic)
                    if (i == 15) {
                        regs.pc = v and -2
                    } else {
                        regs.setReg(i, v)
                    }
                } else {
                    bus.writeU32(addr, regs.getReg(i), periph, nvic)
                }
                addr += 4
            }

            if (writeback) {
                val newBase = if (decrementBefore) start else base + (count shl 2)
                regs.setReg(rn, newBase)
            }
            return 3
        }

        return StepCode.undefined(w1)
    }

    /** ARM AddWithCarry storing C/V into [regs.tmpCarry] / [regs.tmpOverflow]. */
    fun addWithCarry(a: Int, b: Int, carryIn: Boolean, regs: Registers): Int {
        val aL = a.toLong() and 0xFFFF_FFFFL
        val bL = b.toLong() and 0xFFFF_FFFFL
        val sum = aL + bL + (if (carryIn) 1L else 0L)
        val res = sum.toInt()
        regs.tmpCarry = (sum ushr 32) != 0L
        regs.tmpOverflow = (((a xor res) and (b xor res)) < 0)
        return res
    }

    private fun thumbExpandImmC(imm12: Int, carryIn: Boolean, regs: Registers): Int {
        return if ((imm12 and 0xC00) == 0) {
            val imm8 = imm12 and 0xFF
            regs.tmpCarry = carryIn
            when ((imm12 ushr 8) and 0x3) {
                0 -> imm8
                1 -> (imm8 shl 16) or imm8
                2 -> (imm8 shl 24) or (imm8 shl 8)
                else -> imm8 * 0x0101_0101
            }
        } else {
            val unrotated = 0x80 or (imm12 and 0x7F)
            val v = Integer.rotateRight(unrotated, (imm12 ushr 7) and 0x1F)
            regs.tmpCarry = v < 0
            v
        }
    }

    private fun shiftC(rm: Int, shift: Int, type: Int, carryIn: Boolean, regs: Registers): Int {
        return when (type) {
            0 -> if (shift == 0) {
                regs.tmpCarry = carryIn
                rm
            } else {
                regs.tmpCarry = ((rm ushr (32 - shift)) and 1) != 0
                rm shl shift
            }
            1 -> {
                val s = if (shift == 0) 32 else shift
                if (s == 32) {
                    regs.tmpCarry = rm < 0
                    0
                } else {
                    regs.tmpCarry = ((rm ushr (s - 1)) and 1) != 0
                    rm ushr s
                }
            }
            2 -> {
                val s = if (shift == 0) 32 else shift
                if (s >= 32) {
                    regs.tmpCarry = rm < 0
                    rm shr 31
                } else {
                    regs.tmpCarry = ((rm ushr (s - 1)) and 1) != 0
                    rm shr s
                }
            }
            else -> if (shift == 0) {
                regs.tmpCarry = (rm and 1) != 0
                ((if (carryIn) 1 else 0) shl 31) or (rm ushr 1)
            } else {
                val v = Integer.rotateRight(rm, shift)
                regs.tmpCarry = v < 0
                v
            }
        }
    }

    private fun shiftLsl(value: Int, amount: Int, carryIn: Boolean, regs: Registers): Int {
        return when {
            amount == 0 -> {
                regs.tmpCarry = carryIn
                value
            }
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
    }

    private fun shiftLsr(value: Int, amount: Int, carryIn: Boolean, regs: Registers): Int {
        return when {
            amount == 0 -> {
                regs.tmpCarry = carryIn
                value
            }
            amount < 32 -> {
                regs.tmpCarry = ((value ushr (amount - 1)) and 1) != 0
                value ushr amount
            }
            amount == 32 -> {
                regs.tmpCarry = value < 0
                0
            }
            else -> {
                regs.tmpCarry = false
                0
            }
        }
    }

    private fun shiftAsr(value: Int, amount: Int, carryIn: Boolean, regs: Registers): Int {
        return when {
            amount == 0 -> {
                regs.tmpCarry = carryIn
                value
            }
            amount < 32 -> {
                regs.tmpCarry = ((value shr (amount - 1)) and 1) != 0
                value shr amount
            }
            else -> {
                regs.tmpCarry = value < 0
                value shr 31
            }
        }
    }

    private fun shiftRor(value: Int, amount: Int, carryIn: Boolean, regs: Registers): Int {
        if (amount == 0) {
            regs.tmpCarry = carryIn
            return value
        }
        val n = amount and 31
        if (n == 0) {
            regs.tmpCarry = value < 0
            return value
        }
        val res = Integer.rotateRight(value, n)
        regs.tmpCarry = res < 0
        return res
    }
}

package com.brickemupy.android.cores.s1c33

/**
 * Complete 32-bit Epson S1C33 PE CPU interpreter, faithfully ported from `tamaemu/cpu.c`.
 *
 * All unsigned 32-bit comparisons use `(a xor Int.MIN_VALUE) < (b xor Int.MIN_VALUE)` (exact
 * unsigned 32-bit `<` with zero Long/heap overhead on ART), and logical vs arithmetic right
 * shifts strictly use `ushr` vs `shr`.
 */
class S1C33Cpu(
    private val s: S1C33State,
    private val mem: S1C33Mem
) {
    companion object {
        private val SP_SCALE = intArrayOf(1, 1, 2, 2, 4, 1, 2, 4)

        private fun sext(v: Int, bits: Int): Int {
            val sh = 32 - bits
            return (v shl sh) shr sh
        }

        private fun u32Lt(a: Int, b: Int): Boolean =
            (a xor Int.MIN_VALUE) < (b xor Int.MIN_VALUE)
    }

    private val r = s.r
    private val dev = s.dev
    private val romBase = dev.romBase
    private val romSize = dev.romSize
    private val a0ramBase = dev.a0ramBase
    private val a0ramSize = dev.a0ramSize
    private val ivramBase = dev.ivramBase
    private val ivramSize = dev.ivramSize
    private val dstramBase = dev.dstramBase
    private val dstramSize = dev.dstramSize

    // ---- Flag & ALU Helpers ----

    private fun resultFlags(res: Int) {
        s.fN = res ushr 31
        s.fZ = if (res == 0) 1 else 0
    }

    private fun scarry(a: Int, b: Int): Int {
        val sum = a + b
        return ((a xor b).inv() and (a xor sum)) ushr 31
    }

    private fun sborrow(a: Int, b: Int): Int {
        val diff = a - b
        return ((a xor b) and (a xor diff)) ushr 31
    }

    private fun addOp(a: Int, b: Int): Int {
        val res = a + b
        s.fV = scarry(a, b)
        s.fC = if (u32Lt(res, a)) 1 else 0
        resultFlags(res)
        return res
    }

    private fun adcOp(a: Int, b: Int): Int {
        val cz = s.fC
        val sum = a + b
        val res = sum + cz
        s.fV = scarry(a, b) xor scarry(sum, cz)
        s.fC = if (u32Lt(sum, a) || u32Lt(res, sum)) 1 else 0
        resultFlags(res)
        return res
    }

    private fun subOp(a: Int, b: Int): Int {
        val res = a - b
        s.fV = sborrow(a, b)
        s.fC = if (u32Lt(a, b)) 1 else 0
        resultFlags(res)
        return res
    }

    private fun sbcOp(a: Int, b: Int): Int {
        val cz = s.fC
        val diff = a - b
        val res = diff - cz
        s.fV = if (sborrow(a, b) != 0 || sborrow(diff, cz) != 0) 1 else 0
        s.fC = if (u32Lt(a, b) || u32Lt(diff, cz)) 1 else 0
        resultFlags(res)
        return res
    }

    private fun cmpOp(a: Int, b: Int) {
        s.fV = sborrow(a, b)
        s.fC = if (u32Lt(a, b)) 1 else 0
        resultFlags(a - b)
    }

    private fun logFlags(res: Int): Int {
        resultFlags(res)
        s.fV = 0
        return res
    }

    private fun slOp(a: Int, n: Int): Int {
        val res = a shl (n and 31)
        resultFlags(res)
        return res
    }

    private fun srlOp(a: Int, n: Int): Int {
        val res = a ushr (n and 31)
        resultFlags(res)
        return res
    }

    private fun sraOp(a: Int, n: Int): Int {
        val res = a shr (n and 31)
        resultFlags(res)
        return res
    }

    private fun rrOp(a: Int, n: Int): Int {
        val k = n and 31
        val res = if (k != 0) (a ushr k) or (a shl (32 - k)) else a
        resultFlags(res)
        return res
    }

    private fun rlOp(a: Int, n: Int): Int {
        val k = n and 31
        val res = if (k != 0) (a shl k) or (a ushr (32 - k)) else a
        resultFlags(res)
        return res
    }

    // ---- PSR & Stack ----

    private fun psrPack(): Int =
        (s.psrRest and 0xF1F.inv()) or
            s.fN or (s.fZ shl 1) or (s.fV shl 2) or
            (s.fC shl 3) or (s.fIe shl 4) or ((s.il and 0xF) shl 8)

    private fun psrUnpack(v: Int) {
        s.fN = v and 1
        s.fZ = (v ushr 1) and 1
        s.fV = (v ushr 2) and 1
        s.fC = (v ushr 3) and 1
        s.fIe = (v ushr 4) and 1
        s.il = (v ushr 8) and 0xF
        s.psrRest = v
    }

    private fun push32(v: Int) {
        s.sp -= 4
        mem.write32(s.sp, v)
    }

    private fun pop32(): Int {
        val v = mem.read32(s.sp)
        s.sp += 4
        return v
    }

    private fun stop(iaddr: Int, why: String, detail: Int) {
        s.stopped = true
        s.stopReason = "$why (detail ${Integer.toHexString(detail)}) at pc=${Integer.toHexString(iaddr)} cyc=${s.cycles}"
    }

    private fun pcMapped(a: Int): Boolean {
        val o1 = a - romBase
        if (o1 >= 0 && o1 < romSize) return true
        val o2 = a - a0ramBase
        if (o2 >= 0 && o2 < a0ramSize) return true
        val o3 = a - ivramBase
        if (o3 >= 0 && o3 < ivramSize) return true
        val o4 = a - dstramBase
        return o4 >= 0 && o4 < dstramSize
    }

    private fun sregRead(idx: Int, iaddr: Int): Int = when (idx) {
        0 -> psrPack()
        1 -> s.sp
        2 -> s.alr
        3 -> s.ahr
        8 -> s.ttbr
        10 -> s.idir
        11 -> s.dbbr
        15 -> iaddr
        else -> {
            stop(iaddr, "read of invalid special reg", idx)
            0
        }
    }

    private fun sregWrite(idx: Int, v: Int, iaddr: Int) {
        when (idx) {
            0 -> psrUnpack(v)
            1 -> s.sp = v
            2 -> s.alr = v
            3 -> s.ahr = v
            8 -> s.ttbr = v
            10 -> s.idir = v
            11 -> s.dbbr = v
            15 -> s.pc = v
            else -> stop(iaddr, "write of invalid special reg", idx)
        }
    }

    private fun condTrue(op: Int): Boolean = when (op) {
        4 -> s.fZ == 0 && s.fN == s.fV       // jrgt
        5 -> s.fN == s.fV                     // jrge
        6 -> s.fN != s.fV                     // jrlt
        7 -> s.fZ != 0 || s.fN != s.fV       // jrle
        8 -> s.fZ == 0 && s.fC == 0           // jrugt
        9 -> s.fC == 0                        // jruge
        10 -> s.fC != 0                       // jrult
        11 -> s.fZ != 0 || s.fC != 0          // jrule
        12 -> s.fZ != 0                       // jreq
        13 -> s.fZ == 0                       // jrne
        else -> true                          // call / jp
    }

    // ---- Fetch / Execute ----

    private fun stepOne(inSlot: Boolean) {
        s.pc = s.pc and 0x0FFFFFFF
        if (!pcMapped(s.pc)) {
            stop(s.pc, "fetch from unmapped memory", s.pc)
            return
        }
        var hw = mem.read16(s.pc)
        var guard = 0
        while ((hw ushr 13) == 6) { // class 6 = ext prefix
            if (s.extCount == 0) s.extVal0 = hw and 0x1FFF
            else if (s.extCount == 1) s.extVal1 = hw and 0x1FFF
            s.extCount++
            s.pc += 2
            s.cycles++
            hw = mem.read16(s.pc)
            if (++guard > 2) {
                stop(s.pc, "more than two ext prefixes", hw)
                return
            }
        }
        val iaddr = s.pc
        s.pc += 2
        s.cycles++
        execInsn(hw, iaddr, inSlot)
    }

    private fun runSlot() {
        if (!s.stopped) stepOne(true)
    }

    private fun execInsn(hw: Int, iaddr: Int, inSlot: Boolean) {
        val cls = hw ushr 13
        val rd = hw and 0xF
        val rs = (hw ushr 4) and 0xF
        val extN = if (s.extCount > 2) 2 else s.extCount
        val ext0 = s.extVal0
        val ext1 = s.extVal1
        s.extCount = 0

        when (cls) {
            0 -> {
                val op1 = (hw ushr 9) and 0xF
                val d = (hw ushr 8) and 1
                if (op1 <= 3) {
                    val cnst = (hw ushr 4) and 3
                    if (cnst == 0) {
                        val op2 = (hw ushr 6) and 3
                        when (op1 * 8 + d * 4 + op2) {
                            0 -> {} // nop
                            1 -> { // slp
                                s.halted = true
                                s.haltHard = (s.cmuOpt and 0x3E00) == 0
                                s.wakeAt = s.cycles + 20000L
                            }
                            2 -> { // halt
                                s.halted = true
                                s.haltHard = true
                            }
                            8 -> { // pushn rd
                                for (i in rd downTo 0) push32(r[i])
                            }
                            9 -> { // popn rd
                                for (i in 0..rd) r[i] = pop32()
                            }
                            11 -> s.pc = iaddr + r[rd] // jpr rd
                            15 -> { // jpr.d rd
                                val t = iaddr + r[rd]
                                runSlot()
                                s.pc = t
                            }
                            16 -> stop(iaddr, "brk", 0)
                            17 -> stop(iaddr, "retd (debug) unsupported", 0)
                            18 -> { // int imm2
                                val vec = 12 + (hw and 3)
                                push32(s.pc)
                                push32(psrPack())
                                s.fIe = 0
                                s.pc = mem.read32(s.ttbr + vec * 4)
                            }
                            19 -> { // reti
                                psrUnpack(pop32())
                                s.pc = pop32()
                            }
                            24 -> { // call rd
                                push32(s.pc)
                                s.pc = r[rd]
                            }
                            25 -> s.pc = pop32() // ret
                            26 -> s.pc = r[rd]   // jp rd
                            28 -> { // call.d rd
                                val t = r[rd]
                                runSlot()
                                push32(s.pc)
                                s.pc = t
                            }
                            29 -> { // ret.d
                                runSlot()
                                s.pc = pop32()
                            }
                            30 -> { // jp.d rd
                                val t = r[rd]
                                runSlot()
                                s.pc = t
                            }
                            else -> stop(iaddr, "bad class0 group", hw)
                        }
                    } else if (cnst == 1 && op1 == 0) {
                        val op2 = (hw ushr 6) and 7
                        when (op2) {
                            0 -> push32(r[rd])
                            1 -> r[rd] = pop32()
                            2 -> when (hw and 0xF) { // pushs
                                2 -> push32(s.alr)
                                3 -> {
                                    push32(s.ahr)
                                    push32(s.alr)
                                }
                                else -> stop(iaddr, "pushs bad sx", hw)
                            }
                            3 -> when (hw and 0xF) { // pops
                                2 -> s.alr = pop32()
                                3 -> {
                                    s.alr = pop32()
                                    s.ahr = pop32()
                                }
                                else -> stop(iaddr, "pops bad sx", hw)
                            }
                            7 -> { // ld.cf
                                s.fN = 0; s.fZ = 0; s.fV = 0; s.fC = 0
                            }
                            else -> stop(iaddr, "bad class0 const1", hw)
                        }
                    } else {
                        stop(iaddr, "bad class0 encoding", hw)
                    }
                } else {
                    // rel8 branches, c0_op1 4..15
                    val u8 = hw and 0xFF
                    val target = when (extN) {
                        0 -> iaddr + (sext(u8, 8) shl 1)
                        1 -> iaddr + ((sext(ext0, 13) shl 9) or (u8 shl 1))
                        else -> iaddr + (((ext0 and 0x1FF8) shl 19) or (ext1 shl 9) or (u8 shl 1))
                    }
                    val taken = condTrue(op1)
                    if (inSlot) return
                    when (op1) {
                        14 -> { // call / call.d
                            if (d != 0) runSlot()
                            push32(s.pc)
                            s.pc = target
                        }
                        15 -> { // jp / jp.d
                            if (d != 0) runSlot()
                            s.pc = target
                        }
                        else -> { // conditional
                            if (d != 0) runSlot()
                            if (taken) s.pc = target
                        }
                    }
                }
            }

            1 -> {
                val op1 = (hw ushr 10) and 7
                val op2 = (hw ushr 8) and 3
                if (op2 == 3) { // shifts by DoubleImm5 = imm4 + 16
                    val n = ((hw ushr 4) and 0xF) + 16
                    when (op1) {
                        0 -> r[rd] = srlOp(r[rd], n)
                        1 -> r[rd] = slOp(r[rd], n)
                        2 -> r[rd] = sraOp(r[rd], n)
                        3 -> r[rd] = slOp(r[rd], n) // sla
                        4 -> r[rd] = rrOp(r[rd], n)
                        5 -> r[rd] = rlOp(r[rd], n)
                        else -> stop(iaddr, "bad class1 shift", hw)
                    }
                } else if (op2 == 2) { // reg-reg ALU; with ext -> rd = rs OP imm
                    val imm = if (extN == 1) ext0 else ((ext0 shl 13) or ext1)
                    when (op1) {
                        0 -> r[rd] = if (extN != 0) addOp(r[rs], imm) else addOp(r[rd], r[rs])
                        1 -> r[rd] = if (extN != 0) subOp(r[rs], imm) else subOp(r[rd], r[rs])
                        2 -> if (extN != 0) cmpOp(r[rs], imm) else cmpOp(r[rd], r[rs])
                        3 -> {
                            if (extN != 0) stop(iaddr, "ext on ld.w rd,rs", hw)
                            else r[rd] = r[rs]
                        }
                        4 -> r[rd] = if (extN != 0) logFlags(r[rs] and imm) else logFlags(r[rd] and r[rs])
                        5 -> r[rd] = if (extN != 0) logFlags(r[rs] or imm) else logFlags(r[rd] or r[rs])
                        6 -> r[rd] = if (extN != 0) logFlags(r[rs] xor imm) else logFlags(r[rd] xor r[rs])
                        7 -> {
                            if (extN != 0) stop(iaddr, "ext on not rd,rs", hw)
                            else r[rd] = logFlags(r[rs].inv())
                        }
                    }
                } else {
                    // op2 0/1: memory ops
                    var addr = r[rs]
                    val postinc = (op2 == 1)
                    if (extN != 0) {
                        if (postinc) {
                            stop(iaddr, "ext on post-inc load", hw)
                            return
                        }
                        addr += if (extN == 1) ext0 else ((ext0 shl 13) or ext1)
                    }
                    when (op1) {
                        0 -> { r[rd] = sext(mem.read8(addr), 8); if (postinc) r[rs] += 1 }
                        1 -> { r[rd] = mem.read8(addr); if (postinc) r[rs] += 1 }
                        2 -> { r[rd] = sext(mem.read16(addr), 16); if (postinc) r[rs] += 2 }
                        3 -> { r[rd] = mem.read16(addr); if (postinc) r[rs] += 2 }
                        4 -> { r[rd] = mem.read32(addr); if (postinc) r[rs] += 4 }
                        5 -> { mem.write8(addr, r[rd]); if (postinc) r[rs] += 1 }
                        6 -> { mem.write16(addr, r[rd]); if (postinc) r[rs] += 2 }
                        7 -> { mem.write32(addr, r[rd]); if (postinc) r[rs] += 4 }
                    }
                }
            }

            2 -> { // SP-relative
                val op1 = (hw ushr 10) and 7
                val imm6 = (hw ushr 4) and 0x3F
                val off = when (extN) {
                    0 -> imm6 * SP_SCALE[op1]
                    1 -> (ext0 shl 6) or imm6
                    else -> (ext0 shl 19) or (ext1 shl 6) or imm6
                }
                val addr = s.sp + off
                when (op1) {
                    0 -> r[rd] = sext(mem.read8(addr), 8)
                    1 -> r[rd] = mem.read8(addr)
                    2 -> r[rd] = sext(mem.read16(addr), 16)
                    3 -> r[rd] = mem.read16(addr)
                    4 -> r[rd] = mem.read32(addr)
                    5 -> mem.write8(addr, r[rd])
                    6 -> mem.write16(addr, r[rd])
                    7 -> mem.write32(addr, r[rd])
                }
            }

            3 -> { // imm6 ALU
                val op1 = (hw ushr 10) and 7
                val imm6 = (hw ushr 4) and 0x3F
                val imm = when (extN) {
                    0 -> if (op1 == 0 || op1 == 1) imm6 else sext(imm6, 6)
                    1 -> {
                        val raw = (ext0 shl 6) or imm6
                        if (op1 == 0 || op1 == 1) raw else sext(raw, 19)
                    }
                    else -> (ext0 shl 19) or (ext1 shl 6) or imm6
                }
                when (op1) {
                    0 -> r[rd] = addOp(r[rd], imm)
                    1 -> r[rd] = subOp(r[rd], imm)
                    2 -> cmpOp(r[rd], imm)
                    3 -> r[rd] = imm
                    4 -> r[rd] = logFlags(r[rd] and imm)
                    5 -> r[rd] = logFlags(r[rd] or imm)
                    6 -> r[rd] = logFlags(r[rd] xor imm)
                    7 -> r[rd] = logFlags(imm.inv())
                }
            }

            4 -> {
                val op1 = (hw ushr 10) and 7
                val op2 = (hw ushr 8) and 3
                if (op1 == 0) {
                    s.sp += (hw and 0x3FF) shl 2
                    return
                }
                if (op1 == 1) {
                    s.sp -= (hw and 0x3FF) shl 2
                    return
                }
                val imm4 = (hw ushr 4) and 0xF
                val amt = if (op2 == 0) imm4 else r[rs]
                when (op1) {
                    2 -> r[rd] = srlOp(r[rd], amt)
                    3 -> r[rd] = slOp(r[rd], amt)
                    4 -> {
                        if (op2 == 2) {
                            val v = r[rs]
                            r[rd] = (v shl 24) or ((v and 0xFF00) shl 8) or ((v ushr 8) and 0xFF00) or (v ushr 24)
                        } else {
                            r[rd] = sraOp(r[rd], amt)
                        }
                    }
                    5 -> r[rd] = slOp(r[rd], amt) // sla
                    6 -> {
                        if (op2 == 2) {
                            val v = r[rs] // swaph
                            r[rd] = ((v and 0x00FF0000) shl 8) or ((v ushr 8) and 0x00FF0000) or
                                ((v and 0x000000FF) shl 8) or ((v ushr 8) and 0x000000FF)
                        } else {
                            r[rd] = rrOp(r[rd], amt)
                        }
                    }
                    7 -> r[rd] = rlOp(r[rd], amt)
                }
            }

            5 -> {
                val op1 = (hw ushr 10) and 7
                val op2 = (hw ushr 8) and 3
                when (op1 * 4 + op2) {
                    0 * 4 + 0 -> sregWrite(hw and 0xF, r[rs], iaddr)
                    0 * 4 + 1 -> r[rd] = sext(r[rs] and 0xFF, 8)
                    0 * 4 + 2 -> s.alr = sext(r[rd] and 0xFFFF, 16) * sext(r[rs] and 0xFFFF, 16)
                    1 * 4 + 0 -> r[rd] = sregRead(rs, iaddr)
                    1 * 4 + 1 -> r[rd] = r[rs] and 0xFF
                    1 * 4 + 2 -> s.alr = (r[rd] and 0xFFFF) * (r[rs] and 0xFFFF)
                    2 * 4 + 0, 3 * 4 + 0, 4 * 4 + 0, 5 * 4 + 0 -> {
                        var addr = r[rs]
                        if (extN != 0) addr += if (extN == 1) ext0 else ((ext0 shl 13) or ext1)
                        val pos = hw and 7
                        val b = mem.read8(addr)
                        when (op1) {
                            2 -> s.fZ = if (((b ushr pos) and 1) == 0) 1 else 0 // btst
                            3 -> mem.write8(addr, b and (1 shl pos).inv())       // bclr
                            4 -> mem.write8(addr, b or (1 shl pos))              // bset
                            5 -> mem.write8(addr, b xor (1 shl pos))             // bnot
                        }
                    }
                    2 * 4 + 1 -> r[rd] = sext(r[rs] and 0xFFFF, 16)
                    2 * 4 + 2 -> { // mlt.w
                        val p = r[rd].toLong() * r[rs].toLong()
                        s.alr = p.toInt()
                        s.ahr = (p ushr 32).toInt()
                    }
                    3 * 4 + 1 -> r[rd] = r[rs] and 0xFFFF
                    3 * 4 + 2 -> { // mltu.w
                        val p = (r[rd].toLong() and 0xFFFFFFFFL) * (r[rs].toLong() and 0xFFFFFFFFL)
                        s.alr = p.toInt()
                        s.ahr = (p ushr 32).toInt()
                    }
                    4 * 4 + 1, 5 * 4 + 1 -> {} // coprocessor ld.c ignored
                    6 * 4 + 0 -> r[rd] = adcOp(r[rd], r[rs])
                    7 * 4 + 0 -> r[rd] = sbcOp(r[rd], r[rs])
                    7 * 4 + 3 -> { // do.c / psrset / psrclr
                        val op3 = (hw ushr 6) and 3
                        val imm5 = hw and 0x1F
                        if (op3 == 0) return // do.c ignored
                        if (op3 == 1 || op3 == 2) {
                            val v = if (op3 == 1) 1 else 0
                            when (imm5) {
                                0 -> s.fN = v
                                1 -> s.fZ = v
                                2 -> s.fV = v
                                3 -> s.fC = v
                                4 -> s.fIe = v
                            }
                            return
                        }
                        stop(iaddr, "bad class5(2)", hw)
                    }
                    else -> stop(iaddr, "bad class5 encoding", hw)
                }
            }

            else -> stop(iaddr, "unreachable class", hw)
        }
    }

    // ---- Reset & Step ----

    fun reset() {
        r.fill(0)
        s.sp = 0
        s.alr = 0
        s.ahr = 0
        s.ttbr = dev.ttbrReset
        s.idir = 0
        s.dbbr = 0
        s.fN = 0; s.fZ = 0; s.fV = 0; s.fC = 0; s.fIe = 0
        s.il = 0
        s.psrRest = 0
        s.extCount = 0
        s.extVal0 = 0
        s.extVal1 = 0
        s.halted = false
        s.haltHard = false
        s.stopped = false
        s.stopReason = ""
        if (dev.nfcPn512) s.pn512.powerOn()
        s.pc = mem.read32(s.ttbr)
    }

    fun step() {
        if (s.stopped) return

        // 4U / 4U+ bingo/gashapon auto-touch hook
        if (dev.bingoOpenPc != 0 && s.autoTouch && !s.halted) {
            if (s.pc == dev.bingoOpenPc && s.nfcProbeAt == 0L) {
                s.pn512.probeSet(true)
                s.nfcProbeUntil = s.cycles + (s.activeMclkHz() * 120.0).toLong()
            } else if (s.nfcProbeAt != 0L && (s.pc == dev.bingoDonePc0 || s.pc == dev.bingoDonePc1)) {
                s.pn512.probeSet(false)
            }
        }

        if (s.halted) {
            s.cycles += 16L
            if (s.pendingIrq != 0 || s.wakeReq || (!s.haltHard && s.cycles >= s.wakeAt)) {
                s.halted = false
                s.haltWakes++
            } else {
                return
            }
        }

        // Interrupt accept point (never between ext prefix and target)
        if (s.pendingIrq != 0 && s.fIe != 0 && s.pendingLevel > s.il) {
            val vec = s.pendingIrq
            if (vec in 0 until 80) s.irqTaken[vec]++
            push32(s.pc)
            push32(psrPack())
            s.fIe = 0
            s.il = s.pendingLevel
            s.pc = mem.read32(s.ttbr + vec * 4)
            s.pendingIrq = 0
        }

        stepOne(false)
    }
}

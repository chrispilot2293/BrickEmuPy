package com.brickemupy.android.cores.nijiiro

/**
 * Memory bus as seen by the ARM926EJ-S core.
 * 16- and 32-bit addresses are aligned by the CPU before calling read/write.
 */
interface ArmBus {
    fun read8(addr: Int): Int
    fun read16(addr: Int): Int
    fun read32(addr: Int): Int
    fun write8(addr: Int, value: Int)
    fun write16(addr: Int, value: Int)
    fun write32(addr: Int, value: Int)
    fun fetch32(addr: Int): Int = read32(addr)
    fun fetch16(addr: Int): Int = read16(addr)
}

/**
 * Why the ARM926EJ-S core stopped execution.
 */
sealed class ArmFault {
    data class Undefined(val addr: Int, val op: Int, val thumb: Boolean) : ArmFault()
    data class SoftwareInterrupt(val addr: Int) : ArmFault()
    data class Breakpoint(val addr: Int) : ArmFault()
    data class PrefetchAbort(val addr: Int) : ArmFault()
    data class DataAbort(val addr: Int) : ArmFault()
}

/**
 * Pure Kotlin (ART) ARMv5TE / ARM926EJ-S interpreter ported from `oreo-fox/nijiiro-egg` (`cpu.rs`).
 *
 * Covers the complete ARM and Thumb instruction sets of ARMv5TE:
 * - Data processing (immediate, immediate-shift, register-shift) with exact N/Z/C/V flags
 * - 32-bit and 64-bit multiplies / multiply-accumulate, plus ARMv5TE DSP multiplies & saturating QADD/QSUB
 * - Single, halfword, signed-byte/halfword, doubleword (LDRD/STRD), swap (SWP/SWPB), and block (LDM/STM) transfers
 * - Branches & interworking (B/BL/BX/BLX)
 * - Banked registers across USR/SYS, FIQ, IRQ, SVC, ABT, UND modes and CPSR/SPSR (MRS/MSR)
 * - CLZ, CP15 ID register stub (0x41069265), exception entry/return
 *
 * Between steps `r[15]` holds the address of the next instruction. While executing an instruction,
 * reading `r[15]` observes `pc + 8` (ARM) or `pc + 4` (Thumb), matching hardware pipeline semantics.
 */
class Arm926Cpu {
    companion object {
        const val MODE_USR: Int = 0x10
        const val MODE_FIQ: Int = 0x11
        const val MODE_IRQ: Int = 0x12
        const val MODE_SVC: Int = 0x13
        const val MODE_ABT: Int = 0x17
        const val MODE_UND: Int = 0x1B
        const val MODE_SYS: Int = 0x1F

        const val FLAG_N: Int = 1 shl 31
        const val FLAG_Z: Int = 1 shl 30
        const val FLAG_C: Int = 1 shl 29
        const val FLAG_V: Int = 1 shl 28
        const val FLAG_Q: Int = 1 shl 27
        const val FLAG_I: Int = 1 shl 7
        const val FLAG_F: Int = 1 shl 6
        const val FLAG_T: Int = 1 shl 5

        /** Number of 32-bit words serialized by [exportStateWords] / [importStateWords]. */
        const val STATE_WORDS: Int = 45

        private const val CP15_MAIN_ID: Int = 0x4106_9265

        private fun bank(mode: Int): Int = when (mode) {
            MODE_FIQ -> 1
            MODE_IRQ -> 2
            MODE_SVC -> 3
            MODE_ABT -> 4
            MODE_UND -> 5
            else -> 0
        }
    }

    /** Active registers for the current processor mode (`r[0]..r[15]`). */
    val r: IntArray = IntArray(16)

    /** Current Program Status Register. */
    var cpsr: Int = MODE_SVC or FLAG_I or FLAG_F

    /** Banked r13/r14 for each of the 6 banks (stored as flat 12-element array: bank*2 + 0/1). */
    private val bankedR13R14: IntArray = IntArray(12)

    /** r8..r12 of non-FIQ modes while in FIQ mode. */
    private val usrR8To12: IntArray = IntArray(5)

    /** r8..r12 of FIQ mode while in non-FIQ modes. */
    private val fiqR8To12: IntArray = IntArray(5)

    /** SPSR for each bank (index 0 unused). */
    private val spsrBanks: IntArray = IntArray(6)

    /** Next PC written at the end of [step]. */
    private var nextPc: Int = 0

    /** Non-null if the CPU hit an unhandled fault. */
    var fault: ArmFault? = null

    // Zero-allocation scratch outputs for ALU and barrel shifter helpers.
    private var aluC: Boolean = false
    private var aluV: Boolean = false
    private var shiftC: Boolean = false

    fun reset() {
        r.fill(0)
        cpsr = MODE_SVC or FLAG_I or FLAG_F
        bankedR13R14.fill(0)
        usrR8To12.fill(0)
        fiqR8To12.fill(0)
        spsrBanks.fill(0)
        nextPc = 0
        fault = null
    }

    fun copy(): Arm926Cpu {
        val c = Arm926Cpu()
        c.copyFrom(this)
        return c
    }

    fun copyFrom(src: Arm926Cpu) {
        System.arraycopy(src.r, 0, r, 0, 16)
        cpsr = src.cpsr
        System.arraycopy(src.bankedR13R14, 0, bankedR13R14, 0, 12)
        System.arraycopy(src.usrR8To12, 0, usrR8To12, 0, 5)
        System.arraycopy(src.fiqR8To12, 0, fiqR8To12, 0, 5)
        System.arraycopy(src.spsrBanks, 0, spsrBanks, 0, 6)
        nextPc = src.nextPc
        fault = src.fault
    }

    fun pc(): Int = r[15]

    fun thumb(): Boolean = (cpsr and FLAG_T) != 0

    fun mode(): Int = cpsr and 0x1F

    // --- Modes and PSRs ------------------------------------------------------

    /** Switch visible registers to another mode's bank (updates only mode bits in CPSR). */
    fun setMode(mode: Int) {
        val old = bank(cpsr and 0x1F)
        val nw = bank(mode)
        if (old != nw) {
            bankedR13R14[old shl 1] = r[13]
            bankedR13R14[(old shl 1) + 1] = r[14]
            if (old == 1) {
                System.arraycopy(r, 8, fiqR8To12, 0, 5)
                System.arraycopy(usrR8To12, 0, r, 8, 5)
            } else if (nw == 1) {
                System.arraycopy(r, 8, usrR8To12, 0, 5)
                System.arraycopy(fiqR8To12, 0, r, 8, 5)
            }
            r[13] = bankedR13R14[nw shl 1]
            r[14] = bankedR13R14[(nw shl 1) + 1]
        }
        cpsr = (cpsr and 0x1F.inv()) or (mode and 0x1F)
    }

    /** Write the entire CPSR, switching register banks if mode bits changed. */
    fun writeCpsr(value: Int) {
        if ((value and 0x1F) != (cpsr and 0x1F)) {
            setMode(value and 0x1F)
        }
        cpsr = value
    }

    fun spsr(): Int {
        val b = bank(cpsr and 0x1F)
        return if (b == 0) cpsr else spsrBanks[b]
    }

    fun setSpsr(value: Int) {
        val b = bank(cpsr and 0x1F)
        if (b != 0) {
            spsrBanks[b] = value
        }
    }

    /** Enter IRQ exception at [vector]; `r[14]` receives interrupted PC + 4. */
    fun enterIrq(vector: Int) {
        val old = cpsr
        val ret = r[15] + 4
        setMode(MODE_IRQ)
        spsrBanks[bank(MODE_IRQ)] = old
        cpsr = (cpsr and FLAG_T.inv()) or FLAG_I
        r[14] = ret
        r[15] = vector
    }

    /** Enter FIQ exception at [vector]; disables both IRQ and FIQ. */
    fun enterFiq(vector: Int) {
        val old = cpsr
        val ret = r[15] + 4
        setMode(MODE_FIQ)
        spsrBanks[bank(MODE_FIQ)] = old
        cpsr = (cpsr and FLAG_T.inv()) or FLAG_I or FLAG_F
        r[14] = ret
        r[15] = vector
    }

    /** Enter SWI / Abort / Undefined exception at [vector]. */
    fun enterException(targetMode: Int, vector: Int, returnAddr: Int) {
        val old = cpsr
        setMode(targetMode)
        val b = bank(targetMode)
        if (b != 0) spsrBanks[b] = old
        cpsr = (cpsr and FLAG_T.inv()) or FLAG_I
        r[14] = returnAddr
        r[15] = vector
    }

    /** Export all registers across all banks in exact `cpu.rs::Cpu::state()` layout (45 u32 words). */
    fun exportStateWords(): IntArray {
        val s = IntArray(STATE_WORDS)
        System.arraycopy(r, 0, s, 0, 16)
        s[16] = cpsr

        val cur = bank(cpsr and 0x1F)
        val tmpBanked = bankedR13R14.copyOf()
        tmpBanked[cur shl 1] = r[13]
        tmpBanked[(cur shl 1) + 1] = r[14]
        for (b in 0 until 6) {
            s[17 + 2 * b] = tmpBanked[b shl 1]
            s[18 + 2 * b] = tmpBanked[(b shl 1) + 1]
        }

        val tmpUsr = usrR8To12.copyOf()
        val tmpFiq = fiqR8To12.copyOf()
        if (cur == 1) {
            System.arraycopy(r, 8, tmpFiq, 0, 5)
        } else {
            System.arraycopy(r, 8, tmpUsr, 0, 5)
        }
        System.arraycopy(tmpUsr, 0, s, 29, 5)
        System.arraycopy(tmpFiq, 0, s, 34, 5)
        System.arraycopy(spsrBanks, 0, s, 39, 6)
        return s
    }

    /** Import all registers from 45-word snapshot layout. */
    fun importStateWords(s: IntArray) {
        System.arraycopy(s, 0, r, 0, 16)
        cpsr = s[16]
        for (b in 0 until 6) {
            bankedR13R14[b shl 1] = s[17 + 2 * b]
            bankedR13R14[(b shl 1) + 1] = s[18 + 2 * b]
        }
        System.arraycopy(s, 29, usrR8To12, 0, 5)
        System.arraycopy(s, 34, fiqR8To12, 0, 5)
        System.arraycopy(s, 39, spsrBanks, 0, 6)
        fault = null
    }

    // --- ALU & Flag Helpers --------------------------------------------------

    private fun carryBit(): Int = (cpsr ushr 29) and 1

    private fun setNz(res: Int) {
        cpsr = (cpsr and (FLAG_N or FLAG_Z).inv()) or
            (res and FLAG_N) or
            if (res == 0) FLAG_Z else 0
    }

    private fun setNzc(res: Int, c: Boolean) {
        cpsr = (cpsr and (FLAG_N or FLAG_Z or FLAG_C).inv()) or
            (res and FLAG_N) or
            (if (res == 0) FLAG_Z else 0) or
            if (c) FLAG_C else 0
    }

    private fun setNzcv(res: Int, c: Boolean, v: Boolean) {
        cpsr = (cpsr and (FLAG_N or FLAG_Z or FLAG_C or FLAG_V).inv()) or
            (res and FLAG_N) or
            (if (res == 0) FLAG_Z else 0) or
            (if (c) FLAG_C else 0) or
            if (v) FLAG_V else 0
    }

    /**
     * Exact unsigned 32-bit `a + b + cin` (with `cin` in `{0, 1}`).
     * Sets [aluC] (unsigned carry out) and [aluV] (signed 32-bit overflow).
     */
    internal fun addWithCarry(a: Int, b: Int, cin: Int): Int {
        val wide = (a.toLong() and 0xFFFF_FFFFL) + (b.toLong() and 0xFFFF_FFFFL) + (cin.toLong() and 1L)
        val res = wide.toInt()
        aluC = (wide ushr 32) != 0L
        aluV = (((a xor res) and (b xor res)) ushr 31) != 0
        return res
    }

    /**
     * Exact unsigned 32-bit subtraction with borrow/carry (`a - b - (1 - cin)` = `a + ~b + cin`).
     */
    internal fun subWithCarry(a: Int, b: Int, cin: Int): Int = addWithCarry(a, b.inv(), cin)

    private fun cond(c: Int): Boolean {
        val f = cpsr ushr 28
        val n = (f and 8) != 0
        val z = (f and 4) != 0
        val cf = (f and 2) != 0
        val v = (f and 1) != 0
        return when (c) {
            0x0 -> z
            0x1 -> !z
            0x2 -> cf
            0x3 -> !cf
            0x4 -> n
            0x5 -> !n
            0x6 -> v
            0x7 -> !v
            0x8 -> cf && !z
            0x9 -> !cf || z
            0xA -> n == v
            0xB -> n != v
            0xC -> !z && (n == v)
            0xD -> z || (n != v)
            else -> true
        }
    }

    private fun setReg(n: Int, value: Int) {
        if (n == 15) {
            nextPc = if ((cpsr and FLAG_T) != 0) value and 1.inv() else value and 3.inv()
        } else {
            r[n] = value
        }
    }

    private fun bx(value: Int) {
        if ((value and 1) != 0) {
            cpsr = cpsr or FLAG_T
            nextPc = value and 1.inv()
        } else {
            cpsr = cpsr and FLAG_T.inv()
            nextPc = value and 3.inv()
        }
    }

    private fun exceptionReturn(target: Int) {
        val saved = spsr()
        writeCpsr(saved)
        nextPc = if ((cpsr and FLAG_T) != 0) target and 1.inv() else target and 3.inv()
    }

    private fun userReg(n: Int): Int {
        val b = bank(cpsr and 0x1F)
        return when {
            n in 8..12 && b == 1 -> usrR8To12[n - 8]
            (n == 13 || n == 14) && b != 0 -> bankedR13R14[n - 13]
            else -> r[n]
        }
    }

    private fun setUserReg(n: Int, value: Int) {
        val b = bank(cpsr and 0x1F)
        when {
            n in 8..12 && b == 1 -> usrR8To12[n - 8] = value
            (n == 13 || n == 14) && b != 0 -> bankedR13R14[n - 13] = value
            n == 15 -> setReg(15, value)
            else -> r[n] = value
        }
    }

    /**
     * Barrel shifter with immediate shift amount (`0..31`).
     * Encodes ARM rules: LSR #0 -> #32, ASR #0 -> #32, ROR #0 -> RRX.
     * Writes carry-out into [shiftC].
     */
    private fun shiftImm(value: Int, typ: Int, amt: Int): Int {
        val c = (cpsr and FLAG_C) != 0
        return when (typ) {
            0 -> if (amt == 0) {
                shiftC = c
                value
            } else {
                shiftC = ((value ushr (32 - amt)) and 1) != 0
                value shl amt
            }
            1 -> if (amt == 0) {
                shiftC = (value ushr 31) != 0
                0
            } else {
                shiftC = ((value ushr (amt - 1)) and 1) != 0
                value ushr amt
            }
            2 -> if (amt == 0) {
                shiftC = (value ushr 31) != 0
                value shr 31
            } else {
                shiftC = ((value ushr (amt - 1)) and 1) != 0
                value shr amt
            }
            else -> if (amt == 0) {
                shiftC = (value and 1) != 0
                (if (c) FLAG_N else 0) or (value ushr 1)
            } else {
                shiftC = ((value ushr (amt - 1)) and 1) != 0
                Integer.rotateRight(value, amt)
            }
        }
    }

    /**
     * Barrel shifter with register-specified shift amount (`0..255`).
     * Writes carry-out into [shiftC].
     */
    private fun shiftReg(value: Int, typ: Int, amt: Int): Int {
        val c = (cpsr and FLAG_C) != 0
        if (amt == 0) {
            shiftC = c
            return value
        }
        return when (typ) {
            0 -> when {
                amt < 32 -> {
                    shiftC = ((value ushr (32 - amt)) and 1) != 0
                    value shl amt
                }
                amt == 32 -> {
                    shiftC = (value and 1) != 0
                    0
                }
                else -> {
                    shiftC = false
                    0
                }
            }
            1 -> when {
                amt < 32 -> {
                    shiftC = ((value ushr (amt - 1)) and 1) != 0
                    value ushr amt
                }
                amt == 32 -> {
                    shiftC = (value ushr 31) != 0
                    0
                }
                else -> {
                    shiftC = false
                    0
                }
            }
            2 -> if (amt < 32) {
                shiftC = ((value ushr (amt - 1)) and 1) != 0
                value shr amt
            } else {
                shiftC = (value ushr 31) != 0
                value shr 31
            }
            else -> {
                val a = amt and 31
                if (a == 0) {
                    shiftC = (value ushr 31) != 0
                    value
                } else {
                    shiftC = ((value ushr (a - 1)) and 1) != 0
                    Integer.rotateRight(value, a)
                }
            }
        }
    }

    // --- Execution -----------------------------------------------------------

    /** Execute a single ARM or Thumb instruction. */
    fun step(bus: ArmBus) {
        if ((cpsr and FLAG_T) != 0) {
            val pc = r[15]
            val op = bus.fetch16(pc) and 0xFFFF
            r[15] = pc + 4
            nextPc = pc + 2
            execThumb(bus, op, pc)
        } else {
            val pc = r[15]
            val op = bus.fetch32(pc)
            r[15] = pc + 8
            nextPc = pc + 4
            val c = op ushr 28
            if (c == 0xF) {
                execArmUncond(op, pc)
            } else if (c == 0xE || cond(c)) {
                execArm(bus, op, pc)
            }
        }
        r[15] = nextPc
    }

    private fun undefined(op: Int, pc: Int) {
        fault = ArmFault.Undefined(pc, op, thumb())
        nextPc = pc
    }

    private fun execArmUncond(op: Int, pc: Int) {
        if ((op and 0x0E00_0000) == 0x0A00_0000) {
            // BLX immediate: switch to Thumb; H bit (bit 24) adds 2 bytes
            val off = ((op and 0x00FF_FFFF) shl 8) shr 6
            val target = (pc + 8 + off) or ((op ushr 23) and 2)
            r[14] = pc + 4
            cpsr = cpsr or FLAG_T
            nextPc = target
        } else if ((op and 0x0D70_F000) == 0x0550_F000) {
            // PLD: cache preload hint (NOP)
        } else {
            undefined(op, pc)
        }
    }

    private fun execArm(bus: ArmBus, op: Int, pc: Int) {
        when ((op ushr 25) and 7) {
            0 -> {
                if ((op and 0x90) == 0x90) {
                    if ((op and 0x60) == 0) {
                        when {
                            (op and 0x0F80_0000) == 0x0000_0000 -> armMul(op)
                            (op and 0x0F80_0000) == 0x0080_0000 -> armMulLong(op)
                            (op and 0x0FB0_0FF0) == 0x0100_0090 -> armSwap(bus, op)
                            else -> undefined(op, pc)
                        }
                    } else {
                        armExtraLoadStore(bus, op, pc)
                    }
                } else if ((op and 0x0190_0000) == 0x0100_0000) {
                    armMisc(op, pc)
                } else {
                    armData(op)
                }
            }
            1 -> {
                if ((op and 0x0190_0000) == 0x0100_0000) {
                    if ((op and 0x0020_0000) != 0) {
                        // MSR immediate
                        val imm = Integer.rotateRight(op and 0xFF, ((op ushr 8) and 15) * 2)
                        msr((op and (1 shl 22)) != 0, (op ushr 16) and 15, imm)
                    } else {
                        undefined(op, pc)
                    }
                } else {
                    armData(op)
                }
            }
            2 -> armLoadStore(bus, op)
            3 -> {
                if ((op and 0x10) != 0) {
                    undefined(op, pc)
                } else {
                    armLoadStore(bus, op)
                }
            }
            4 -> armBlock(bus, op)
            5 -> {
                val off = ((op and 0x00FF_FFFF) shl 8) shr 6
                if ((op and (1 shl 24)) != 0) {
                    r[14] = pc + 4
                }
                nextPc = pc + 8 + off
            }
            6 -> {
                // LDC/STC: ignored (no memory-accessing coprocessors)
            }
            else -> {
                if ((op and (1 shl 24)) != 0) {
                    fault = ArmFault.SoftwareInterrupt(pc)
                    nextPc = pc
                } else if ((op and 0x10) != 0 && (op and (1 shl 20)) != 0) {
                    // MRC: read 0, except CP15 Main ID register
                    val rd = (op ushr 12) and 15
                    val cp = (op ushr 8) and 15
                    val crn = (op ushr 16) and 15
                    val value = if (cp == 15 && crn == 0) CP15_MAIN_ID else 0
                    if (rd == 15) {
                        cpsr = (cpsr and 0x0FFF_FFFF) or (value and 0xF000_0000.toInt())
                    } else {
                        r[rd] = value
                    }
                }
                // MCR / CDP: cache & MMU maintenance stubs (NOP)
            }
        }
    }

    private fun armData(op: Int) {
        val s = (op and (1 shl 20)) != 0
        val rn = (op ushr 16) and 15
        val rd = (op ushr 12) and 15
        val a: Int
        val b: Int
        val sc: Boolean

        if ((op and (1 shl 25)) != 0) {
            val rot = ((op ushr 8) and 15) * 2
            val v = Integer.rotateRight(op and 0xFF, rot)
            sc = if (rot == 0) (cpsr and FLAG_C) != 0 else (v ushr 31) != 0
            b = v
            a = r[rn]
        } else if ((op and 0x10) != 0) {
            // Register-specified shift: r15 as operand reads pc + 12
            val rm = op and 15
            val rs = (op ushr 8) and 15
            val rsVal = if (rs == 15) r[15] + 4 else r[rs]
            val rmVal = if (rm == 15) r[15] + 4 else r[rm]
            b = shiftReg(rmVal, (op ushr 5) and 3, rsVal and 0xFF)
            sc = shiftC
            a = if (rn == 15) r[15] + 4 else r[rn]
        } else {
            b = shiftImm(r[op and 15], (op ushr 5) and 3, (op ushr 7) and 31)
            sc = shiftC
            a = r[rn]
        }

        val cin = carryBit()
        val opc = (op ushr 21) and 15
        val res: Int
        val write: Boolean
        when (opc) {
            0x0, 0x8 -> {
                res = a and b
                write = opc == 0x0
            }
            0x1, 0x9 -> {
                res = a xor b
                write = opc == 0x1
            }
            0xC -> {
                res = a or b
                write = true
            }
            0xD -> {
                res = b
                write = true
            }
            0xE -> {
                res = a and b.inv()
                write = true
            }
            0xF -> {
                res = b.inv()
                write = true
            }
            else -> {
                val arith = when (opc) {
                    0x2, 0xA -> subWithCarry(a, b, 1)
                    0x3 -> subWithCarry(b, a, 1)
                    0x4, 0xB -> addWithCarry(a, b, 0)
                    0x5 -> addWithCarry(a, b, cin)
                    0x6 -> subWithCarry(a, b, cin)
                    else -> subWithCarry(b, a, cin) // RSC (0x7)
                }
                if (s && (rd != 15 || opc >= 0x8)) {
                    setNzcv(arith, aluC, aluV)
                }
                if (opc < 0x8) {
                    writeDataResult(rd, arith, s)
                }
                return
            }
        }
        if (s && (rd != 15 || !write)) {
            setNzc(res, sc)
        }
        if (write) {
            writeDataResult(rd, res, s)
        }
    }

    private fun writeDataResult(rd: Int, res: Int, s: Boolean) {
        if (rd == 15) {
            if (s) {
                exceptionReturn(res)
            } else {
                nextPc = res and 3.inv()
            }
        } else {
            r[rd] = res
        }
    }

    private fun armMul(op: Int) {
        val rd = (op ushr 16) and 15
        val rn = (op ushr 12) and 15
        val rs = (op ushr 8) and 15
        val rm = op and 15
        var res = r[rm] * r[rs]
        if ((op and (1 shl 21)) != 0) {
            res += r[rn]
        }
        if ((op and (1 shl 20)) != 0) {
            setNz(res)
        }
        setReg(rd, res)
    }

    private fun armMulLong(op: Int) {
        val hi = (op ushr 16) and 15
        val lo = (op ushr 12) and 15
        val rs = (op ushr 8) and 15
        val rm = op and 15
        val signed = (op and (1 shl 22)) != 0
        var res: Long = if (signed) {
            r[rm].toLong() * r[rs].toLong()
        } else {
            (r[rm].toLong() and 0xFFFF_FFFFL) * (r[rs].toLong() and 0xFFFF_FFFFL)
        }
        if ((op and (1 shl 21)) != 0) {
            val acc = ((r[hi].toLong() and 0xFFFF_FFFFL) shl 32) or (r[lo].toLong() and 0xFFFF_FFFFL)
            res += acc
        }
        if ((op and (1 shl 20)) != 0) {
            cpsr = (cpsr and (FLAG_N or FLAG_Z).inv()) or
                ((res ushr 32).toInt() and FLAG_N) or
                if (res == 0L) FLAG_Z else 0
        }
        setReg(lo, res.toInt())
        setReg(hi, (res ushr 32).toInt())
    }

    private fun armSwap(bus: ArmBus, op: Int) {
        val rn = (op ushr 16) and 15
        val rd = (op ushr 12) and 15
        val rm = op and 15
        val addr = r[rn]
        val newVal = r[rm]
        if ((op and (1 shl 22)) != 0) {
            val old = bus.read8(addr) and 0xFF
            bus.write8(addr, newVal and 0xFF)
            setReg(rd, old)
        } else {
            val old = Integer.rotateRight(bus.read32(addr and 3.inv()), (addr and 3) * 8)
            bus.write32(addr and 3.inv(), newVal)
            setReg(rd, old)
        }
    }

    private fun armMisc(op: Int, pc: Int) {
        val rd = (op ushr 12) and 15
        val rm = op and 15
        when {
            (op and 0x0FBF_0FFF) == 0x010F_0000 -> {
                val v = if ((op and (1 shl 22)) != 0) spsr() else cpsr
                setReg(rd, v)
            }
            (op and 0x0FB0_FFF0) == 0x0120_F000 -> {
                msr((op and (1 shl 22)) != 0, (op ushr 16) and 15, r[rm])
            }
            (op and 0x0FFF_FFF0) == 0x012F_FF10 -> {
                bx(r[rm])
            }
            (op and 0x0FFF_FFF0) == 0x012F_FF30 -> {
                val target = r[rm]
                r[14] = pc + 4
                bx(target)
            }
            (op and 0x0FFF_0FF0) == 0x016F_0F10 -> {
                setReg(rd, Integer.numberOfLeadingZeros(r[rm]))
            }
            (op and 0x0FF0_00F0) == 0x0120_0070 -> {
                fault = ArmFault.Breakpoint(pc)
                nextPc = pc
            }
            (op and 0x0F90_0FF0) == 0x0100_0050 -> armQadd(op)
            (op and 0x0F90_0090) == 0x0100_0080 -> armDspMul(op)
            else -> undefined(op, pc)
        }
    }

    private fun msr(toSpsr: Boolean, fields: Int, value: Int) {
        var mask = 0
        if ((fields and 1) != 0) mask = mask or 0x0000_00FF
        if ((fields and 2) != 0) mask = mask or 0x0000_FF00
        if ((fields and 4) != 0) mask = mask or 0x00FF_0000
        if ((fields and 8) != 0) mask = mask or 0xFF00_0000.toInt()
        if (toSpsr) {
            if (bank(cpsr and 0x1F) != 0) {
                val s = spsr()
                setSpsr((s and mask.inv()) or (value and mask))
            }
        } else {
            if ((cpsr and 0x1F) == MODE_USR) {
                mask = mask and 0xFF00_0000.toInt()
            }
            mask = mask and FLAG_T.inv() // T bit only changes via branching
            val newVal = (cpsr and mask.inv()) or (value and mask)
            writeCpsr(newVal)
        }
    }

    private fun satAdd(a: Int, b: Int): Int {
        val sum = a.toLong() + b.toLong()
        return when {
            sum > Int.MAX_VALUE.toLong() -> {
                cpsr = cpsr or FLAG_Q
                Int.MAX_VALUE
            }
            sum < Int.MIN_VALUE.toLong() -> {
                cpsr = cpsr or FLAG_Q
                Int.MIN_VALUE
            }
            else -> sum.toInt()
        }
    }

    private fun satSub(a: Int, b: Int): Int {
        val diff = a.toLong() - b.toLong()
        return when {
            diff > Int.MAX_VALUE.toLong() -> {
                cpsr = cpsr or FLAG_Q
                Int.MAX_VALUE
            }
            diff < Int.MIN_VALUE.toLong() -> {
                cpsr = cpsr or FLAG_Q
                Int.MIN_VALUE
            }
            else -> diff.toInt()
        }
    }

    /** QADD, QSUB, QDADD, QDSUB */
    private fun armQadd(op: Int) {
        val rn = (op ushr 16) and 15
        val rd = (op ushr 12) and 15
        val rm = op and 15
        val a = r[rm]
        var b = r[rn]
        if ((op and (1 shl 22)) != 0) {
            b = satAdd(b, b)
        }
        val res = if ((op and (1 shl 21)) != 0) satSub(a, b) else satAdd(a, b)
        setReg(rd, res)
    }

    /** SMLAxy, SMLAWy, SMULWy, SMLALxy, SMULxy */
    private fun armDspMul(op: Int) {
        val rd = (op ushr 16) and 15
        val rn = (op ushr 12) and 15
        val rs = (op ushr 8) and 15
        val rm = op and 15
        val x = (op ushr 5) and 1
        val y = (op ushr 6) and 1
        val rmHalf = (if (x != 0) (r[rm] ushr 16) else r[rm]).toShort().toInt()
        val rsHalf = (if (y != 0) (r[rs] ushr 16) else r[rs]).toShort().toInt()
        when ((op ushr 21) and 3) {
            0 -> {
                val p = rmHalf * rsHalf
                val sum = p.toLong() + r[rn].toLong()
                if (sum < Int.MIN_VALUE.toLong() || sum > Int.MAX_VALUE.toLong()) {
                    cpsr = cpsr or FLAG_Q
                }
                setReg(rd, sum.toInt())
            }
            1 -> {
                val p = ((r[rm].toLong() * rsHalf.toLong()) shr 16).toInt()
                if (x == 0) {
                    val sum = p.toLong() + r[rn].toLong()
                    if (sum < Int.MIN_VALUE.toLong() || sum > Int.MAX_VALUE.toLong()) {
                        cpsr = cpsr or FLAG_Q
                    }
                    setReg(rd, sum.toInt())
                } else {
                    setReg(rd, p)
                }
            }
            2 -> {
                val p = (rmHalf * rsHalf).toLong()
                val acc = ((r[rd].toLong() and 0xFFFF_FFFFL) shl 32) or (r[rn].toLong() and 0xFFFF_FFFFL)
                val res = acc + p
                setReg(rn, res.toInt())
                setReg(rd, (res ushr 32).toInt())
            }
            else -> {
                setReg(rd, rmHalf * rsHalf)
            }
        }
    }

    private fun armLoadStore(bus: ArmBus, op: Int) {
        val rn = (op ushr 16) and 15
        val rd = (op ushr 12) and 15
        val off = if ((op and (1 shl 25)) == 0) {
            op and 0xFFF
        } else {
            shiftImm(r[op and 15], (op ushr 5) and 3, (op ushr 7) and 31)
        }
        val base = r[rn]
        val moved = if ((op and (1 shl 23)) != 0) base + off else base - off
        val pre = (op and (1 shl 24)) != 0
        val addr = if (pre) moved else base
        val writeback = !pre || (op and (1 shl 21)) != 0
        val isByte = (op and (1 shl 22)) != 0
        if ((op and (1 shl 20)) != 0) {
            val value = if (isByte) {
                bus.read8(addr) and 0xFF
            } else {
                Integer.rotateRight(bus.read32(addr and 3.inv()), (addr and 3) * 8)
            }
            if (writeback) {
                setReg(rn, moved)
            }
            if (rd == 15) {
                bx(value)
            } else {
                r[rd] = value
            }
        } else {
            val value = r[rd]
            if (isByte) {
                bus.write8(addr, value and 0xFF)
            } else {
                bus.write32(addr and 3.inv(), value)
            }
            if (writeback) {
                setReg(rn, moved)
            }
        }
    }

    private fun armExtraLoadStore(bus: ArmBus, op: Int, pc: Int) {
        val rn = (op ushr 16) and 15
        val rd = (op ushr 12) and 15
        val off = if ((op and (1 shl 22)) != 0) {
            ((op ushr 4) and 0xF0) or (op and 0xF)
        } else {
            r[op and 15]
        }
        val base = r[rn]
        val moved = if ((op and (1 shl 23)) != 0) base + off else base - off
        val pre = (op and (1 shl 24)) != 0
        val addr = if (pre) moved else base
        val writeback = !pre || (op and (1 shl 21)) != 0
        val load = (op and (1 shl 20)) != 0
        val sh = (op ushr 5) and 3

        if (load) {
            val value = when (sh) {
                1 -> bus.read16(addr and 1.inv()) and 0xFFFF
                2 -> bus.read8(addr).toByte().toInt()
                else -> bus.read16(addr and 1.inv()).toShort().toInt()
            }
            if (writeback) setReg(rn, moved)
            setReg(rd, value)
        } else {
            when (sh) {
                1 -> {
                    bus.write16(addr and 1.inv(), r[rd] and 0xFFFF)
                    if (writeback) setReg(rn, moved)
                }
                2 -> {
                    if ((rd and 1) != 0) {
                        undefined(op, pc)
                        return
                    }
                    val aligned = addr and 3.inv()
                    val lo = bus.read32(aligned)
                    val hi = bus.read32(aligned + 4)
                    if (writeback) setReg(rn, moved)
                    setReg(rd, lo)
                    setReg(rd + 1, hi)
                }
                else -> {
                    if ((rd and 1) != 0) {
                        undefined(op, pc)
                        return
                    }
                    val aligned = addr and 3.inv()
                    bus.write32(aligned, r[rd])
                    bus.write32(aligned + 4, r[rd + 1])
                    if (writeback) setReg(rn, moved)
                }
            }
        }
    }

    private fun armBlock(bus: ArmBus, op: Int) {
        val rn = (op ushr 16) and 15
        val list = op and 0xFFFF
        val n = Integer.bitCount(list)
        val base = r[rn]
        val up = (op and (1 shl 23)) != 0
        val pre = (op and (1 shl 24)) != 0
        val start: Int
        val end: Int
        if (up) {
            end = base + 4 * n
            start = if (pre) base + 4 else base
        } else {
            end = base - 4 * n
            start = if (pre) end else end + 4
        }
        val s = (op and (1 shl 22)) != 0
        val writeback = (op and (1 shl 21)) != 0
        var addr = start and 3.inv()

        if ((op and (1 shl 20)) != 0) {
            val user = s && (list and 0x8000) == 0
            if (writeback) {
                setReg(rn, end)
            }
            for (i in 0 until 16) {
                if ((list and (1 shl i)) == 0) continue
                val v = bus.read32(addr)
                addr += 4
                when {
                    i == 15 -> if (s) exceptionReturn(v) else bx(v)
                    user -> setUserReg(i, v)
                    else -> r[i] = v
                }
            }
        } else {
            for (i in 0 until 16) {
                if ((list and (1 shl i)) == 0) continue
                val v = if (s) userReg(i) else r[i]
                bus.write32(addr, v)
                addr += 4
            }
            if (writeback) {
                setReg(rn, end)
            }
        }
    }

    // --- Thumb ---------------------------------------------------------------

    private fun execThumb(bus: ArmBus, op: Int, pc: Int) {
        when (op ushr 11) {
            0x00, 0x01, 0x02 -> {
                val rd = op and 7
                val v = shiftImm(r[(op ushr 3) and 7], op ushr 11, (op ushr 6) and 31)
                r[rd] = v
                setNzc(v, shiftC)
            }
            0x03 -> {
                val rd = op and 7
                val a = r[(op ushr 3) and 7]
                val n = (op ushr 6) and 7
                val b = if ((op and (1 shl 10)) != 0) n else r[n]
                val res = if ((op and (1 shl 9)) != 0) subWithCarry(a, b, 1) else addWithCarry(a, b, 0)
                r[rd] = res
                setNzcv(res, aluC, aluV)
            }
            0x04, 0x05, 0x06, 0x07 -> {
                val rd = (op ushr 8) and 7
                val imm = op and 0xFF
                when ((op ushr 11) and 3) {
                    0 -> {
                        r[rd] = imm
                        setNz(imm)
                    }
                    1 -> {
                        val res = subWithCarry(r[rd], imm, 1)
                        setNzcv(res, aluC, aluV)
                    }
                    2 -> {
                        val res = addWithCarry(r[rd], imm, 0)
                        r[rd] = res
                        setNzcv(res, aluC, aluV)
                    }
                    else -> {
                        val res = subWithCarry(r[rd], imm, 1)
                        r[rd] = res
                        setNzcv(res, aluC, aluV)
                    }
                }
            }
            0x08 -> {
                if ((op and 0x400) == 0) thumbAlu(op) else thumbHi(op, pc)
            }
            0x09 -> {
                val rd = (op ushr 8) and 7
                val addr = (r[15] and 3.inv()) + ((op and 0xFF) shl 2)
                r[rd] = bus.read32(addr)
            }
            0x0A, 0x0B -> {
                val rd = op and 7
                val addr = r[(op ushr 3) and 7] + r[(op ushr 6) and 7]
                when ((op ushr 9) and 7) {
                    0 -> bus.write32(addr and 3.inv(), r[rd])
                    1 -> bus.write16(addr and 1.inv(), r[rd] and 0xFFFF)
                    2 -> bus.write8(addr, r[rd] and 0xFF)
                    3 -> r[rd] = bus.read8(addr).toByte().toInt()
                    4 -> r[rd] = Integer.rotateRight(bus.read32(addr and 3.inv()), (addr and 3) * 8)
                    5 -> r[rd] = bus.read16(addr and 1.inv()) and 0xFFFF
                    6 -> r[rd] = bus.read8(addr) and 0xFF
                    else -> r[rd] = bus.read16(addr and 1.inv()).toShort().toInt()
                }
            }
            0x0C, 0x0D, 0x0E, 0x0F -> {
                val rd = op and 7
                val base = r[(op ushr 3) and 7]
                val imm = (op ushr 6) and 31
                val isByte = (op and (1 shl 12)) != 0
                val addr = base + if (isByte) imm else (imm shl 2)
                val isLoad = (op and (1 shl 11)) != 0
                if (isByte) {
                    if (isLoad) r[rd] = bus.read8(addr) and 0xFF
                    else bus.write8(addr, r[rd] and 0xFF)
                } else {
                    if (isLoad) r[rd] = Integer.rotateRight(bus.read32(addr and 3.inv()), (addr and 3) * 8)
                    else bus.write32(addr and 3.inv(), r[rd])
                }
            }
            0x10, 0x11 -> {
                val rd = op and 7
                val addr = r[(op ushr 3) and 7] + (((op ushr 6) and 31) shl 1)
                if ((op and (1 shl 11)) != 0) {
                    r[rd] = bus.read16(addr and 1.inv()) and 0xFFFF
                } else {
                    bus.write16(addr and 1.inv(), r[rd] and 0xFFFF)
                }
            }
            0x12, 0x13 -> {
                val rd = (op ushr 8) and 7
                val addr = r[13] + ((op and 0xFF) shl 2)
                if ((op and (1 shl 11)) != 0) {
                    r[rd] = Integer.rotateRight(bus.read32(addr and 3.inv()), (addr and 3) * 8)
                } else {
                    bus.write32(addr and 3.inv(), r[rd])
                }
            }
            0x14, 0x15 -> {
                val rd = (op ushr 8) and 7
                val base = if ((op and (1 shl 11)) != 0) r[13] else (r[15] and 3.inv())
                r[rd] = base + ((op and 0xFF) shl 2)
            }
            0x16, 0x17 -> thumbMisc(bus, op, pc)
            0x18, 0x19 -> {
                val rb = (op ushr 8) and 7
                val list = op and 0xFF
                var addr = r[rb]
                val end = addr + 4 * Integer.bitCount(list)
                if ((op and (1 shl 11)) != 0) {
                    for (i in 0 until 8) {
                        if ((list and (1 shl i)) != 0) {
                            r[i] = bus.read32(addr and 3.inv())
                            addr += 4
                        }
                    }
                    if ((list and (1 shl rb)) == 0) {
                        r[rb] = end
                    }
                } else {
                    for (i in 0 until 8) {
                        if ((list and (1 shl i)) != 0) {
                            bus.write32(addr and 3.inv(), r[i])
                            addr += 4
                        }
                    }
                    r[rb] = end
                }
            }
            0x1A, 0x1B -> {
                val c = (op ushr 8) and 15
                when {
                    c == 0xF -> {
                        fault = ArmFault.SoftwareInterrupt(pc)
                        nextPc = pc
                    }
                    c == 0xE -> undefined(op, pc)
                    cond(c) -> {
                        val off = (op and 0xFF).toByte().toInt() shl 1
                        nextPc = r[15] + off
                    }
                }
            }
            0x1C -> {
                val off = ((op and 0x7FF) shl 21) shr 20
                nextPc = r[15] + off
            }
            0x1D -> thumbBlSuffix(op, pc)
            0x1E -> {
                // BL/BLX prefix; execute paired suffix in one step (matching Unicorn/QEMU/nijiiro-egg)
                val off = ((op and 0x7FF) shl 21) shr 9
                r[14] = r[15] + off
                val nextOp = bus.fetch16(pc + 2) and 0xFFFF
                val hi5 = nextOp ushr 11
                if (hi5 == 0x1F || (hi5 == 0x1D && (nextOp and 1) == 0)) {
                    thumbBlSuffix(nextOp, pc + 2)
                }
            }
            else -> thumbBlSuffix(op, pc)
        }
    }

    private fun thumbBlSuffix(op: Int, pc: Int) {
        val target = r[14] + ((op and 0x7FF) shl 1)
        if ((op ushr 11) == 0x1D) {
            if ((op and 1) != 0) {
                undefined(op, pc)
                return
            }
            cpsr = cpsr and FLAG_T.inv()
            nextPc = target and 3.inv()
        } else {
            nextPc = target and 1.inv()
        }
        r[14] = (pc + 2) or 1
    }

    private fun thumbAlu(op: Int) {
        val rd = op and 7
        val rm = (op ushr 3) and 7
        val a = r[rd]
        val b = r[rm]
        when ((op ushr 6) and 15) {
            0x0 -> {
                val res = a and b
                r[rd] = res
                setNz(res)
            }
            0x1 -> {
                val res = a xor b
                r[rd] = res
                setNz(res)
            }
            0x2 -> {
                val res = shiftReg(a, 0, b and 0xFF)
                r[rd] = res
                setNzc(res, shiftC)
            }
            0x3 -> {
                val res = shiftReg(a, 1, b and 0xFF)
                r[rd] = res
                setNzc(res, shiftC)
            }
            0x4 -> {
                val res = shiftReg(a, 2, b and 0xFF)
                r[rd] = res
                setNzc(res, shiftC)
            }
            0x5 -> {
                val res = addWithCarry(a, b, carryBit())
                r[rd] = res
                setNzcv(res, aluC, aluV)
            }
            0x6 -> {
                val res = subWithCarry(a, b, carryBit())
                r[rd] = res
                setNzcv(res, aluC, aluV)
            }
            0x7 -> {
                val res = shiftReg(a, 3, b and 0xFF)
                r[rd] = res
                setNzc(res, shiftC)
            }
            0x8 -> setNz(a and b)
            0x9 -> {
                val res = subWithCarry(0, b, 1)
                r[rd] = res
                setNzcv(res, aluC, aluV)
            }
            0xA -> {
                val res = subWithCarry(a, b, 1)
                setNzcv(res, aluC, aluV)
            }
            0xB -> {
                val res = addWithCarry(a, b, 0)
                setNzcv(res, aluC, aluV)
            }
            0xC -> {
                val res = a or b
                r[rd] = res
                setNz(res)
            }
            0xD -> {
                val res = a * b
                r[rd] = res
                setNz(res)
            }
            0xE -> {
                val res = a and b.inv()
                r[rd] = res
                setNz(res)
            }
            else -> {
                val res = b.inv()
                r[rd] = res
                setNz(res)
            }
        }
    }

    private fun thumbHi(op: Int, pc: Int) {
        val rd = (op and 7) or ((op ushr 4) and 8)
        val rm = (op ushr 3) and 15
        val b = r[rm]
        when ((op ushr 8) and 3) {
            0 -> setReg(rd, r[rd] + b)
            1 -> {
                val res = subWithCarry(r[rd], b, 1)
                setNzcv(res, aluC, aluV)
            }
            2 -> setReg(rd, b)
            else -> {
                if ((op and 0x80) != 0) {
                    r[14] = (pc + 2) or 1
                }
                bx(b)
            }
        }
    }

    private fun thumbMisc(bus: ArmBus, op: Int, pc: Int) {
        when {
            (op and 0xFF00) == 0xB000 -> {
                val imm = (op and 0x7F) shl 2
                r[13] = if ((op and 0x80) != 0) r[13] - imm else r[13] + imm
            }
            (op and 0xF600) == 0xB400 -> {
                val list = op and 0xFF
                val extra = (op and 0x100) != 0
                val n = Integer.bitCount(list) + if (extra) 1 else 0
                if ((op and (1 shl 11)) != 0) {
                    // POP {list, pc}
                    var addr = r[13]
                    for (i in 0 until 8) {
                        if ((list and (1 shl i)) != 0) {
                            r[i] = bus.read32(addr and 3.inv())
                            addr += 4
                        }
                    }
                    if (extra) {
                        val v = bus.read32(addr and 3.inv())
                        bx(v)
                    }
                    r[13] = r[13] + 4 * n
                } else {
                    // PUSH {list, lr}
                    val start = r[13] - 4 * n
                    var addr = start
                    for (i in 0 until 8) {
                        if ((list and (1 shl i)) != 0) {
                            bus.write32(addr and 3.inv(), r[i])
                            addr += 4
                        }
                    }
                    if (extra) {
                        bus.write32(addr and 3.inv(), r[14])
                    }
                    r[13] = start
                }
            }
            (op and 0xFF00) == 0xBE00 -> {
                fault = ArmFault.Breakpoint(pc)
                nextPc = pc
            }
            else -> undefined(op, pc)
        }
    }
}

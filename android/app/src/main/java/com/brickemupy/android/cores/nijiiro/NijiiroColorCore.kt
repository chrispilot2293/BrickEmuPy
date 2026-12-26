package com.brickemupy.android.cores.nijiiro

import com.brickemupy.android.cores.KotlinAudioBatchBuilder
import com.brickemupy.android.cores.KotlinColorCore
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

// --- Machine Execution Outcomes & HLE Machine (machine.rs) -------------------

enum class NijiiroOutcome {
    LIMIT,
    POWER_OFF,
    BLUETOOTH,
    INFRARED,
    BLE_FAIL,
    CRASH,
    STUCK
}

/**
 * Complete Tamagotchi ON / Meets (GPBT03 + ARM926EJ-S) machine ported from `machine.rs`.
 * Includes hardware interrupts, idle-loop skipping, firmware pattern hooks (HLE flash write,
 * halfword save loop, spin-loop acceleration, printf log, BLE/IR guards), clock refresh,
 * and deep-sleep / alarm-wake power cycling.
 */
class NijiiroMachine(
    /** Original unmodified 8 MiB ROM dump. */
    val image: ByteArray,
    flash: ByteArray,
    rtcSeconds: Double
) {
    companion object {
        const val CPU_HZ: Double = 96_000_000.0
        const val RESET_PC: Int = 0x2000_0048
        const val IRQ_VECTOR: Int = 0x2000_03C4
        const val CALL_RETURN: Int = 0x207F_FFF0

        private const val SLICE: Long = 1_000L
        private const val IDLE_PROBE: Long = 10_000L
        private const val IDLE_PASSES: Int = 3
        private const val IDLE_BACKOFF: Int = 20
        private const val STUCK_INSNS: Long = 200_000_000L

        private const val HOOK_PRINTF = 1
        private const val HOOK_SPI2_TRANSFER = 2
        private const val HOOK_BLE_FAIL = 3
        internal const val HOOK_FLASH_WRITE = 4
        internal const val HOOK_SAVE_LOOP = 5
        private const val HOOK_RAND = 6
        private const val HOOK_SPIN = 7

        private const val HOOK_BITS: Int = (NijiiroConst.RAM_SIZE + NijiiroConst.SRAM_SIZE) / 2

        private fun hookBit(pc: Int): Int {
            if ((pc ushr 24) == 0x20) {
                return (pc and 0x00FF_FFFF) ushr 1
            }
            val so = pc - NijiiroConst.SRAM_BASE
            if (so >= 0 && so < NijiiroConst.SRAM_SIZE) {
                return (NijiiroConst.RAM_SIZE ushr 1) + (so ushr 1)
            }
            return -1
        }
    }

    var cpu: Arm926Cpu = Arm926Cpu()
    var sys: Gpbt03Sys = Gpbt03Sys(flash)

    var executed: Long = 0L
    var irqs: Long = 0L
    var idleSkip: Boolean = true
    var idleSkipped: Long = 0L
    var neverSleep: Boolean = false
    private var idleResetAt: Double = 0.0
    var idleCounter: Int? = null
    private var clockRefresh: Int? = null
    internal var clockMinute: Long? = null
    var stopOnBluetooth: Boolean = false
    var alarmWake: Boolean = false
    var bluetoothUsed: Boolean = false
    var bleFailed: Boolean = false
    val log: ArrayList<String> = ArrayList()

    private var hookAddrs: IntArray = IntArray(32)
    private var hookKinds: IntArray = IntArray(32)
    private var hookCount: Int = 0
    private val hookPages: LongArray = LongArray(HOOK_BITS / 64)

    private val saveCheck: IntArray = IntArray(3)
    private var saveLoopAddr: Int = 0
    var flashHle: Int? = null
    private var spinSkipped: Long = 0L
    private var probeWait: Int = 0
    val probeStats: LongArray = LongArray(5)

    // Preallocated scratch buffers to avoid allocations during hot loops.
    private val wantRegs = IntArray(17)
    private val curRegs = IntArray(17)
    private val savedCpu = Arm926Cpu()
    private var flashScratch = ByteArray(4096)

    init {
        sys.rtc.baseTicks = (rtcSeconds * 32768.0).toLong()
        cpu.r[15] = RESET_PC
        installRomSignatures()
    }

    private fun installRomSignatures() {
        idleCounter = NijiiroSigs.findIdleCounter(image)
        clockRefresh = NijiiroSigs.findCode(image, NijiiroSigs.CLOCK_REFRESH_SIG, NijiiroSigs.CODE_END)
        NijiiroSigs.findCode(image, NijiiroSigs.PRINTF_STUB, 0x20_0000)?.let { addHook(it, HOOK_PRINTF) }
        NijiiroSigs.findCode(image, NijiiroSigs.SPI2_XFER_SIG, NijiiroSigs.CODE_END)?.let {
            addHook(it, HOOK_SPI2_TRANSFER)
        }
        NijiiroSigs.findBleFailLoop(image)?.let { addHook(it, HOOK_BLE_FAIL) }
        NijiiroSigs.findCode(image, NijiiroSigs.RAND_SIG, 0x20_0000)?.let { addHook(it, HOOK_RAND) }
        val spins = NijiiroSigs.PAT_SPIN_LOOP.findAll(image, 0, NijiiroSigs.CODE_END)
        for (o in spins) {
            addHook(NijiiroConst.FLASH_BASE + o, HOOK_SPIN)
        }
    }

    private fun addHook(addr: Int, kind: Int) {
        if (hookCount == hookAddrs.size) {
            hookAddrs = hookAddrs.copyOf(hookAddrs.size * 2)
            hookKinds = hookKinds.copyOf(hookKinds.size * 2)
        }
        hookAddrs[hookCount] = addr
        hookKinds[hookCount] = kind
        hookCount++
        val bit = hookBit(addr)
        if (bit >= 0) {
            hookPages[bit ushr 6] = hookPages[bit ushr 6] or (1L shl (bit and 63))
        }
    }

    internal fun removeHook(kind: Int) {
        var dst = 0
        for (i in 0 until hookCount) {
            if (hookKinds[i] != kind) {
                hookAddrs[dst] = hookAddrs[i]
                hookKinds[dst] = hookKinds[i]
                dst++
            }
        }
        hookCount = dst
        rebuildHookPages()
    }

    private fun rebuildHookPages() {
        hookPages.fill(0L)
        for (i in 0 until hookCount) {
            val bit = hookBit(hookAddrs[i])
            if (bit >= 0) {
                hookPages[bit ushr 6] = hookPages[bit ushr 6] or (1L shl (bit and 63))
            }
        }
    }

    private fun hookedPage(pc: Int): Boolean {
        val bit = hookBit(pc)
        return bit >= 0 && ((hookPages[bit ushr 6] ushr (bit and 63)) and 1L) != 0L
    }

    fun now(): Double = executed.toDouble() / CPU_HZ

    fun press(at: Double, key: NijiiroKey) {
        sys.keyScript.add(at to key)
    }

    // --- Firmware Hooks ------------------------------------------------------

    private fun runHook(pc: Int): Boolean {
        var kind = 0
        for (i in 0 until hookCount) {
            if (hookAddrs[i] == pc) {
                kind = hookKinds[i]
                break
            }
        }
        if (kind == 0) return false
        return when (kind) {
            HOOK_PRINTF -> {
                onPrintf()
                false
            }
            HOOK_RAND -> {
                sys.randState = cpu.r[0] + NijiiroSigs.RAND_STATE_OFF
                removeHook(HOOK_RAND)
                false
            }
            HOOK_SPIN -> {
                val n = cpu.r[3].toLong() and 0xFFFF_FFFFL
                if (n > 1L) {
                    cpu.r[3] = 1
                    spinSkipped += (n - 1L) * NijiiroSigs.SPIN_LOOP_INSNS
                }
                false
            }
            HOOK_BLE_FAIL -> {
                bleFailed = true
                sys.stop = true
                true
            }
            HOOK_SPI2_TRANSFER -> {
                if (!bluetoothUsed) {
                    bluetoothUsed = true
                    if (stopOnBluetooth) {
                        sys.stop = true
                        return true
                    }
                }
                val txlen = cpu.r[2].toLong() and 0xFFFF_FFFFL
                val rx = cpu.r[3]
                val sp = cpu.r[13]
                val lr = cpu.r[14]
                val rxlen = min(sys.peek32(sp).toLong() and 0xFFFF_FFFFL, txlen).toInt()
                if (rx != 0 && rxlen > 0) {
                    val idleByte = Gpbt03Sys.SPI2_IDLE and 0xFF
                    for (i in 0 until rxlen) {
                        sys.pokeByte(rx + i, idleByte)
                    }
                }
                cpu.r[0] = 0
                returnTo(lr)
                true
            }
            HOOK_FLASH_WRITE -> {
                val addr = cpu.r[0]
                val buf = cpu.r[1]
                val n = cpu.r[2].toLong() and 0xFFFF_FFFFL
                val lr = cpu.r[14]
                if (n != 0L) {
                    val off = (addr and 0xFF_FFFF) and (NijiiroConst.FLASH_SIZE - 1)
                    val len = min(n, (NijiiroConst.FLASH_SIZE - off).toLong()).toInt()
                    programFlash(off, buf, len)
                    sys.flash.writes++
                }
                cpu.r[0] = 0
                returnTo(lr)
                true
            }
            HOOK_SAVE_LOOP -> saveLoopHle()
            else -> false
        }
    }

    private fun returnTo(lr: Int) {
        if ((lr and 1) != 0) {
            cpu.cpsr = cpu.cpsr or Arm926Cpu.FLAG_T
            cpu.r[15] = lr and 1.inv()
        } else {
            cpu.cpsr = cpu.cpsr and Arm926Cpu.FLAG_T.inv()
            cpu.r[15] = lr and 3.inv()
        }
    }

    private fun programFlash(off: Int, src: Int, len: Int) {
        if (flashScratch.size < len) {
            flashScratch = ByteArray(max(len, flashScratch.size * 2))
        }
        sys.readBlock(src, flashScratch, 0, len)
        val ram = sys.ram
        for (i in 0 until len) {
            ram[off + i] = ((ram[off + i].toInt() and 0xFF) and (flashScratch[i].toInt() and 0xFF)).toByte()
        }
        sys.changed = true
    }

    private fun saveLoopHle(): Boolean {
        val dst = cpu.r[8]
        val count = cpu.r[9]
        val src = cpu.r[11]
        val countL = count.toLong() and 0xFFFF_FFFFL
        val mask = saveCheck[0]
        val offset = saveCheck[1]
        val limitL = saveCheck[2].toLong() and 0xFFFF_FFFFL

        fun allowed(a: Int): Boolean {
            val v = ((a and mask) + offset).toLong() and 0xFFFF_FFFFL
            return v <= limitL
        }

        if (countL == 0L || (dst and 1) != 0 ||
            !allowed(dst) || !allowed(dst + 2 * (count - 1))
        ) {
            return false
        }
        val nL = 2L * countL
        val off = (dst and 0xFF_FFFF) and (NijiiroConst.FLASH_SIZE - 1)
        if (off.toLong() + nL > NijiiroConst.FLASH_SIZE.toLong()) return false
        val n = nL.toInt()
        programFlash(off, src, n)
        sys.flash.writes += countL
        val r = cpu.r
        r[0] = 0
        r[4] = dst + n
        r[5] = count
        r[6] = 0
        r[7] = src - dst
        cpu.cpsr = cpu.cpsr or Arm926Cpu.FLAG_T
        cpu.r[15] = saveLoopAddr + NijiiroSigs.SAVE_LOOP_EXIT
        return true
    }

    /** Hook SRAM copies of `flash_write` and halfword `save_loop` once boot has copied them. */
    fun hookFlashWrite() {
        if (flashHle != null) return
        val off = NijiiroSigs.PAT_FLASH_WRITE.find(sys.sram, 0, NijiiroConst.SRAM_SIZE)
        if (off < 0) {
            flashHle = 0
            return
        }
        val addr = NijiiroConst.SRAM_BASE + off
        flashHle = addr
        addHook(addr, HOOK_FLASH_WRITE)
        hookSaveLoop()
    }

    private fun hookSaveLoop() {
        val off = NijiiroSigs.PAT_SAVE_LOOP.find(sys.sram, 0, NijiiroConst.SRAM_SIZE)
        if (off < 0) return
        val s = sys.sram
        val hi = (s[off + 0x10].toInt() and 0xFF) or ((s[off + 0x11].toInt() and 0xFF) shl 8)
        val lo = (s[off + 0x12].toInt() and 0xFF) or ((s[off + 0x13].toInt() and 0xFF) shl 8)
        val loopAddr = NijiiroConst.SRAM_BASE + off
        val func = NijiiroSigs.thumbBlTarget(hi, lo, loopAddr + 0x10) ?: return
        val consts = IntArray(4)
        var constCount = 0
        var pc = func
        while (pc < func + 24 && constCount < 3) {
            val ins = (sys.peek8(pc) and 0xFF) or ((sys.peek8(pc + 1) and 0xFF) shl 8)
            if ((ins ushr 11) == 0b01001) {
                val lit = ((pc + 4) and 3.inv()) + (ins and 0xFF) * 4
                consts[constCount++] = sys.peek32(lit)
            }
            pc += 2
        }
        if (constCount < 3) return
        saveCheck[0] = consts[0]
        saveCheck[1] = consts[1]
        saveCheck[2] = consts[2]
        saveLoopAddr = loopAddr
        addHook(loopAddr, HOOK_SAVE_LOOP)
    }

    private fun onPrintf() {
        if (log.size >= 10_000) return
        val fmtAddr = cpu.r[0]
        val args = IntArray(11)
        args[0] = cpu.r[1]
        args[1] = cpu.r[2]
        args[2] = cpu.r[3]
        val sp = cpu.r[13]
        for (i in 0 until 8) {
            args[3 + i] = sys.peek32(sp + 4 * i)
        }
        val fmt = readCStr(fmtAddr, 256)
        val msg = formatCPrintf(fmt, args).trimEnd('\r', '\n')
        log.add(msg)
    }

    fun readCStr(addr: Int, limit: Int): String {
        val sb = StringBuilder(64)
        for (i in 0 until limit) {
            val b = sys.peek8(addr + i) and 0xFF
            if (b == 0) break
            sb.append(b.toChar())
        }
        return sb.toString()
    }

    // --- Main Run Loop & Idle Skipping ---------------------------------------

    private fun enterIrq() {
        cpu.enterIrq(IRQ_VECTOR)
        irqs++
    }

    private fun exec(n: Long, watch: Int): Long {
        var done = 0L
        val c = cpu
        val s = sys
        while (done < n) {
            val pc = c.r[15]
            if (done > 0L && pc == watch) break
            if (hookedPage(pc) && runHook(pc)) {
                done++
                if (s.stop) break
                continue
            }
            c.step(s)
            done++
            if (s.stop || c.fault != null) break
        }
        return done
    }

    fun run(limit: Long): NijiiroOutcome {
        var lastWinPc = 0
        var lastWinWrites = 0L
        var lastWinFrames = 0L
        var windowSince = executed

        while (executed < limit) {
            val curNow = now()
            sys.advance(curNow)
            if (neverSleep && curNow - idleResetAt >= 1.0) {
                idleCounter?.let { sys.pokeByte(it, 0) }
                idleResetAt = curNow
            }
            if (sys.irqWanted() && (cpu.cpsr and Arm926Cpu.FLAG_I) == 0) {
                enterIrq()
            }
            val n = min(SLICE, limit - executed)
            val ran = exec(n, 1)
            executed += ran + spinSkipped
            spinSkipped = 0L
            checkStop()?.let { return it }

            if (idleSkip && executed < limit) {
                if (probeWait > 0) {
                    probeWait--
                } else if (tryIdleSkip(limit)) {
                    windowSince = executed
                    if (neverSleep) refreshClock()
                    continue
                } else {
                    checkStop()?.let { return it }
                    probeWait = IDLE_BACKOFF
                }
            }

            val winPc = cpu.r[15] and 0xFF.inv()
            val winWrites = sys.flash.writes
            val winFrames = sys.lcd.frames
            if (winPc != lastWinPc || winWrites != lastWinWrites || winFrames != lastWinFrames) {
                lastWinPc = winPc
                lastWinWrites = winWrites
                lastWinFrames = winFrames
                windowSince = executed
            } else if (executed - windowSince >= STUCK_INSNS) {
                return NijiiroOutcome.STUCK
            }
        }
        return NijiiroOutcome.LIMIT
    }

    private fun checkStop(): NijiiroOutcome? {
        if (cpu.fault != null) return NijiiroOutcome.CRASH
        if (!sys.stop) return null
        sys.stop = false
        if (sys.poweredOff) return NijiiroOutcome.POWER_OFF
        if (bleFailed) return NijiiroOutcome.BLE_FAIL
        if (bluetoothUsed && stopOnBluetooth) return NijiiroOutcome.BLUETOOTH
        if (sys.infraredUsed && !sys.uartIsRam) {
            if (stopOnBluetooth) return NijiiroOutcome.INFRARED
            sys.uartToRam()
        }
        if (flashHle == null) {
            hookFlashWrite()
        }
        return null
    }

    private fun captureIdleRegs(dst: IntArray) {
        System.arraycopy(cpu.r, 0, dst, 0, 16)
        dst[16] = cpu.cpsr
    }

    private fun regsEqual(a: IntArray, b: IntArray): Boolean {
        for (i in 0 until 17) {
            if (a[i] != b[i]) return false
        }
        return true
    }

    private fun tryIdleSkip(limit: Long): Boolean {
        if (cpu.mode() == Arm926Cpu.MODE_IRQ) return false
        val pc = cpu.r[15]
        captureIdleRegs(wantRegs)
        probeStats[0]++

        for (pass in 0 until IDLE_PASSES) {
            sys.trackWrites()
            val writesBefore = sys.mmioWrites
            var budget = IDLE_PROBE
            var found = false
            while (true) {
                val ran = exec(min(budget, limit - executed), pc)
                executed += ran + spinSkipped
                spinSkipped = 0L
                budget = max(0L, budget - ran)
                if (sys.stop || cpu.fault != null || cpu.r[15] != pc) {
                    found = false
                    break
                }
                captureIdleRegs(curRegs)
                if (regsEqual(curRegs, wantRegs)) {
                    found = true
                    break
                }
                if (budget == 0L || executed >= limit) {
                    found = false
                    break
                }
                val stepOne = exec(1L, 1)
                executed += stepOne
                budget = max(0L, budget - stepOne)
            }
            if (!found) {
                sys.writesUndone()
                probeStats[1]++
                return false
            }
            val same = sys.writesUndone()
            if (!same) {
                probeStats[2]++
            } else if (sys.mmioWrites != writesBefore) {
                probeStats[3]++
            }
            if (same && sys.mmioWrites == writesBefore) {
                probeStats[4]++
                val target = min((sys.nextEvent() * CPU_HZ).toLong() + 1L, limit)
                if (target > executed) {
                    idleSkipped += target - executed
                    executed = target
                }
                return true
            }
            captureIdleRegs(wantRegs)
        }
        return false
    }

    /** Run a Thumb firmware subroutine to completion while preserving CPU register state. */
    fun callFirmware(func: Int, arg: Int, limit: Long): Boolean {
        savedCpu.copyFrom(cpu)
        val sp = cpu.r[13]
        cpu.r[0] = arg
        cpu.r[13] = (sp - 0x100) and 7.inv()
        cpu.r[14] = CALL_RETURN or 1
        cpu.r[15] = func and 1.inv()
        cpu.cpsr = cpu.cpsr or Arm926Cpu.FLAG_T
        var n = 0L
        var done = false
        while (n < limit) {
            if (cpu.r[15] == CALL_RETURN) {
                done = true
                break
            }
            n += exec(min(1000L, limit - n), CALL_RETURN)
            if (cpu.fault != null) break
        }
        val wasStop = sys.stop
        cpu.copyFrom(savedCpu)
        sys.stop = wasStop
        return done
    }

    /** With never-sleep enabled, invoke the firmware's clock refresh once per minute. */
    fun refreshClock() {
        val func = clockRefresh ?: return
        val minute = sys.rtcIrq.tod(sys.gameTime) / 60L
        if (minute == clockMinute || cpu.mode() == Arm926Cpu.MODE_IRQ) return
        if (callFirmware(func, 0, 5_000_000L)) {
            clockMinute = minute
        }
    }

    // --- Sleep, Wake & Cold Boot ---------------------------------------------

    /**
     * Force the firmware to enter sleep cleanly (saving to flash) by bumping its idle counter.
     */
    fun forceSleep(limitSec: Double = 10.0): Boolean {
        if (sys.poweredOff) return true
        val counter = idleCounter ?: return false
        val prevNever = neverSleep
        neverSleep = false
        val end = executed + (limitSec * CPU_HZ).toLong()
        while (!sys.poweredOff && executed < end) {
            sys.pokeByte(counter, 0xFE)
            val out = run(min(end, executed + (CPU_HZ / 10.0).toLong()))
            if (out != NijiiroOutcome.LIMIT && out != NijiiroOutcome.POWER_OFF) break
        }
        neverSleep = prevNever
        sys.sound.events.clear()
        return sys.poweredOff
    }

    /**
     * Deep sleep: skip to next RTC alarm or scripted button press, then cold-boot.
     * Returns false if nothing will wake the device.
     */
    fun powerCycle(limit: Long): Boolean {
        val curNow = now()
        val turbo = sys.turbo
        val alarmDt: Double? = sys.rtc.alarmTicks()?.let { alarm ->
            max(0.0, (alarm - sys.rtc.ticks(sys.gameTime)).toDouble() / 32768.0 / turbo)
        }
        var keyDt: Double? = null
        for (i in sys.keyScript.indices) {
            val t = sys.keyScript[i].first
            if (t >= curNow) {
                val d = t - curNow
                keyDt = if (keyDt == null) d else min(keyDt, d)
            }
        }
        val dt: Double
        val byAlarm: Boolean
        when {
            alarmDt != null && keyDt != null -> {
                dt = min(alarmDt, keyDt)
                byAlarm = alarmDt < keyDt
            }
            alarmDt != null -> {
                dt = alarmDt
                byAlarm = true
            }
            keyDt != null -> {
                dt = keyDt
                byAlarm = false
            }
            else -> return false
        }
        if (executed + (dt * CPU_HZ).toLong() > limit) {
            sys.gameTime += (limit.toDouble() / CPU_HZ - curNow) * turbo
            executed = limit
            sys.now = limit.toDouble() / CPU_HZ
            return true
        }
        coldBoot(dt)
        alarmWake = byAlarm
        return true
    }

    /** Restart immediately (battery change), preserving flash and RTC. */
    fun restart() {
        coldBoot(0.0)
    }

    /** Cold-boot from current flash [dt] seconds later, keeping RTC, keys, sound & LCD counters. */
    fun coldBoot(dt: Double) {
        val oldNow = now()
        val oldSys = sys
        val flashCopy = oldSys.ram.copyOfRange(0, NijiiroConst.FLASH_SIZE)

        val newCpu = Arm926Cpu()
        newCpu.r[15] = RESET_PC
        val newSys = Gpbt03Sys(flashCopy)

        val newExecuted = executed + (dt * CPU_HZ).toLong()
        newSys.flash.writes = oldSys.flash.writes
        newSys.now = newExecuted.toDouble() / CPU_HZ
        newSys.gameTime = oldSys.gameTime + dt * oldSys.turbo
        newSys.turbo = oldSys.turbo
        newSys.keyScript.addAll(oldSys.keyScript)
        System.arraycopy(oldSys.liveKeys, 0, newSys.liveKeys, 0, 3)
        System.arraycopy(oldSys.holdUntil, 0, newSys.holdUntil, 0, 3)
        newSys.sound.events.addAll(oldSys.sound.events)
        if (oldSys.sound.freq != 0.0) {
            newSys.sound.events.add(BuzzerEvent(oldNow, 0.0, 0.5))
        }
        newSys.rtc.copyFrom(oldSys.rtc)
        newSys.rtcIrq.fired = (newSys.gameTime / Gpbt03Sys.RTC_TICK_PERIOD).toLong()
        newSys.lcd.frames = oldSys.lcd.frames
        newSys.lcd.lastVsync = (newSys.now * Gpbt03Sys.VSYNC_HZ).toLong()

        cpu = newCpu
        sys = newSys
        executed = newExecuted
        idleResetAt = 0.0
        clockMinute = null
        alarmWake = false
        bluetoothUsed = false
        bleFailed = false
        flashHle = null
        saveLoopAddr = 0
        spinSkipped = 0L
        probeWait = 0

        hookCount = 0
        hookPages.fill(0L)
        installRomSignatures()
    }

    fun runWithSleep(limit: Long): NijiiroOutcome {
        while (true) {
            val out = run(limit)
            if (out != NijiiroOutcome.POWER_OFF) return out
            if (!powerCycle(limit)) return NijiiroOutcome.POWER_OFF
            if (executed >= limit) return NijiiroOutcome.LIMIT
        }
    }

    fun buildSaveMeta(clean: Boolean, asleep: Boolean): SaveMeta {
        val regsMap = HashMap<Int, Int>()
        for (i in 0 until 256) {
            val v = sys.rtc.regs[i].toInt() and 0xFF
            if (v != 0) regsMap[i] = v
        }
        return SaveMeta(
            rtcTicks = sys.rtc.ticks(sys.gameTime),
            rtcRegs = regsMap,
            savedAt = NijiiroConst.unixNow(),
            clean = clean,
            asleep = asleep
        )
    }

    fun restoreRtc(meta: SaveMeta, advance: Boolean) {
        sys.rtc.regs.fill(0)
        for ((k, v) in meta.rtcRegs) {
            if (k in 0..255) sys.rtc.regs[k] = (v and 0xFF).toByte()
        }
        val elapsed = if (advance) max(0.0, NijiiroConst.unixNow() - meta.savedAt) else 0.0
        sys.rtc.baseTicks = meta.rtcTicks + (elapsed * 32768.0).toLong()
        sys.rtc.baseTime = sys.gameTime
    }

    private fun formatCPrintf(fmt: String, args: IntArray): String {
        val out = StringBuilder(fmt.length + 16)
        var argIdx = 0
        var i = 0
        val len = fmt.length
        while (i < len) {
            val c = fmt[i++]
            if (c != '%') {
                out.append(c)
                continue
            }
            var leftAlign = false
            var zeroPad = false
            while (i < len && (fmt[i] == '-' || fmt[i] == '0' || fmt[i] == ' ' || fmt[i] == '+' || fmt[i] == '#')) {
                if (fmt[i] == '-') leftAlign = true
                if (fmt[i] == '0') zeroPad = true
                i++
            }
            var width = 0
            while (i < len && fmt[i] in '0'..'9') {
                width = width * 10 + (fmt[i].code - '0'.code)
                i++
            }
            while (i < len && (fmt[i] == 'l' || fmt[i] == 'h')) i++
            if (i >= len) break
            val conv = fmt[i++]
            fun nextArg(): Int = if (argIdx < args.size) args[argIdx++] else 0
            val body = when (conv) {
                '%' -> "%"
                's' -> readCStr(nextArg(), 256)
                'c' -> (nextArg() and 0xFF).toChar().toString()
                'd', 'i' -> nextArg().toString()
                'u' -> (nextArg().toLong() and 0xFFFF_FFFFL).toString()
                'x' -> (nextArg().toLong() and 0xFFFF_FFFFL).toString(16)
                'X' -> (nextArg().toLong() and 0xFFFF_FFFFL).toString(16).uppercase()
                'p' -> "%08X".format(java.util.Locale.US, nextArg())
                else -> "%$conv"
            }
            if (body.length < width) {
                val pad = width - body.length
                when {
                    leftAlign -> {
                        out.append(body)
                        repeat(pad) { out.append(' ') }
                    }
                    zeroPad && conv != 's' -> {
                        if (body.startsWith("-")) {
                            out.append('-')
                            repeat(pad) { out.append('0') }
                            out.append(body, 1, body.length)
                        } else {
                            repeat(pad) { out.append('0') }
                            out.append(body)
                        }
                    }
                    else -> {
                        repeat(pad) { out.append(' ') }
                        out.append(body)
                    }
                }
            } else {
                out.append(body)
            }
        }
        return out.toString()
    }
}

// --- Binary Snapshot Format (`T18SNAP1` + zlib, snapshot.rs) -----------------

object NijiiroSnapshot {
    private val MAGIC = "T18SNAP1".toByteArray(Charsets.US_ASCII)

    private class ChunkWriter(initialCapacity: Int = 256) {
        private var buf = ByteBuffer.allocate(initialCapacity).order(ByteOrder.LITTLE_ENDIAN)

        private fun ensure(extra: Int) {
            if (buf.remaining() < extra) {
                val nextCap = max(buf.capacity() * 2, buf.position() + extra)
                val next = ByteBuffer.allocate(nextCap).order(ByteOrder.LITTLE_ENDIAN)
                next.put(buf.array(), 0, buf.position())
                buf = next
            }
        }

        fun u8(v: Int): ChunkWriter {
            ensure(1)
            buf.put(v.toByte())
            return this
        }

        fun u32(v: Int): ChunkWriter {
            ensure(4)
            buf.putInt(v)
            return this
        }

        fun u64(v: Long): ChunkWriter {
            ensure(8)
            buf.putLong(v)
            return this
        }

        fun f64(v: Double): ChunkWriter {
            ensure(8)
            buf.putDouble(v)
            return this
        }

        fun bytes(data: ByteArray, offset: Int = 0, len: Int = data.size): ChunkWriter {
            ensure(len)
            buf.put(data, offset, len)
            return this
        }

        fun toByteArray(): ByteArray = buf.array().copyOf(buf.position())
    }

    private class ChunkReader(private val data: ByteArray) {
        var pos: Int = 0
        val remaining: Int get() = data.size - pos

        private fun require(n: Int) {
            if (pos + n > data.size) throw IllegalArgumentException("Snapshot chunk truncated")
        }

        fun u8(): Int {
            require(1)
            return data[pos++].toInt() and 0xFF
        }

        fun u32(): Int {
            require(4)
            val v = (data[pos].toInt() and 0xFF) or
                ((data[pos + 1].toInt() and 0xFF) shl 8) or
                ((data[pos + 2].toInt() and 0xFF) shl 16) or
                ((data[pos + 3].toInt() and 0xFF) shl 24)
            pos += 4
            return v
        }

        fun u64(): Long {
            val lo = u32().toLong() and 0xFFFF_FFFFL
            val hi = u32().toLong() and 0xFFFF_FFFFL
            return lo or (hi shl 32)
        }

        fun f64(): Double = java.lang.Double.longBitsToDouble(u64())

        fun bytes(n: Int): ByteArray {
            require(n)
            val out = data.copyOfRange(pos, pos + n)
            pos += n
            return out
        }

        fun copyInto(dst: ByteArray, dstOff: Int, n: Int) {
            require(n)
            System.arraycopy(data, pos, dst, dstOff, n)
            pos += n
        }
    }

    fun exportBytes(m: NijiiroMachine): ByteArray {
        val s = m.sys
        val chunks = ArrayList<Pair<String, ByteArray>>(16)
        fun add(name: String, w: ChunkWriter) {
            chunks.add(name to w.toByteArray())
        }

        add("info", ChunkWriter(16).u64(NijiiroConst.codeHash(m.image)).f64(NijiiroConst.unixNow()))

        val cpuW = ChunkWriter(Arm926Cpu.STATE_WORDS * 4)
        for (v in m.cpu.exportStateWords()) cpuW.u32(v)
        add("cpu", cpuW)

        chunks.add("ram" to s.ram)
        chunks.add("sram" to s.sram)
        chunks.add("gpio" to s.gpio)
        if (s.uartIsRam) chunks.add("uart" to s.uart)

        val extraW = ChunkWriter(max(16, s.extra.size * (4 + 0x10000)))
        for ((page, mem) in s.extra) {
            extraW.u32(page).bytes(mem)
        }
        add("extra", extraW)

        val sortedRegs = s.regs.sortedEntries()
        val regsW = ChunkWriter(max(16, sortedRegs.size * 4))
        for (v in sortedRegs) regsW.u32(v)
        add("regs", regsW)

        add(
            "machine",
            ChunkWriter(24)
                .u64(m.executed)
                .u64(m.irqs)
                .u32(s.randState)
                .u8(if (m.bluetoothUsed) 1 else 0)
                .u8(if (s.infraredUsed) 1 else 0)
                .u8(if (s.infraredArmed) 1 else 0)
        )

        val timeW = ChunkWriter(64)
            .f64(s.now)
            .f64(s.gameTime)
            .u8(if (s.poweredOff) 1 else 0)
        for (v in s.gpioApplied) timeW.u32(v)
        add("time", timeW)

        val timersW = ChunkWriter(Gpbt03Sys.TIMER_COUNT * 17)
        for (t in s.timers) {
            timersW.f64(t.start).u64(t.periodsSeen).u8(if (t.pending) 1 else 0)
        }
        add("timers", timersW)

        val l = s.lcd
        val lcdW = ChunkWriter(l.fb.size + 64 + l.argsLen)
            .bytes(l.fb)
            .u32(if (l.cmd < 0) -1 else l.cmd)
            .u32(l.argsLen)
            .bytes(l.args, 0, l.argsLen)
            .u32(l.x0).u32(l.x1).u32(l.y0).u32(l.y1).u32(l.x).u32(l.y)
            .u32(if (l.half < 0) -1 else l.half)
            .u64(l.frames)
            .u64(l.lastVsync)
        add("lcd", lcdW)

        add(
            "rtc",
            ChunkWriter(280)
                .bytes(s.rtc.regs)
                .u64(s.rtc.baseTicks)
                .f64(s.rtc.baseTime)
                .u32(s.rtc.dataOut)
        )

        add(
            "rtcirq",
            ChunkWriter(24)
                .u64(s.rtcIrq.fired)
                .u64(s.rtcIrq.todBase)
                .f64(s.rtcIrq.todSetAt)
        )

        add("adc", ChunkWriter(1).u8(if (s.adcConverting) 1 else 0))

        val f = s.flash
        val fBuf = f.bufBytes()
        add(
            "flash",
            ChunkWriter(20 + fBuf.size)
                .u8(if (f.cs) 1 else 0)
                .u32(fBuf.size)
                .bytes(fBuf)
                .u32(f.rx)
                .u8(if (f.wel) 1 else 0)
                .u64(f.writes)
        )

        val payloadOut = ByteArrayOutputStream(1024 * 1024)
        val lenBuf = ByteArray(4)
        for ((name, data) in chunks) {
            val nameBytes = name.toByteArray(Charsets.US_ASCII)
            payloadOut.write(nameBytes.size and 0xFF)
            payloadOut.write(nameBytes)
            val n = data.size
            lenBuf[0] = (n and 0xFF).toByte()
            lenBuf[1] = ((n ushr 8) and 0xFF).toByte()
            lenBuf[2] = ((n ushr 16) and 0xFF).toByte()
            lenBuf[3] = ((n ushr 24) and 0xFF).toByte()
            payloadOut.write(lenBuf)
            payloadOut.write(data)
        }
        val payload = payloadOut.toByteArray()

        val finalOut = ByteArrayOutputStream(payload.size / 4 + 64)
        finalOut.write(MAGIC)
        val deflater = Deflater(3, false)
        try {
            deflater.setInput(payload)
            deflater.finish()
            val buf = ByteArray(8192)
            while (!deflater.finished()) {
                val n = deflater.deflate(buf)
                if (n > 0) finalOut.write(buf, 0, n) else break
            }
        } finally {
            deflater.end()
        }
        return finalOut.toByteArray()
    }

    fun importBytes(stateBytes: ByteArray, m: NijiiroMachine): Boolean = runCatching {
        if (stateBytes.size <= MAGIC.size) return false
        for (i in MAGIC.indices) {
            if (stateBytes[i] != MAGIC[i]) return false
        }

        val inflater = Inflater(false)
        val payload = try {
            inflater.setInput(stateBytes, MAGIC.size, stateBytes.size - MAGIC.size)
            val baos = ByteArrayOutputStream(1024 * 1024)
            val buf = ByteArray(8192)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n > 0) {
                    baos.write(buf, 0, n)
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break
                }
            }
            baos.toByteArray()
        } finally {
            inflater.end()
        }

        val chunks = HashMap<String, ByteArray>(20)
        val pr = ChunkReader(payload)
        while (pr.remaining > 0) {
            val nameLen = pr.u8()
            val name = String(pr.bytes(nameLen), Charsets.US_ASCII)
            val dataLen = pr.u32()
            chunks[name] = pr.bytes(dataLen)
        }

        fun need(name: String): ByteArray =
            chunks[name] ?: throw IllegalArgumentException("Missing chunk $name")

        val infoR = ChunkReader(need("info"))
        if (infoR.u64() != NijiiroConst.codeHash(m.image)) return false

        val cpuR = ChunkReader(need("cpu"))
        val cpuWords = IntArray(Arm926Cpu.STATE_WORDS) { cpuR.u32() }
        m.cpu.importStateWords(cpuWords)

        val s = m.sys
        val ramData = need("ram")
        val sramData = need("sram")
        val gpioData = need("gpio")
        if (ramData.size != s.ram.size || sramData.size != s.sram.size || gpioData.size != s.gpio.size) {
            return false
        }
        System.arraycopy(ramData, 0, s.ram, 0, s.ram.size)
        System.arraycopy(sramData, 0, s.sram, 0, s.sram.size)
        System.arraycopy(gpioData, 0, s.gpio, 0, s.gpio.size)

        s.uartIsRam = false
        chunks["uart"]?.let { u ->
            if (u.size != s.uart.size) return false
            System.arraycopy(u, 0, s.uart, 0, s.uart.size)
            s.uartIsRam = true
        }

        s.extra.clear()
        val extraR = ChunkReader(need("extra"))
        while (extraR.remaining > 0) {
            val page = extraR.u32()
            s.extra[page] = extraR.bytes(0x10000)
        }

        s.regs.clear()
        val regsR = ChunkReader(need("regs"))
        while (regsR.remaining > 0) {
            val a = regsR.u32()
            val v = regsR.u32()
            s.regs.put(a, v)
        }

        val machR = ChunkReader(need("machine"))
        m.executed = machR.u64()
        m.irqs = machR.u64()
        s.randState = machR.u32()
        m.bluetoothUsed = machR.u8() != 0
        s.infraredUsed = machR.u8() != 0
        s.infraredArmed = machR.u8() != 0

        val timeR = ChunkReader(need("time"))
        s.now = timeR.f64()
        s.gameTime = timeR.f64()
        s.poweredOff = timeR.u8() != 0
        for (i in s.gpioApplied.indices) s.gpioApplied[i] = timeR.u32()

        val timersR = ChunkReader(need("timers"))
        for (t in s.timers) {
            t.start = timersR.f64()
            t.periodsSeen = timersR.u64()
            t.pending = timersR.u8() != 0
        }
        s.timersResync()

        val lcdR = ChunkReader(need("lcd"))
        val l = s.lcd
        lcdR.copyInto(l.fb, 0, l.fb.size)
        val cmdVal = lcdR.u32()
        l.cmd = if (cmdVal == -1) -1 else (cmdVal and 0xFF)
        val argsLen = lcdR.u32()
        val argsBytes = lcdR.bytes(argsLen)
        l.argsLen = min(argsBytes.size, l.args.size)
        System.arraycopy(argsBytes, 0, l.args, 0, l.argsLen)
        l.x0 = lcdR.u32()
        l.x1 = lcdR.u32()
        l.y0 = lcdR.u32()
        l.y1 = lcdR.u32()
        l.x = lcdR.u32()
        l.y = lcdR.u32()
        val halfVal = lcdR.u32()
        l.half = if (halfVal == -1) -1 else (halfVal and 0xFF)
        l.frames = lcdR.u64()
        l.lastVsync = lcdR.u64()

        val rtcR = ChunkReader(need("rtc"))
        rtcR.copyInto(s.rtc.regs, 0, 256)
        s.rtc.baseTicks = rtcR.u64()
        s.rtc.baseTime = rtcR.f64()
        s.rtc.dataOut = rtcR.u32()

        val rtcIrqR = ChunkReader(need("rtcirq"))
        s.rtcIrq.fired = rtcIrqR.u64()
        s.rtcIrq.todBase = rtcIrqR.u64()
        s.rtcIrq.todSetAt = rtcIrqR.f64()

        s.adcConverting = need("adc")[0].toInt() != 0

        val flashR = ChunkReader(need("flash"))
        s.flash.cs = flashR.u8() != 0
        val fLen = flashR.u32()
        s.flash.setBufBytes(flashR.bytes(fLen))
        s.flash.rx = flashR.u32()
        s.flash.wel = flashR.u8() != 0
        s.flash.writes = flashR.u64()

        s.flashFirstUse = false
        s.stop = false
        s.sound.freq = 0.0
        s.sound.duty = 0.5
        s.sound.events.clear()
        m.alarmWake = false
        m.bleFailed = false
        m.clockMinute = null

        // Re-hook SRAM flash_write and save_loop cleanly for the restored SRAM.
        m.flashHle = null
        m.removeHook(NijiiroMachine.HOOK_FLASH_WRITE)
        m.removeHook(NijiiroMachine.HOOK_SAVE_LOOP)
        m.hookFlashWrite()
        true
    }.getOrDefault(false)
}

// --- BrickEmuPy KotlinColorCore Implementation -------------------------------

/**
 * Pure Kotlin (ART) Tamagotchi ON / Meets (`oreo-fox/nijiiro-egg`) core implementing [KotlinColorCore].
 *
 * - Supports all 9 firmware dumps:
 *   ON Fairy (EN v057), ON Magic (EN v058), ON Wonder Garden (EN v063),
 *   Meets Fairy (JP v030), Meets Magic (JP v031), Meets Fantasy (JP v047),
 *   Meets Pastel (JP v055), Meets Sanrio (JP v056), Meets Sweets (JP v062).
 * - Renders 128x128 opaque ARGB8888 LCD frames (with crescent-moon sleep screen when asleep).
 * - Emits GPBT03 Timer-4 square-wave buzzer transitions via [KotlinAudioBatchBuilder] (`square = true`),
 *   matching BrickEmuPy's `AudioEngine` and Wear OS Watch Speaker streaming.
 * - Persists 8 MiB NOR flash + `.json` RTC metadata via [flushSave].
 */
class NijiiroColorCore private constructor(
    val machine: NijiiroMachine,
    val romInfo: KnownRom?,
    private val defaultSavPath: String
) : KotlinColorCore {

    companion object {
        private const val FRAME_SEC: Double = 1.0 / 60.0
        private const val INSNS_PER_FRAME: Long = (NijiiroMachine.CPU_HZ / 60.0).toLong()
        private const val MIN_HOLD_SEC: Double = 0.05

        /** 128x128 opaque ARGB8888 night-sky crescent moon sleep screen (matching `desktop/src/main.rs`). */
        private val SLEEP_SCREEN: IntArray by lazy {
            val px = IntArray(GpLcd.WIDTH * GpLcd.HEIGHT) { 0xFF0A_0C1A.toInt() }
            val cx = 64.0
            val cy = 46.0
            val r = 14.0
            for (y in 0 until GpLcd.HEIGHT) {
                for (x in 0 until GpLcd.WIDTH) {
                    val fx = x + 0.5
                    val fy = y + 0.5
                    val d = hypot(fx - cx, fy - cy)
                    val bite = hypot(fx - cx - 6.0, fy - cy + 4.0)
                    if (d <= r && bite > r * 0.82) {
                        px[y * GpLcd.WIDTH + x] = if (d > r - 1.5) 0xFFE0_B850.toInt() else 0xFFF6_DF8A.toInt()
                    }
                }
            }
            val stars = arrayOf(
                intArrayOf(36, 30, 1),
                intArrayOf(92, 26, 0),
                intArrayOf(96, 58, 1),
                intArrayOf(30, 60, 0),
                intArrayOf(82, 40, 0)
            )
            for (s in stars) {
                val sx = s[0]
                val sy = s[1]
                px[sy * GpLcd.WIDTH + sx] = 0xFFDF_E6FF.toInt()
                if (s[2] != 0) {
                    px[sy * GpLcd.WIDTH + (sx + 1)] = 0xFF6A_7299.toInt()
                    px[sy * GpLcd.WIDTH + (sx - 1)] = 0xFF6A_7299.toInt()
                    px[(sy + 1) * GpLcd.WIDTH + sx] = 0xFF6A_7299.toInt()
                    px[(sy - 1) * GpLcd.WIDTH + sx] = 0xFF6A_7299.toInt()
                }
            }
            px
        }

        /**
         * Load a Tamagotchi ON / Meets 8 MiB SPI flash dump from [romPath] and optional existing
         * flash save + `.json` RTC metadata from [savPath]. Returns `null` if invalid.
         */
        fun create(romPath: String, savPath: String): NijiiroColorCore? {
            val romFile = File(romPath)
            if (!romFile.isFile) return null
            val image = runCatching { romFile.readBytes() }.getOrNull() ?: return null
            if (!NijiiroConst.isImage(image)) return null

            val romInfo = NijiiroRoms.identify(image)
            val savedFlash = if (savPath.isNotEmpty()) SaveMeta.loadFlash(savPath, image) else null
            val savedMeta = if (savedFlash != null) SaveMeta.readMeta(savPath) else null

            val machine = NijiiroMachine(
                image = image,
                flash = savedFlash ?: image,
                rtcSeconds = NijiiroConst.rtcSecondsNow()
            )
            if (savedMeta != null) {
                machine.restoreRtc(savedMeta, advance = true)
            }
            return NijiiroColorCore(machine, romInfo, savPath)
        }
    }

    override val panelWidth: Int = GpLcd.WIDTH
    override val panelHeight: Int = GpLcd.HEIGHT
    override val coreTag: String = "nijiiro-gpbt03"

    private val audioBuilder = KotlinAudioBatchBuilder(64)
    private val toneSynth = ToneSynth(rateHz = 44100, volume = 0.45)
    private var pendingPcm: ShortArray? = null
    val callDetector = CallDetector()

    private var prevBtnMask: Int = 0
    private var lastFlushedWrites: Long = machine.sys.flash.writes
    private var wasAsleep: Boolean = machine.sys.poweredOff

    override fun reset() {
        machine.restart()
        prevBtnMask = 0
        audioBuilder.clear()
        pendingPcm = null
        wasAsleep = false
    }

    override fun stepFrame(
        btnMask: Int,
        rtcMult: Int,
        stayAwake: Boolean,
        wallRelSec: Double,
        outPixels: IntArray
    ): ByteArray {
        val m = machine
        m.neverSleep = stayAwake
        m.sys.turbo = rtcMult.coerceIn(1, 10).toDouble()

        val tStart = m.now()
        applyButtons(btnMask, tStart)

        val target = m.executed + INSNS_PER_FRAME
        if (m.sys.poweredOff) {
            val curNow = m.now()
            if (m.neverSleep && m.sys.keyScript.none { it.first >= curNow }) {
                m.press(curNow, NijiiroKey.B)
            }
            if (!m.powerCycle(target)) {
                m.sys.gameTime += (target - m.executed).toDouble() / NijiiroMachine.CPU_HZ * m.sys.turbo
                m.executed = target
                m.sys.now = target.toDouble() / NijiiroMachine.CPU_HZ
            }
        } else {
            when (m.run(target)) {
                NijiiroOutcome.POWER_OFF -> {
                    if (m.executed < target) {
                        if (!m.powerCycle(target)) {
                            m.sys.gameTime += (target - m.executed).toDouble() / NijiiroMachine.CPU_HZ * m.sys.turbo
                            m.executed = target
                            m.sys.now = target.toDouble() / NijiiroMachine.CPU_HZ
                        }
                    }
                }
                NijiiroOutcome.BLE_FAIL, NijiiroOutcome.CRASH, NijiiroOutcome.STUCK -> {
                    m.restart()
                }
                else -> {}
            }
        }

        // Prune expired scripted key presses.
        val endNow = m.now()
        if (m.sys.keyScript.isNotEmpty()) {
            m.sys.keyScript.removeAll { it.first + Gpbt03Sys.KEY_HOLD < endNow - 1.0 }
        }

        // 1. Render Timer-4 buzzer events through band-limited ToneSynth into crisp 44.1 kHz 16-bit PCM
        val events = m.sys.sound.events
        val frameSamples = 735 // 44100 / 60
        pendingPcm = toneSynth.render(events, tStart, endNow.coerceAtLeast(tStart + 1e-6), frameSamples)

        // 2. Also emit AudioEngine event packets for Wear OS live mirror speaker routing
        if (events.isNotEmpty()) {
            callDetector.feed(events)
            for (i in events.indices) {
                val ev = events[i]
                val relDt = (ev.time - tStart).coerceIn(0.0, FRAME_SEC)
                val goalSec = wallRelSec + relDt
                if (ev.freq > 0.0 && ev.freq < 22050.0) {
                    audioBuilder.emitTone(
                        channel = 0,
                        freq = ev.freq,
                        amplitude = 0.65,
                        goalTimeSec = goalSec,
                        durationSec = 0.0,
                        noise = false,
                        square = true
                    )
                } else {
                    audioBuilder.emitStop(channel = 0, goalTimeSec = goalSec)
                }
            }
            events.clear()
        }

        // Persist cleanly when transitioning into deep sleep (the firmware just saved to flash).
        val asleepNow = m.sys.poweredOff
        if (asleepNow && !wasAsleep && defaultSavPath.isNotEmpty()) {
            flushSave(defaultSavPath)
        }
        wasAsleep = asleepNow

        // Output 128x128 opaque ARGB8888 framebuffer (or sleep screen while powered off / alarm wake).
        if (m.sys.poweredOff || m.alarmWake) {
            val copyLen = min(SLEEP_SCREEN.size, outPixels.size)
            System.arraycopy(SLEEP_SCREEN, 0, outPixels, 0, copyLen)
        } else {
            m.sys.lcd.copyArgb8888(outPixels)
        }

        return audioBuilder.drain()
    }

    override fun drainPcmSamples(): Pair<ShortArray, Int>? {
        val out = pendingPcm ?: return null
        pendingPcm = null
        return out to 44100
    }

    private fun applyButtons(btnMask: Int, nowSec: Double) {
        val m = machine
        val s = m.sys
        for (i in 0 until 3) {
            val bit = 1 shl i
            val isDown = (btnMask and bit) != 0
            val wasDown = (prevBtnMask and bit) != 0
            s.liveKeys[i] = isDown
            if (isDown && !wasDown) {
                m.alarmWake = false
                s.holdUntil[i] = nowSec + MIN_HOLD_SEC
                if (s.poweredOff) {
                    s.keyScript.removeAll { it.first <= nowSec - 1.0 }
                    m.press(nowSec, NijiiroKey.ALL[i])
                }
            }
        }
        prevBtnMask = btnMask
    }

    override fun syncClock(
        year: Int,
        month: Int,
        day: Int,
        dow: Int,
        hour24: Int,
        minute: Int,
        second: Int
    ) {
        val m = machine
        val targetTicks = (NijiiroConst.rtcSeconds(year, month, day, hour24, minute, second) * 32768.0).toLong()
        val todSec = ((hour24 % 24) * 3600L + (minute % 60) * 60L + (second % 60)).coerceIn(0L, 86399L)

        if (m.sys.poweredOff) {
            val shift = targetTicks - m.sys.rtc.ticks(m.sys.gameTime)
            m.sys.rtc.baseTicks += shift
            m.sys.rtcIrq.todBase = todSec
            m.sys.rtcIrq.todSetAt = m.sys.gameTime
            return
        }

        // Try the canonical real-hardware sleep -> shift RTC -> wake flow first.
        if (m.forceSleep(10.0)) {
            val shift = targetTicks - m.sys.rtc.ticks(m.sys.gameTime)
            m.sys.rtc.baseTicks += shift
            val curNow = m.now()
            m.press(curNow, NijiiroKey.B)
            m.powerCycle(m.executed + NijiiroMachine.CPU_HZ.toLong())
            m.sys.rtcIrq.todBase = todSec
            m.sys.rtcIrq.todSetAt = m.sys.gameTime
            return
        }

        // Fallback (e.g. during initial boot/setup or active care call): update RTC & TOD directly.
        val shift = targetTicks - m.sys.rtc.ticks(m.sys.gameTime)
        m.sys.rtc.baseTicks += shift
        m.sys.rtcIrq.todBase = todSec
        m.sys.rtcIrq.todSetAt = m.sys.gameTime
        m.clockMinute = null
        m.refreshClock()
    }

    override fun exportStateBytes(): ByteArray? =
        runCatching { NijiiroSnapshot.exportBytes(machine) }.getOrNull()

    override fun importStateBytes(stateBytes: ByteArray): Boolean {
        val ok = NijiiroSnapshot.importBytes(stateBytes, machine)
        if (ok) {
            prevBtnMask = 0
            audioBuilder.clear()
            lastFlushedWrites = machine.sys.flash.writes
            wasAsleep = machine.sys.poweredOff
        }
        return ok
    }

    override fun flushSave(savPath: String?): Boolean {
        val path = savPath?.takeIf { it.isNotEmpty() } ?: defaultSavPath
        if (path.isEmpty()) return false
        val m = machine
        val meta = m.buildSaveMeta(clean = m.sys.poweredOff, asleep = m.sys.poweredOff)
        val curWrites = m.sys.flash.writes
        val destFile = File(path)
        if (!destFile.isFile || curWrites != lastFlushedWrites) {
            val flashSlice = m.sys.ram.copyOfRange(0, NijiiroConst.FLASH_SIZE)
            val ok = SaveMeta.writeAtomic(flashSlice, meta, path)
            if (ok) lastFlushedWrites = curWrites
            return ok
        }
        return SaveMeta.writeMetaOnly(meta, path)
    }

    override fun destroy() {
        flushSave(defaultSavPath)
    }
}

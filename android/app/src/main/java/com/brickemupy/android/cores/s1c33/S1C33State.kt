package com.brickemupy.android.cores.s1c33

import com.brickemupy.android.cores.KotlinColorCore

/**
 * Shared flat primitive-array state for an S1C33 Color Tamagotchi emulator instance
 * (equivalent to `struct Emu` in `tamaemu/emu.h`).
 */
class S1C33State(val dev: S1C33DeviceProfile) {
    // ---- CPU registers ----
    val r = IntArray(16)
    var sp: Int = 0
    var alr: Int = 0
    var ahr: Int = 0
    var ttbr: Int = dev.ttbrReset
    var idir: Int = 0
    var dbbr: Int = 0
    var pc: Int = 0

    // PSR flags (0 or 1 for branchless bitwise ops)
    var fN: Int = 0
    var fZ: Int = 0
    var fV: Int = 0
    var fC: Int = 0
    var fIe: Int = 0
    var il: Int = 0
    var psrRest: Int = 0

    // Ext prefix state
    var extCount: Int = 0
    var extVal0: Int = 0
    var extVal1: Int = 0

    // Execution state
    var halted: Boolean = false
    var haltHard: Boolean = false
    var wakeAt: Long = 0L
    var cycles: Long = 0L
    var stopped: Boolean = false
    var stopReason: String = ""

    // ---- Memory regions ----
    val rom = ByteArray(dev.romSize)
    val a0ram = ByteArray(S1C33Consts.A0RAM_MAX)
    val ivram = ByteArray(S1C33Consts.IVRAM_MAX)
    val dstram = ByteArray(S1C33Consts.DSTRAM_MAX)
    val ioram = ByteArray(S1C33Consts.IORAM_MAX)

    // ---- CMU (Clock Management Unit) ----
    var cmuUnlocked: Boolean = false
    var cmuSccr: Int = 0
    var cmuPllc: Int = 0
    var cmuOpt: Int = 0
    var cmuOsc3Hz: Double = dev.osc3Hz
    var cmuMclkHz: Double = 0.0

    // ---- 6x 16-bit Timers (T16) ----
    val t16Counter = IntArray(6)     // 0..0xFFFF
    val t16AFired = ByteArray(6)
    val t16Accum = LongArray(6)
    val t16Fires = LongArray(6)

    // ---- Interrupt Controller (ITC) & Input ----
    var pendingIrq: Int = 0
    var pendingLevel: Int = 0
    var wakeReq: Boolean = false
    var lastTick: Long = 0L
    var btnMask: Int = 0
    var noSleep: Boolean = false
    var stayAwake: Boolean = false
    var debugStrap: Boolean = false

    // ---- RTC & Time ----
    var rtcSecFrac: Double = 0.0
    var rtcIrqFrac: Double = 0.0
    var emuSecs: Double = 0.0
    var rtcMult: Int = 1
    var rtcIrqClears: Long = 0L
    var rtcSecondsCounted: Long = 0L

    // ---- Audio / Tone Events (T0 piezo & T2 attacks) ----
    var t2Attacks: Int = 0
    var t2Freq: Double = 0.0
    var t2Duty: Double = 0.5
    val toneEvCyc = LongArray(S1C33Consts.TONE_EV_N)
    val toneEvFreq = FloatArray(S1C33Consts.TONE_EV_N)
    val toneEvOn = ByteArray(S1C33Consts.TONE_EV_N)
    var toneEvW: Int = 0
    var toneEvR: Int = 0
    var toneOn: Int = 0
    var toneFreq: Float = 0f

    // ---- NOR Flash (AMD/JEDEC KH29LV320DT / MX29LV640 class) ----
    var flashState: Int = 0
    var flashAutoselect: Boolean = false
    var flashDirty: Boolean = false
    var flashPrograms: Long = 0L
    var flashErases: Long = 0L
    var flashBusy: Int = 0
    var flashOpData: Int = 0
    var flashToggle: Boolean = false

    // ---- IR / UART / GPIO-IR ----
    var irFast: Boolean = false
    var irActiveAt: Double = 0.0
    var irTxReadyAt: Long = 0L
    var irRxNextAt: Long = 0L
    var irOverruns: Long = 0L
    var irTxSymbols: Long = 0L
    var irRxSymbols: Long = 0L
    var irLastEdgeCyc: Long = 0L
    var irEdges: Long = 0L
    var irRxDroppedIdle: Long = 0L

    // GPIO-IR (Plus Color / Hexagontchi)
    var irgPortLatch: Int = 0
    var irgTxBurst: Int = 0
    var irgTxStart: Long = 0L
    var irgTxLastEdge: Long = 0L
    var irgTxPrevEnd: Long = 0L
    val irgEvt = ByteArray(4)
    var irgEvtN: Int = 0
    var irgRxHave: Int = 0
    var irgRxGapUs: Int = 0
    var irgRxMarkUs: Int = 0
    var irgRxStart: Long = 0L
    var irgRxUntil: Long = 0L
    var irgRxMarking: Int = 0
    var irgVEnd: Long = 0L
    var irgTxEvents: Long = 0L
    var irgRxEvents: Long = 0L

    // ---- NFC Probe / Auto-Touch ----
    var touchType: Int = 0
    var nfcProbeAt: Long = 0L
    var nfcProbeNext: Long = 0L
    var nfcProbeUntil: Long = 0L
    var nfcTagSeenAt: Long = 0L
    var nfcProbeOn: Int = 0
    var autoTouch: Boolean = true

    // ---- Stats ----
    var haltWakes: Long = 0L
    val irqTaken = LongArray(80)
    var lastIoRead: Int = 0
    var ioWrites: Long = 0L
    var lcdWrites: Long = 0L

    // ---- Sub-components ----
    val lcd = S1C33Lcd()
    val link = S1C33Link()
    val pn512 = S1C33Pn512(this)
    var nfcVPeer: S1C33NfcPeer? = null
    val vdp = S1C33DecoPierce()

    // Live peer-to-peer link partner
    @Volatile
    var linkPeer: KotlinColorCore? = null

    fun iob(addr: Int): Int = ioram[addr - dev.ioBase].toInt() and 0xFF

    fun setIob(addr: Int, v: Int) {
        ioram[addr - dev.ioBase] = v.toByte()
    }

    fun activeMclkHz(): Double =
        if (cmuMclkHz > 0.0) cmuMclkHz
        else if (dev.osc3Hz > 0.0) dev.osc3Hz
        else 20_000_000.0
}

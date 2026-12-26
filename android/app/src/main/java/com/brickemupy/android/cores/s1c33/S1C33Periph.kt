package com.brickemupy.android.cores.s1c33

/**
 * S1C33E07 Peripherals: CMU, ITC, 6x 16-bit Timers, T0/T2 Piezo Tone Events, BCD RTC,
 * ADC Battery, GPIO/Buttons, UART/IrDA, GPIO-IR, PN512 UART pump, and Tamagotchi P's
 * SPI Deco Pierce hook — faithfully ported from `tamaemu/periph.c`.
 */
class S1C33Periph(private val s: S1C33State) {

    companion object {
        private const val CMU_BASE = 0x301B00
        private const val SIO_RX = 0x301700
        private const val SIO_TX = 0x301704
        private const val SIO_CTL = 0x301708
        private const val SIO_STAT = 0x301714

        private const val IRG_CLOSE_US = 150.0
        private const val IRG_DEMOD_STRETCH_US = 150.0

        private val PRESC_DIV = intArrayOf(1, 2, 4, 16, 64, 256, 1024, 4096)
        private val VEC_B = intArrayOf(30, 34, 38, 42, 46, 50)
        private val MONTH_DAYS = intArrayOf(
            0, 0x31, 0x28, 0x31, 0x30, 0x31, 0x30, 0x31, 0x31, 0x30, 0x31, 0x30, 0x31
        )
        private val RTC_IRQ_PERIOD = doubleArrayOf(1.0 / 64.0, 1.0, 60.0, 3600.0)
        private val SPEED_LADDER = intArrayOf(1, 2, 5, 10, 30, 60, 120, 300, 600)

        fun toBcd(v: Int): Int {
            val c = v.coerceIn(0, 99)
            return ((c / 10) shl 4) or (c % 10)
        }

        fun speedStep(cur: Int, dir: Int): Int {
            val c = if (cur < 1) 1 else cur
            if (dir > 0) {
                for (v in SPEED_LADDER) if (v > c) return v
                return c
            }
            for (i in SPEED_LADDER.size - 1 downTo 0) if (SPEED_LADDER[i] < c) return SPEED_LADDER[i]
            return c
        }
    }

    private val ioBase = s.dev.ioBase
    private val irBase = s.dev.irBase
    private val irData0 = irBase + 0
    private val irRxData = irBase + 1
    private val irStat = irBase + 2
    private val irCtl = irBase + 3
    private val irTrig = irBase + 5
    private val irBaudLo = irBase + 6
    private val irBaudHi = irBase + 7
    private val irLast = irBase + 7

    private var inTick = false

    init {
        s.pn512.onFieldEdge = { nfcFieldEdge() }
    }

    private fun iob(a: Int): Int = s.ioram[a - ioBase].toInt() and 0xFF
    private fun setIob(a: Int, v: Int) {
        s.ioram[a - ioBase] = v.toByte()
    }

    private fun ioramR32(a: Int): Int {
        val o = a - ioBase
        val io = s.ioram
        return (io[o].toInt() and 0xFF) or
            ((io[o + 1].toInt() and 0xFF) shl 8) or
            ((io[o + 2].toInt() and 0xFF) shl 16) or
            ((io[o + 3].toInt() and 0xFF) shl 24)
    }

    private fun ioramW32(a: Int, v: Int) {
        val o = a - ioBase
        val io = s.ioram
        io[o] = v.toByte()
        io[o + 1] = (v ushr 8).toByte()
        io[o + 2] = (v ushr 16).toByte()
        io[o + 3] = (v ushr 24).toByte()
    }

    // ---- CMU (Clock Management Unit) ----

    private fun cmuRecalc() {
        val oscsel = (s.cmuSccr ushr 2) and 3
        val osc3div = (s.cmuSccr ushr 8) and 7
        val mclkdiv = (s.cmuSccr ushr 12) and 1
        val pllindiv = (s.cmuSccr ushr 20) and 0xF
        val pllpowr = s.cmuPllc and 1
        val plln = (s.cmuPllc ushr 4) and 0xF

        var f = when {
            oscsel == 1 -> 32768.0
            oscsel == 3 && pllpowr != 0 -> s.cmuOsc3Hz / (pllindiv + 1).toDouble() * (plln + 1).toDouble()
            else -> s.cmuOsc3Hz / (1 shl osc3div).toDouble()
        }
        if (mclkdiv != 0) f /= 2.0

        if (f != s.cmuMclkHz) {
            // Settle elapsed cycles at the previous MCLK before changing frequency to avoid RTC drift
            val pending = (s.cycles - s.lastTick).toInt()
            if (pending > 0 && s.cmuMclkHz > 0.0 && !inTick) {
                tick(pending)
                s.lastTick = s.cycles
            }
            s.cmuMclkHz = f
        }
    }

    private fun cmuWrite32(a: Int, v: Int) {
        val off = a - CMU_BASE
        if (off == 0x24) {
            s.cmuUnlocked = ((v and 0xFF) == 0x96)
            ioramW32(a, v)
            return
        }
        if (off in 0..0x14 && !s.cmuUnlocked) {
            return
        }
        ioramW32(a, v)
        when (off) {
            0x08 -> {
                s.cmuSccr = v
                cmuRecalc()
            }
            0x0C -> {
                s.cmuPllc = v
                cmuRecalc()
            }
            0x14 -> s.cmuOpt = v
        }
    }

    // ---- 32-bit Peripheral Access ----

    fun write32(a: Int, v: Int) {
        if (a == SIO_TX) {
            ioramW32(a, v)
            if (s.vdp.spiMode && irSessionState() == 0 && iob(irTrig) == 0) {
                val rx = s.vdp.spiTransferByte(v and 0xFF)
                ioramW32(SIO_RX, rx)
            } else {
                irTxByte(v and 0xFF)
            }
            return
        }
        if (a == SIO_CTL && s.vdp.spiMode) {
            ioramW32(a, v)
            s.vdp.setChipSelect((v and 1) != 0)
            return
        }
        val cmuOff = a - CMU_BASE
        if (cmuOff >= 0 && cmuOff <= 0x24) {
            cmuWrite32(a, v)
            return
        }
        if (a == 0x301900) {
            if ((v and 1) != 0) {
                setIob(0x301900, iob(0x301900) and 1.inv())
                s.rtcIrqClears++
            }
            return
        }
        ioramW32(a, v)
    }

    fun read32(a: Int): Int {
        if (a == SIO_STAT) {
            return ioramR32(a) and 0x40.inv()
        }
        if (a == SIO_RX) {
            val b = ioramR32(a)
            setIob(irStat, iob(irStat) and 0x01.inv())
            return b
        }
        return ioramR32(a)
    }

    // ---- Tone (T0 Piezo) ----

    private fun toneUpdate() {
        val cra = iob(0x300780) or (iob(0x300781) shl 8)
        val crb = iob(0x300782) or (iob(0x300783) shl 8)
        val ctl = iob(0x300786)
        val ck = iob(0x3007E0)
        val on = if ((ctl and 1) != 0 && (ctl and 4) != 0 && (ck and 8) != 0 && cra > 0 && cra < crb) 1 else 0
        val mhz = s.activeMclkHz()
        val freq = (mhz / PRESC_DIV[ck and 7].toDouble() / (crb + 1).toDouble()).toFloat()
        if (on == s.toneOn && (on == 0 || freq == s.toneFreq)) return
        s.toneOn = on
        s.toneFreq = freq
        val idx = s.toneEvW and (S1C33Consts.TONE_EV_N - 1)
        s.toneEvCyc[idx] = s.cycles
        s.toneEvFreq[idx] = freq
        s.toneEvOn[idx] = on.toByte()
        s.toneEvW++
    }

    // ---- IR / UART / PN512 Transport ----

    private fun irByteCycles(): Long {
        val div = iob(irBaudLo) or ((iob(irBaudHi) and 0xF) shl 16)
        val mclk = s.activeMclkHz()
        val base = if (s.dev.nfcPn512) mclk / 16.0 else 576000.0
        var baud = base / (div + 1).toDouble()
        if (!(baud >= 300.0 && baud <= 1_000_000.0)) baud = 115200.0
        val c = mclk * 10.0 / baud
        return if (c > 1.0) c.toLong() else 1L
    }

    private fun irRaise(bit: Int) {
        setIob(0x300286, iob(0x300286) or (1 shl bit))
        itcScan()
    }

    private fun irTxDoneRaise() {
        if (s.dev.nfcPn512) {
            irRaise(5)
            return
        }
        val en = iob(0x300276)
        when {
            (en and 0x20) != 0 -> irRaise(5)
            (en and 0x08) != 0 -> irRaise(3)
            (en and 0x10) != 0 -> irRaise(4)
        }
    }

    private fun nfcPump() {
        val n = s.pn512
        if (n.txqR == n.txqW) return
        if (iob(irTrig) == 0) return
        if ((iob(irStat) and 0x01) != 0) {
            if (s.cycles < n.replyAt + 64L * irByteCycles()) return
            s.irOverruns++
        }
        val b = n.txq[n.txqR and (S1C33Consts.PN512_TXQ_N - 1)].toInt() and 0xFF
        n.txqR++
        setIob(irRxData, b)
        setIob(irStat, iob(irStat) or 0x01)
        n.replyAt = s.cycles
        irRaise(4)
    }

    private fun irTxByte(byte: Int) {
        s.irTxSymbols++
        if (s.dev.nfcPn512) {
            s.pn512.hostByte(byte)
        } else {
            val peer = s.linkPeer
            if (peer != null) {
                val mclk = s.activeMclkHz()
                s.link.txByteUs = (irByteCycles() * 1_000_000.0 / mclk).toInt()
                s.link.bytesTx++
                peer.receiveIrBytes(byteArrayOf(byte.toByte()))
            }
        }
        setIob(irStat, iob(irStat) and 0x20.inv())
        if (!s.irFast) {
            s.irTxReadyAt = s.cycles + irByteCycles()
            return
        }
        irTxDoneRaise()
    }

    fun irSessionBegin() {
        s.irRxNextAt = s.cycles + irByteCycles()
    }

    private fun ramPeek8(a: Int): Int {
        val d = s.dev
        val a0Off = a - d.a0ramBase
        if (a0Off >= 0 && a0Off < d.a0ramSize) return s.a0ram[a0Off].toInt() and 0xFF
        val ivOff = a - d.ivramBase
        if (ivOff >= 0 && ivOff < d.ivramSize) return s.ivram[ivOff].toInt() and 0xFF
        val dsOff = a - d.dstramBase
        if (dsOff >= 0 && dsOff < d.dstramSize) return s.dstram[dsOff].toInt() and 0xFF
        return 0
    }

    fun irSessionState(): Int {
        val d = s.dev
        if (d.irModeFlag != 0) return ramPeek8(d.irModeFlag)
        if (d.irCtxPtr == 0) return 0
        val p = d.irCtxPtr
        val ctx = ramPeek8(p) or
            (ramPeek8(p + 1) shl 8) or
            (ramPeek8(p + 2) shl 16) or
            (ramPeek8(p + 3) shl 24)
        if (ctx == 0) return 0
        val inA0 = (ctx - d.a0ramBase).let { it >= 0 && it < d.a0ramSize }
        val inIv = (ctx - d.ivramBase).let { it >= 0 && it < d.ivramSize }
        val inDs = (ctx - d.dstramBase).let { it >= 0 && it < d.dstramSize }
        if (!inA0 && !inIv && !inDs) return 0
        return ramPeek8(ctx + S1C33Consts.IR_CTX_STATE)
    }

    private fun irRxGatedOnSession(): Boolean = s.dev.irModeFlag != 0

    private fun irRxPoll() {
        if ((irRxGatedOnSession() && irSessionState() == 0) || iob(irTrig) == 0) {
            while (s.link.rxPending()) {
                s.link.rxByte()
                s.irRxDroppedIdle++
                if (irSessionState() != 1) {
                    setIob(0x300287, iob(0x300287) or 0x08)
                    itcScan()
                }
            }
            return
        }
        if (!s.irFast && s.cycles < s.irRxNextAt) return
        if ((iob(irStat) and 0x01) != 0) {
            if (s.cycles < s.irRxNextAt + 64L * irByteCycles()) return
            s.irOverruns++
        }
        if (!s.link.rxPending()) return
        val b = s.link.rxByte()
        if (b < 0) return
        s.irRxSymbols++
        setIob(SIO_RX, b)
        setIob(irRxData, b)
        setIob(irStat, iob(irStat) or 0x01)
        s.irRxNextAt = s.cycles + irByteCycles()
        irRaise(4)
    }

    // ---- 8-bit Peripheral Access ----

    fun write8(a: Int, vRaw: Int) {
        val v = vRaw and 0xFF
        val cmuOff = a - CMU_BASE
        if (cmuOff >= 0 && cmuOff <= 0x27) {
            val word = a and 3.inv()
            val cur = ioramR32(word)
            val sh = (a and 3) * 8
            cmuWrite32(word, (cur and (0xFF shl sh).inv()) or (v shl sh))
            return
        }
        if (a in 0x300280..0x30028F) {
            setIob(a, iob(a) and v.inv())
            itcScan()
            return
        }
        if (a == 0x3002A9) {
            setIob(a, iob(a) and v.inv())
            itcScan()
            return
        }
        if (a == 0x301900) {
            if ((v and 1) != 0) {
                setIob(a, iob(a) and 1.inv())
                s.rtcIrqClears++
            }
            return
        }
        // Battery ADC conversion: healthy reading 0x0350
        if (a == 0x300544 && (v and 0x06) != 0) {
            setIob(a, v)
            setIob(0x300540, 0x50); setIob(0x300541, 0x03)
            setIob(0x300548, 0x50); setIob(0x300549, 0x03)
            setIob(0x300287, iob(0x300287) or 2)
            itcScan()
            return
        }
        // GPIO-IR (Plus Color / Hexagontchi)
        if (s.dev.irGpio && a == 0x300380) {
            val old = s.irgPortLatch
            s.irgPortLatch = v
            setIob(a, v)
            if (((old xor v) and (1 shl s.dev.irGpioTxBit)) != 0) {
                if (s.irgTxBurst == 0) {
                    s.irgTxBurst = 1
                    s.irgTxStart = s.cycles
                    s.irActiveAt = s.emuSecs
                }
                s.irgTxLastEdge = s.cycles
            }
            return
        }
        // IR register block (irBase..irLast)
        if (a in irBase..irLast) {
            val oldTrig = iob(irTrig)
            s.irActiveAt = s.emuSecs
            val old = iob(a)
            setIob(a, v)
            if (a == irCtl) {
                val onNow = (v and 0xC0) != 0
                val onBefore = (old and 0xC0) != 0
                if (onNow != onBefore) {
                    s.irEdges++
                    s.irLastEdgeCyc = s.cycles
                }
            }
            if (a == irData0) irTxByte(v)
            if (a == irTrig && v != 0 && oldTrig == 0) irSessionBegin()
            return
        }
        // T2 tone attack latch
        if (a == 0x3007E4 && (v and 8) != 0) {
            val mhz = s.activeMclkHz()
            val cra = iob(0x300790) or (iob(0x300791) shl 8)
            val crb = iob(0x300792) or (iob(0x300793) shl 8)
            if (crb > 1) {
                s.t2Freq = mhz / PRESC_DIV[v and 7].toDouble() / (crb + 1).toDouble()
                s.t2Duty = if (cra in 1 until crb) cra.toDouble() / (crb + 1).toDouble() else 0.5
                s.t2Attacks++
            }
        }
        // 6x 16-bit Timers (T16)
        if (a in 0x300780..0x3007AF) {
            val rel = a - 0x300780
            val x = rel ushr 3
            val off = rel and 7
            if (off == 6) {
                if ((v and 2) != 0) {
                    s.t16Counter[x] = 0
                    s.t16Accum[x] = 0L
                }
                setIob(a, v and 2.inv())
                if (x == 0) toneUpdate()
                return
            }
            if (off == 4) {
                s.t16Counter[x] = (s.t16Counter[x] and 0xFF00) or v
                s.t16AFired[x] = 0
                setIob(a, v)
                return
            }
            if (off == 5) {
                s.t16Counter[x] = (s.t16Counter[x] and 0x00FF) or (v shl 8)
                setIob(a, v)
                return
            }
        }
        setIob(a, v)
        if (a in 0x300270..0x30027F || a == 0x3002A6) itcScan()
        if (a in 0x300780..0x300783 || a == 0x3007E0) toneUpdate()
    }

    fun read8(a: Int): Int {
        if (a == 0x300380) {
            val p06 = if (s.debugStrap == s.dev.debugStrapHigh) 0x40 else 0x00
            var v = (0x07 or p06) and (s.btnMask and 7).inv()
            if (s.dev.irGpio) {
                val rb = 1 shl s.dev.irGpioRxBit
                v = v or rb
                if (s.irgRxMarking != 0) v = v and rb.inv()
            }
            return v and 0xFF
        }
        if (a == irRxData) {
            val v = iob(a)
            setIob(irStat, iob(irStat) and 0x01.inv())
            return v
        }
        if (a == irStat) {
            var st = iob(a)
            st = if (s.irFast || s.cycles >= s.irTxReadyAt) {
                st or 0x02
            } else {
                st and 0x02.inv()
            }
            return st and 0xFF
        }
        return iob(a)
    }

    // ---- Buttons & ITC ----

    fun buttons(maskRaw: Int) {
        val mask = maskRaw and 7
        val newly = mask and s.btnMask.inv() and 7
        s.btnMask = mask
        if (newly != 0) {
            setIob(0x300280, iob(0x300280) or newly)
            itcScan()
        }
    }

    private fun t16SetFlag(x: Int, isA: Boolean) {
        val freg = 0x300282 + (x ushr 1)
        val bit = if ((x and 1) != 0) (if (isA) 7 else 6) else (if (isA) 3 else 2)
        setIob(freg, iob(freg) or (1 shl bit))
        if (!isA) s.t16Fires[x]++
    }

    private fun t16Run(x: Int, clocksIn: Int) {
        val base = 0x300780 + x * 8
        val cra = iob(base) or (iob(base + 1) shl 8)
        val crb = iob(base + 2) or (iob(base + 3) shl 8)
        var counter = s.t16Counter[x] and 0xFFFF
        var aFired = s.t16AFired[x].toInt() and 0xFF
        var clocks = clocksIn
        while (clocks-- > 0) {
            counter = (counter + 1) and 0xFFFF
            if (cra != 0 && aFired == 0 && counter >= cra) {
                t16SetFlag(x, true)
                aFired = 1
            }
            if (counter >= crb) {
                t16SetFlag(x, false)
                counter = 0
                aFired = 0
            }
        }
        s.t16Counter[x] = counter
        s.t16AFired[x] = aFired.toByte()
        setIob(base + 4, counter and 0xFF)
        setIob(base + 5, (counter ushr 8) and 0xFF)
    }

    private fun itcConsider(vec: Int, lvl: Int) {
        s.wakeReq = true
        if (lvl > s.pendingLevel || s.pendingIrq == 0) {
            s.pendingIrq = vec
            s.pendingLevel = lvl
        }
    }

    fun itcScan() {
        s.pendingIrq = 0
        s.pendingLevel = 0
        s.wakeReq = false

        // Port interrupts 0-3 -> vectors 16-19
        val portAct = iob(0x300270) and iob(0x300280) and 0x0F
        if (portAct != 0) {
            for (p in 0 until 4) {
                if ((portAct and (1 shl p)) == 0) continue
                val lr = iob(0x300260 + (p ushr 1))
                val lvl = if ((p and 1) != 0) (lr ushr 4) and 7 else lr and 7
                itcConsider(16 + p, lvl)
            }
        }

        // 6x T16 compare B / compare A
        for (x in 0 until 6) {
            val half = x ushr 1
            val act = iob(0x300272 + half) and iob(0x300282 + half)
            if (act == 0) continue
            val odd = (x and 1) != 0
            val bBit = if (odd) 6 else 2
            val aBit = if (odd) 7 else 3
            val lvlReg = iob(0x300266 + half)
            val lvl = if (odd) (lvlReg ushr 4) and 7 else lvlReg and 7
            if ((act and (1 shl bBit)) != 0) itcConsider(VEC_B[x], lvl)
            if ((act and (1 shl aBit)) != 0) itcConsider(VEC_B[x] + 1, lvl)
        }

        val r77 = iob(0x300277) and iob(0x300287)
        if (r77 != 0) {
            // RTC: bit 2 -> vector 65
            if ((r77 and 4) != 0) {
                val lvl = (iob(0x30026A) ushr 4) and 7
                itcConsider(65, if (lvl != 0) lvl else 1)
            }
            // A/D converter: bit 1 -> vector 64
            if ((r77 and 2) != 0) {
                val lvl = iob(0x30026A) and 7
                itcConsider(64, if (lvl != 0) lvl else 1)
            }
            // IR port activity: bit 3 -> vector 68, prio 4
            if ((r77 and 0x08) != 0) itcConsider(68, 4)
        }

        // PN512 field wake: vector 88, prio 4
        if ((iob(0x3002A6) and iob(0x3002A9) and 0x10) != 0) {
            itcConsider(88, 4)
        }

        // IR UART bits 3/4/5 -> vectors 60/61/62, prio 4
        val irAct = iob(0x300276) and iob(0x300286)
        if ((irAct and 0x38) != 0) {
            for (b in 3..5) {
                if ((irAct and (1 shl b)) != 0) itcConsider(57 + b, 4)
            }
        }
    }

    fun nfcFieldEdge() {
        setIob(0x3002A9, iob(0x3002A9) or 0x10)
        itcScan()
    }

    // ---- Hardware BCD RTC ----

    fun syncClock(year: Int, month: Int, day: Int, dow: Int, hour24: Int, minute: Int, second: Int) {
        if (0x301928 < ioBase || (0x301928 - ioBase) >= s.ioram.size) return
        setIob(0x301910, toBcd(((second % 60) + 60) % 60))
        setIob(0x301914, toBcd(((minute % 60) + 60) % 60))
        setIob(0x301918, toBcd(((hour24 % 24) + 24) % 24))
        setIob(0x30191C, toBcd(day.coerceIn(1, 31)))
        setIob(0x301920, toBcd(month.coerceIn(1, 12)))
        setIob(0x301924, toBcd(((year % 100) + 100) % 100))
        setIob(0x301928, ((dow % 7) + 7) % 7)
    }

    private fun bcdInc(vIn: Int, wrapAfter: Int): Int {
        var v = (vIn + 1) and 0xFF
        if ((v and 0xF) > 9) v = ((v and 0xF0) + 0x10) and 0xFF
        return if (v > wrapAfter) 0xFF else v
    }

    private fun rtcCountSecond() {
        s.rtcSecondsCounted++
        var v = bcdInc(iob(0x301910), 0x59)
        setIob(0x301910, if (v == 0xFF) 0 else v)
        if (v != 0xFF) return

        v = bcdInc(iob(0x301914), 0x59)
        setIob(0x301914, if (v == 0xFF) 0 else v)
        if (v != 0xFF) return

        v = bcdInc(iob(0x301918), 0x23)
        setIob(0x301918, if (v == 0xFF) 0 else v)
        if (v != 0xFF) return

        setIob(0x301928, (iob(0x301928) + 1) % 7)
        val mon = iob(0x301920)
        val mi = ((mon ushr 4) and 1) * 10 + (mon and 0xF)
        var dim = if (mi in 1..12) MONTH_DAYS[mi] else 0x31
        if (mi == 2 && ((iob(0x301924) and 0xF) % 4 == 0)) dim = 0x29

        v = bcdInc(iob(0x30191C), dim)
        setIob(0x30191C, if (v == 0xFF) 1 else v)
        if (v != 0xFF) return

        v = bcdInc(iob(0x301920), 0x12)
        setIob(0x301920, if (v == 0xFF) 1 else v)
        if (v != 0xFF) return

        v = bcdInc(iob(0x301924), 0x99)
        setIob(0x301924, if (v == 0xFF) 0 else v)
    }

    private fun rtcTick(cycles: Int) {
        val hz = s.activeMclkHz()
        var secs = cycles.toDouble() / hz
        s.emuSecs += secs
        if (s.rtcMult > 1) secs *= s.rtcMult.toDouble()
        if ((iob(0x301908) and 2) == 0 && (iob(0x30190C) and 1) == 0) {
            s.rtcSecFrac += secs
            while (s.rtcSecFrac >= 1.0) {
                s.rtcSecFrac -= 1.0
                rtcCountSecond()
            }
        }
        val p = RTC_IRQ_PERIOD[(iob(0x301904) ushr 2) and 3]
        s.rtcIrqFrac += secs
        if (s.rtcIrqFrac >= p) {
            s.rtcIrqFrac -= p
            setIob(0x301900, iob(0x301900) or 1)
            if ((iob(0x301904) and 1) != 0) {
                setIob(0x300287, iob(0x300287) or 4)
            }
        }
    }

    // ---- GPIO-IR Envelope Modem (Plus Color / Hexagontchi) ----

    private fun irgUs2Cyc(us: Double): Long {
        val mclk = s.activeMclkHz()
        return (us * mclk / 1e6).toLong()
    }

    private fun irgTick() {
        val mclk = s.activeMclkHz()
        if (s.irgTxBurst != 0 && (s.cycles - s.irgTxLastEdge) > irgUs2Cyc(IRG_CLOSE_US)) {
            val markc = s.irgTxLastEdge - s.irgTxStart
            val hasPrev = s.irgTxPrevEnd != 0L
            val markUs = ((markc.toDouble() * 1e6 / mclk).toLong()).coerceIn(0L, 65535L).toInt()
            val gapUs = if (hasPrev) {
                val gapc = s.irgTxStart - s.irgTxPrevEnd
                ((gapc.toDouble() * 1e6 / mclk).toLong()).coerceIn(0L, 65535L).toInt()
            } else {
                65535
            }
            s.irgTxPrevEnd = s.irgTxLastEdge
            s.irgTxBurst = 0
            s.irgTxEvents++
            s.irActiveAt = s.emuSecs
            val peer = s.linkPeer
            if (peer != null) {
                s.link.txByteUs = markUs
                val pkt = byteArrayOf(
                    gapUs.toByte(),
                    (gapUs ushr 8).toByte(),
                    markUs.toByte(),
                    (markUs ushr 8).toByte()
                )
                s.link.bytesTx += 4L
                peer.receiveIrBytes(pkt)
            }
        }

        while (s.irgRxHave == 0 && s.link.rxPending()) {
            val b = s.link.rxByte()
            if (b < 0) break
            s.irgEvt[s.irgEvtN++] = b.toByte()
            if (s.irgEvtN == 4) {
                s.irgEvtN = 0
                s.irgRxGapUs = (s.irgEvt[0].toInt() and 0xFF) or ((s.irgEvt[1].toInt() and 0xFF) shl 8)
                s.irgRxMarkUs = (s.irgEvt[2].toInt() and 0xFF) or ((s.irgEvt[3].toInt() and 0xFF) shl 8)
                s.irgRxHave = 1
                val start = s.irgVEnd + irgUs2Cyc(s.irgRxGapUs.toDouble())
                s.irgRxStart = if (start > s.cycles) start else s.cycles
                s.irgRxUntil = s.irgRxStart + irgUs2Cyc(s.irgRxMarkUs.toDouble() + IRG_DEMOD_STRETCH_US)
            }
        }

        if (s.irgRxHave != 0) {
            if (s.irgRxMarking == 0 && s.cycles >= s.irgRxStart) {
                s.irgRxMarking = 1
                s.irActiveAt = s.emuSecs
                s.irgRxEvents++
            }
            if (s.irgRxMarking != 0 && s.cycles >= s.irgRxUntil) {
                s.irgRxMarking = 0
                s.irgVEnd = s.irgRxStart + irgUs2Cyc(s.irgRxMarkUs.toDouble())
                s.irgRxHave = 0
            }
        }
    }

    // ---- Master Peripheral Tick ----

    fun tick(cycles: Int) {
        if (cycles <= 0) return
        inTick = true
        try {
            rtcTick(cycles)
            if (s.irTxReadyAt != 0L && s.cycles >= s.irTxReadyAt) {
                s.irTxReadyAt = 0L
                irTxDoneRaise()
            }
            if (s.dev.nfcPn512) {
                nfcPump()
                s.pn512.caTick()
            }
            if (s.dev.irGpio) {
                irgTick()
            } else if (!s.dev.nfcPn512) {
                irRxPoll()
            }

            val cycL = cycles.toLong() and 0xFFFFFFFFL
            for (x in 0 until 6) {
                val ctl = iob(0x300780 + x * 8 + 6)
                if ((ctl and 1) == 0) continue
                val ck = iob(0x3007E0 + x * 2)
                if ((ck and 8) == 0) continue
                val acc = s.t16Accum[x] + cycL
                val div = PRESC_DIV[ck and 7].toLong()
                val clocks = acc / div
                s.t16Accum[x] = acc - clocks * div
                if (clocks > 0L) {
                    t16Run(x, if (clocks > 65536L) 65536 else clocks.toInt())
                }
            }
            itcScan()
        } finally {
            inTick = false
        }
    }
}

package com.brickemupy.android.cores.s1c33

/**
 * PN512 NFC transceiver + built-in Type 2 Touch Spot + 4U/4U+ Phone NFC-DEP/LLCP/SNEP Target
 * (`S1C33NfcPeer`), faithfully ported from `tamaemu/pn512.c`, `tamaemu/nfcpeer.c`, and `tamaemu/nfc_taps.h`.
 */
class S1C33Pn512(private val s: S1C33State) {

    companion object {
        // CommandReg bits 3..0
        const val CMD_IDLE = 0x0
        const val CMD_MEM = 0x1
        const val CMD_RANDOMID = 0x2
        const val CMD_CALCCRC = 0x3
        const val CMD_TRANSMIT = 0x4
        const val CMD_NOCMDCHANGE = 0x7
        const val CMD_RECEIVE = 0x8
        const val CMD_TRANSCEIVE = 0xC
        const val CMD_AUTOCOLL = 0xD
        const val CMD_MFAUTHENT = 0xE
        const val CMD_SOFTRESET = 0xF

        // Register addresses
        const val R_COMMAND = 0x01
        const val R_COMIEN = 0x02
        const val R_DIVIEN = 0x03
        const val R_COMIRQ = 0x04
        const val R_DIVIRQ = 0x05
        const val R_ERROR = 0x06
        const val R_STATUS1 = 0x07
        const val R_STATUS2 = 0x08
        const val R_FIFODATA = 0x09
        const val R_FIFOLEVEL = 0x0A
        const val R_CONTROL = 0x0C
        const val R_BITFRAME = 0x0D
        const val R_MODE = 0x11
        const val R_TXCONTROL = 0x14
        const val R_CRCMSB = 0x21
        const val R_CRCLSB = 0x22
        const val R_VERSION = 0x37

        // ComIrq / DivIrq bits
        const val IRQ_TIMER = 0x01
        const val IRQ_IDLE = 0x10
        const val IRQ_RX = 0x20
        const val IRQ_TX = 0x40
        const val IRQ_CRC = 0x04

        private val CRC_PRESET = intArrayOf(0x0000, 0x6363, 0xA671, 0xFFFF)
        private val SPOT_EVENTS = intArrayOf(1, 2, 3, 4, 7, 8, 9, 10)

        fun crc16Iso(presetSel: Int, p: ByteArray, len: Int): Int {
            var crc = CRC_PRESET[presetSel and 3]
            for (i in 0 until len) {
                var ch = ((p[i].toInt() and 0xFF) xor (crc and 0xFF)) and 0xFF
                ch = (ch xor (ch shl 4)) and 0xFF
                crc = ((crc ushr 8) xor (ch shl 8) xor (ch shl 3) xor (ch ushr 4)) and 0xFFFF
            }
            return crc
        }
    }

    val reg = ByteArray(0x40)
    val fifo = ByteArray(S1C33Consts.PN512_FIFO_N)
    var fifoN: Int = 0
    val buf25 = ByteArray(25)
    var wrAddr: Int = 0
    val txq = ByteArray(S1C33Consts.PN512_TXQ_N)
    var txqR: Int = 0
    var txqW: Int = 0
    var replyAt: Long = 0L
    var prng: Int = 0

    var rxWait: Int = 0
    val pend = ByteArray(S1C33Consts.PN512_FIFO_N)
    var pendN: Int = 0
    var pendAt: Long = 0L

    val air = ByteArray(S1C33Consts.PN512_AIR_N + 2)
    var airN: Int = 0
    var airR: Int = 0
    var airAt: Long = 0L
    var rxDoneAt: Long = 0L

    var cmds: Long = 0L
    var reads: Long = 0L
    var writes: Long = 0L
    var rfSent: Long = 0L
    var rfRcvd: Long = 0L
    var rfDropped: Long = 0L

    val tagMem = ByteArray(0x100)
    val tagOut = ByteArray(20)
    var tagOutN: Int = 0
    var tagOutCrc: Int = 0
    var tagOutAt: Long = 0L
    var tagLive: Int = 0

    // Callback to S1C33Periph.nfcFieldEdge() wired by core
    var onFieldEdge: (() -> Unit)? = null

    private val netRxScratch = ByteArray(S1C33Consts.PN512_AIR_N + 2)
    private val netRxCrcScratch = BooleanArray(1)

    fun reset() {
        reg.fill(0)
        reg[R_COMMAND] = 0x20.toByte()
        reg[R_MODE] = 0x3F.toByte()
        reg[R_TXCONTROL] = 0x80.toByte()
        reg[0x15] = 0x40.toByte()       // TxASK
        reg[0x18] = 0x84.toByte()       // RxThreshold
        reg[0x19] = 0x4D.toByte()       // Demod
        reg[0x1F] = 0xEB.toByte()       // SerialSpeed: 9600
        reg[0x26] = 0x48.toByte()       // RFCfg
        reg[0x27] = 0x88.toByte()       // GsN
        reg[R_VERSION] = 0x82.toByte()  // PN512 v2
        fifoN = 0
        wrAddr = 0
        rxWait = 0
        pendN = 0
        airN = 0
        airR = 0
        rxDoneAt = 0L
        tagOutN = 0
        tagLive = 0
    }

    fun powerOn() {
        reset()
        txqR = 0
        txqW = 0
        replyAt = 0L
        cmds = 0L
        reads = 0L
        writes = 0L
        if (prng == 0) prng = 0x4E464331
    }

    private fun reply(b: Int) {
        if ((txqW - txqR) >= S1C33Consts.PN512_TXQ_N) txqR++
        txq[txqW and (S1C33Consts.PN512_TXQ_N - 1)] = b.toByte()
        txqW++
    }

    private fun fifoPush(b: Int) {
        if (fifoN < S1C33Consts.PN512_FIFO_N) {
            fifo[fifoN++] = b.toByte()
        } else {
            reg[R_ERROR] = ((reg[R_ERROR].toInt() and 0xFF) or 0x10).toByte() // BufferOvfl
        }
    }

    private fun fifoPop(): Int {
        if (fifoN <= 0) return 0
        val b = fifo[0].toInt() and 0xFF
        fifoN--
        if (fifoN > 0) fifo.copyInto(fifo, 0, 1, 1 + fifoN)
        return b
    }

    private fun prngByte(): Int {
        prng = prng xor (prng shl 13)
        prng = prng xor (prng ushr 17)
        prng = prng xor (prng shl 5)
        return prng and 0xFF
    }

    // ---- Built-in Passive Type 2 Touch Spot ----

    private fun spotRecord(dst: ByteArray, dstOff: Int) {
        for (i in 0 until 0x30) dst[dstOff + i] = 0
        dst[dstOff + 0] = 0x00
        dst[dstOff + 1] = 0x80.toByte()
        dst[dstOff + 2] = 0x00
        dst[dstOff + 3] = 0x01
        dst[dstOff + 4] = when {
            s.touchType > 0 -> s.touchType.toByte()
            s.nfcProbeAt != 0L -> 1.toByte()
            else -> SPOT_EVENTS[prngByte() and 7].toByte()
        }
        var sum = 0
        for (i in 0 until 0x2E) sum += dst[dstOff + i].toInt() and 0xFF
        dst[dstOff + 0x2E] = (sum ushr 8).toByte()
        dst[dstOff + 0x2F] = sum.toByte()
    }

    private fun touchtagArm() {
        tagMem.fill(0)
        spotRecord(tagMem, 0x10)
    }

    private fun touchtagSay(p: ByteArray, len: Int, crc: Int) {
        val mhz = s.activeMclkHz()
        p.copyInto(tagOut, 0, 0, len)
        tagOutN = len
        tagOutCrc = crc
        tagOutAt = s.cycles + (mhz * 1e-6 * 300.0).toLong()
    }

    private fun touchtagHear(f: ByteArray, len: Int) {
        if (s.nfcVPeer != null) return // phone target owns the field
        val f0 = if (len >= 1) f[0].toInt() and 0xFF else 0
        val f1 = if (len >= 2) f[1].toInt() and 0xFF else 0
        if (len == 1 && (f0 == 0x52 || (f0 == 0x26 && s.nfcProbeAt != 0L))) {
            val atqa = byteArrayOf(0x10, 0x08)
            if (s.nfcProbeAt == 0L) touchtagArm()
            tagLive = 1
            s.nfcTagSeenAt = s.cycles
            touchtagSay(atqa, 2, 0)
            return
        }
        if (tagLive == 0) return
        s.nfcTagSeenAt = s.cycles
        if (len == 2 && f0 == 0x93 && f1 == 0x20) {
            val a = byteArrayOf(0x04, 0x54, 0x53, 0x50, (0x04 xor 0x54 xor 0x53 xor 0x50).toByte())
            touchtagSay(a, 5, 0)
        } else if (len >= 7 && f0 == 0x93 && f1 == 0x70) {
            val sak = byteArrayOf(0x00)
            touchtagSay(sak, 1, 1)
        } else if (len == 2 && f0 == 0x30) {
            val out = ByteArray(16)
            val base = (f1 and 0x3F) * 4
            for (i in 0 until 16) out[i] = tagMem[(base + i) and 0xFF]
            touchtagSay(out, 16, 1)
        } else if (len == 6 && f0 == 0xA2) {
            val ack = byteArrayOf(0x0A)
            val pageOff = (f1 and 0x3F) * 4
            f.copyInto(tagMem, pageOff, 2, 6)
            touchtagSay(ack, 1, 0)
        } else if (len == 2 && f0 == 0x50) {
            tagLive = 0
        }
    }

    fun probeSet(on: Boolean) {
        if (on) {
            if (s.nfcProbeAt != 0L) return
            s.nfcProbeAt = if (s.cycles != 0L) s.cycles else 1L
            s.nfcProbeNext = 0L
            s.nfcProbeUntil = 0L
        } else {
            if (s.nfcProbeAt == 0L) return
            s.nfcProbeAt = 0L
            s.nfcProbeOn = 0
            s.nfcProbeUntil = 0L
            s.nfcTagSeenAt = 0L
            tagLive = 0
        }
    }

    // ---- RF Transport ----

    private fun rfOut(frame: ByteArray, len: Int) {
        val peer = s.linkPeer
        val vpeer = s.nfcVPeer
        if (peer != null) {
            val copy = frame.copyOf(len)
            s.link.nfcFramesTx++
            peer.receiveNfcPayload(copy)
        } else if (vpeer != null) {
            vpeer.rfIn(s, frame, len)
        }
        // Local touch spot also hears addressed tag commands when no vpeer owns the field
        touchtagHear(frame, len)
    }

    private fun rfNetPoll() {
        if (s.nfcVPeer != null) return
        val len = s.link.dequeueNfcFrame(netRxScratch, netRxCrcScratch)
        if (len > 0) {
            rfDeliverEx(netRxScratch, len, netRxCrcScratch[0])
        }
    }

    private fun rfSend() {
        rfSent++
        val len = fifoN
        val frame = ByteArray(len)
        fifo.copyInto(frame, 0, 0, len)
        fifoN = 0
        rfOut(frame, len)
        reg[R_COMIRQ] = ((reg[R_COMIRQ].toInt() and 0xFF) or IRQ_TX).toByte()
    }

    fun rfDeliver(frame: ByteArray, len: Int = frame.size) {
        rfDeliverEx(frame, len, addCrc = true)
    }

    fun rfDeliverEx(frame: ByteArray, len: Int, addCrc: Boolean) {
        if (prng == 0) powerOn()
        onFieldEdge?.invoke()
        if (rxWait == 0 || fifoN != 0 || airR < airN || len > S1C33Consts.PN512_AIR_N) {
            rfDropped++
            return
        }
        frame.copyInto(air, 0, 0, len)
        if (addCrc) {
            val c = crc16Iso(0, frame, len)
            air[len] = c.toByte()
            air[len + 1] = (c ushr 8).toByte()
        }
        airN = len + if (addCrc) 2 else 0
        airR = 0
        airAt = s.cycles
        rxWait = 0
        rfRcvd++
        if (pendN != 0) {
            val mhz = s.activeMclkHz()
            pendAt = s.cycles + (mhz * 1e-6 * 3000.0).toLong()
        }
        if (s.irFast) {
            while (airR < airN) fifoPush(air[airR++].toInt() and 0xFF)
        }
        if (airR >= airN) {
            reg[R_COMIRQ] = ((reg[R_COMIRQ].toInt() and 0xFF) or IRQ_RX).toByte()
            rxDoneAt = s.cycles
        }
    }

    // ---- Command & Register Interface ----

    private fun cmdExec(v: Int) {
        var cmd = v and 0x0F
        val modeBits = v and 0x30
        cmds++
        if (cmd == CMD_NOCMDCHANGE) {
            cmd = reg[R_COMMAND].toInt() and 0x0F
        }
        when (cmd) {
            CMD_IDLE -> {
                rxWait = 0
                pendN = 0
                airN = 0
                airR = 0
            }
            CMD_MEM -> {
                if (fifoN == 0) {
                    for (i in 0 until 25) fifoPush(buf25[i].toInt() and 0xFF)
                } else {
                    var i = 0
                    while (i < 25 && fifoN > 0) {
                        buf25[i++] = fifoPop().toByte()
                    }
                }
                cmd = CMD_IDLE
            }
            CMD_RANDOMID -> {
                prng = prng xor (s.cycles.toInt() or 1)
                for (i in 0 until 10) buf25[i] = prngByte().toByte()
                cmd = CMD_IDLE
            }
            CMD_CALCCRC -> {
                val c = crc16Iso(reg[R_MODE].toInt() and 0xFF, fifo, fifoN)
                fifoN = 0
                reg[R_CRCMSB] = (c ushr 8).toByte()
                reg[R_CRCLSB] = c.toByte()
                reg[R_DIVIRQ] = ((reg[R_DIVIRQ].toInt() and 0xFF) or IRQ_CRC).toByte()
            }
            CMD_TRANSMIT -> {
                rfSend()
                reg[R_COMIRQ] = ((reg[R_COMIRQ].toInt() and 0xFF) or IRQ_IDLE).toByte()
                cmd = CMD_IDLE
            }
            CMD_RECEIVE, CMD_AUTOCOLL -> {
                rxWait = 1
            }
            CMD_TRANSCEIVE -> {
                if (((reg[R_TXCONTROL].toInt() and 0xFF) and 0x03) == 0) rxWait = 1
            }
            CMD_MFAUTHENT -> {}
            CMD_SOFTRESET -> {
                reset()
                return
            }
        }
        reg[R_COMMAND] = (modeBits or cmd).toByte()
    }

    private fun regWrite(a: Int, v: Int) {
        writes++
        when (a) {
            R_COMMAND -> cmdExec(v)
            R_COMIRQ, R_DIVIRQ -> {
                val cur = reg[a].toInt() and 0xFF
                reg[a] = if ((v and 0x80) != 0) {
                    (cur or (v and 0x7F)).toByte()
                } else {
                    (cur and (v and 0x7F).inv()).toByte()
                }
            }
            R_FIFODATA -> fifoPush(v)
            R_FIFOLEVEL -> {
                if ((v and 0x80) != 0) {
                    fifoN = 0
                    reg[R_ERROR] = ((reg[R_ERROR].toInt() and 0xFF) and 0x10.inv()).toByte()
                    rxWait = 0
                    airN = 0
                    airR = 0
                }
            }
            R_CONTROL -> {
                if ((v and 0x40) != 0) {
                    reg[R_COMIRQ] = ((reg[R_COMIRQ].toInt() and 0xFF) or IRQ_TIMER).toByte()
                }
                if ((v and 0x20) != 0) {
                    for (i in 0 until 10) fifoPush(buf25[i].toInt() and 0xFF)
                }
                reg[a] = (v and 0x1F).toByte()
            }
            R_BITFRAME -> {
                reg[a] = (v and 0x7F).toByte()
                if ((v and 0x80) != 0 && (reg[R_COMMAND].toInt() and 0x0F) == CMD_TRANSCEIVE) {
                    if (((reg[R_TXCONTROL].toInt() and 0xFF) and 0x03) != 0) {
                        rfSend()
                        rxWait = 1
                    } else {
                        val mhz = s.activeMclkHz()
                        pendN = fifoN
                        fifo.copyInto(pend, 0, 0, fifoN)
                        fifoN = 0
                        if (rxDoneAt != 0L && (s.cycles - rxDoneAt) < (mhz * 1e-6 * 5000.0).toLong()) {
                            pendAt = s.cycles + (mhz * 1e-6 * 150.0).toLong()
                        } else {
                            pendAt = s.cycles + (mhz * 1e-6 * (1000.0 + 300.0 * (prngByte() and 7))).toLong()
                        }
                        rxWait = 1
                    }
                }
            }
            R_ERROR, R_STATUS1, R_STATUS2 -> {} // read-only
            else -> reg[a] = v.toByte()
        }
    }

    private fun regRead(a: Int): Int {
        reads++
        return when (a) {
            R_FIFODATA -> fifoPop()
            R_FIFOLEVEL -> fifoN and 0xFF
            R_STATUS1 -> {
                val crcZero = ((reg[R_CRCMSB].toInt() and 0xFF) == 0 && (reg[R_CRCLSB].toInt() and 0xFF) == 0)
                0x20 or if (crcZero) 0x40 else 0
            }
            R_STATUS2 -> {
                val cmd = reg[R_COMMAND].toInt() and 0x0F
                if (cmd == CMD_TRANSCEIVE || cmd == CMD_RECEIVE) 0x05 else 0x00
            }
            else -> reg[a].toInt() and 0xFF
        }
    }

    /** Host UART byte received on B10. */
    fun hostByte(bRaw: Int) {
        val b = bRaw and 0xFF
        if (prng == 0) powerOn()
        if (wrAddr != 0) {
            val a = wrAddr and 0x3F
            wrAddr = 0
            regWrite(a, b)
            reply(a)
        } else if ((b and 0x80) != 0) {
            reply(regRead(b and 0x3F))
        } else {
            wrAddr = 0x100 or (b and 0x3F)
        }
    }

    /** Periodic PN512 tick: polls peer frames, streams 212 kbps RX, fires probe pulses & CA holds. */
    fun caTick() {
        rfNetPoll()
        if (s.nfcProbeUntil != 0L && s.cycles >= s.nfcProbeUntil) {
            s.nfcProbeUntil = 0L
            s.nfcTagSeenAt = 0L
            probeSet(false)
        }
        if (s.nfcProbeAt != 0L && s.cycles >= s.nfcProbeAt) {
            if (s.nfcProbeOn == 0) {
                s.nfcProbeOn = 1
                touchtagArm()
            }
            if (s.cycles >= s.nfcProbeNext) {
                val mhz = s.activeMclkHz()
                s.nfcProbeNext = s.cycles + (mhz * 0.25).toLong()
                onFieldEdge?.invoke()
            }
        }
        s.nfcVPeer?.tick(s)
        if (tagOutN != 0 && s.cycles >= tagOutAt) {
            val len = tagOutN
            tagOutN = 0
            rfDeliverEx(tagOut, len, tagOutCrc != 0)
        }
        if (airR < airN) {
            val mhz = s.activeMclkHz()
            val byteCyc = (mhz * 8.0 / 212000.0).toLong().coerceAtLeast(1L)
            while (airR < airN && s.cycles >= airAt) {
                fifoPush(air[airR++].toInt() and 0xFF)
                airAt += byteCyc
            }
            if (airR >= airN) {
                reg[R_COMIRQ] = ((reg[R_COMIRQ].toInt() and 0xFF) or IRQ_RX).toByte()
                rxDoneAt = s.cycles
            }
        }
        if (pendN == 0 || s.cycles < pendAt) return
        if (airR < airN) {
            val mhz = s.activeMclkHz()
            pendAt = airAt + (mhz * 1e-6 * 500.0).toLong()
            return
        }
        rfSent++
        rfOut(pend, pendN)
        pendN = 0
        reg[R_COMIRQ] = ((reg[R_COMIRQ].toInt() and 0xFF) or IRQ_TX).toByte()
    }
}

/**
 * In-process Tamagotchi 4U/4U+ Android Phone NFC-DEP/LLCP/SNEP target emulator
 * ported faithfully from `tamaemu/nfcpeer.c` and `tamaemu/nfc_taps.h`.
 */
class S1C33NfcPeer(payloadBytes: ByteArray) {
    companion object {
        private const val NP_WAIT_ATR = 0
        private const val NP_LINK = 1
        private const val NP_CONNECTING = 2
        private const val NP_SENDING = 3
        private const val NP_RECEIVING = 4
        private const val NP_TAP_DONE = 5

        private const val LL_SYMM = 0
        private const val LL_CONNECT = 4
        private const val LL_DISC = 5
        private const val LL_CC = 6
        private const val LL_DM = 7
        private const val LL_I = 12
        private const val LL_RR = 13

        private const val LL_OUR_SAP = 32
        private const val LL_SNEP_SAP = 4
        private const val LL_FRAG = 125
        private const val NP_REPLY_US = 300.0

        private val MIME_BYTES = "application/jp.co.bandai.tamagotchiapp".encodeToByteArray()

        private val ATR_GT = byteArrayOf(
            0x46, 0x66, 0x6D,
            0x01, 0x01, 0x13,
            0x02, 0x02, 0x07, 0xFF.toByte(),
            0x03, 0x02, 0x00, 0x13,
            0x04, 0x01, 0x96.toByte(),
            0x07, 0x01, 0x03
        )

        private val DEFAULT_NFCID3 = byteArrayOf(
            0xF0.toByte(), 0x40, 0x5A, 0x11, 0x93.toByte(), 0x2C, 0x7E, 0x04, 0xF0.toByte(), 0x40
        )

        private val DEFAULT_UID = byteArrayOf(0x08, 0x5A, 0x11, 0x93.toByte())

        private fun buildTapHandshake(): ByteArray {
            val a = ByteArray(252)
            a[0] = 0x54; a[1] = 0x41; a[2] = 0x4D; a[3] = 0x41; a[4] = 0x47; a[5] = 0x4F
            a[72] = 0x02; a[73] = 0x01; a[76] = 0x08
            a[82] = 0x7C; a[83] = 0x68
            a[84] = 0x48; a[85] = 0x97.toByte(); a[86] = 0x75; a[87] = 0xA6.toByte()
            a[88] = 0x4E; a[89] = 0x99.toByte()
            a[242] = 0x02; a[249] = 0x01; a[250] = 0x8C.toByte(); a[251] = 0x05
            return a
        }

        private fun buildTapDownload(): ByteArray {
            val a = ByteArray(256)
            a[0] = 0x54; a[1] = 0x41; a[2] = 0x4D; a[3] = 0x41; a[4] = 0x47; a[5] = 0x4F
            a[72] = 0xBE.toByte(); a[73] = 0x06; a[76] = 0x08
            a[82] = 0x7C; a[83] = 0x68
            a[84] = 0x48; a[85] = 0x97.toByte(); a[86] = 0x75; a[87] = 0xA6.toByte()
            a[88] = 0x4E; a[89] = 0x99.toByte()
            a[94] = 0x10
            a[231] = 0x01
            a[248] = 0x02
            a[255] = 0x01
            return a
        }

        private val NFC_TAP_HANDSHAKE = buildTapHandshake()
        private val NFC_TAP_DOWNLOAD = buildTapDownload()
    }

    val payload: ByteArray = payloadBytes.copyOf()
    val payloadN: Int = payload.size
    var state: Int = NP_WAIT_ATR
    var tap: Int = 0
    var llcp: Int = 0
    val nfcid3 = DEFAULT_NFCID3.copyOf()
    var did: Int = 0
    var pni: Int = 0
    val uid = DEFAULT_UID.copyOf()
    var activated: Int = 0

    val out = ByteArray(S1C33Consts.PN512_AIR_N)
    var outN: Int = 0
    var outCrc: Boolean = true
    var outAt: Long = 0L

    var llPeerSap: Int = 0
    var ns: Int = 0
    var nr: Int = 0

    val tx = ByteArray(S1C33Consts.NFCPEER_MAX)
    var txN: Int = 0
    var txSent: Int = 0
    val rx = ByteArray(S1C33Consts.NFCPEER_MAX)
    var rxN: Int = 0
    var rxWant: Int = 0
    var framesIn: Long = 0L
    var framesOut: Long = 0L

    private fun replyEx(s: S1C33State, f: ByteArray, n: Int, crc: Boolean) {
        if (n > out.size) return
        val mhz = s.activeMclkHz()
        f.copyInto(out, 0, 0, n)
        outN = n
        outCrc = crc
        outAt = s.cycles + (mhz * 1e-6 * NP_REPLY_US).toLong()
    }

    private fun reply(s: S1C33State, f: ByteArray, n: Int) = replyEx(s, f, n, true)

    private fun sendLlcp(s: S1C33State, pdu: ByteArray, n: Int) {
        if (n + 4 > S1C33Consts.PN512_AIR_N) return
        val f = ByteArray(n + 4)
        f[0] = (n + 4).toByte()
        f[1] = 0xD5.toByte()
        f[2] = 0x07
        f[3] = (pni and 3).toByte()
        pdu.copyInto(f, 4, 0, n)
        reply(s, f, n + 4)
    }

    private fun llcpHdr(o: ByteArray, dsap: Int, ptype: Int, ssap: Int): Int {
        val v = ((dsap and 0x3F) shl 10) or ((ptype and 0x0F) shl 6) or (ssap and 0x3F)
        o[0] = (v ushr 8).toByte()
        o[1] = v.toByte()
        return 2
    }

    private fun sendSymm(s: S1C33State) {
        val pdu = ByteArray(2)
        llcpHdr(pdu, 0, LL_SYMM, 0)
        sendLlcp(s, pdu, 2)
    }

    private fun buildTap() {
        val app = ByteArray(S1C33Consts.NFCPEER_MAX)
        var total: Int
        if (tap == 0) {
            NFC_TAP_HANDSHAKE.copyInto(app, 0, 0, 242)
            NFC_TAP_HANDSHAKE.copyInto(app, 248, 242, 252)
            total = 258
        } else {
            val item = payloadN
            total = 256 + 8 + item + 2
            if (total > app.size) {
                state = NP_TAP_DONE
                return
            }
            NFC_TAP_DOWNLOAD.copyInto(app, 0, 0, 256)
            app[256] = 0x03; app[257] = 0; app[258] = 0; app[259] = 0
            app[260] = 0x01; app[261] = 0
            app[262] = item.toByte(); app[263] = (item ushr 8).toByte()
            payload.copyInto(app, 264, 0, item)
            app[72] = total.toByte(); app[73] = (total ushr 8).toByte()
            app[132] = 0x01
            var sum = 0
            for (i in 0 until total - 2) sum = (sum + (app[i].toInt() and 0xFF)) and 0xFFFF
            app[total - 2] = sum.toByte()
            app[total - 1] = (sum ushr 8).toByte()
        }
        while ((total and 3) != 0) app[total++] = 0

        val tl = MIME_BYTES.size
        val ndef = ByteArray(S1C33Consts.NFCPEER_MAX)
        var n = 0
        ndef[n++] = 0xC2.toByte()
        ndef[n++] = tl.toByte()
        ndef[n++] = (total ushr 24).toByte()
        ndef[n++] = (total ushr 16).toByte()
        ndef[n++] = (total ushr 8).toByte()
        ndef[n++] = total.toByte()
        MIME_BYTES.copyInto(ndef, n, 0, tl); n += tl
        app.copyInto(ndef, n, 0, total); n += total

        txN = 0
        tx[txN++] = 0x10
        tx[txN++] = 0x02
        tx[txN++] = (n ushr 24).toByte()
        tx[txN++] = (n ushr 16).toByte()
        tx[txN++] = (n ushr 8).toByte()
        tx[txN++] = n.toByte()
        ndef.copyInto(tx, txN, 0, n)
        txN += n
        txSent = 0
    }

    private fun sendFragment(s: S1C33State) {
        val left = txN - txSent
        val n = if (left > LL_FRAG) LL_FRAG else left
        val pdu = ByteArray(3 + LL_FRAG)
        var k = llcpHdr(pdu, LL_SNEP_SAP, LL_I, LL_OUR_SAP)
        pdu[k++] = (((ns and 15) shl 4) or (nr and 15)).toByte()
        tx.copyInto(pdu, k, txSent, txSent + n)
        txSent += n
        ns = (ns + 1) and 15
        sendLlcp(s, pdu, k + n)
    }

    private fun sendAtrRes(s: S1C33State, atrReq: ByteArray, reqLen: Int) {
        val f = ByteArray(64)
        val bn = reqLen - 1
        did = if (bn >= 13) atrReq[13].toInt() and 0xFF else 0
        llcp = 0
        if (bn >= 19 && ((atrReq[16].toInt() and 0x02) != 0)) {
            if ((atrReq[17].toInt() and 0xFF) == 0x46 &&
                (atrReq[18].toInt() and 0xFF) == 0x66 &&
                (atrReq[19].toInt() and 0xFF) == 0x6D
            ) {
                llcp = 1
            }
        }
        var n = 0
        f[n++] = 0
        f[n++] = 0xD5.toByte()
        f[n++] = 0x01
        nfcid3.copyInto(f, n, 0, 10); n += 10
        f[n++] = did.toByte()
        f[n++] = 0x00 // BSt
        f[n++] = 0x00 // BRt
        f[n++] = 0x08 // TO
        f[n++] = 0x32 // PPt
        ATR_GT.copyInto(f, n, 0, ATR_GT.size); n += ATR_GT.size
        f[0] = n.toByte()
        reply(s, f, n)

        state = NP_LINK
        ns = 0; nr = 0
        rxN = 0; rxWant = 0
        txN = 0; txSent = 0
        llPeerSap = 0
    }

    private fun llcpIn(s: S1C33State, frame: ByteArray, off: Int, n: Int) {
        if (n < 2) {
            sendSymm(s)
            return
        }
        val v = ((frame[off].toInt() and 0xFF) shl 8) or (frame[off + 1].toInt() and 0xFF)
        val dsap = (v ushr 10) and 0x3F
        val ptype = (v ushr 6) and 0x0F
        val ssap = v and 0x3F
        val bodyOff = off + 2
        val bn = n - 2

        if (ptype == LL_DISC) {
            val o = ByteArray(3)
            val k = llcpHdr(o, ssap, LL_DM, dsap)
            o[k] = 0x00
            sendLlcp(s, o, k + 1)
            state = NP_TAP_DONE
            return
        }

        if (ptype == LL_CONNECT && dsap == LL_SNEP_SAP) {
            llPeerSap = ssap
            nr = 0
            rxN = 0
            rxWant = 0
            val o = ByteArray(16)
            var k = llcpHdr(o, ssap, LL_CC, LL_SNEP_SAP)
            o[k++] = 0x02; o[k++] = 0x02; o[k++] = 0x07; o[k++] = 0x40
            o[k++] = 0x05; o[k++] = 0x01; o[k++] = 0x0F
            sendLlcp(s, o, k)
            state = NP_RECEIVING
            return
        }

        if (ptype == LL_I) {
            if (bn < 1) {
                sendSymm(s)
                return
            }
            val inNs = ((frame[bodyOff].toInt() and 0xFF) ushr 4) and 15
            var dataOff = bodyOff + 1
            var dn = bn - 1
            nr = (inNs + 1) and 15

            if (state == NP_RECEIVING || llPeerSap != 0) {
                if (rxWant == 0 && dn >= 6) {
                    rxWant = ((frame[dataOff + 2].toInt() and 0xFF) shl 24) or
                        ((frame[dataOff + 3].toInt() and 0xFF) shl 16) or
                        ((frame[dataOff + 4].toInt() and 0xFF) shl 8) or
                        (frame[dataOff + 5].toInt() and 0xFF)
                    dataOff += 6
                    dn -= 6
                }
                if (dn > 0 && rxN + dn <= rx.size) {
                    frame.copyInto(rx, rxN, dataOff, dataOff + dn)
                    rxN += dn
                }
                val o = ByteArray(16)
                if (rxN >= rxWant) {
                    var k = llcpHdr(o, llPeerSap, LL_I, LL_SNEP_SAP)
                    o[k++] = (((ns and 15) shl 4) or (nr and 15)).toByte()
                    o[k++] = 0x10; o[k++] = 0x81.toByte()
                    o[k++] = 0; o[k++] = 0; o[k++] = 0; o[k++] = 0
                    ns = (ns + 1) and 15
                    sendLlcp(s, o, k)
                    state = NP_TAP_DONE
                    if (tap == 0) tap = 1
                } else if (rxN == dn) {
                    var k = llcpHdr(o, llPeerSap, LL_I, LL_SNEP_SAP)
                    o[k++] = (((ns and 15) shl 4) or (nr and 15)).toByte()
                    o[k++] = 0x10; o[k++] = 0x80.toByte()
                    o[k++] = 0; o[k++] = 0; o[k++] = 0; o[k++] = 0
                    ns = (ns + 1) and 15
                    sendLlcp(s, o, k)
                } else {
                    var k = llcpHdr(o, llPeerSap, LL_RR, LL_SNEP_SAP)
                    o[k++] = (nr and 15).toByte()
                    sendLlcp(s, o, k)
                }
                return
            }

            val b1 = if (dn >= 2) frame[dataOff + 1].toInt() and 0xFF else 0
            if (dn >= 2 && b1 == 0x80) {
                sendFragment(s)
            } else if (dn >= 2 && b1 == 0x81) {
                val o = ByteArray(3)
                var k = llcpHdr(o, LL_SNEP_SAP, LL_RR, LL_OUR_SAP)
                o[k++] = (nr and 15).toByte()
                sendLlcp(s, o, k)
                state = NP_TAP_DONE
            } else {
                sendSymm(s)
            }
            return
        }

        if (ptype == LL_CC) {
            buildTap()
            if (txN > 0) {
                state = NP_SENDING
                sendFragment(s)
            } else {
                sendSymm(s)
            }
            return
        }

        if (ptype == LL_RR) {
            if (state == NP_SENDING && txSent < txN) sendFragment(s)
            else sendSymm(s)
            return
        }

        if (ptype == LL_SYMM) {
            if (state == NP_LINK) {
                val o = ByteArray(2)
                llcpHdr(o, LL_SNEP_SAP, LL_CONNECT, LL_OUR_SAP)
                sendLlcp(s, o, 2)
                state = NP_CONNECTING
            } else if (state == NP_SENDING && txSent < txN) {
                sendFragment(s)
            } else {
                sendSymm(s)
            }
            return
        }

        sendSymm(s)
    }

    fun rfIn(s: S1C33State, frame: ByteArray, len: Int) {
        if (len < 1) return
        framesIn++
        val f0 = frame[0].toInt() and 0xFF
        val f1 = if (len >= 2) frame[1].toInt() and 0xFF else 0

        if (len == 1 && (f0 == 0x26 || f0 == 0x52)) {
            activated = 0
            replyEx(s, byteArrayOf(0x01, 0x01), 2, false)
            return
        }
        if (len == 2 && f0 == 0x93 && f1 == 0x20) {
            val a = ByteArray(5)
            uid.copyInto(a, 0, 0, 4)
            a[4] = (a[0].toInt() xor a[1].toInt() xor a[2].toInt() xor a[3].toInt()).toByte()
            replyEx(s, a, 5, false)
            return
        }
        if (len >= 7 && f0 == 0x93 && f1 == 0x70) {
            activated = 1
            reply(s, byteArrayOf(0x40), 1)
            return
        }

        val bn = len - 1
        if (bn < 2) return
        val b0 = frame[1].toInt() and 0xFF
        val b1 = frame[2].toInt() and 0xFF

        if (b0 == 0xD4 && b1 == 0x00) {
            sendAtrRes(s, frame, len)
            return
        }
        if (b0 == 0xD4 && b1 == 0x06) {
            if (bn < 3) return
            val pfb = frame[3].toInt() and 0xFF
            pni = pfb and 0x03
            val hasDid = (pfb ushr 2) and 1
            val hasNad = (pfb ushr 3) and 1
            val relOff = 3 + hasDid + hasNad
            if (relOff > bn) return
            val dataOff = 1 + relOff
            val dn = bn - relOff
            if (llcp != 0) {
                llcpIn(s, frame, dataOff, dn)
                return
            }
            val f = byteArrayOf(4, 0xD5.toByte(), 0x07, pni.toByte())
            reply(s, f, 4)
        }
    }

    fun tick(s: S1C33State) {
        if (outAt == 0L || s.cycles < outAt) return
        outAt = 0L
        framesOut++
        s.pn512.rfDeliverEx(out, outN, outCrc)
    }
}

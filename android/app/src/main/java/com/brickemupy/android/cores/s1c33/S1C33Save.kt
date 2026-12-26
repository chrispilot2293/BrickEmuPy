package com.brickemupy.android.cores.s1c33

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * NOR flash `.sav` persistence, `TAMASAVE` v1 container codec (ported from `tamaemu/tamasave.c`),
 * and full binary emulator state snapshots (ported from `tamaemu/state.c`).
 */
object S1C33Save {

    private val STATE_MAGIC = "S1C33KT1".encodeToByteArray()
    private const val STATE_VERSION = 1

    private val TAMASAVE_MAGIC = "TAMASAVE".encodeToByteArray()
    private const val TAMASAVE_VERSION = 1
    private const val HEADER_SIZE = 16
    private const val RECORD_HEADER_SIZE = 12
    private const val META_SIZE = 32
    private const val STAT_HEADER_SIZE = 52

    data class TamaSaveContainer(
        val lineage: ByteArray = ByteArray(16),
        val revision: Long = 0L,
        val savedUtcMs: Long = 0L,
        val device: String = "",
        val sav: ByteArray = ByteArray(0),
        val ram: ByteArray = ByteArray(0),
        val state: ByteArray? = null,
        val stateRuntime: String = "",
        val stateBuild: String = "",
        val stateVersion: Int = 0
    )

    fun crc32(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        val c = CRC32()
        c.update(data, offset, length)
        return c.value.toInt()
    }

    // ---- NOR Flash .sav Persistence ----

    fun loadSavIntoState(state: S1C33State, savPath: String): Boolean {
        if (savPath.isBlank()) return false
        val f = File(savPath)
        if (!f.isFile || f.length() <= 0L) return false
        return runCatching {
            val bytes = f.readBytes()
            if (bytes.size >= HEADER_SIZE && matchesMagic(bytes, 0, TAMASAVE_MAGIC)) {
                val container = decodeTamaSave(bytes) ?: return@runCatching false
                val savLen = container.sav.size.coerceAtMost(state.rom.size)
                container.sav.copyInto(state.rom, 0, 0, savLen)
                val ramLen = container.ram.size.coerceAtMost(state.a0ram.size)
                container.ram.copyInto(state.a0ram, 0, 0, ramLen)
                true
            } else {
                val len = bytes.size.coerceAtMost(state.rom.size)
                bytes.copyInto(state.rom, 0, 0, len)
                true
            }
        }.getOrDefault(false)
    }

    fun flushSavFromState(state: S1C33State, savPath: String?): Boolean {
        if (savPath.isNullOrBlank()) return false
        if (!state.flashDirty) return true
        return runCatching {
            val target = File(savPath)
            target.parentFile?.mkdirs()
            val tmp = File(savPath + ".tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(state.rom, 0, state.dev.romSize)
                fos.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                // Fallback direct write if rename across mount fails
                FileOutputStream(target).use { fos ->
                    fos.write(state.rom, 0, state.dev.romSize)
                }
                tmp.delete()
            }
            state.flashDirty = false
            true
        }.getOrDefault(false)
    }

    // ---- TAMASAVE Container Codec (tamaemu/tamasave.c) ----

    private fun matchesMagic(data: ByteArray, off: Int, magic: ByteArray): Boolean {
        if (off < 0 || off + magic.size > data.size) return false
        for (i in magic.indices) if (data[off + i] != magic[i]) return false
        return true
    }

    private fun validAsciiDevice(s: ByteArray, off: Int, len: Int): Boolean {
        if (len <= 0 || len >= 32 || off + len > s.size) return false
        for (i in 0 until len) {
            val c = s[off + i].toInt() and 0xFF
            if (c < 0x20 || c > 0x7E) return false
        }
        return true
    }

    private fun validTag(data: ByteArray, off: Int, size: Int): Boolean {
        var len = 0
        while (len < size && data[off + len].toInt() != 0) len++
        return len in 1 until size && validAsciiDevice(data, off, len)
    }

    private fun writeRecord(out: ByteArrayOutputStream, type: String, payload: ByteArray) {
        val hdr = ByteBuffer.allocate(RECORD_HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put(type.encodeToByteArray(), 0, 4)
        hdr.putInt(payload.size)
        hdr.putInt(crc32(payload))
        out.write(hdr.array())
        out.write(payload)
    }

    fun encodeTamaSave(save: TamaSaveContainer): ByteArray? {
        if (save.sav.isEmpty() || save.ram.isEmpty()) return null
        val devBytes = save.device.encodeToByteArray()
        if (!validAsciiDevice(devBytes, 0, devBytes.size)) return null

        var statPayload: ByteArray? = null
        var recordCount = 4
        if (save.state != null && save.state.isNotEmpty()) {
            val rt = save.stateRuntime.encodeToByteArray()
            val bld = save.stateBuild.encodeToByteArray()
            if (rt.isEmpty() || rt.size >= 16 || bld.isEmpty() || bld.size >= 32) return null
            val sb = ByteBuffer.allocate(STAT_HEADER_SIZE + save.state.size).order(ByteOrder.LITTLE_ENDIAN)
            val rtPad = ByteArray(16)
            rt.copyInto(rtPad)
            val bldPad = ByteArray(32)
            bld.copyInto(bldPad)
            sb.put(rtPad)
            sb.put(bldPad)
            sb.putInt(save.stateVersion)
            sb.put(save.state)
            statPayload = sb.array()
            recordCount++
        }

        val baos = ByteArrayOutputStream(HEADER_SIZE + 256 + save.sav.size + save.ram.size + (statPayload?.size ?: 0))
        val hdr = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put(TAMASAVE_MAGIC)
        hdr.putInt(TAMASAVE_VERSION)
        hdr.putInt(recordCount)
        baos.write(hdr.array())

        val meta = ByteBuffer.allocate(META_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        val lin = ByteArray(16)
        save.lineage.copyInto(lin, 0, 0, save.lineage.size.coerceAtMost(16))
        meta.put(lin)
        meta.putLong(save.revision)
        meta.putLong(save.savedUtcMs)

        writeRecord(baos, "META", meta.array())
        writeRecord(baos, "DEV ", devBytes)
        writeRecord(baos, "SAV ", save.sav)
        writeRecord(baos, "RAM ", save.ram)
        if (statPayload != null) writeRecord(baos, "STAT", statPayload)
        return baos.toByteArray()
    }

    fun decodeTamaSave(wire: ByteArray): TamaSaveContainer? {
        if (wire.size < HEADER_SIZE || !matchesMagic(wire, 0, TAMASAVE_MAGIC)) return null
        val bb = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        if (bb.getInt(8) != TAMASAVE_VERSION) return null
        val recordCount = bb.getInt(12)
        if (recordCount < 4) return null

        var offset = HEADER_SIZE
        var hasMeta = false
        var hasDev = false
        var hasSav = false
        var hasRam = false
        var hasStat = false

        var lineage = ByteArray(16)
        var revision = 0L
        var savedUtcMs = 0L
        var device = ""
        var sav = ByteArray(0)
        var ram = ByteArray(0)
        var stateBytes: ByteArray? = null
        var stateRuntime = ""
        var stateBuild = ""
        var stateVersion = 0

        for (recIdx in 0 until recordCount) {
            if (offset < 0 || wire.size - offset < RECORD_HEADER_SIZE) return null
            val typeStr = String(wire, offset, 4, Charsets.US_ASCII)
            val length = bb.getInt(offset + 4)
            val expectedCrc = bb.getInt(offset + 8)
            if (length < 0 || length > wire.size - offset - RECORD_HEADER_SIZE) return null
            val dataOff = offset + RECORD_HEADER_SIZE
            if (crc32(wire, dataOff, length) != expectedCrc) {
                if (typeStr == "STAT") {
                    offset = dataOff + length
                    continue
                }
                return null
            }

            when (typeStr) {
                "META" -> {
                    if (hasMeta || length != META_SIZE) return null
                    lineage = wire.copyOfRange(dataOff, dataOff + 16)
                    revision = bb.getLong(dataOff + 16)
                    savedUtcMs = bb.getLong(dataOff + 24)
                    hasMeta = true
                }
                "DEV " -> {
                    if (hasDev || !validAsciiDevice(wire, dataOff, length)) return null
                    device = String(wire, dataOff, length, Charsets.US_ASCII)
                    hasDev = true
                }
                "SAV " -> {
                    if (hasSav || length == 0) return null
                    sav = wire.copyOfRange(dataOff, dataOff + length)
                    hasSav = true
                }
                "RAM " -> {
                    if (hasRam || length == 0) return null
                    ram = wire.copyOfRange(dataOff, dataOff + length)
                    hasRam = true
                }
                "STAT" -> {
                    if (!hasStat && length > STAT_HEADER_SIZE &&
                        validTag(wire, dataOff, 16) && validTag(wire, dataOff + 16, 32)
                    ) {
                        stateRuntime = cString(wire, dataOff, 16)
                        stateBuild = cString(wire, dataOff + 16, 32)
                        stateVersion = bb.getInt(dataOff + 48)
                        stateBytes = wire.copyOfRange(dataOff + STAT_HEADER_SIZE, dataOff + length)
                        hasStat = true
                    }
                }
                else -> {
                    // Future record types skipped after CRC validation
                }
            }
            offset = dataOff + length
        }

        if (offset != wire.size || !hasMeta || !hasDev || !hasSav || !hasRam) return null
        return TamaSaveContainer(
            lineage = lineage,
            revision = revision,
            savedUtcMs = savedUtcMs,
            device = device,
            sav = sav,
            ram = ram,
            state = stateBytes,
            stateRuntime = stateRuntime,
            stateBuild = stateBuild,
            stateVersion = stateVersion
        )
    }

    private fun cString(buf: ByteArray, off: Int, maxLen: Int): String {
        var n = 0
        while (n < maxLen && buf[off + n].toInt() != 0) n++
        return String(buf, off, n, Charsets.US_ASCII)
    }

    // ---- Full Binary Emulator State Snapshot (exportStateBytes / importStateBytes) ----

    fun encodeState(s: S1C33State): ByteArray? {
        if (s.stopped) return null
        val devNameBytes = s.dev.name.encodeToByteArray()
        if (devNameBytes.size >= 32) return null

        // Calculate exact buffer size:
        // Header (52) + CPU/state (~512) + RAMs (32K + 12K + 4K + 8K = 56K) + LCD GRAM (42768) + PN512 (~1K) + CRC32 (4)
        val cap = 128 * 1024
        val buf = ByteBuffer.allocate(cap).order(ByteOrder.LITTLE_ENDIAN)

        // Header
        buf.put(STATE_MAGIC)                              // 8
        buf.putInt(STATE_VERSION)                         // 4
        val devPad = ByteArray(32)
        devNameBytes.copyInto(devPad)
        buf.put(devPad)                                   // 32
        buf.putInt(s.dev.romSize)                         // 4
        buf.putInt(crc32(s.rom, 0, s.dev.romSize))        // 4

        // CPU
        for (i in 0 until 16) buf.putInt(s.r[i])
        buf.putInt(s.sp); buf.putInt(s.alr); buf.putInt(s.ahr)
        buf.putInt(s.ttbr); buf.putInt(s.idir); buf.putInt(s.dbbr)
        buf.putInt(s.pc)
        buf.put(s.fN.toByte()); buf.put(s.fZ.toByte()); buf.put(s.fV.toByte())
        buf.put(s.fC.toByte()); buf.put(s.fIe.toByte()); buf.put(s.il.toByte())
        buf.putInt(s.psrRest)
        buf.putInt(s.extCount); buf.putInt(s.extVal0); buf.putInt(s.extVal1)
        buf.put(if (s.halted) 1 else 0)
        buf.put(if (s.haltHard) 1 else 0)
        buf.putLong(s.wakeAt)
        buf.putLong(s.cycles)

        // RAM regions
        buf.put(s.a0ram)
        buf.put(s.ivram)
        buf.put(s.dstram)
        buf.put(s.ioram)

        // CMU
        buf.put(if (s.cmuUnlocked) 1 else 0)
        buf.putInt(s.cmuSccr); buf.putInt(s.cmuPllc); buf.putInt(s.cmuOpt)
        buf.putDouble(s.cmuOsc3Hz); buf.putDouble(s.cmuMclkHz)

        // 6x T16
        for (i in 0 until 6) {
            buf.putInt(s.t16Counter[i])
            buf.put(s.t16AFired[i])
            buf.putLong(s.t16Accum[i])
            buf.putLong(s.t16Fires[i])
        }

        // ITC & Input
        buf.putInt(s.pendingIrq)
        buf.put(s.pendingLevel.toByte())
        buf.put(if (s.wakeReq) 1 else 0)
        buf.putLong(s.lastTick)
        buf.put(s.btnMask.toByte())

        // RTC & Tone
        buf.putDouble(s.rtcSecFrac)
        buf.putDouble(s.rtcIrqFrac)
        buf.putDouble(s.emuSecs)
        buf.putLong(s.rtcIrqClears)
        buf.putLong(s.rtcSecondsCounted)
        buf.putInt(s.t2Attacks)
        buf.putDouble(s.t2Freq)
        buf.putDouble(s.t2Duty)
        buf.put(s.toneOn.toByte())
        buf.putFloat(s.toneFreq)

        // NOR Flash controller state
        buf.putInt(s.flashState)
        buf.put(if (s.flashAutoselect) 1 else 0)
        buf.putInt(s.flashBusy)
        buf.putInt(s.flashOpData)
        buf.put(if (s.flashToggle) 1 else 0)

        // IR & GPIO-IR
        buf.putDouble(s.irActiveAt)
        buf.putLong(s.irTxReadyAt)
        buf.putLong(s.irRxNextAt)
        buf.put(s.irgPortLatch.toByte())
        buf.putInt(s.irgTxBurst)
        buf.putLong(s.irgTxStart)
        buf.putLong(s.irgTxLastEdge)
        buf.putLong(s.irgTxPrevEnd)
        buf.put(s.irgEvt)
        buf.putInt(s.irgEvtN)
        buf.putInt(s.irgRxHave)
        buf.putInt(s.irgRxGapUs)
        buf.putInt(s.irgRxMarkUs)
        buf.putLong(s.irgRxStart)
        buf.putLong(s.irgRxUntil)
        buf.putInt(s.irgRxMarking)
        buf.putLong(s.irgVEnd)

        // LCD
        val lcd = s.lcd
        for (i in lcd.gram.indices) buf.putShort(lcd.gram[i])
        buf.put(lcd.cmd.toByte())
        buf.putInt(lcd.argc)
        buf.put(lcd.args)
        buf.putInt(lcd.xs); buf.putInt(lcd.xe); buf.putInt(lcd.ys); buf.putInt(lcd.ye)
        buf.putInt(lcd.cx); buf.putInt(lcd.cy)
        buf.put(lcd.madctl.toByte()); buf.put(lcd.colmod.toByte())
        buf.put(if (lcd.sleepOut) 1 else 0)
        buf.put(if (lcd.dispOn) 1 else 0)
        buf.put(if (lcd.inverted) 1 else 0)
        buf.put(lcd.pixBuf)
        buf.putInt(lcd.pixN)
        buf.putLong(lcd.frameMarker)

        // PN512 + Probe
        val n = s.pn512
        buf.put(n.reg)
        buf.put(n.fifo)
        buf.putInt(n.fifoN)
        buf.put(n.buf25)
        buf.putInt(n.wrAddr)
        buf.put(n.txq)
        buf.putInt(n.txqR); buf.putInt(n.txqW)
        buf.putLong(n.replyAt)
        buf.putInt(n.prng)
        buf.put(n.rxWait.toByte())
        buf.put(n.pend)
        buf.putInt(n.pendN)
        buf.putLong(n.pendAt)
        buf.put(n.air)
        buf.putInt(n.airN); buf.putInt(n.airR)
        buf.putLong(n.airAt)
        buf.putLong(n.rxDoneAt)
        buf.put(n.tagMem)
        buf.put(n.tagOut)
        buf.putInt(n.tagOutN)
        buf.put(n.tagOutCrc.toByte())
        buf.putLong(n.tagOutAt)
        buf.put(n.tagLive.toByte())
        buf.putLong(s.nfcProbeAt)
        buf.putLong(s.nfcProbeNext)
        buf.putLong(s.nfcProbeUntil)
        buf.putLong(s.nfcTagSeenAt)
        buf.putInt(s.nfcProbeOn)

        val payloadLen = buf.position()
        val checksum = crc32(buf.array(), 0, payloadLen)
        buf.putInt(checksum)
        return buf.array().copyOf(payloadLen + 4)
    }

    fun decodeState(s: S1C33State, blob: ByteArray): Boolean {
        if (blob.size < 56 || !matchesMagic(blob, 0, STATE_MAGIC)) return false
        val expectedCrc = ByteBuffer.wrap(blob, blob.size - 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        if (crc32(blob, 0, blob.size - 4) != expectedCrc) return false

        val buf = ByteBuffer.wrap(blob, 0, blob.size - 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(8)
        if (buf.int != STATE_VERSION) return false

        val devPad = ByteArray(32)
        buf.get(devPad)
        val savedDev = cString(devPad, 0, 32)
        if (savedDev != s.dev.name) return false
        val savedRomSize = buf.int
        if (savedRomSize != s.dev.romSize) return false
        val savedFlashCrc = buf.int
        if (savedFlashCrc != crc32(s.rom, 0, s.dev.romSize)) return false

        return runCatching {
            // CPU
            for (i in 0 until 16) s.r[i] = buf.int
            s.sp = buf.int; s.alr = buf.int; s.ahr = buf.int
            s.ttbr = buf.int; s.idir = buf.int; s.dbbr = buf.int
            s.pc = buf.int
            s.fN = buf.get().toInt() and 1
            s.fZ = buf.get().toInt() and 1
            s.fV = buf.get().toInt() and 1
            s.fC = buf.get().toInt() and 1
            s.fIe = buf.get().toInt() and 1
            s.il = buf.get().toInt() and 0xF
            s.psrRest = buf.int
            s.extCount = buf.int; s.extVal0 = buf.int; s.extVal1 = buf.int
            s.halted = buf.get().toInt() != 0
            s.haltHard = buf.get().toInt() != 0
            s.wakeAt = buf.long
            s.cycles = buf.long
            s.stopped = false
            s.stopReason = ""

            // RAMs
            buf.get(s.a0ram)
            buf.get(s.ivram)
            buf.get(s.dstram)
            buf.get(s.ioram)

            // CMU
            s.cmuUnlocked = buf.get().toInt() != 0
            s.cmuSccr = buf.int; s.cmuPllc = buf.int; s.cmuOpt = buf.int
            s.cmuOsc3Hz = buf.double; s.cmuMclkHz = buf.double

            // 6x T16
            for (i in 0 until 6) {
                s.t16Counter[i] = buf.int and 0xFFFF
                s.t16AFired[i] = buf.get()
                s.t16Accum[i] = buf.long
                s.t16Fires[i] = buf.long
            }

            // ITC & Input
            s.pendingIrq = buf.int
            s.pendingLevel = buf.get().toInt() and 0xFF
            s.wakeReq = buf.get().toInt() != 0
            s.lastTick = buf.long
            s.btnMask = buf.get().toInt() and 7

            // RTC & Tone
            s.rtcSecFrac = buf.double
            s.rtcIrqFrac = buf.double
            s.emuSecs = buf.double
            s.rtcIrqClears = buf.long
            s.rtcSecondsCounted = buf.long
            s.t2Attacks = buf.int
            s.t2Freq = buf.double
            s.t2Duty = buf.double
            s.toneOn = buf.get().toInt() and 1
            s.toneFreq = buf.float
            s.toneEvR = s.toneEvW

            // NOR Flash
            s.flashState = buf.int
            s.flashAutoselect = buf.get().toInt() != 0
            s.flashBusy = buf.int
            s.flashOpData = buf.int
            s.flashToggle = buf.get().toInt() != 0

            // IR & GPIO-IR
            s.irActiveAt = buf.double
            s.irTxReadyAt = buf.long
            s.irRxNextAt = buf.long
            s.irgPortLatch = buf.get().toInt() and 0xFF
            s.irgTxBurst = buf.int
            s.irgTxStart = buf.long
            s.irgTxLastEdge = buf.long
            s.irgTxPrevEnd = buf.long
            buf.get(s.irgEvt)
            s.irgEvtN = buf.int
            s.irgRxHave = buf.int
            s.irgRxGapUs = buf.int
            s.irgRxMarkUs = buf.int
            s.irgRxStart = buf.long
            s.irgRxUntil = buf.long
            s.irgRxMarking = buf.int
            s.irgVEnd = buf.long

            // LCD
            val lcd = s.lcd
            for (i in lcd.gram.indices) lcd.gram[i] = buf.short
            lcd.cmd = buf.get().toInt() and 0xFF
            lcd.argc = buf.int
            buf.get(lcd.args)
            lcd.xs = buf.int; lcd.xe = buf.int; lcd.ys = buf.int; lcd.ye = buf.int
            lcd.cx = buf.int; lcd.cy = buf.int
            lcd.madctl = buf.get().toInt() and 0xFF
            lcd.colmod = buf.get().toInt() and 0xFF
            lcd.sleepOut = buf.get().toInt() != 0
            lcd.dispOn = buf.get().toInt() != 0
            lcd.inverted = buf.get().toInt() != 0
            buf.get(lcd.pixBuf)
            lcd.pixN = buf.int
            lcd.frameMarker = buf.long

            // PN512 + Probe
            val n = s.pn512
            buf.get(n.reg)
            buf.get(n.fifo)
            n.fifoN = buf.int
            buf.get(n.buf25)
            n.wrAddr = buf.int
            buf.get(n.txq)
            n.txqR = buf.int; n.txqW = buf.int
            n.replyAt = buf.long
            n.prng = buf.int
            n.rxWait = buf.get().toInt() and 0xFF
            buf.get(n.pend)
            n.pendN = buf.int
            n.pendAt = buf.long
            buf.get(n.air)
            n.airN = buf.int; n.airR = buf.int
            n.airAt = buf.long
            n.rxDoneAt = buf.long
            buf.get(n.tagMem)
            buf.get(n.tagOut)
            n.tagOutN = buf.int
            n.tagOutCrc = buf.get().toInt() and 0xFF
            n.tagOutAt = buf.long
            n.tagLive = buf.get().toInt() and 0xFF
            s.nfcProbeAt = buf.long
            s.nfcProbeNext = buf.long
            s.nfcProbeUntil = buf.long
            s.nfcTagSeenAt = buf.long
            s.nfcProbeOn = buf.int

            buf.remaining() == 0
        }.getOrDefault(false)
    }
}

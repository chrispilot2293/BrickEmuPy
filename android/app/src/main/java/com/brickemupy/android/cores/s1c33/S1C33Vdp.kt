package com.brickemupy.android.cores.s1c33

/**
 * Tamagotchi P's Virtual Deco Pierce (VDP) & Physical Deco Pierce (GigaDevice GD25Q20 SPI Flash)
 * controller.
 *
 * Supports BOTH real-world Tamagotchi P's pierce formats seamlessly via `attachVdp(vdpBytes)`:
 * 1. **Mr. Blinky Virtual Deco Pierce (VDP) / TAMAGO DLC payloads** (raw `.vdp`/`.bin`, JPEG-wrapped
 *    `.jpg` containing `TAMAGO` records after `FF D9`, or concatenated multi-part VDP packs):
 *    Extracts each verified `TAMAGO` record (big-endian length + 16-bit additive MAC), routes it
 *    using the exact `tamaemu/tools/dlc.c` NOR flash slot geometry (`0x720000` VDP destinations,
 *    `0x750000` VDP recipes, plus Meals/Snacks/Clothing/Accessories/Items/Wallpapers/Games),
 *    and installs it into NOR flash while keeping backups so `attachVdp(null)` can cleanly eject.
 * 2. **Physical Deco Pierce 256 KiB GD25Q20 SPI Flash ROM dumps** (raw binary dump without a
 *    `TAMAGO` header): mounts into a complete GD25Q20 SPI Flash state machine (`0x03` Read,
 *    `0x0B` Fast Read, `0x9F` RDID -> `C8 40 12`, `0x90` REMS -> `C8 11`, `0xAB` Release PD,
 *    `0x05` RDSR, `0x06` WREN, `0x04` WRDI, `0x02` Page Program, `0x20` 4 KiB Sector Erase,
 *    `0x52`/`0xD8` Block Erase, `0xC7`/`0x60` Chip Erase).
 */
class S1C33DecoPierce {

    companion object {
        private val TAMAGO_MAGIC = byteArrayOf(0x54, 0x41, 0x4D, 0x41, 0x47, 0x4F) // "TAMAGO"
        private const val GD25Q20_SIZE = 256 * 1024 // 2 Mbit = 256 KiB

        // GD25Q20 SPI Flash states
        private const val SPI_IDLE = 0
        private const val SPI_ADDR = 1
        private const val SPI_DUMMY = 2
        private const val SPI_READ = 3
        private const val SPI_PROG = 4
        private const val SPI_RDID = 5
        private const val SPI_REMS = 6
        private const val SPI_RDSR = 7
        private const val SPI_RES = 8
    }

    // ---- Attachment status ----
    var attached: Boolean = false
        private set
    var spiMode: Boolean = false
        private set

    // Backing GD25Q20 SPI flash (when a raw hardware pierce dump is mounted)
    var spiFlash: ByteArray = ByteArray(0)
        private set
    private var spiCsLow: Boolean = false
    private var spiState: Int = SPI_IDLE
    private var spiCmd: Int = 0
    private var spiAddr: Int = 0
    private var spiByteIdx: Int = 0
    private var spiWel: Boolean = false
    private var spiLastRx: Int = 0xFF

    // Tracked NOR flash slots written by VDP TAMAGO injection so eject can restore cleanly
    private data class PatchedSlot(val offset: Int, val slotSize: Int, val backup: ByteArray)
    private val patchedSlots = ArrayList<PatchedSlot>()

    fun resetSpiSession() {
        spiCsLow = false
        spiState = SPI_IDLE
        spiCmd = 0
        spiAddr = 0
        spiByteIdx = 0
        spiLastRx = 0xFF
    }

    fun setChipSelect(low: Boolean) {
        if (!low) {
            spiCsLow = false
            spiState = SPI_IDLE
            spiByteIdx = 0
            spiLastRx = 0xFF
        } else if (!spiCsLow) {
            spiCsLow = true
            spiState = SPI_IDLE
            spiByteIdx = 0
        }
    }

    /** Clocks one SPI byte to the GD25Q20 flash chip, returning the MISO byte. */
    fun spiTransferByte(txRaw: Int): Int {
        if (!spiMode || spiFlash.isEmpty()) {
            spiLastRx = 0xFF
            return 0xFF
        }
        val tx = txRaw and 0xFF
        val mask = spiFlash.size - 1
        var rx = 0xFF

        when (spiState) {
            SPI_IDLE -> {
                spiCmd = tx
                spiByteIdx = 0
                spiAddr = 0
                when (tx) {
                    0x06 -> spiWel = true                     // WREN
                    0x04 -> spiWel = false                    // WRDI
                    0x05 -> spiState = SPI_RDSR               // RDSR
                    0x9F -> spiState = SPI_RDID               // JEDEC ID
                    0x90 -> spiState = SPI_REMS               // REMS
                    0xAB -> spiState = SPI_RES                // Release PD / Device ID
                    0x03, 0x0B, 0x02, 0x20, 0x52, 0xD8 -> spiState = SPI_ADDR
                    0xC7, 0x60 -> {                           // Chip Erase
                        if (spiWel) {
                            spiFlash.fill(0xFF.toByte())
                            spiWel = false
                        }
                    }
                }
            }
            SPI_RDSR -> {
                rx = if (spiWel) 0x02 else 0x00
            }
            SPI_RDID -> {
                rx = when (spiByteIdx++) {
                    0 -> 0xC8 // GigaDevice
                    1 -> 0x40 // Memory Type
                    2 -> 0x12 // Capacity: 2 Mbit (GD25Q20)
                    else -> 0xFF
                }
            }
            SPI_REMS -> {
                if (spiByteIdx < 3) {
                    spiAddr = ((spiAddr shl 8) or tx) and 0xFFFFFF
                    spiByteIdx++
                } else {
                    val odd = ((spiAddr and 1) + (spiByteIdx - 3)) and 1
                    spiByteIdx++
                    rx = if (odd == 0) 0xC8 else 0x11
                }
            }
            SPI_RES -> {
                if (spiByteIdx < 3) {
                    spiByteIdx++
                } else {
                    rx = 0x11 // GD25Q20 electronic signature
                }
            }
            SPI_ADDR -> {
                spiAddr = ((spiAddr shl 8) or tx) and 0xFFFFFF
                spiByteIdx++
                if (spiByteIdx == 3) {
                    when (spiCmd) {
                        0x03 -> spiState = SPI_READ
                        0x0B -> spiState = SPI_DUMMY
                        0x02 -> spiState = if (spiWel) SPI_PROG else SPI_IDLE
                        0x20 -> { // 4 KiB sector erase
                            if (spiWel) {
                                val base = (spiAddr and mask) and 0xFFF.inv()
                                val end = (base + 4096).coerceAtMost(spiFlash.size)
                                for (i in base until end) spiFlash[i] = 0xFF.toByte()
                                spiWel = false
                            }
                            spiState = SPI_IDLE
                        }
                        0x52 -> { // 32 KiB block erase
                            if (spiWel) {
                                val base = (spiAddr and mask) and 0x7FFF.inv()
                                val end = (base + 32768).coerceAtMost(spiFlash.size)
                                for (i in base until end) spiFlash[i] = 0xFF.toByte()
                                spiWel = false
                            }
                            spiState = SPI_IDLE
                        }
                        0xD8 -> { // 64 KiB block erase
                            if (spiWel) {
                                val base = (spiAddr and mask) and 0xFFFF.inv()
                                val end = (base + 65536).coerceAtMost(spiFlash.size)
                                for (i in base until end) spiFlash[i] = 0xFF.toByte()
                                spiWel = false
                            }
                            spiState = SPI_IDLE
                        }
                        else -> spiState = SPI_IDLE
                    }
                }
            }
            SPI_DUMMY -> {
                spiState = SPI_READ
            }
            SPI_READ -> {
                rx = spiFlash[spiAddr and mask].toInt() and 0xFF
                spiAddr = (spiAddr + 1) and mask
            }
            SPI_PROG -> {
                val pageBase = spiAddr and 0xFF.inv()
                val idx = spiAddr and mask
                spiFlash[idx] = ((spiFlash[idx].toInt() and 0xFF) and tx).toByte()
                spiAddr = pageBase or ((spiAddr + 1) and 0xFF)
            }
        }
        spiLastRx = rx
        return rx
    }

    fun lastSpiRx(): Int = spiLastRx

    /**
     * Attaches (or ejects when [vdpBytes] is null) a Virtual Deco Pierce / DLC payload
     * (`.png`, `.jpg`, `.jpeg`, `.bin`, `.vdp`, `.did`, or `.zip` multi-part pack) or raw
     * GD25Q20 hardware Deco Pierce dump onto [state].
     *
     * Supports cumulative multi-part VDP installs (2–4 DecoPierceLoader files) without wiping
     * previously installed parts until `attach(state, null)` is explicitly called.
     */
    fun attach(state: S1C33State, vdpBytes: ByteArray?): Boolean {
        if (vdpBytes == null) {
            eject(state)
            return true
        }
        if (vdpBytes.isEmpty()) return false

        // 1. Check if vdpBytes is a ZIP archive or contains one or more TAMAGO records (raw, PNG, or JPEG)
        val records = if (isZipHeader(vdpBytes)) {
            extractTamagoFromZip(vdpBytes)
        } else {
            extractAllTamagoRecords(vdpBytes)
        }
        if (records.isNotEmpty()) {
            if (state.dev.dlcKinds.isEmpty()) return false
            if (spiMode) eject(state)
            var placedAny = false
            for (rec in records) {
                if (injectTamagoRecord(state, rec)) placedAny = true
            }
            if (placedAny) {
                attached = true
                spiMode = false
                state.flashDirty = true
                return true
            }
            return false
        }

        // Check for PNG-wrapped raw SPI Deco Pierce binary appended after IEND (>= 4 KiB trailer)
        var effectiveSpiBytes = vdpBytes
        if (isPngHeader(vdpBytes)) {
            val iendTrailer = byteArrayOf(0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())
            val iendPos = indexOfMagic(vdpBytes, 8, iendTrailer)
            val trailerStart = if (iendPos >= 0) iendPos + iendTrailer.size else -1
            if (trailerStart > 0 && (vdpBytes.size - trailerStart) >= 4096) {
                effectiveSpiBytes = vdpBytes.copyOfRange(trailerStart, vdpBytes.size)
            } else {
                return false
            }
        } else if (isJpegHeader(vdpBytes) || isZipHeader(vdpBytes)) {
            return false
        }

        // 2. Otherwise treat as a raw physical Deco Pierce GD25Q20 SPI flash dump (Tamagotchi P's)
        if (!state.dev.supportsVdp) return false
        eject(state)
        var size = GD25Q20_SIZE
        while (size < effectiveSpiBytes.size && size < 4 * 1024 * 1024) size = size shl 1
        val flash = ByteArray(size) { 0xFF.toByte() }
        effectiveSpiBytes.copyInto(flash, 0, 0, effectiveSpiBytes.size.coerceAtMost(size))
        spiFlash = flash
        spiMode = true
        attached = true
        resetSpiSession()
        return true
    }

    fun eject(state: S1C33State) {
        if (patchedSlots.isNotEmpty()) {
            for (i in patchedSlots.size - 1 downTo 0) {
                val p = patchedSlots[i]
                if (p.offset >= 0 && p.offset + p.backup.size <= state.rom.size) {
                    p.backup.copyInto(state.rom, p.offset, 0, p.backup.size)
                }
            }
            patchedSlots.clear()
            state.flashDirty = true
        }
        spiFlash = ByteArray(0)
        spiMode = false
        attached = false
        resetSpiSession()
    }

    // ---- TAMAGO Extraction & Routing (exact port of tamaemu/tools/dlc.c + PNG/ZIP support) ----

    private fun isPngHeader(d: ByteArray): Boolean =
        d.size >= 8 &&
            (d[0].toInt() and 0xFF) == 0x89 &&
            (d[1].toInt() and 0xFF) == 0x50 &&
            (d[2].toInt() and 0xFF) == 0x4E &&
            (d[3].toInt() and 0xFF) == 0x47

    private fun isJpegHeader(d: ByteArray): Boolean =
        d.size >= 2 && (d[0].toInt() and 0xFF) == 0xFF && (d[1].toInt() and 0xFF) == 0xD8

    private fun isZipHeader(d: ByteArray): Boolean =
        d.size >= 4 &&
            (d[0].toInt() and 0xFF) == 0x50 &&
            (d[1].toInt() and 0xFF) == 0x4B &&
            (d[2].toInt() and 0xFF) == 0x03 &&
            (d[3].toInt() and 0xFF) == 0x04

    private fun extractTamagoFromZip(zipBytes: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        runCatching {
            java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(zipBytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory && entry.size <= 4 * 1024 * 1024) {
                        val content = zis.readBytes()
                        out.addAll(extractAllTamagoRecords(content))
                    }
                    zis.closeEntry()
                }
            }
        }
        return out
    }

    private fun macOk(data: ByteArray, off: Int, len: Int): Boolean {
        if (len < 3 || off + len > data.size) return false
        val mac = ((data[off + len - 2].toInt() and 0xFF) shl 8) or (data[off + len - 1].toInt() and 0xFF)
        var sum = 0
        for (i in 0 until len - 2) sum += data[off + i].toInt() and 0xFF
        return (sum and 0xFFFF) == mac
    }

    private fun indexOfMagic(data: ByteArray, start: Int, needle: ByteArray): Int {
        val limit = data.size - needle.size
        var i = start
        while (i <= limit) {
            var match = true
            for (j in needle.indices) {
                if (data[i + j] != needle[j]) {
                    match = false
                    break
                }
            }
            if (match) return i
            i++
        }
        return -1
    }

    private fun extractAllTamagoRecords(data: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var pos = 0

        // 1. If JPEG-wrapped (starts with FF D8), advance past first EOI (FF D9) if present
        if (isJpegHeader(data)) {
            val eoi = indexOfMagic(data, 2, byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
            if (eoi >= 0) pos = eoi + 2
        } else if (isPngHeader(data)) {
            // 2. If PNG-wrapped, scan chunks for embedded/compressed TAMAGO AND advance past IEND trailer
            val iendTrailer = byteArrayOf(0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte())
            val iendPos = indexOfMagic(data, 8, iendTrailer)
            // First scan PNG chunks (including zTXt/iTXt/private chunks) for TAMAGO payloads
            var cOff = 8
            while (cOff + 12 <= data.size) {
                val cLen = ((data[cOff].toInt() and 0xFF) shl 24) or
                    ((data[cOff + 1].toInt() and 0xFF) shl 16) or
                    ((data[cOff + 2].toInt() and 0xFF) shl 8) or
                    (data[cOff + 3].toInt() and 0xFF)
                val cType = String(data, cOff + 4, 4, Charsets.ISO_8859_1)
                val dataStart = cOff + 8
                if (cLen < 0 || dataStart + cLen + 4 > data.size) break
                if (cType == "zTXt" && cLen > 4) {
                    // Find NUL separator + compression method byte (0 = zlib)
                    var nul = dataStart
                    while (nul < dataStart + cLen && data[nul].toInt() != 0) nul++
                    if (nul + 2 < dataStart + cLen && data[nul + 1].toInt() == 0) {
                        val compStart = nul + 2
                        val compLen = (dataStart + cLen) - compStart
                        runCatching {
                            val inf = java.util.zip.InflaterInputStream(java.io.ByteArrayInputStream(data, compStart, compLen))
                            val inflated = inf.readBytes()
                            out.addAll(scanRawTamagoRecords(inflated, 0))
                        }
                    }
                } else if (cType != "IHDR" && cType != "IDAT" && cType != "IEND" && cLen >= 0x60) {
                    out.addAll(scanRawTamagoRecords(data.copyOfRange(dataStart, dataStart + cLen), 0))
                }
                cOff = dataStart + cLen + 4
                if (cType == "IEND") break
            }
            if (iendPos >= 0) {
                pos = iendPos + iendTrailer.size
            }
        }

        out.addAll(scanRawTamagoRecords(data, pos))

        // Fallback: if starting after EOI/IEND found nothing, scan from byte 0 in case TAMAGO is stored earlier
        if (out.isEmpty() && pos > 0) {
            out.addAll(scanRawTamagoRecords(data, 0))
        }
        return out
    }

    private fun scanRawTamagoRecords(data: ByteArray, startPos: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var pos = startPos.coerceAtLeast(0)
        while (pos < data.size) {
            val m = indexOfMagic(data, pos, TAMAGO_MAGIC)
            if (m < 0) break
            val avail = data.size - m
            if (avail < 0x60) break

            var declared = 0
            if (avail >= 0x4C) {
                val ln = ((data[m + 0x48].toInt() and 0xFF) shl 24) or
                    ((data[m + 0x49].toInt() and 0xFF) shl 16) or
                    ((data[m + 0x4A].toInt() and 0xFF) shl 8) or
                    (data[m + 0x4B].toInt() and 0xFF)
                if (ln in 0x60..avail) declared = ln
            }

            var len = 0
            if (declared > 0 && macOk(data, m, declared)) {
                len = declared
            } else {
                val nextM = indexOfMagic(data, m + 6, TAMAGO_MAGIC)
                val endCap = if (nextM > m) nextM - m else avail
                for (slack in 0..32) {
                    val cand = endCap - slack
                    if (cand < 0x60 || cand < declared) continue
                    if (macOk(data, m, cand)) {
                        len = cand
                        break
                    }
                }
                // Relaxed fallback: if declared length is sane and header has valid type byte, accept declared slice
                if (len == 0 && declared in 0x60..0x8000 && (m + declared) <= data.size) {
                    val typ = data[m + 0x4E].toInt() and 0xFF
                    if (typ == 0x81 || typ == 0x94 || typ == 0x01 || typ == 0x02 || typ == 0x14) {
                        len = declared
                    }
                }
            }

            if (len > 0) {
                out.add(data.copyOfRange(m, m + len))
                pos = m + len
            } else {
                pos = m + 6
            }
        }
        return out
    }

    private fun extractAsciiId(rec: ByteArray): String {
        val sb = StringBuilder()
        var i = 0x34
        val end = minOf(0x48, rec.size)
        while (i < end) {
            val b = rec[i].toInt() and 0xFF
            if (b == 0) break
            sb.append(b.toChar())
            i++
        }
        return sb.toString()
    }

    private fun fourUItemId(s: String): Int {
        for (i in 0 until s.length - 1) {
            if (s[i] in '0'..'9' && s[i + 1] in '0'..'9') {
                var n = 0
                var j = i
                while (j < s.length && s[j] in '0'..'9') {
                    n = n * 10 + (s[j] - '0')
                    if (n > 0xFFFF) return -1
                    j++
                }
                return n
            }
        }
        return -1
    }

    private fun routeKind(dev: S1C33DeviceProfile, rec: ByteArray): Int {
        if (rec.size <= 0x51) return -1
        val typ = rec[0x4E].toInt() and 0xFF
        val cat = rec[dev.dlcCatOff].toInt() and 0xFF
        val flag = rec[dev.dlcCatOff + 1].toInt() and 0xFF
        val asciiId = extractAsciiId(rec)

        return when (dev.name) {
            "ps" -> {
                if (typ == 0x94 && cat == 0x5B) return if (flag == 0x01) 7 else 8
                if (typ == 0x81 && cat == 0x29 && asciiId.startsWith("idn_rec")) return -1
                when ((typ shl 8) or cat) {
                    0x8102 -> 0
                    0x810D -> 1
                    0x8133 -> 2
                    0x8134, 0x8135 -> 3
                    0x812A -> 4
                    0x811F -> 6
                    0x8129 -> 10
                    0x9447 -> 8
                    else -> -1
                }
            }
            "idl" -> when ((typ shl 16) or (cat shl 8) or flag) {
                0x810201 -> 0
                0x810C02, 0x810D02 -> 1
                0x811F00 -> 6
                0x812900, 0x812902 -> 5
                0x812A01 -> 4
                0x813300 -> 2
                0x813400, 0x813500 -> 3
                0x944702 -> 8
                0x945B01 -> 7
                else -> -1
            }
            "id", "id-melody" -> {
                if (typ == 0x14 && cat == 0x02 && flag == 0x00) {
                    if (rec.size <= 0x64) return -1
                    return if ((rec[0x64].toInt() and 0xFF) == 0x37) 5 else 9
                }
                when ((typ shl 16) or (cat shl 8) or flag) {
                    0x010101 -> 0
                    0x010103 -> 1
                    0x010401 -> 2
                    0x010600 -> 3
                    0x010700 -> 4
                    0x010200 -> 8
                    0x020301 -> 6
                    0x020302 -> 7
                    else -> -1
                }
            }
            "4u", "4u-plain" -> {
                if (typ == 0x81 && cat == 0x2A && flag == 0x01) {
                    val id = fourUItemId(asciiId)
                    if (id < 0) return -1
                    val m = id % 1000
                    return when {
                        m in 601..749 -> 16
                        m in 801..949 -> 15
                        else -> 4
                    }
                }
                if (typ == 0x81 && cat == 0x29 && flag == 0x00) {
                    val id = fourUItemId(asciiId)
                    if (id < 0) return -1
                    val m = id % 1000
                    return when {
                        m in 301..449 -> 17
                        m in 601..749 -> 18
                        else -> -1
                    }
                }
                when ((typ shl 16) or (cat shl 8) or flag) {
                    0x810101, 0x810201 -> 0
                    0x810102, 0x810D02 -> 1
                    0x811F00 -> 6
                    0x813300 -> 2
                    0x813400, 0x813500 -> 3
                    0x945B01 -> 7
                    0x945B02, 0x944702 -> 8
                    0x944803 -> 19
                    else -> -1
                }
            }
            else -> -1
        }
    }

    private fun isSlotOccupied(rom: ByteArray, off: Int): Boolean {
        if (off < 0 || off + 6 > rom.size) return false
        for (i in 0 until 6) {
            if (rom[off + i] != TAMAGO_MAGIC[i]) return false
        }
        return true
    }

    private fun injectTamagoRecord(state: S1C33State, rec: ByteArray): Boolean {
        val kindId = routeKind(state.dev, rec)
        val kind = state.dev.dlcKinds.firstOrNull { it.kind == kindId } ?: return false
        if (rec.size > kind.slotSize) return false

        // Find first free slot; if all full, overwrite slot 0
        var targetSlot = -1
        for (slot in 0 until kind.nSlots) {
            val off = kind.base + slot * kind.slotSize
            if (!isSlotOccupied(state.rom, off)) {
                targetSlot = slot
                break
            }
        }
        if (targetSlot < 0) targetSlot = 0

        val off = kind.base + targetSlot * kind.slotSize
        if (off < 0 || off + kind.slotSize > state.rom.size) return false

        val backup = state.rom.copyOfRange(off, off + kind.slotSize)
        patchedSlots.add(PatchedSlot(off, kind.slotSize, backup))

        // Erase slot to 0xFF then write record verbatim
        for (i in 0 until kind.slotSize) state.rom[off + i] = 0xFF.toByte()
        rec.copyInto(state.rom, off, 0, rec.size)
        return true
    }
}

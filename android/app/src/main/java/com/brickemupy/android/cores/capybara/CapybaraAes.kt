package com.brickemupy.android.cores.capybara

import java.io.File

/**
 * FIPS-197 AES-128 & AES-256 ECB cipher matching `capybara/src/emulator/aes.rs`.
 */
class CapybaraAes(key: ByteArray) {
    private val rounds: Int
    private val roundKeys: Array<ByteArray>

    init {
        require(key.size == 16 || key.size == 32) { "AES requires 16-byte or 32-byte key" }
        val nk = key.size / 4
        rounds = nk + 6
        val words = 4 * (rounds + 1)
        val w = Array(words) { ByteArray(4) }
        for (i in 0 until nk) {
            System.arraycopy(key, i * 4, w[i], 0, 4)
        }

        var rcon = 1
        for (i in nk until words) {
            val temp = w[i - 1].copyOf()
            if (i % nk == 0) {
                val t0 = temp[0]
                temp[0] = temp[1]
                temp[1] = temp[2]
                temp[2] = temp[3]
                temp[3] = t0
                for (k in 0 until 4) {
                    temp[k] = SBOX[temp[k].toInt() and 0xFF].toByte()
                }
                temp[0] = ((temp[0].toInt() and 0xFF) xor rcon).toByte()
                rcon = gmul(rcon, 2)
            } else if (nk > 6 && i % nk == 4) {
                for (k in 0 until 4) {
                    temp[k] = SBOX[temp[k].toInt() and 0xFF].toByte()
                }
            }
            for (j in 0 until 4) {
                w[i][j] = ((w[i - nk][j].toInt() and 0xFF) xor (temp[j].toInt() and 0xFF)).toByte()
            }
        }

        roundKeys = Array(rounds + 1) { r ->
            val rk = ByteArray(16)
            for (c in 0 until 4) {
                System.arraycopy(w[r * 4 + c], 0, rk, c * 4, 4)
            }
            rk
        }
    }

    fun encryptBlock(block: ByteArray): ByteArray {
        val s = block.copyOf(16)
        addRoundKey(s, roundKeys[0])
        val p = ByteArray(16)

        for (r in 1..rounds) {
            for (i in 0 until 16) {
                s[i] = SBOX[s[i].toInt() and 0xFF].toByte()
            }
            // ShiftRows
            System.arraycopy(s, 0, p, 0, 16)
            for (c in 0 until 4) {
                for (row in 0 until 4) {
                    s[c * 4 + row] = p[((c + row) and 3) * 4 + row]
                }
            }
            // MixColumns
            if (r != rounds) {
                System.arraycopy(s, 0, p, 0, 16)
                for (c in 0 until 4) {
                    val b = c * 4
                    val c0 = p[b].toInt() and 0xFF
                    val c1 = p[b + 1].toInt() and 0xFF
                    val c2 = p[b + 2].toInt() and 0xFF
                    val c3 = p[b + 3].toInt() and 0xFF
                    s[b] = (gmul(c0, 2) xor gmul(c1, 3) xor c2 xor c3).toByte()
                    s[b + 1] = (c0 xor gmul(c1, 2) xor gmul(c2, 3) xor c3).toByte()
                    s[b + 2] = (c0 xor c1 xor gmul(c2, 2) xor gmul(c3, 3)).toByte()
                    s[b + 3] = (gmul(c0, 3) xor c1 xor c2 xor gmul(c3, 2)).toByte()
                }
            }
            addRoundKey(s, roundKeys[r])
        }
        return s
    }

    fun decryptBlock(block: ByteArray): ByteArray {
        val s = block.copyOf(16)
        addRoundKey(s, roundKeys[rounds])
        val p = ByteArray(16)

        for (r in rounds downTo 1) {
            // InvShiftRows
            System.arraycopy(s, 0, p, 0, 16)
            for (c in 0 until 4) {
                for (row in 0 until 4) {
                    s[((c + row) and 3) * 4 + row] = p[c * 4 + row]
                }
            }
            // InvSubBytes
            for (i in 0 until 16) {
                s[i] = INV_SBOX[s[i].toInt() and 0xFF].toByte()
            }
            addRoundKey(s, roundKeys[r - 1])
            // InvMixColumns
            if (r != 1) {
                System.arraycopy(s, 0, p, 0, 16)
                for (c in 0 until 4) {
                    val b = c * 4
                    val c0 = p[b].toInt() and 0xFF
                    val c1 = p[b + 1].toInt() and 0xFF
                    val c2 = p[b + 2].toInt() and 0xFF
                    val c3 = p[b + 3].toInt() and 0xFF
                    s[b] = (gmul(c0, 14) xor gmul(c1, 11) xor gmul(c2, 13) xor gmul(c3, 9)).toByte()
                    s[b + 1] = (gmul(c0, 9) xor gmul(c1, 14) xor gmul(c2, 11) xor gmul(c3, 13)).toByte()
                    s[b + 2] = (gmul(c0, 13) xor gmul(c1, 9) xor gmul(c2, 14) xor gmul(c3, 11)).toByte()
                    s[b + 3] = (gmul(c0, 11) xor gmul(c1, 13) xor gmul(c2, 9) xor gmul(c3, 14)).toByte()
                }
            }
        }
        return s
    }

    companion object {
        private val SBOX = IntArray(256)
        private val INV_SBOX = IntArray(256)

        init {
            var p = 1
            var q = 1
            do {
                p = (p xor ((p shl 1) and 0xFF) xor (if ((p and 0x80) != 0) 0x1B else 0)) and 0xFF
                q = (q xor ((q shl 1) and 0xFF)) and 0xFF
                q = (q xor ((q shl 2) and 0xFF)) and 0xFF
                q = (q xor ((q shl 4) and 0xFF)) and 0xFF
                if ((q and 0x80) != 0) q = q xor 0x09
                val r1 = ((q shl 1) or (q ushr 7)) and 0xFF
                val r2 = ((q shl 2) or (q ushr 6)) and 0xFF
                val r3 = ((q shl 3) or (q ushr 5)) and 0xFF
                val r4 = ((q shl 4) or (q ushr 4)) and 0xFF
                SBOX[p] = (q xor r1 xor r2 xor r3 xor r4 xor 0x63) and 0xFF
            } while (p != 1)
            SBOX[0] = 0x63
            for (i in 0 until 256) {
                INV_SBOX[SBOX[i]] = i
            }
        }

        private fun addRoundKey(state: ByteArray, rk: ByteArray) {
            for (i in 0 until 16) {
                state[i] = ((state[i].toInt() and 0xFF) xor (rk[i].toInt() and 0xFF)).toByte()
            }
        }

        private fun gmul(aIn: Int, bIn: Int): Int {
            var a = aIn and 0xFF
            var b = bIn and 0xFF
            var r = 0
            while (b != 0) {
                if ((b and 1) != 0) r = r xor a
                val hi = a and 0x80
                a = (a shl 1) and 0xFF
                if (hi != 0) a = a xor 0x1B
                b = b ushr 1
            }
            return r
        }
    }
}

/**
 * Tamagotchi Paradise editions matching `capybara/src/emulator/edition.rs`.
 */
enum class CapybaraEdition(val displayName: String) {
    EARTH("Earth"),
    WATER("Water"),
    SKY("Sky"),
    LAND("Land"),
    JADE_FOREST("Jade Forest"),
    UNKNOWN("Unknown");

    companion object {
        fun fromFilename(path: String): CapybaraEdition {
            val name = File(path).name.lowercase()
            return when {
                name.contains("jade") || name.contains("forest") -> JADE_FOREST
                name.contains("water") -> WATER
                name.contains("earth") -> EARTH
                name.contains("sky") -> SKY
                name.contains("land") -> LAND
                else -> UNKNOWN
            }
        }
    }
}

enum class SonixCipherMode { OFB, CBC }

data class SonixRegion(val addr: Int, val len: Int) {
    fun flashOffset(): Int = addr and 0x00FF_FFFF
    fun isEmpty(): Boolean = len == 0
}

/**
 * Sonix SNC73xx flash load table parser and AES decryptor matching `capybara/src/emulator/sonix.rs`.
 */
class SonixLoadTable(
    val tableOffset: Int,
    val magic: String,
    val version: Int,
    val loadCfg: Int,
    val encrypted: Boolean,
    val mode: SonixCipherMode,
    val aesKey: ByteArray,
    val userCode: SonixRegion,
    val sramCode: SonixRegion,
    val dpdCode: SonixRegion
) {
    fun regions(): List<SonixRegion> =
        listOf(userCode, sramCode, dpdCode).filter { !it.isEmpty() }

    private fun deriveIv(deviceKey: Int): ByteArray {
        val key = aesKey.copyOf()
        key.reverse()
        val iv = ByteArray(16)
        System.arraycopy(key, 0x10, iv, 0, 16)
        val dk = byteArrayOf(
            ((deviceKey ushr 24) and 0xFF).toByte(),
            ((deviceKey ushr 16) and 0xFF).toByte(),
            ((deviceKey ushr 8) and 0xFF).toByte(),
            (deviceKey and 0xFF).toByte()
        )
        for (i in 0 until 16) {
            iv[i] = ((iv[i].toInt() and 0xFF) xor (dk[i and 3].toInt() and 0xFF)).toByte()
        }
        val key128 = key.copyOfRange(0, 16)
        return CapybaraAes(key128).encryptBlock(iv)
    }

    fun decryptRegion(flash: ByteArray, region: SonixRegion, deviceKey: Int) {
        val off = region.flashOffset()
        val len = region.len and -16
        if (len <= 0 || off < 0 || off + len > flash.size) return

        val iv = deriveIv(deviceKey)
        val key = aesKey.copyOf()
        key.reverse()
        val aes = CapybaraAes(key)

        when (mode) {
            SonixCipherMode.CBC -> {
                val slice = 0x1000
                var start = 0
                while (start < len) {
                    var prev = iv.copyOf()
                    val end = minOf(start + slice, len)
                    var b = start
                    while (b < end) {
                        val ct = flash.copyOfRange(off + b, off + b + 16)
                        ct.reverse()
                        val pt = aes.decryptBlock(ct)
                        for (i in 0 until 16) {
                            pt[i] = ((pt[i].toInt() and 0xFF) xor (prev[i].toInt() and 0xFF)).toByte()
                        }
                        prev = ct
                        pt.reverse()
                        System.arraycopy(pt, 0, flash, off + b, 16)
                        b += 16
                    }
                    start += slice
                }
            }
            SonixCipherMode.OFB -> {
                var stream = iv
                var b = 0
                while (b < len) {
                    stream = aes.encryptBlock(stream)
                    for (w in 0 until 4) {
                        val si = (3 - w) * 4
                        val s = rd32Le(stream, si)
                        val p = off + b + w * 4
                        val v = rd32Le(flash, p)
                        wr32Le(flash, p, v xor Integer.reverseBytes(s))
                    }
                    b += 16
                }
            }
        }
    }

    companion object {
        const val XIP_UNCACHED: Int = 0x6000_0000
        const val XIP_CACHED: Int = 0x1000_0000
        private const val TABLE_STRIDE: Int = 0x200
        private const val VERSION_MASK: Int = 0x5A5A_0000
        private const val VERSION_V3: Int = 0x5A5A_0033
        private const val ENCRYPTER_PENDING: Int = 0x5F5F_4E45 // "EN__"

        val MAGICS: Array<ByteArray> = arrayOf(
            "SNC7320".toByteArray(Charsets.US_ASCII),
            "SN323200".toByteArray(Charsets.US_ASCII),
            "SNUR00".toByteArray(Charsets.US_ASCII),
            "SN98300".toByteArray(Charsets.US_ASCII),
            "SONIXDEV".toByteArray(Charsets.US_ASCII),
            "SNCSPINF".toByteArray(Charsets.US_ASCII)
        )

        fun startsWith(buf: ByteArray, offset: Int, prefix: ByteArray): Boolean {
            if (offset < 0 || offset + prefix.size > buf.size) return false
            for (i in prefix.indices) {
                if (buf[offset + i] != prefix[i]) return false
            }
            return true
        }

        fun parse(buf: ByteArray, base: Int): SonixLoadTable? {
            if (base < 0 || base + TABLE_STRIDE > buf.size) return null
            val magic = MAGICS.firstOrNull { startsWith(buf, base, it) } ?: return null
            val version = rd32Le(buf, base + 0x1F8)
            if ((version and 0xFFFF_0000.toInt()) != VERSION_MASK) return null

            val mode = if ((version.toLong() and 0xFFFF_FFFFL) < (VERSION_V3.toLong() and 0xFFFF_FFFFL)) {
                SonixCipherMode.OFB
            } else {
                SonixCipherMode.CBC
            }
            val loadCfg = rd32Le(buf, base + 8)
            var encrypted = (loadCfg and 1) != 0
            val isV3OrNewer = (version.toLong() and 0xFFFF_FFFFL) >= (VERSION_V3.toLong() and 0xFFFF_FFFFL)
            if (encrypted && isV3OrNewer && rd32Le(buf, base + 0x80) == ENCRYPTER_PENDING) {
                encrypted = false
            }
            val aesKey = buf.copyOfRange(base + 0x28, base + 0x48)
            val sramCode = if (isV3OrNewer) {
                SonixRegion(rd32Le(buf, base + 0x90), rd32Le(buf, base + 0x94))
            } else {
                SonixRegion(0, 0)
            }
            val dpdCode = if (isV3OrNewer) {
                SonixRegion(rd32Le(buf, base + 0x98), rd32Le(buf, base + 0x9C))
            } else {
                SonixRegion(0, 0)
            }
            return SonixLoadTable(
                tableOffset = base,
                magic = String(magic, Charsets.US_ASCII),
                version = version,
                loadCfg = loadCfg,
                encrypted = encrypted,
                mode = mode,
                aesKey = aesKey,
                userCode = SonixRegion(rd32Le(buf, base + 0x10), rd32Le(buf, base + 0x14)),
                sramCode = sramCode,
                dpdCode = dpdCode
            )
        }

        fun rd32Le(buf: ByteArray, off: Int): Int {
            return (buf[off].toInt() and 0xFF) or
                ((buf[off + 1].toInt() and 0xFF) shl 8) or
                ((buf[off + 2].toInt() and 0xFF) shl 16) or
                ((buf[off + 3].toInt() and 0xFF) shl 24)
        }

        fun wr32Le(buf: ByteArray, off: Int, value: Int) {
            buf[off] = (value and 0xFF).toByte()
            buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[off + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[off + 3] = ((value ushr 24) and 0xFF).toByte()
        }
    }
}

class SonixImage(
    val flash: ByteArray,
    val tables: List<SonixLoadTable>,
    val wasEncrypted: Boolean,
    val decrypted: Boolean
) {
    fun primary(): SonixLoadTable = tables[0]

    companion object {
        fun isSonix(buf: ByteArray): Boolean =
            SonixLoadTable.MAGICS.any { SonixLoadTable.startsWith(buf, 0, it) }

        fun load(buf: ByteArray, deviceKey: Int?): SonixImage? {
            val flash = buf.copyOf()
            val offsets = ArrayList<Int>(16)
            offsets.add(0)
            offsets.add(0x1000)
            var probe = 0x1000
            while (probe <= flash.size / 2 && probe > 0) {
                offsets.add(flash.size - probe)
                probe = probe shl 1
            }

            val tables = ArrayList<SonixLoadTable>()
            for (off in offsets) {
                val t = SonixLoadTable.parse(flash, off)
                if (t != null && tables.none { it.tableOffset == t.tableOffset }) {
                    tables.add(t)
                }
            }
            if (tables.isEmpty()) return null

            val wasEncrypted = tables.any { it.encrypted }
            if (!wasEncrypted) {
                return SonixImage(flash, tables, wasEncrypted = false, decrypted = true)
            }
            if (deviceKey == null) {
                return SonixImage(flash, tables, wasEncrypted = true, decrypted = false)
            }
            for (table in tables) {
                if (table.encrypted) {
                    for (r in table.regions()) {
                        table.decryptRegion(flash, r, deviceKey)
                    }
                }
            }
            return SonixImage(flash, tables, wasEncrypted = true, decrypted = true)
        }
    }
}

enum class ImageKind { SONIX, RAW_CORTEX_M, UNKNOWN }

data class LoadReport(
    val bytes: Int,
    val kind: ImageKind,
    val encrypted: Boolean,
    val bootable: Boolean,
    val entrySp: Int,
    val entryPc: Int,
    val resolvedKey: Int?
)

/**
 * Firmware image loader matching `capybara/src/emulator/loader.rs`.
 */
object FirmwareLoader {
    const val BOOT_INFO_BLOCK: Int = 0x2000_0000
    private const val BOOT_INFO_PTR: Int = 0xF60
    private const val BOOT_INFO_XIP_BASE: Int = 0x818

    fun loadFlashBytes(
        bus: MemoryBus,
        buffer: ByteArray,
        romPath: String?,
        deviceKey: Int?,
        onProgress: ((percent: Int, message: String) -> Unit)? = null
    ): LoadReport {
        if (!SonixImage.isSonix(buffer)) {
            return loadRaw(bus, buffer)
        }

        var key = deviceKey ?: romPath?.let { resolveDeviceKey(it) }
        var image = SonixImage.load(buffer, key)
            ?: return LoadReport(buffer.size, ImageKind.UNKNOWN, false, false, 0, 0, key)

        // If encrypted and key is missing (or cached key failed to produce a valid vector table),
        // automatically run Capybara's device_key recovery (sonix.rs::recherche_cle::chercher)!
        if (image.wasEncrypted && !image.decrypted) {
            onProgress?.invoke(0, "Searching Paradise device key… 0%")
            val recovered = SonixKeyFinder.search(
                buf = buffer,
                onProgress = { pct -> onProgress?.invoke(pct, "Searching Paradise device key… $pct%") }
            )
            if (recovered != null) {
                key = recovered
                if (!romPath.isNullOrBlank()) {
                    cacheDeviceKey(romPath, recovered)
                }
                image = SonixImage.load(buffer, recovered) ?: image
            }
        }

        bus.flash.loadBinary(0, image.flash)

        val table = image.primary()
        if (!image.decrypted) {
            bus.pram.clear()
            return LoadReport(buffer.size, ImageKind.SONIX, image.wasEncrypted, false, 0, 0, key)
        }

        val src = table.userCode.flashOffset()
        val end = minOf(src + table.userCode.len, image.flash.size)
        if (src >= end || src < 0) {
            return LoadReport(buffer.size, ImageKind.SONIX, image.wasEncrypted, false, 0, 0, key)
        }

        bus.pram.load(image.flash, src, end - src)
        installBootInfo(bus, table)

        val entrySp = bus.pram.readU32(0)
        val entryPc = bus.pram.readU32(4)
        val reset = entryPc and -2
        val spInRam = (entrySp in 0x1800_0000..0x1804_0000) || (entrySp in 0x2000_0000..0x2004_0000)
        val bootable = (entrySp and 3) == 0 &&
            spInRam &&
            (entryPc and 1) != 0 &&
            reset >= 8 &&
            reset < (end - src)

        if (!bootable) {
            // Cached key was stale or wrong — try full recovery once if we haven't already
            if (image.wasEncrypted && deviceKey == null && key != null) {
                onProgress?.invoke(0, "Searching Paradise device key… 0%")
                val recovered = SonixKeyFinder.search(
                    buf = buffer,
                    onProgress = { pct -> onProgress?.invoke(pct, "Searching Paradise device key… $pct%") }
                )
                if (recovered != null && recovered != key) {
                    if (!romPath.isNullOrBlank()) cacheDeviceKey(romPath, recovered)
                    return loadFlashBytes(bus, buffer, romPath, recovered, onProgress)
                }
            }
            bus.pram.clear()
        }
        return LoadReport(buffer.size, ImageKind.SONIX, image.wasEncrypted, bootable, entrySp, entryPc, key)
    }

    private fun loadRaw(bus: MemoryBus, buffer: ByteArray): LoadReport {
        bus.flash.loadBinary(0, buffer)
        if (buffer.size < 8) {
            return LoadReport(buffer.size, ImageKind.UNKNOWN, false, false, 0, 0, null)
        }
        val sp = SonixLoadTable.rd32Le(buffer, 0)
        val pc = SonixLoadTable.rd32Le(buffer, 4)
        val spInRam = (sp in 0x1800_0000..0x1804_0000) || (sp in 0x2000_0000..0x2002_0000)
        if (!spInRam || (pc and 1) == 0) {
            return LoadReport(buffer.size, ImageKind.UNKNOWN, false, false, 0, 0, null)
        }
        val copyLen = minOf(buffer.size, Pram.PRAM_SIZE)
        bus.pram.load(buffer, 0, copyLen)
        return LoadReport(buffer.size, ImageKind.RAW_CORTEX_M, false, true, sp, pc, null)
    }

    fun installIdleState(bus: MemoryBus) {
        bus.pram.clear()
        bus.sram.data.fill(0)
    }

    private fun xipRegionBase(table: SonixLoadTable): Int {
        return if (table.sramCode.addr != 0) {
            table.sramCode.addr
        } else {
            table.userCode.addr + table.userCode.len
        }
    }

    private fun installBootInfo(bus: MemoryBus, table: SonixLoadTable) {
        val mb = bus.sram.mailbox
        val ptrOff = BOOT_INFO_BLOCK and 0xFFF
        if (mb.size < BOOT_INFO_PTR + 4 || mb.size < ptrOff + BOOT_INFO_XIP_BASE + 4) return
        SonixLoadTable.wr32Le(mb, BOOT_INFO_PTR, BOOT_INFO_BLOCK)
        SonixLoadTable.wr32Le(mb, ptrOff + BOOT_INFO_XIP_BASE, xipRegionBase(table))
    }

    fun cacheDeviceKey(romPath: String, deviceKey: Int) {
        val hex = "%08X".format(deviceKey)
        runCatching {
            val romFile = File(romPath)
            File("$romPath.key").writeText(hex)
            romFile.parentFile?.let { parent ->
                val common = File(parent, "cle-device.txt")
                if (!common.exists()) common.writeText(hex)
            }
        }
    }

    fun resolveDeviceKey(romPath: String): Int? {
        fun parseHex(s: String): Int? {
            val clean = s.trim().removePrefix("0x").removePrefix("0X")
            if (clean.isEmpty()) return null
            return clean.toLongOrNull(16)?.toInt()
        }

        System.getenv("SONIX_DEVICE_KEY")?.let { env ->
            parseHex(env)?.let { return it }
        }

        val romFile = File(romPath)
        val candidates = listOf(
            File("$romPath.key"),
            File(romFile.parentFile, "${romFile.nameWithoutExtension}.key"),
            File(romFile.parentFile, "cle-device.txt"),
            File(romFile.parentFile, "device.key")
        )
        for (f in candidates) {
            if (f.isFile) {
                runCatching { f.readText() }.getOrNull()?.let { text ->
                    parseHex(text)?.let { return it }
                }
            }
        }
        return null
    }
}

/**
 * Automatic 32-bit Sonix SNC73xx `device_key` recovery ported from `capybara/src/emulator/sonix.rs`
 * (`recherche_cle::chercher`). Uses batched JCA/BoringSSL hardware AES-128 across all CPU cores
 * to scan the 32-bit key space directly from the ROM dump and verify a plausible Cortex-M3
 * vector table (aligned RAM SP + odd Thumb reset/NMI/HardFault handlers).
 */
object SonixKeyFinder {
    private const val BATCH_KEYS = 16_384
    private const val BATCH_BYTES = BATCH_KEYS * 16

    fun isPlausibleVectorBlock(b: ByteArray, off: Int): Boolean {
        val w0 = (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
        if ((w0 and 3) != 0) return false
        val inRam = (w0 in 0x1800_0000..0x1803_FFFF) || (w0 in 0x2000_0000..0x2003_FFFF)
        if (!inRam) return false

        val w1 = (b[off + 4].toInt() and 0xFF) or
            ((b[off + 5].toInt() and 0xFF) shl 8) or
            ((b[off + 6].toInt() and 0xFF) shl 16) or
            ((b[off + 7].toInt() and 0xFF) shl 24)
        if ((w1 and 1) == 0 || w1 == 1) return false
        val resetTarget = w1 and -2
        if (resetTarget < 0 || resetTarget >= 0x0004_0000) return false

        for (idx in 2..3) {
            val bo = off + idx * 4
            val v = (b[bo].toInt() and 0xFF) or
                ((b[bo + 1].toInt() and 0xFF) shl 8) or
                ((b[bo + 2].toInt() and 0xFF) shl 16) or
                ((b[bo + 3].toInt() and 0xFF) shl 24)
            if ((v and 1) == 0 || v == 1) return false
            val target = v and -2
            val okTarget = (target in 0 until 0x0004_0000) || (target in 0x1000_0000..0x100F_FFFF)
            if (!okTarget) return false
        }
        return true
    }

    /**
     * Searches `[startKey, endKeyExclusive)` (defaults to full 32-bit `0L..0x1_0000_0000L`)
     * for the 32-bit `device_key` that decrypts the primary encrypted region's Cortex-M3 vectors.
     */
    fun search(
        buf: ByteArray,
        threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 8),
        startKey: Long = 0L,
        endKeyExclusive: Long = 0x1_0000_0000L,
        cancelled: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean(false),
        onProgress: ((percent: Int) -> Unit)? = null
    ): Int? {
        val image = SonixImage.load(buf, null) ?: return null
        val table = image.tables.firstOrNull { it.encrypted } ?: return null
        val region = if (!table.sramCode.isEmpty()) table.sramCode else table.userCode
        val off = region.flashOffset()
        if (off < 0 || off + 16 > buf.size) return null

        val firstBlock = buf.copyOfRange(off, off + 16)
        val keyRev = table.aesKey.copyOf().also { it.reverse() }
        val key128 = keyRev.copyOfRange(0, 16)
        val ivBrut = keyRev.copyOfRange(0x10, 0x20)
        val mode = table.mode

        val premier = firstBlock.copyOf()
        if (mode == SonixCipherMode.CBC) {
            premier.reverse()
        }
        val decryptedCbc = CapybaraAes(keyRev).decryptBlock(premier)
        val totalSpan = (endKeyExclusive - startKey).coerceAtLeast(1L)

        val found = java.util.concurrent.atomic.AtomicReference<Int?>(null)
        val doneCount = java.util.concurrent.atomic.AtomicLong(0L)
        val lastPct = java.util.concurrent.atomic.AtomicInteger(-1)
        val nextChunk = java.util.concurrent.atomic.AtomicLong(startKey)

        val workerCount = threads.coerceAtLeast(1)
        val workers = Array(workerCount) { idx ->
            Thread({
                val cipher = runCatching {
                    javax.crypto.Cipher.getInstance("AES/ECB/NoPadding").apply {
                        init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(key128, "AES"))
                    }
                }.getOrNull()
                val swAes = if (cipher == null) CapybaraAes(key128) else null
                val inBuf = ByteArray(BATCH_BYTES)
                val outBuf = ByteArray(BATCH_BYTES)
                val ofbBuf = if (mode == SonixCipherMode.OFB) ByteArray(BATCH_BYTES) else null
                val pt = ByteArray(16)

                val iv0 = ivBrut[0].toInt() and 0xFF; val iv1 = ivBrut[1].toInt() and 0xFF
                val iv2 = ivBrut[2].toInt() and 0xFF; val iv3 = ivBrut[3].toInt() and 0xFF
                val iv4 = ivBrut[4].toInt() and 0xFF; val iv5 = ivBrut[5].toInt() and 0xFF
                val iv6 = ivBrut[6].toInt() and 0xFF; val iv7 = ivBrut[7].toInt() and 0xFF
                val iv8 = ivBrut[8].toInt() and 0xFF; val iv9 = ivBrut[9].toInt() and 0xFF
                val iv10 = ivBrut[10].toInt() and 0xFF; val iv11 = ivBrut[11].toInt() and 0xFF
                val iv12 = ivBrut[12].toInt() and 0xFF; val iv13 = ivBrut[13].toInt() and 0xFF
                val iv14 = ivBrut[14].toInt() and 0xFF; val iv15 = ivBrut[15].toInt() and 0xFF

                while (!cancelled.get() && found.get() == null) {
                    val base = nextChunk.getAndAdd(BATCH_KEYS.toLong())
                    if (base >= endKeyExclusive) break
                    val count = minOf(BATCH_KEYS.toLong(), endKeyExclusive - base).toInt()
                    val byteLen = count * 16

                    var p = 0
                    for (k in 0 until count) {
                        val dk = (base + k).toInt()
                        val b0 = (dk ushr 24) and 0xFF
                        val b1 = (dk ushr 16) and 0xFF
                        val b2 = (dk ushr 8) and 0xFF
                        val b3 = dk and 0xFF
                        inBuf[p] = (iv0 xor b0).toByte()
                        inBuf[p + 1] = (iv1 xor b1).toByte()
                        inBuf[p + 2] = (iv2 xor b2).toByte()
                        inBuf[p + 3] = (iv3 xor b3).toByte()
                        inBuf[p + 4] = (iv4 xor b0).toByte()
                        inBuf[p + 5] = (iv5 xor b1).toByte()
                        inBuf[p + 6] = (iv6 xor b2).toByte()
                        inBuf[p + 7] = (iv7 xor b3).toByte()
                        inBuf[p + 8] = (iv8 xor b0).toByte()
                        inBuf[p + 9] = (iv9 xor b1).toByte()
                        inBuf[p + 10] = (iv10 xor b2).toByte()
                        inBuf[p + 11] = (iv11 xor b3).toByte()
                        inBuf[p + 12] = (iv12 xor b0).toByte()
                        inBuf[p + 13] = (iv13 xor b1).toByte()
                        inBuf[p + 14] = (iv14 xor b2).toByte()
                        inBuf[p + 15] = (iv15 xor b3).toByte()
                        p += 16
                    }

                    if (cipher != null) {
                        cipher.update(inBuf, 0, byteLen, outBuf, 0)
                        if (mode == SonixCipherMode.OFB && ofbBuf != null) {
                            cipher.update(outBuf, 0, byteLen, ofbBuf, 0)
                        }
                    } else if (swAes != null) {
                        var o = 0
                        while (o < byteLen) {
                            val blk = swAes.encryptBlock(inBuf.copyOfRange(o, o + 16))
                            System.arraycopy(blk, 0, outBuf, o, 16)
                            if (mode == SonixCipherMode.OFB && ofbBuf != null) {
                                val blk2 = swAes.encryptBlock(blk)
                                System.arraycopy(blk2, 0, ofbBuf, o, 16)
                            }
                            o += 16
                        }
                    }

                    if (mode == SonixCipherMode.CBC) {
                        var o = 0
                        for (k in 0 until count) {
                            // Fast pre-check on w0 (bytes 15,14,13,12 after reverse -> pt[0..3])
                            val r0 = (decryptedCbc[15].toInt() xor outBuf[o + 15].toInt()) and 0xFF
                            if ((r0 and 3) == 0) {
                                val r3 = (decryptedCbc[12].toInt() xor outBuf[o + 12].toInt()) and 0xFF
                                if (r3 == 0x18 || r3 == 0x20) {
                                    for (i in 0 until 16) {
                                        pt[15 - i] = (decryptedCbc[i].toInt() xor outBuf[o + i].toInt()).toByte()
                                    }
                                    if (isPlausibleVectorBlock(pt, 0)) {
                                        found.compareAndSet(null, (base + k).toInt())
                                        cancelled.set(true)
                                        break
                                    }
                                }
                            }
                            o += 16
                        }
                    } else if (ofbBuf != null) {
                        var o = 0
                        for (k in 0 until count) {
                            for (w in 0 until 4) {
                                val si = o + (3 - w) * 4
                                val s = (ofbBuf[si].toInt() and 0xFF) or
                                    ((ofbBuf[si + 1].toInt() and 0xFF) shl 8) or
                                    ((ofbBuf[si + 2].toInt() and 0xFF) shl 16) or
                                    ((ofbBuf[si + 3].toInt() and 0xFF) shl 24)
                                val v = SonixLoadTable.rd32Le(premier, w * 4)
                                SonixLoadTable.wr32Le(pt, w * 4, v xor Integer.reverseBytes(s))
                            }
                            if (isPlausibleVectorBlock(pt, 0)) {
                                found.compareAndSet(null, (base + k).toInt())
                                cancelled.set(true)
                                break
                            }
                            o += 16
                        }
                    }

                    val done = doneCount.addAndGet(count.toLong())
                    val pct = ((done * 100L) / totalSpan).toInt().coerceIn(0, 100)
                    if (pct > lastPct.get() && lastPct.compareAndSet(lastPct.get(), pct)) {
                        onProgress?.invoke(pct)
                    }
                }
            }, "Emugotchi-KeyFinder-$idx").apply {
                isDaemon = true
                start()
            }
        }
        workers.forEach { runCatching { it.join() } }
        return found.get()
    }
}

/**
 * Pattern recognizer for the firmware's TE VSync polling loop (`capybara/src/emulator/attente_te.rs`),
 * enabling idle-skipping of VSync busy-waits for high emulation speed on ART.
 */
class AttenteTe(
    val decalage: Int,
    val baseXip: Int,
    val teteTantQueHaut: Int,
    val teteTantQueBas0: Int,
    val teteTantQueBas1: Int
) {
    /** Returns 1 if waiting while TE is high, 0 if waiting while TE is low, -1 otherwise. */
    fun boucle(pc: Int): Int {
        return when (pc) {
            teteTantQueHaut -> 1
            teteTantQueBas0, teteTantQueBas1 -> 0
            else -> -1
        }
    }

    companion object {
        private val MOTIF = intArrayOf(
            0xB580, // push {r7, lr}
            0xBF00, // nop
            0x201A, // movs r0, #0x1a
            -1,     // bl gpio_lire (hi)
            -1,     // bl gpio_lire (lo)
            0xB110, // cbz r0, +4
            0xBF00, // nop
            0xE7F9, // b A
            0xBF00, // nop
            0x201A, // movs r0, #0x1a
            -1,     // bl gpio_lire (hi)
            -1,     // bl gpio_lire (lo)
            0x2800, // cmp r0, #0
            0xBF18, // it ne
            0xBD80, // popne {r7, pc}
            0xE7F7  // b B-2
        )
        private const val BL_A = 3
        private const val BL_B = 10
        private const val TETE_TANT_QUE_HAUT = 4
        private const val TETE_TANT_QUE_BAS_0 = 16
        private const val TETE_TANT_QUE_BAS_1 = 18

        private fun rd16(flash: ByteArray, o: Int): Int =
            (flash[o].toInt() and 0xFF) or ((flash[o + 1].toInt() and 0xFF) shl 8)

        private fun cibleBl(premier: Int, second: Int): Long? {
            if ((premier and 0xF800) != 0xF000 || (second and 0xD000) != 0xD000) return null
            val s = ((premier ushr 10) and 1).toLong()
            val i1 = 1L xor ((second ushr 13) and 1).toLong() xor s
            val i2 = 1L xor ((second ushr 11) and 1).toLong() xor s
            val imm = (i1 shl 23) or (i2 shl 22) or (((premier and 0x3FF).toLong()) shl 12) or (((second and 0x7FF).toLong()) shl 1)
            val offset = if (s != 0L) imm - (1L shl 24) else imm
            return 4L + offset
        }

        fun correspond(flash: ByteArray, o: Int): Boolean {
            if (o < 0 || o + MOTIF.size * 2 > flash.size) return false
            for (i in MOTIF.indices) {
                val expected = MOTIF[i]
                if (expected >= 0 && rd16(flash, o + i * 2) != expected) {
                    return false
                }
            }
            val a1 = o + BL_A * 2
            val a2 = o + BL_B * 2
            val c1 = cibleBl(rd16(flash, a1), rd16(flash, a1 + 2)) ?: return false
            val c2 = cibleBl(rd16(flash, a2), rd16(flash, a2 + 2)) ?: return false
            return (a1.toLong() + c1) == (a2.toLong() + c2)
        }

        fun chercher(flash: ByteArray): Int? {
            var found: Int? = null
            var o = 0
            val limit = flash.size - MOTIF.size * 2
            while (o <= limit) {
                if ((flash[o].toInt() and 0xFF) == 0x80 &&
                    (flash[o + 1].toInt() and 0xFF) == 0xB5 &&
                    correspond(flash, o)
                ) {
                    if (found != null) return null
                    found = o
                }
                o += 2
            }
            return found
        }

        fun placer(decalage: Int, baseXip: Int): AttenteTe? {
            val debutFenetre = baseXip and 0x00FF_FFFF
            val dansFenetre = decalage - debutFenetre
            if (dansFenetre < 0) return null
            val adresse = MemoryMap.ICACHE_BASE + dansFenetre
            if (adresse + MOTIF.size * 2 > MemoryMap.ICACHE_END) return null
            return AttenteTe(
                decalage = decalage,
                baseXip = baseXip,
                teteTantQueHaut = adresse + TETE_TANT_QUE_HAUT,
                teteTantQueBas0 = adresse + TETE_TANT_QUE_BAS_0,
                teteTantQueBas1 = adresse + TETE_TANT_QUE_BAS_1
            )
        }
    }
}

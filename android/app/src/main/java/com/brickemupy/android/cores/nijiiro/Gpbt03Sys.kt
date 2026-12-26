package com.brickemupy.android.cores.nijiiro

import java.io.File
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// --- Core Constants & Time/Hash Helpers (lib.rs) -----------------------------

object NijiiroConst {
    /** Flash image XIP base (8 MiB flash + 8 MiB RAM above it). */
    const val FLASH_BASE: Int = 0x2000_0000
    const val FLASH_SIZE: Int = 0x80_0000
    const val RAM_SIZE: Int = 0x100_0000

    /** Internal SRAM: .data/.bss, stacks, flash driver & ISR routines copied at boot. */
    const val SRAM_BASE: Int = 0xF800_0000.toInt()
    const val SRAM_SIZE: Int = 0x10_0000

    /** Code region compared to verify saves/snapshots match the ROM version. */
    const val CODE_CHECK_LEN: Int = 0x1E_0000

    /** True if [data] looks like a valid 8 MiB tg18 SPI flash dump. */
    fun isImage(data: ByteArray): Boolean =
        data.size == FLASH_SIZE &&
            data[0] == 'S'.code.toByte() &&
            data[1] == 'P'.code.toByte() &&
            data[2] == 'I'.code.toByte() &&
            data[3] == 'I'.code.toByte()

    /** FNV-1a 64-bit hash of the ROM's code region (`0..CODE_CHECK_LEN`). */
    fun codeHash(image: ByteArray): Long {
        var h: Long = 0xCBF2_9CE4_8422_2325uL.toLong()
        val end = min(CODE_CHECK_LEN, image.size)
        for (i in 0 until end) {
            h = h xor (image[i].toLong() and 0xFFL)
            h *= 0x0000_0100_0000_01B3L
        }
        return h
    }

    private fun floorDiv(a: Long, b: Long): Long {
        val q = a / b
        return if ((a xor b) < 0L && q * b != a) q - 1L else q
    }

    /** Days since 1970-01-01 of a proleptic Gregorian date. */
    fun daysFromCivil(year: Long, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1L else year
        val era = floorDiv(y, 400L)
        val yoe = y - era * 400L
        val m = month.toLong()
        val doy = (153L * (if (m > 2L) m - 3L else m + 9L) + 2L) / 5L + day.toLong() - 1L
        val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
        return era * 146097L + doe - 719468L
    }

    private val EPOCH_2007_12_31: Long = daysFromCivil(2007L, 12, 31)

    /** Seconds from the RTC's epoch (2007-12-31 00:00:00) to the given civil date/time. */
    fun rtcSeconds(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Double {
        val days = daysFromCivil(year.toLong(), month, day) - EPOCH_2007_12_31
        return (days * 86400L + hour.toLong() * 3600L + minute.toLong() * 60L + second.toLong()).toDouble()
    }

    /** RTC seconds for current local time. */
    fun rtcSecondsNow(): Double {
        val cal = Calendar.getInstance()
        return rtcSeconds(
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH),
            cal.get(Calendar.HOUR_OF_DAY),
            cal.get(Calendar.MINUTE),
            cal.get(Calendar.SECOND)
        ) + cal.get(Calendar.MILLISECOND) / 1000.0
    }

    /** Unix timestamp in seconds (UTC). */
    fun unixNow(): Double = System.currentTimeMillis() / 1000.0
}

// --- Known Firmware Variants (roms.rs) ---------------------------------------

data class KnownRom(
    val hash: Long,
    val region: String,
    val version: Int,
    val date: String,
    val slug: String,
    val name: String
) {
    fun displayName(): String =
        "$name (${region.uppercase(Locale.US)} v${"%03d".format(Locale.US, version)})"

    fun stem(): String =
        "fw_tg18_${region}_v${"%03d".format(Locale.US, version)}_${date}_$slug"
}

object NijiiroRoms {
    val KNOWN: List<KnownRom> = listOf(
        KnownRom(0xD780_5452_8833_EB90uL.toLong(), "en", 57, "2019-05-13", "fairy", "Fairy"),
        KnownRom(0x8313_24F3_B2FA_6768uL.toLong(), "en", 58, "2019-05-13", "magic", "Magic"),
        KnownRom(0xA38D_22B6_76C5_3108uL.toLong(), "en", 63, "2020-02-13", "wondergarden", "Wonder Garden"),
        KnownRom(0x7056_A91C_C05E_227FuL.toLong(), "jp", 30, "2018-10-19", "fairy", "Fairy"),
        KnownRom(0x4089_9249_C2E4_6D53uL.toLong(), "jp", 31, "2018-10-19", "magic", "Magic"),
        KnownRom(0xEA18_7BF0_CBFA_04F3uL.toLong(), "jp", 47, "2019-05-28", "fantasy", "Fantasy"),
        KnownRom(0xA6FF_6D03_28E7_0278uL.toLong(), "jp", 55, "2019-03-10", "pastel", "Pastel"),
        KnownRom(0x3A68_A53E_2DB1_64B2uL.toLong(), "jp", 56, "2019-04-24", "sanrio", "Sanrio"),
        KnownRom(0x28AD_63C3_4FA9_E369uL.toLong(), "jp", 62, "2019-09-12", "sweets", "Sweets")
    )

    fun identify(image: ByteArray): KnownRom? = identifyHash(NijiiroConst.codeHash(image))

    fun identifyHash(hash: Long): KnownRom? = KNOWN.firstOrNull { it.hash == hash }
}

// --- Firmware Code Pattern Scanner (sigs.rs) ---------------------------------

/** Byte pattern matcher (`-1` = wildcard `??`, `0..255` = literal byte). */
class BytePattern(private val bytes: IntArray) {
    companion object {
        fun parse(text: String): BytePattern {
            val clean = StringBuilder(text.length)
            for (ch in text) {
                if (!ch.isWhitespace()) clean.append(ch)
            }
            val n = clean.length / 2
            val out = IntArray(n)
            for (i in 0 until n) {
                val c0 = clean[i * 2]
                val c1 = clean[i * 2 + 1]
                out[i] = if (c0 == '?' && c1 == '?') {
                    -1
                } else {
                    (hexDigit(c0) shl 4) or hexDigit(c1)
                }
            }
            return BytePattern(out)
        }

        private fun hexDigit(c: Char): Int = when (c) {
            in '0'..'9' -> c.code - '0'.code
            in 'a'..'f' -> c.code - 'a'.code + 10
            in 'A'..'F' -> c.code - 'A'.code + 10
            else -> throw IllegalArgumentException("Invalid hex digit '$c'")
        }
    }

    val size: Int get() = bytes.size

    fun matchesAt(hay: ByteArray, index: Int): Boolean {
        val len = bytes.size
        if (index + len > hay.size) return false
        for (j in 0 until len) {
            val p = bytes[j]
            if (p >= 0 && (hay[index + j].toInt() and 0xFF) != p) return false
        }
        return true
    }

    fun find(hay: ByteArray, start: Int, end: Int): Int {
        val limit = min(end, hay.size)
        val len = bytes.size
        if (len == 0) return -1
        val first = bytes[0]
        if (first < 0) {
            for (i in start..limit - len) {
                if (matchesAt(hay, i)) return i
            }
            return -1
        }
        val firstByte = first.toByte()
        var i = start
        val maxStart = limit - len
        while (i <= maxStart) {
            if (hay[i] == firstByte && matchesAt(hay, i)) {
                return i
            }
            i++
        }
        return -1
    }

    fun findAll(hay: ByteArray, start: Int, end: Int): IntArray {
        val list = ArrayList<Int>()
        var i = start
        while (true) {
            val p = find(hay, i, end)
            if (p < 0) break
            list.add(p)
            i = p + 1
        }
        val out = IntArray(list.size)
        for (k in list.indices) out[k] = list[k]
        return out
    }
}

object NijiiroSigs {
    const val CODE_END: Int = 0x22_0000

    /** newlib rand(): 64-bit LCG step from `ldr lr, [r0, #0xa8]`. */
    const val RAND_SIG: String =
        "a8e090e5910e03e02cc09fe5ac1090e59c3121e09e2c83e0012092e2033081e00030a3e2a82080e5ac3080e5"
    const val RAND_STATE_OFF: Int = 0xA8

    /** SPI flash driver `flash_write(cpu_addr, buf, len)` copied to SRAM at boot. */
    const val FLASH_WRITE_SIG: String =
        "f0472de90070a0e10180a0e1ff4000e2023084e0ff5083e22554a0e1014c64e2020054e10240a021010c54e34000000aff0053e33400009a022080e0ff6002e2"

    /** Halfword save loop in SRAM (Thumb); `????????` is BL to write_halfword. */
    const val SAVE_LOOP_SIG: String =
        "444600255b461f1b395b802292052000 ???????? 061e0fd102340135a945f3d1"
    const val SAVE_LOOP_EXIT: Int = 0x20

    /** Software delay loop (Thumb): `mov r8,r8; subs r3,#1; cmp r3,#0; bne back`. */
    const val SPIN_LOOP: String = "c046013b002bfbd1"
    const val SPIN_LOOP_INSNS: Long = 4L

    /** Firmware clock refresh routine (Thumb). */
    const val CLOCK_REFRESH_SIG: String =
        "70b58ab0060006a8 ?? 4b ???????? 099b019303a91800 ?? 4b ???????? 049d ?? 4c 2573 0599 6173 089a a273 079b e373"

    /** Second SPI master `spi_transfer` (Bluetooth). */
    const val SPI2_XFER_SIG: String =
        "f0412de908d04de20050a0e10160a0e10270a0e10380a0e1c6fcffeb000050e3100000ba44409fe5003094e540209fe5202083e520309de500308de50830a0e1"

    /** Compiled-out `printf` stub (`push {r0-r3}; add sp,#0x10; bx lr`). */
    const val PRINTF_STUB: String = "0f002de9 10d08de2 1eff2fe1"

    val PAT_FLASH_WRITE: BytePattern = BytePattern.parse(FLASH_WRITE_SIG)
    val PAT_SAVE_LOOP: BytePattern = BytePattern.parse(SAVE_LOOP_SIG)
    val PAT_SPIN_LOOP: BytePattern = BytePattern.parse(SPIN_LOOP)

    private fun u16At(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)

    fun u32At(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or
            ((b[i + 1].toInt() and 0xFF) shl 8) or
            ((b[i + 2].toInt() and 0xFF) shl 16) or
            ((b[i + 3].toInt() and 0xFF) shl 24)

    fun findCode(image: ByteArray, sig: String, end: Int): Int? {
        val off = BytePattern.parse(sig).find(image, 0, end)
        return if (off >= 0) NijiiroConst.FLASH_BASE + off else null
    }

    /**
     * Locate the firmware's idle-seconds counter in SRAM across all 9 ROM variants.
     */
    fun findIdleCounter(image: ByteArray): Int? {
        val codeLen = min(CODE_END, image.size)
        val found = ArrayList<Int>(2)
        val limit = max(18, codeLen - 16)
        for (i in 18 until limit) {
            val b0 = image[i].toInt() and 0xFF
            val b1 = image[i + 1].toInt() and 0xFF
            val b3 = image[i + 3].toInt() and 0xFF
            val b5 = image[i + 5].toInt() and 0xFF
            if (!(b0 >= 0xC0 && (b1 == 0x78 || b1 == 0x79) && b3 == 0x2B && b5 == 0xD8)) {
                continue
            }
            val ins = u16At(image, i)
            if ((ins ushr 11) != 0b01111 || (ins and 7) != 3) continue
            val rn = (ins ushr 3) and 7
            val k = (ins ushr 6) and 31

            // Find [0x02, 0x22] in image[i+6 .. i+16)
            var j = -1
            for (t in i + 6 until i + 15) {
                if ((image[t].toInt() and 0xFF) == 0x02 && (image[t + 1].toInt() and 0xFF) == 0x22) {
                    j = t
                    break
                }
            }
            if (j < 0) continue

            // Find [0x1A, 0x70] in tail[j .. min(j+8, i+16))
            val restEnd = min(j + 8, i + 16)
            var hasStrb = false
            for (t in j until restEnd - 1) {
                if ((image[t].toInt() and 0xFF) == 0x1A && (image[t + 1].toInt() and 0xFF) == 0x70) {
                    hasStrb = true
                    break
                }
            }
            if (!hasStrb) continue

            var back = 2
            while (back < 18) {
                val ld = u16At(image, i - back)
                if ((ld ushr 11) == 0b01001 && ((ld ushr 8) and 7) == rn) {
                    val lit = ((i - back + 4) and 3.inv()) + (ld and 0xFF) * 4
                    if (lit + 4 <= image.size) {
                        val base = u32At(image, lit)
                        val sOff = base - NijiiroConst.SRAM_BASE
                        if (sOff >= 0 && sOff < NijiiroConst.SRAM_SIZE) {
                            val candidate = base + k
                            if (!found.contains(candidate)) {
                                found.add(candidate)
                            }
                        }
                    }
                    break
                }
                back += 2
            }
        }
        return if (found.size == 1) found[0] else null
    }

    /** Locate the `while (1) delay(500)` loop following `"BLE Initial Fail"`. */
    fun findBleFailLoop(image: ByteArray): Int? {
        val needle = "BLE Initial Fail".toByteArray(Charsets.US_ASCII)
        var s = -1
        for (i in 0..image.size - needle.size) {
            var ok = true
            for (k in needle.indices) {
                if (image[i + k] != needle[k]) {
                    ok = false
                    break
                }
            }
            if (ok) {
                s = i
                break
            }
        }
        if (s < 0) return null

        val targetAddr = NijiiroConst.FLASH_BASE + s
        val p0 = (targetAddr and 0xFF).toByte()
        val p1 = ((targetAddr ushr 8) and 0xFF).toByte()
        val p2 = ((targetAddr ushr 16) and 0xFF).toByte()
        val p3 = ((targetAddr ushr 24) and 0xFF).toByte()

        val codeLen = min(CODE_END, image.size)
        var p = 0
        while (p <= codeLen - 4) {
            if (image[p] == p0 && image[p + 1] == p1 && image[p + 2] == p2 && image[p + 3] == p3) {
                val at = p
                var back = 8
                while (back < 0x1000 && back <= at) {
                    val ins = u32At(image, at - back)
                    if ((ins and 0xFFFF_F000.toInt()) == 0xE59F_0000.toInt() && (ins and 0xFFF) == back - 8) {
                        val i = at - back
                        var j = i
                        while (j < i + 0x40 && j + 4 <= image.size) {
                            if (u32At(image, j) == 0xEAFF_FFFB.toInt()) {
                                return NijiiroConst.FLASH_BASE + j
                            }
                            j += 4
                        }
                        break
                    }
                    back += 4
                }
            }
            p++
        }
        return null
    }

    /** Compute target address of a Thumb BL pair at [addr]. */
    fun thumbBlTarget(hi: Int, lo: Int, addr: Int): Int? {
        if ((hi ushr 11) != 0b11110 || (lo ushr 11) != 0b11111) return null
        var rel = ((hi and 0x7FF) shl 12) or ((lo and 0x7FF) shl 1)
        if ((rel and (1 shl 22)) != 0) rel -= (1 shl 23)
        return addr + 4 + rel
    }
}

// --- Sound Synthesis & Care-Call Detection (sound.rs) ------------------------

data class BuzzerEvent(val time: Double, val freq: Double, val duty: Double)

/**
 * Band-limited (box-averaged) square-wave buzzer synthesizer ported from `sound.rs`.
 * Keeps phase continuous across note transitions and removes high-note aliasing.
 */
class ToneSynth(rateHz: Int = 44100, volume: Double = 0.5) {
    val rate: Double = rateHz.toDouble()
    var amp: Int = (12000.0 * volume).toInt()
    var freq: Double = 0.0
    var duty: Double = 0.5
    private var phase: Double = 0.0

    fun setVolume(volume: Double) {
        amp = (12000.0 * volume).toInt()
    }

    fun tone(n: Int, out: ShortArray, startIdx: Int): Int {
        if (n <= 0) return startIdx
        if (freq == 0.0 || amp == 0 || freq >= rate / 2.0) {
            out.fill(0, startIdx, startIdx + n)
            return startIdx + n
        }
        val step = freq / rate
        var ph = phase
        val d = duty
        val a = amp.toDouble()
        val scale = 2.0 * a / step
        var idx = startIdx
        for (i in 0 until n) {
            val end = ph + step
            val high = max(0.0, min(end, d) - ph) + max(0.0, min(end, 1.0 + d) - max(ph, 1.0))
            out[idx++] = (high * scale - a).toInt().toShort()
            ph = if (end >= 1.0) end - 1.0 else end
        }
        phase = ph
        return idx
    }

    fun render(events: List<BuzzerEvent>, t0: Double, t1: Double, n: Int): ShortArray {
        val out = ShortArray(n)
        val span = t1 - t0
        var done = 0
        for (ev in events) {
            val upto = if (span <= 0.0) {
                n
            } else {
                min(n, max(0.0, (ev.time - t0) / span * n.toDouble()).roundToInt())
            }
            if (upto > done) {
                tone(upto - done, out, done)
                done = upto
            }
            freq = ev.freq
            duty = ev.duty
        }
        if (n > done) {
            tone(n - done, out, done)
        }
        return out
    }
}

/**
 * Recognizes the pet's 5-note care call tune: F7 D7 F7 G7 C8 (64, 256, 64, 64, 128 ms).
 */
class CallDetector {
    private data class Note(val freq: Double, val start: Double, val end: Double)

    private val notes = ArrayDeque<Note>(6)
    private var curFreq: Double = 0.0
    private var curStart: Double = 0.0
    private var hasCur: Boolean = false

    companion object {
        private val CALL_FREQ = doubleArrayOf(2793.0, 2350.0, 2793.0, 3136.0, 4187.0)
        private val CALL_LEN = doubleArrayOf(0.064, 0.256, 0.064, 0.064, 0.128)
    }

    fun feed(events: List<BuzzerEvent>): Boolean {
        var heard = false
        for (ev in events) {
            if (hasCur) {
                if (curFreq == ev.freq) continue
                notes.addLast(Note(curFreq, curStart, ev.time))
                if (notes.size > CALL_FREQ.size) notes.removeFirst()
                if (isCall()) heard = true
            }
            if (ev.freq > 0.0) {
                curFreq = ev.freq
                curStart = ev.time
                hasCur = true
            } else {
                hasCur = false
            }
        }
        return heard
    }

    private fun isCall(): Boolean {
        if (notes.size < CALL_FREQ.size) return false
        for (i in CALL_FREQ.indices) {
            val n = notes[i]
            val wf = CALL_FREQ[i]
            val wl = CALL_LEN[i]
            if (abs(n.freq - wf) > wf * 0.03) return false
            if (abs((n.end - n.start) - wl) > 0.02) return false
        }
        val span = notes.last().end - notes.first().start
        return span < 1.3
    }
}

// --- Save Metadata & Flash Persistence (save.rs) -----------------------------

data class SaveMeta(
    val rtcTicks: Long = 0L,
    val rtcRegs: Map<Int, Int> = emptyMap(),
    val savedAt: Double = 0.0,
    val clean: Boolean = false,
    val asleep: Boolean = false
) {
    companion object {
        fun metaPath(path: String): String = "$path.json"

        fun readMeta(path: String): SaveMeta? {
            val file = File(metaPath(path))
            if (!file.isFile) return null
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
            return parseJson(text)
        }

        fun loadFlash(path: String, image: ByteArray): ByteArray? {
            val file = File(path)
            if (!file.isFile) return null
            val flash = runCatching { file.readBytes() }.getOrNull() ?: return null
            if (flash.size != image.size) return null
            val checkLen = min(NijiiroConst.CODE_CHECK_LEN, image.size)
            for (i in 0 until checkLen) {
                if (flash[i] != image[i]) return null
            }
            return flash
        }

        fun writeAtomic(flash: ByteArray, meta: SaveMeta, path: String): Boolean = runCatching {
            val dst = File(path)
            dst.parentFile?.mkdirs()
            val tmp = File("$path.tmp")
            tmp.writeBytes(flash)
            if (!tmp.renameTo(dst)) {
                dst.writeBytes(flash)
                tmp.delete()
            }
            writeMetaOnly(meta, path)
        }.getOrDefault(false)

        fun writeMetaOnly(meta: SaveMeta, path: String): Boolean = runCatching {
            val mp = File(metaPath(path))
            mp.parentFile?.mkdirs()
            val tmp = File("${mp.path}.tmp")
            tmp.writeText(meta.toJson(), Charsets.UTF_8)
            if (!tmp.renameTo(mp)) {
                mp.writeText(meta.toJson(), Charsets.UTF_8)
                tmp.delete()
            }
            true
        }.getOrDefault(false)

        private fun parseJson(text: String): SaveMeta? = runCatching {
            val rtcTicks = Regex("\"rtc_ticks\"\\s*:\\s*(-?\\d+)").find(text)?.groupValues?.get(1)?.toLong() ?: 0L
            val savedAt = Regex("\"saved_at\"\\s*:\\s*(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)")
                .find(text)?.groupValues?.get(1)?.toDouble() ?: 0.0
            val clean = Regex("\"clean\"\\s*:\\s*(true|false)").find(text)?.groupValues?.get(1) == "true"
            val asleep = Regex("\"asleep\"\\s*:\\s*(true|false)").find(text)?.groupValues?.get(1) == "true"
            val regs = HashMap<Int, Int>()
            val regsMatch = Regex("\"rtc_regs\"\\s*:\\s*\\{([^}]*)\\}").find(text)
            if (regsMatch != null) {
                val entryRegex = Regex("\"(\\d+)\"\\s*:\\s*(\\d+)")
                for (m in entryRegex.findAll(regsMatch.groupValues[1])) {
                    val k = m.groupValues[1].toInt()
                    val v = m.groupValues[2].toInt()
                    if (k in 0..255) regs[k] = v and 0xFF
                }
            }
            SaveMeta(rtcTicks, regs, savedAt, clean, asleep)
        }.getOrNull()
    }

    fun toJson(): String {
        val sb = StringBuilder(256)
        sb.append("{\n")
        sb.append("  \"rtc_ticks\": ").append(rtcTicks).append(",\n")
        sb.append("  \"rtc_regs\": {")
        val sortedKeys = rtcRegs.keys.sorted()
        for (idx in sortedKeys.indices) {
            val k = sortedKeys[idx]
            if (idx > 0) sb.append(',')
            sb.append("\n    \"").append(k).append("\": ").append(rtcRegs[k] ?: 0)
        }
        if (sortedKeys.isNotEmpty()) sb.append("\n  ")
        sb.append("},\n")
        sb.append("  \"saved_at\": ").append(savedAt).append(",\n")
        sb.append("  \"clean\": ").append(clean).append(",\n")
        sb.append("  \"asleep\": ").append(asleep).append("\n")
        sb.append("}\n")
        return sb.toString()
    }
}

// --- Zero-Boxing Primitive Int->Int Hash Map for MMIO Registers --------------

/**
 * Open-addressed primitive `Int -> Int` map for aligned 32-bit MMIO register addresses.
 * Uses `-1` (`0xFFFF_FFFF`) as empty sentinel (never a valid 4-byte aligned word address).
 */
class RegIntMap(initialCapacity: Int = 256) {
    companion object {
        private const val EMPTY: Int = -1
    }

    private var keys: IntArray
    private var values: IntArray
    private var mask: Int
    var size: Int = 0
        private set

    init {
        var cap = 16
        while (cap < initialCapacity) cap = cap shl 1
        keys = IntArray(cap) { EMPTY }
        values = IntArray(cap)
        mask = cap - 1
    }

    private fun hash(k: Int): Int {
        var h = k * 0x9E37_79B9.toInt()
        h = h xor (h ushr 16)
        return h
    }

    fun get(key: Int): Int {
        var idx = hash(key) and mask
        while (true) {
            val k = keys[idx]
            if (k == key) return values[idx]
            if (k == EMPTY) return 0
            idx = (idx + 1) and mask
        }
    }

    fun put(key: Int, value: Int) {
        if ((size + 1) * 4 >= keys.size * 3) rehash(keys.size shl 1)
        var idx = hash(key) and mask
        while (true) {
            val k = keys[idx]
            if (k == key) {
                values[idx] = value
                return
            }
            if (k == EMPTY) {
                keys[idx] = key
                values[idx] = value
                size++
                return
            }
            idx = (idx + 1) and mask
        }
    }

    fun clear() {
        keys.fill(EMPTY)
        size = 0
    }

    /** Export sorted `(addr, value)` pairs for deterministic snapshots. */
    fun sortedEntries(): IntArray {
        val pairs = ArrayList<Pair<Long, Int>>(size)
        for (i in keys.indices) {
            val k = keys[i]
            if (k != EMPTY) {
                pairs.add((k.toLong() and 0xFFFF_FFFFL) to values[i])
            }
        }
        pairs.sortBy { it.first }
        val out = IntArray(pairs.size * 2)
        for (i in pairs.indices) {
            out[i * 2] = pairs[i].first.toInt()
            out[i * 2 + 1] = pairs[i].second
        }
        return out
    }

    private fun rehash(newCap: Int) {
        val oldK = keys
        val oldV = values
        keys = IntArray(newCap) { EMPTY }
        values = IntArray(newCap)
        mask = newCap - 1
        size = 0
        for (i in oldK.indices) {
            val k = oldK[i]
            if (k != EMPTY) put(k, oldV[i])
        }
    }
}

// --- Peripheral State Structures (sys.rs) ------------------------------------

enum class NijiiroKey(val index: Int, val gpioPin: Int) {
    A(0, 0x15),
    B(1, 0x16),
    C(2, 0x17);

    companion object {
        val ALL: Array<NijiiroKey> = values()
    }
}

class GpTimer(val base: Int) {
    var start: Double = 0.0
    var periodsSeen: Long = 0L
    var pending: Boolean = false
}

/**
 * 128x128 RGB565 ST7735-like panel behind GPBT03 LCD interface (`0xD050_0000`).
 */
class GpLcd {
    companion object {
        const val WIDTH: Int = 128
        const val HEIGHT: Int = 128

        /** Precomputed 5-bit/6-bit -> 8-bit RGB expansion tables for fast ARGB8888 output. */
        private val R5 = IntArray(32) { (it * 255) / 31 }
        private val G6 = IntArray(64) { (it * 255) / 63 }
        private val B5 = IntArray(32) { (it * 255) / 31 }
    }

    val fb: ByteArray = ByteArray(WIDTH * HEIGHT * 2)
    var cmd: Int = -1
    val args: ByteArray = ByteArray(64)
    var argsLen: Int = 0
    var x0: Int = 0
    var x1: Int = WIDTH - 1
    var y0: Int = 0
    var y1: Int = HEIGHT - 1
    var x: Int = 0
    var y: Int = 0
    var half: Int = -1
    var frames: Long = 0L
    var lastVsync: Long = 0L

    fun command(c: Int) {
        cmd = c and 0xFF
        argsLen = 0
        half = -1
        if (cmd == 0x2C) {
            x = x0
            y = y0
        }
    }

    fun data(b: Int) {
        val ub = b and 0xFF
        if (cmd == 0x2C) {
            if (half < 0) {
                half = ub
            } else {
                val rgb565 = (half shl 8) or ub
                half = -1
                pixel(rgb565)
            }
            return
        }
        if (argsLen < args.size) {
            args[argsLen++] = ub.toByte()
        }
        if (argsLen == 4 && (cmd == 0x2A || cmd == 0x2B)) {
            val lo = ((args[0].toInt() and 0xFF) shl 8) or (args[1].toInt() and 0xFF)
            val hi = ((args[2].toInt() and 0xFF) shl 8) or (args[3].toInt() and 0xFF)
            if (cmd == 0x2A) {
                x0 = lo
                x1 = hi
            } else {
                y0 = lo
                y1 = hi
            }
        }
    }

    private fun pixel(rgb565: Int) {
        if (x >= 0 && x < WIDTH && y >= 0 && y < HEIGHT) {
            val i = (y * WIDTH + x) shl 1
            fb[i] = (rgb565 and 0xFF).toByte()
            fb[i + 1] = ((rgb565 ushr 8) and 0xFF).toByte()
        }
        x++
        if (x > x1) {
            x = x0
            y++
            if (y > y1) {
                y = y0
                frames++
            }
        }
    }

    /** Convert 128x128 RGB565 framebuffer into opaque ARGB8888 pixels (`0xFFRRGGBB`). */
    fun copyArgb8888(out: IntArray) {
        val count = min(WIDTH * HEIGHT, out.size)
        var bi = 0
        for (i in 0 until count) {
            val v = (fb[bi].toInt() and 0xFF) or ((fb[bi + 1].toInt() and 0xFF) shl 8)
            bi += 2
            val r = R5[(v ushr 11) and 0x1F]
            val g = G6[(v ushr 5) and 0x3F]
            val b = B5[v and 0x1F]
            out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
}

/** External low-power RTC chip behind register bus `0xC009_0000` (48-bit 32768 Hz counter). */
class GpRtc {
    val regs: ByteArray = ByteArray(256)
    var baseTicks: Long = 0L
    var baseTime: Double = 0.0
    var dataOut: Int = 0

    fun copyFrom(src: GpRtc) {
        System.arraycopy(src.regs, 0, regs, 0, 256)
        baseTicks = src.baseTicks
        baseTime = src.baseTime
        dataOut = src.dataOut
    }

    fun alarmTicks(): Long? {
        if ((regs[0x40].toInt() and 6) == 0) return null
        var sum = 0L
        for (i in 0 until 6) {
            sum += (regs[0x20 + i].toLong() and 0xFFL) shl (8 * i)
        }
        return sum
    }

    fun ticks(gameTime: Double): Long =
        baseTicks + ((gameTime - baseTime) * 32768.0).toLong()
}

/** SoC time-of-day clock (`0xC004_0000`, 1 Hz tick, IRQ 1). */
class GpRtcIrq {
    var fired: Long = 0L
    var todBase: Long = 0L
    var todSetAt: Double = 0.0

    fun tod(gameTime: Double): Long {
        val raw = (todBase.toDouble() + gameTime - todSetAt).toLong()
        val rem = raw % 86400L
        return if (rem < 0L) rem + 86400L else rem
    }
}

class GpSound {
    var freq: Double = 0.0
    var duty: Double = 0.5
    val events: ArrayList<BuzzerEvent> = ArrayList(64)
}

/** 8 MiB W25Q64-style SPI NOR flash (`0xC015_0000`) backed by `ram[0..FLASH_SIZE)`. */
class GpSpiFlash {
    var cs: Boolean = false
    val buf: ArrayList<Byte> = ArrayList(264)
    var rx: Int = 0
    var wel: Boolean = false
    var writes: Long = 0L

    fun bufBytes(): ByteArray {
        val out = ByteArray(buf.size)
        for (i in buf.indices) out[i] = buf[i]
        return out
    }

    fun setBufBytes(data: ByteArray) {
        buf.clear()
        for (b in data) buf.add(b)
    }
}

// --- Complete GPBT03 Bus & Peripherals (sys.rs) ------------------------------

class Gpbt03Sys(flashImage: ByteArray) : ArmBus {
    companion object {
        const val GPIO_BASE: Int = 0xC000_0000.toInt()
        const val GPIO_SIZE: Int = 0x1000
        const val UART_BASE: Int = 0xC006_0000.toInt()
        const val UART_SIZE: Int = 0x1000
        const val TIMER_BASE: Int = 0xC002_0000.toInt()
        const val TIMER_COUNT: Int = 6
        const val TIMER_IRQ: Int = 8
        const val SOUND_TIMER: Int = 4
        const val RTC_IRQ_BASE: Int = 0xC004_0000.toInt()
        const val RTC_IRQ: Int = 1
        const val RTC_TICK_BIT: Int = 0x2
        const val RTC_TICK_PERIOD: Double = 1.0
        const val SPI2_BASE: Int = 0xC008_0000.toInt()
        const val SPI2_IDLE: Int = 0x00
        const val RTC_BUS: Int = 0xC009_0000.toInt()
        const val ADC_BASE: Int = 0xC00C_0000.toInt()
        const val ADC_IRQ: Int = 29
        const val ADC_BATTERY: Int = 0xC000
        const val SPIFC_BASE: Int = 0xC015_0000.toInt()
        const val POWER_REG: Int = 0xD000_0078.toInt()
        const val CLOCK_SWITCH: Int = 0xD000_001C.toInt()
        const val CLOCK_STATUS: Int = 0xD000_003C.toInt()
        const val INTC_PENDING: Int = 0xD010_0028.toInt()
        const val INTC_PENDING_FIQ: Int = 0xD010_002C.toInt()
        const val INTC_MASK: Int = 0xD010_0030.toInt()
        const val INTC_DISABLE: Int = 0xD010_0038.toInt()
        const val LCD_BASE: Int = 0xD050_0000.toInt()
        const val LCD_IRQ: Int = 27
        const val VSYNC_HZ: Double = 60.0
        const val SYSCLK_VAR: Int = 0xF800_90A4.toInt()

        const val KEY_HOLD: Double = 0.15
        private const val WRITE_LOG_MAX: Int = 4096

        private val FLASH_JEDEC = intArrayOf(0xEF, 0x40, 0x17)

        private fun isMmio(addr: Int): Boolean {
            val o1 = addr - 0xC000_1000.toInt()
            if (o1 >= 0 && o1 < 0x00FF_F000) return true
            val o2 = addr - 0xD000_0000.toInt()
            if (o2 >= 0 && o2 < 0x0100_0000) return true
            val o3 = addr - 0xFF00_0000.toInt()
            if (o3 >= 0 && o3 < 0x00FF_F000) return true
            return false
        }

        private fun isUartIrReg(off: Int): Boolean =
            off == 0x00 || off == 0x10 || off == 0x14 || off == 0x20
    }

    val ram: ByteArray = ByteArray(NijiiroConst.RAM_SIZE)
    val sram: ByteArray = ByteArray(NijiiroConst.SRAM_SIZE)
    val gpio: ByteArray = ByteArray(GPIO_SIZE)
    val uart: ByteArray = ByteArray(UART_SIZE)
    var uartIsRam: Boolean = false

    /** On-demand 64 KiB zero pages for stray accesses. */
    val extra: HashMap<Int, ByteArray> = HashMap()
    val regs: RegIntMap = RegIntMap(256)

    var now: Double = 0.0
    var gameTime: Double = 0.0
    var turbo: Double = 1.0
    var poweredOff: Boolean = false

    val timers: Array<GpTimer> = Array(TIMER_COUNT) { n -> GpTimer(TIMER_BASE + n * 0x20) }
    val lcd: GpLcd = GpLcd()
    val rtc: GpRtc = GpRtc()
    val rtcIrq: GpRtcIrq = GpRtcIrq()
    var adcConverting: Boolean = false
    val sound: GpSound = GpSound()
    val flash: GpSpiFlash = GpSpiFlash()

    /** Scripted key presses `(startTimeSec, key)` held for [KEY_HOLD]. */
    val keyScript: ArrayList<Pair<Double, NijiiroKey>> = ArrayList()
    val liveKeys: BooleanArray = BooleanArray(3)
    val holdUntil: DoubleArray = DoubleArray(3)
    val gpioApplied: IntArray = IntArray(8)

    var mmioWrites: Long = 0L
    var changed: Boolean = false
    private var tracking: Boolean = false
    private val writeLogAddr: IntArray = IntArray(WRITE_LOG_MAX)
    private val writeLogOld: IntArray = IntArray(WRITE_LOG_MAX)
    private var writeLogLen: Int = 0
    private val seenAddr: IntArray = IntArray(WRITE_LOG_MAX)

    /** `rand()`'s 64-bit LCG state address (excluded from idle-skip memory-change checks). */
    var randState: Int = 1

    /** Signals the machine run loop to break out after the current instruction. */
    var stop: Boolean = false
    var infraredArmed: Boolean = true
    var infraredUsed: Boolean = false
    var flashFirstUse: Boolean = true

    init {
        val copyLen = min(flashImage.size, NijiiroConst.RAM_SIZE)
        System.arraycopy(flashImage, 0, ram, 0, copyLen)
    }

    fun reg(addr: Int): Int = regs.get(addr)

    fun sramU32(addr: Int): Int {
        val o = addr - NijiiroConst.SRAM_BASE
        return (sram[o].toInt() and 0xFF) or
            ((sram[o + 1].toInt() and 0xFF) shl 8) or
            ((sram[o + 2].toInt() and 0xFF) shl 16) or
            ((sram[o + 3].toInt() and 0xFF) shl 24)
    }

    fun sysclk(): Double {
        val c = sramU32(SYSCLK_VAR)
        return if (c == 0) 24_000_000.0 else (c.toLong() and 0xFFFF_FFFFL).toDouble()
    }

    // --- Timers & Buzzer -----------------------------------------------------

    private fun timerRate(n: Int): Double {
        val clk = sysclk()
        return if ((reg(timers[n].base) and 1) != 0) clk / 256.0 else clk / 2.0
    }

    fun timerPeriod(n: Int): Long {
        val reload = reg(timers[n].base + 8) and 0xFFFF
        return if (reload != 0) 0x10000L - reload.toLong() else 0x10000L
    }

    private fun timerElapsed(n: Int): Long {
        val t = (now - timers[n].start) * timerRate(n)
        return if (t > 0.0) t.toLong() else 0L
    }

    private fun timerCounter(n: Int): Int {
        val base = timers[n].base
        if ((reg(base) and 0x2000) == 0) return reg(base + 0x10)
        val period = timerPeriod(n)
        return ((0x10000L - period + (timerElapsed(n) % period)) and 0xFFFFL).toInt()
    }

    private fun timerWriteCtrl(n: Int, value: Int, old: Int) {
        val tm = timers[n]
        if ((value and 0x8000) != 0) tm.pending = false
        if ((value and 0x2000) != 0 && (old and 0x2000) == 0) {
            tm.start = now
            tm.periodsSeen = 0L
        }
        regs.put(tm.base, value and 0x8000.inv())
    }

    private fun timerAdvance(n: Int) {
        val tm = timers[n]
        val ctrl = reg(tm.base)
        if ((ctrl and 0x2000) == 0) return
        val periods = timerElapsed(n) / timerPeriod(n)
        if (periods > tm.periodsSeen) {
            tm.periodsSeen = periods
            if ((ctrl and 0x4000) != 0) tm.pending = true
        }
    }

    fun timersResync() {
        for (n in 0 until TIMER_COUNT) {
            timers[n].periodsSeen = if ((reg(timers[n].base) and 0x2000) != 0) {
                timerElapsed(n) / timerPeriod(n)
            } else {
                0L
            }
        }
    }

    private fun soundUpdate() {
        val base = timers[SOUND_TIMER].base
        val newFreq: Double
        val newDuty: Double
        if ((reg(base) and 0x2000) != 0) {
            val period = timerPeriod(SOUND_TIMER).toDouble()
            val high = (0x10000 - (reg(base + 0x0C) and 0xFFFF)).toDouble()
            newFreq = timerRate(SOUND_TIMER) / period
            newDuty = (high / period).coerceIn(0.05, 0.95)
        } else {
            newFreq = 0.0
            newDuty = 0.5
        }
        if (newFreq != sound.freq || newDuty != sound.duty) {
            sound.freq = newFreq
            sound.duty = newDuty
            sound.events.add(BuzzerEvent(now, newFreq, newDuty))
        }
    }

    // --- LCD -----------------------------------------------------------------

    private fun lcdWriteCtrl(value: Int) {
        if ((value and 1) == 0) return
        val data = reg(LCD_BASE + 0x16C)
        when (value and 0xF0) {
            0x80 -> lcd.command(data and 0xFF)
            0xA0 -> {
                if ((value and 0x2000) != 0) {
                    lcd.data(data and 0xFF)
                } else {
                    lcd.data((data ushr 8) and 0xFF)
                    lcd.data(data and 0xFF)
                }
            }
            0xD0 -> lcdDma(reg(LCD_BASE + 0x33C))
        }
        regs.put(LCD_BASE + 0x140, value and 1.inv())
    }

    private fun lcdDma(addr: Int) {
        if (addr == 0) return
        readBlock(addr, lcd.fb, 0, lcd.fb.size)
        regs.put(LCD_BASE + 0x18C, reg(LCD_BASE + 0x18C) or 0x40)
        lcd.frames++
    }

    private fun lcdIrqLine(): Boolean =
        (reg(LCD_BASE + 0x18C) and reg(LCD_BASE + 0x188)) != 0

    // --- External RTC Chip ---------------------------------------------------

    private fun rtcCommand(cmd: Int) {
        val addr = reg(RTC_BUS + 4) and 0xFF
        if ((cmd and 1) != 0) {
            val data = (reg(RTC_BUS + 8) and 0xFF).toByte()
            rtc.regs[addr] = data
            if (addr == 0x15) {
                var sum = 0L
                for (i in 0 until 6) {
                    sum += (rtc.regs[0x10 + i].toLong() and 0xFFL) shl (8 * i)
                }
                rtc.baseTicks = sum
                rtc.baseTime = gameTime
            }
        } else if ((cmd and 2) != 0) {
            rtc.dataOut = when {
                addr in 0x30..0x35 -> ((rtc.ticks(gameTime) ushr ((addr - 0x30) * 8)) and 0xFFL).toInt()
                addr == 0 -> (rtc.regs[0].toInt() and 0xFF) and 0x10.inv()
                else -> rtc.regs[addr].toInt() and 0xFF
            }
        }
    }

    // --- SoC Time-Of-Day Clock -----------------------------------------------

    private fun todRead(field: Int): Int {
        val t = rtcIrq.tod(gameTime)
        return when (field) {
            0 -> (t % 60L).toInt()
            1 -> ((t / 60L) % 60L).toInt()
            else -> (t / 3600L).toInt()
        }
    }

    private fun todWrite(field: Int, value: Int) {
        val t = rtcIrq.tod(gameTime)
        var sec = t % 60L
        var min = (t / 60L) % 60L
        var hr = t / 3600L
        val uv = value.toLong() and 0xFFFF_FFFFL
        when (field) {
            0 -> sec = uv
            1 -> min = uv
            else -> hr = uv
        }
        rtcIrq.todBase = (hr % 24L) * 3600L + (min % 60L) * 60L + (sec % 60L)
        rtcIrq.todSetAt = gameTime
    }

    private fun rtcIrqAdvance() {
        val n = (gameTime / RTC_TICK_PERIOD).toLong()
        if (n > rtcIrq.fired) {
            rtcIrq.fired = n
            regs.put(RTC_IRQ_BASE + 0x54, reg(RTC_IRQ_BASE + 0x54) or RTC_TICK_BIT)
        }
    }

    private fun rtcIrqLine(): Boolean =
        (reg(RTC_IRQ_BASE + 0x54) and reg(RTC_IRQ_BASE + 0x58)) != 0

    // --- Battery ADC ---------------------------------------------------------

    private fun adcWriteCtrl(nw: Int, old: Int) {
        var stored = nw and 0x80B0.inv()
        if ((old and 0x8000) != 0 && (nw and 0x8000) == 0) {
            stored = stored or (old and 0x8080)
        }
        if ((nw and 0x4000) != 0 && (old and 0x4000) == 0) {
            adcConverting = true
        }
        regs.put(ADC_BASE + 4, stored)
    }

    private fun adcAdvance() {
        if (adcConverting) {
            adcConverting = false
            regs.put(ADC_BASE + 8, ADC_BATTERY)
            regs.put(ADC_BASE + 4, reg(ADC_BASE + 4) or 0x8080)
        }
    }

    private fun adcIrqLine(): Boolean =
        (reg(ADC_BASE + 4) and 0x8040) == 0x8040

    // --- SPI NOR Flash Controller --------------------------------------------

    private fun flashAddr(): Int {
        val b = flash.buf
        val a = ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)
        return a and (NijiiroConst.FLASH_SIZE - 1)
    }

    private fun flashSelect(on: Boolean) {
        if (flashFirstUse) {
            flashFirstUse = false
            stop = true
        }
        if (on && !flash.cs) {
            flash.buf.clear()
        } else if (!on && flash.cs) {
            flashFinish()
        }
        flash.cs = on
    }

    private fun flashXfer(byteVal: Int) {
        flash.buf.add((byteVal and 0xFF).toByte())
        val cmd = flash.buf[0].toInt() and 0xFF
        val i = flash.buf.size - 1
        val rx: Int = if (i == 0) {
            0xFF
        } else {
            when (cmd) {
                0x9F -> if (i - 1 < FLASH_JEDEC.size) FLASH_JEDEC[i - 1] else 0xFF
                0x90 -> if (i >= 4) if (((i - 4) and 1) == 0) 0xEF else 0x16 else 0xFF
                0xAB -> if (i >= 4) 0x16 else 0xFF
                0x05 -> if (flash.wel) 0x02 else 0x00
                0x35, 0x15 -> 0x00
                0x03 -> if (i >= 4) {
                    ram[(flashAddr() + i - 4) and (NijiiroConst.FLASH_SIZE - 1)].toInt() and 0xFF
                } else 0xFF
                0x0B -> if (i >= 5) {
                    ram[(flashAddr() + i - 5) and (NijiiroConst.FLASH_SIZE - 1)].toInt() and 0xFF
                } else 0xFF
                0x4B -> if (i >= 5) 0x5A else 0xFF
                else -> 0xFF
            }
        }
        flash.rx = rx
    }

    private fun flashFinish() {
        if (flash.buf.isEmpty()) return
        val cmd = flash.buf[0].toInt() and 0xFF
        when (cmd) {
            0x06 -> flash.wel = true
            0x04 -> flash.wel = false
            0x02 -> if (flash.buf.size > 4 && flash.wel) {
                val addr = flashAddr()
                val page = addr and 0xFF.inv()
                var off = addr and 0xFF
                for (k in 4 until flash.buf.size) {
                    val b = flash.buf[k].toInt() and 0xFF
                    ram[page + off] = ((ram[page + off].toInt() and 0xFF) and b).toByte()
                    off = (off + 1) and 0xFF
                }
                flash.writes++
                flash.wel = false
            }
            0x20, 0x52, 0xD8 -> if (flash.buf.size >= 4 && flash.wel) {
                val size = when (cmd) {
                    0x20 -> 0x1000
                    0x52 -> 0x8000
                    else -> 0x10000
                }
                val start = flashAddr() and (size - 1).inv()
                ram.fill(0xFF.toByte(), start, start + size)
                flash.writes++
                flash.wel = false
            }
            0xC7, 0x60 -> if (flash.wel) {
                ram.fill(0xFF.toByte(), 0, NijiiroConst.FLASH_SIZE)
                flash.wel = false
            }
        }
    }

    // --- Interrupts, Time Advancement & GPIO Buttons -------------------------

    fun pendingIrq(): Int {
        val mask = reg(INTC_MASK)
        if (rtcIrqLine() && ((mask ushr (32 - RTC_IRQ)) and 1) == 0) return RTC_IRQ
        var anyTimer = false
        for (i in 0 until TIMER_COUNT) {
            if (timers[i].pending) {
                anyTimer = true
                break
            }
        }
        if (anyTimer && ((mask ushr (32 - TIMER_IRQ)) and 1) == 0) return TIMER_IRQ
        if (lcdIrqLine() && ((mask ushr (32 - LCD_IRQ)) and 1) == 0) return LCD_IRQ
        if (adcIrqLine() && ((mask ushr (32 - ADC_IRQ)) and 1) == 0) return ADC_IRQ
        return 0
    }

    fun irqWanted(): Boolean =
        (reg(INTC_DISABLE) and 1) == 0 && pendingIrq() != 0

    fun advance(newNow: Double) {
        gameTime += (newNow - now) * turbo
        now = newNow
        for (n in 0 until TIMER_COUNT) {
            timerAdvance(n)
        }
        val v = (newNow * VSYNC_HZ).toLong()
        if (v > lcd.lastVsync) {
            lcd.lastVsync = v
            regs.put(LCD_BASE + 0x18C, reg(LCD_BASE + 0x18C) or 0x2000)
        }
        adcAdvance()
        rtcIrqAdvance()
        syncGpio()
    }

    private val tmpWant = IntArray(8)

    private fun syncGpio() {
        val t = now
        tmpWant.fill(0)
        var k0 = liveKeys[0] || t < holdUntil[0]
        var k1 = liveKeys[1] || t < holdUntil[1]
        var k2 = liveKeys[2] || t < holdUntil[2]
        for (i in keyScript.indices) {
            val (kt, key) = keyScript[i]
            if (kt <= t && t < kt + KEY_HOLD) {
                when (key.index) {
                    0 -> k0 = true
                    1 -> k1 = true
                    2 -> k2 = true
                }
            }
        }
        if (k0) {
            val pin = NijiiroKey.A.gpioPin
            tmpWant[pin ushr 4] = tmpWant[pin ushr 4] or (1 shl (pin and 15))
        }
        if (k1) {
            val pin = NijiiroKey.B.gpioPin
            tmpWant[pin ushr 4] = tmpWant[pin ushr 4] or (1 shl (pin and 15))
        }
        if (k2) {
            val pin = NijiiroKey.C.gpioPin
            tmpWant[pin ushr 4] = tmpWant[pin ushr 4] or (1 shl (pin and 15))
        }

        for (port in 0 until 8) {
            val want = tmpWant[port]
            val applied = gpioApplied[port]
            if (want == applied) continue
            val o = port * 0x20
            val cur = (gpio[o].toInt() and 0xFF) or
                ((gpio[o + 1].toInt() and 0xFF) shl 8) or
                ((gpio[o + 2].toInt() and 0xFF) shl 16) or
                ((gpio[o + 3].toInt() and 0xFF) shl 24)
            val updated = (cur and applied.inv()) or want
            gpio[o] = (updated and 0xFF).toByte()
            gpio[o + 1] = ((updated ushr 8) and 0xFF).toByte()
            gpio[o + 2] = ((updated ushr 16) and 0xFF).toByte()
            gpio[o + 3] = ((updated ushr 24) and 0xFF).toByte()
            gpioApplied[port] = want
        }
    }

    /** Emulated time of the next event that can change hardware state visible to the CPU. */
    fun nextEvent(): Double {
        val cur = now
        if (adcConverting || irqWanted()) return cur
        var t = (lcd.lastVsync + 1L).toDouble() / VSYNC_HZ
        for (n in 0 until TIMER_COUNT) {
            val tm = timers[n]
            if ((reg(tm.base) and 0x6000) == 0x6000) {
                if (tm.pending) return cur
                val next = tm.start + (tm.periodsSeen + 1L).toDouble() * timerPeriod(n).toDouble() / timerRate(n)
                if (next < t) t = next
            }
        }
        val gameNext = (rtcIrq.fired + 1L).toDouble() * RTC_TICK_PERIOD
        val rtcT = cur + (gameNext - gameTime) / turbo
        if (rtcT < t) t = rtcT
        for (i in keyScript.indices) {
            val kt = keyScript[i].first
            if (kt > cur && kt < t) t = kt
            val end = kt + KEY_HOLD
            if (end > cur && end < t) t = end
        }
        for (i in 0 until 3) {
            val h = holdUntil[i]
            if (h > cur && h < t) t = h
        }
        return t
    }

    // --- MMIO Dispatch -------------------------------------------------------

    private fun uartIrAccess(addr: Int) {
        if (!infraredArmed) return
        val off = addr - UART_BASE
        if (off >= 0 && off < UART_SIZE && isUartIrReg(off and 3.inv())) {
            infraredArmed = false
            infraredUsed = true
            stop = true
        }
    }

    private fun mmioRead(addr: Int, size: Int): Int {
        uartIrAccess(addr)
        val word = addr and 3.inv()
        val old = reg(word)
        val v = when (word) {
            CLOCK_STATUS -> if ((reg(CLOCK_SWITCH) and 0x8000) != 0) 2 else 1
            0xC015_0004.toInt() -> old and 0x8.inv()
            0xC015_000C.toInt() -> flash.rx
            INTC_PENDING -> pendingIrq()
            INTC_PENDING_FIQ -> 0
            0xC008_0010.toInt() -> {
                regs.put(SPI2_BASE + 0x0C, reg(SPI2_BASE + 0x0C) and 7.inv())
                old
            }
            0xC004_0000.toInt(), 0xC004_0004.toInt(), 0xC004_0008.toInt() ->
                todRead((word - RTC_IRQ_BASE) ushr 2)
            0xC009_0010.toInt() -> 1
            0xC009_0014.toInt() -> rtc.dataOut
            else -> {
                val off = word - TIMER_BASE
                if (off >= 0 && off < TIMER_COUNT * 0x20) {
                    val rem = off and 0x1F
                    if (rem == 0) {
                        val n = off ushr 5
                        (old and 0x8000.inv()) or if (timers[n].pending) 0x8000 else 0
                    } else if (rem == 0x10) {
                        timerCounter(off ushr 5)
                    } else {
                        old
                    }
                } else {
                    old
                }
            }
        }
        val shift = (addr and 3) * 8
        val mask = if (size == 4) -1 else (1 shl (size * 8)) - 1
        return (v ushr shift) and mask
    }

    private fun mmioWrite(addr: Int, size: Int, value: Int) {
        uartIrAccess(addr)
        val word = addr and 3.inv()
        val sh = (addr and 3) * 8
        val mask = if (size == 4) -1 else ((1 shl (size * 8)) - 1) shl sh
        mmioWrites++
        val old = reg(word)
        val nw = (old and mask.inv()) or ((value shl sh) and mask)

        val off = word - TIMER_BASE
        if (off >= 0 && off < TIMER_COUNT * 0x20 && (off and 0x1F) == 0) {
            val n = off ushr 5
            timerWriteCtrl(n, nw, old)
            if (n == SOUND_TIMER) soundUpdate()
            return
        }

        when (word) {
            0xD050_018C.toInt() -> {
                regs.put(word, old and nw.inv())
                return
            }
            0xC00C_0004.toInt() -> {
                adcWriteCtrl(nw, old)
                return
            }
            0xC004_0054.toInt() -> {
                regs.put(word, old and ((value shl sh) and mask).inv())
                return
            }
            0xC004_0000.toInt(), 0xC004_0004.toInt(), 0xC004_0008.toInt() -> {
                todWrite((word - RTC_IRQ_BASE) ushr 2, nw)
                return
            }
        }

        regs.put(word, nw)
        when (word) {
            POWER_REG -> if ((nw and 1) == 0) {
                poweredOff = true
                stop = true
            }
            0xC015_0000.toInt() -> flashSelect((nw and 0x40) != 0)
            0xC015_0008.toInt() -> flashXfer(nw and 0xFF)
            0xC008_0008.toInt() -> {
                regs.put(SPI2_BASE + 0x10, SPI2_IDLE)
                regs.put(SPI2_BASE + 0x0C, reg(SPI2_BASE + 0x0C) or 1)
            }
            0xD050_0140.toInt() -> lcdWriteCtrl(nw)
            0xC009_000C.toInt() -> rtcCommand(nw)
            0xC002_0088.toInt(), 0xC002_008C.toInt() -> soundUpdate()
        }
    }

    // --- Plain Memory & Side-Effect-Free Access ------------------------------

    private fun plainArray(addr: Int): ByteArray? {
        if ((addr ushr 24) == 0x20) return ram
        val so = addr - NijiiroConst.SRAM_BASE
        if (so >= 0 && so < NijiiroConst.SRAM_SIZE) return sram
        val go = addr - GPIO_BASE
        if (go >= 0 && go < GPIO_SIZE) return gpio
        if (uartIsRam) {
            val uo = addr - UART_BASE
            if (uo >= 0 && uo < UART_SIZE) return uart
        }
        if (isMmio(addr)) return null
        val page = addr and 0xFFFF.inv()
        return extra.getOrPut(page) { ByteArray(0x10000) }
    }

    private fun plainOffset(addr: Int): Int {
        if ((addr ushr 24) == 0x20) return addr and 0x00FF_FFFF
        val so = addr - NijiiroConst.SRAM_BASE
        if (so >= 0 && so < NijiiroConst.SRAM_SIZE) return so
        val go = addr - GPIO_BASE
        if (go >= 0 && go < GPIO_SIZE) return go
        if (uartIsRam) {
            val uo = addr - UART_BASE
            if (uo >= 0 && uo < UART_SIZE) return uo
        }
        return addr and 0xFFFF
    }

    fun readBlock(addr: Int, dst: ByteArray, dstOff: Int, len: Int): Boolean {
        val mem = plainArray(addr)
        if (mem != null) {
            val o = plainOffset(addr)
            if (o + len <= mem.size) {
                System.arraycopy(mem, o, dst, dstOff, len)
                return true
            }
        }
        for (i in 0 until len) {
            dst[dstOff + i] = peek8(addr + i).toByte()
        }
        return false
    }

    fun peek8(addr: Int): Int {
        val mem = plainArray(addr)
        return if (mem != null) {
            mem[plainOffset(addr)].toInt() and 0xFF
        } else {
            (reg(addr and 3.inv()) ushr ((addr and 3) * 8)) and 0xFF
        }
    }

    fun peek32(addr: Int): Int =
        (peek8(addr) and 0xFF) or
            ((peek8(addr + 1) and 0xFF) shl 8) or
            ((peek8(addr + 2) and 0xFF) shl 16) or
            ((peek8(addr + 3) and 0xFF) shl 24)

    fun pokeByte(addr: Int, value: Int) {
        val mem = plainArray(addr) ?: return
        mem[plainOffset(addr)] = (value and 0xFF).toByte()
    }

    fun poke(addr: Int, data: ByteArray) {
        for (i in data.indices) {
            val mem = plainArray(addr + i) ?: continue
            mem[plainOffset(addr + i)] = data[i]
        }
    }

    fun uartToRam() {
        if (uartIsRam) return
        var off = 0
        while (off < 0x40) {
            if (!isUartIrReg(off)) {
                val v = reg(UART_BASE + off)
                uart[off] = (v and 0xFF).toByte()
                uart[off + 1] = ((v ushr 8) and 0xFF).toByte()
                uart[off + 2] = ((v ushr 16) and 0xFF).toByte()
                uart[off + 3] = ((v ushr 24) and 0xFF).toByte()
            }
            off += 4
        }
        uartIsRam = true
        infraredArmed = false
    }

    // --- Idle-Skip Write Tracking --------------------------------------------

    fun trackWrites() {
        writeLogLen = 0
        changed = false
        tracking = true
    }

    fun writesUndone(): Boolean {
        tracking = false
        if (changed || writeLogLen >= WRITE_LOG_MAX) return false
        var seenCount = 0
        val randWord = randState and 3.inv()
        for (i in 0 until writeLogLen) {
            val addr = writeLogAddr[i]
            var dup = false
            for (j in 0 until seenCount) {
                if (seenAddr[j] == addr) {
                    dup = true
                    break
                }
            }
            if (dup) continue
            seenAddr[seenCount++] = addr
            val d = addr - randWord
            if (d >= 0 && d < 8) continue
            if (peekWord(addr) != writeLogOld[i]) {
                return false
            }
        }
        return true
    }

    private fun peekWord(addr: Int): Int {
        val mem = plainArray(addr) ?: return 0
        val o = plainOffset(addr)
        if (o + 4 > mem.size) return 0
        return (mem[o].toInt() and 0xFF) or
            ((mem[o + 1].toInt() and 0xFF) shl 8) or
            ((mem[o + 2].toInt() and 0xFF) shl 16) or
            ((mem[o + 3].toInt() and 0xFF) shl 24)
    }

    private fun logWrite(addr: Int) {
        if (writeLogLen < WRITE_LOG_MAX) {
            val w = addr and 3.inv()
            writeLogAddr[writeLogLen] = w
            writeLogOld[writeLogLen] = peekWord(w)
            writeLogLen++
        }
    }

    // --- Slow Bus Fallbacks --------------------------------------------------

    private fun slowRead(addr: Int, size: Int): Int {
        val mem = plainArray(addr) ?: return mmioRead(addr, size)
        val o = plainOffset(addr)
        if (o + size > mem.size) return 0
        var v = 0
        for (i in size - 1 downTo 0) {
            v = (v shl 8) or (mem[o + i].toInt() and 0xFF)
        }
        return v
    }

    private fun slowWrite(addr: Int, size: Int, value: Int) {
        val mem = plainArray(addr)
        if (mem == null) {
            mmioWrite(addr, size, value)
            return
        }
        val o = plainOffset(addr)
        if (o + size > mem.size) return
        for (i in 0 until size) {
            mem[o + i] = ((value ushr (8 * i)) and 0xFF).toByte()
        }
    }

    // --- ArmBus Fast Paths (RAM / SRAM inlined, zero allocation) -------------

    override fun read8(addr: Int): Int {
        if ((addr ushr 24) == 0x20) {
            return ram[addr and 0x00FF_FFFF].toInt() and 0xFF
        }
        val so = addr - NijiiroConst.SRAM_BASE
        if (so >= 0 && so < NijiiroConst.SRAM_SIZE) {
            return sram[so].toInt() and 0xFF
        }
        return slowRead(addr, 1) and 0xFF
    }

    override fun read16(addr: Int): Int {
        if ((addr ushr 24) == 0x20) {
            val o = addr and 0x00FF_FFFF
            if (o + 2 <= NijiiroConst.RAM_SIZE) {
                return (ram[o].toInt() and 0xFF) or ((ram[o + 1].toInt() and 0xFF) shl 8)
            }
        } else {
            val so = addr - NijiiroConst.SRAM_BASE
            if (so >= 0 && so + 2 <= NijiiroConst.SRAM_SIZE) {
                return (sram[so].toInt() and 0xFF) or ((sram[so + 1].toInt() and 0xFF) shl 8)
            }
        }
        return slowRead(addr, 2) and 0xFFFF
    }

    override fun read32(addr: Int): Int {
        if ((addr ushr 24) == 0x20) {
            val o = addr and 0x00FF_FFFF
            if (o + 4 <= NijiiroConst.RAM_SIZE) {
                return (ram[o].toInt() and 0xFF) or
                    ((ram[o + 1].toInt() and 0xFF) shl 8) or
                    ((ram[o + 2].toInt() and 0xFF) shl 16) or
                    ((ram[o + 3].toInt() and 0xFF) shl 24)
            }
        } else {
            val so = addr - NijiiroConst.SRAM_BASE
            if (so >= 0 && so + 4 <= NijiiroConst.SRAM_SIZE) {
                return (sram[so].toInt() and 0xFF) or
                    ((sram[so + 1].toInt() and 0xFF) shl 8) or
                    ((sram[so + 2].toInt() and 0xFF) shl 16) or
                    ((sram[so + 3].toInt() and 0xFF) shl 24)
            }
        }
        return slowRead(addr, 4)
    }

    override fun write8(addr: Int, value: Int) {
        if (tracking) logWrite(addr)
        if ((addr ushr 24) == 0x20) {
            ram[addr and 0x00FF_FFFF] = value.toByte()
            return
        }
        val so = addr - NijiiroConst.SRAM_BASE
        if (so >= 0 && so < NijiiroConst.SRAM_SIZE) {
            sram[so] = value.toByte()
            return
        }
        slowWrite(addr, 1, value and 0xFF)
    }

    override fun write16(addr: Int, value: Int) {
        if (tracking) logWrite(addr)
        if ((addr ushr 24) == 0x20) {
            val o = addr and 0x00FF_FFFF
            if (o + 2 <= NijiiroConst.RAM_SIZE) {
                ram[o] = value.toByte()
                ram[o + 1] = (value ushr 8).toByte()
                return
            }
        } else {
            val so = addr - NijiiroConst.SRAM_BASE
            if (so >= 0 && so + 2 <= NijiiroConst.SRAM_SIZE) {
                sram[so] = value.toByte()
                sram[so + 1] = (value ushr 8).toByte()
                return
            }
        }
        slowWrite(addr, 2, value and 0xFFFF)
    }

    override fun write32(addr: Int, value: Int) {
        if (tracking) logWrite(addr)
        if ((addr ushr 24) == 0x20) {
            val o = addr and 0x00FF_FFFF
            if (o + 4 <= NijiiroConst.RAM_SIZE) {
                ram[o] = value.toByte()
                ram[o + 1] = (value ushr 8).toByte()
                ram[o + 2] = (value ushr 16).toByte()
                ram[o + 3] = (value ushr 24).toByte()
                return
            }
        } else {
            val so = addr - NijiiroConst.SRAM_BASE
            if (so >= 0 && so + 4 <= NijiiroConst.SRAM_SIZE) {
                sram[so] = value.toByte()
                sram[so + 1] = (value ushr 8).toByte()
                sram[so + 2] = (value ushr 16).toByte()
                sram[so + 3] = (value ushr 24).toByte()
                return
            }
        }
        slowWrite(addr, 4, value)
    }
}

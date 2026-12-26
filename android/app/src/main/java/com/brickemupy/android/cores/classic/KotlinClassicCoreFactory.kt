package com.brickemupy.android.cores.classic

import com.brickemupy.android.cores.KotlinAudioBatchBuilder
import com.brickemupy.android.cores.KotlinClassicCore
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Factory for 100% pure-Kotlin (ART) classic segment/dot-matrix handheld cores:
 * E0C6200, SPLB32, HT943, HT4BIT, and HTG12N0.
 */
object KotlinClassicCoreFactory {
    fun isSupportedCore(coreName: String): Boolean = when (coreName) {
        "E0C6200", "SPLB32", "HT943", "HT4BIT", "HTG12N0" -> true
        else -> false
    }

    fun create(configJson: String): KotlinClassicCore? {
        val root = try {
            JSONObject(configJson)
        } catch (_: Exception) {
            return null
        }

        val coreName = root.optString("core", "")
        if (!isSupportedCore(coreName)) return null

        val clockHz = parseLongFlexible(root, "clock", 0L)
        if (clockHz <= 0L) return null

        val gameId = root.optString("id", "")
        val facePath = root.optString("face_path", "")
        val maskOptions = root.optJSONObject("mask_options") ?: JSONObject()
        val peripherals = root.optJSONObject("peripherals") ?: JSONObject()

        val romPath = maskOptions.optString("rom_path", "")
        val romBytes = readFileBytesOrNull(romPath) ?: return null
        if (romBytes.isEmpty()) return null

        return when (coreName) {
            "E0C6200" -> createE0C6200(clockHz, gameId, facePath, romBytes, maskOptions, peripherals)
            "SPLB32" -> createSPLB32(clockHz, gameId, facePath, romBytes, maskOptions, peripherals)
            "HT943" -> createHT4Bit(HT943Core.Variant.HT943, clockHz, romBytes, maskOptions, peripherals)
            "HT4BIT" -> createHT4Bit(HT943Core.Variant.HT4BIT, clockHz, romBytes, maskOptions, peripherals)
            "HTG12N0" -> createHT4Bit(HT943Core.Variant.HTG12N0, clockHz, romBytes, maskOptions, peripherals)
            else -> null
        }
    }

    private fun createE0C6200(
        clockHz: Long,
        gameId: String,
        facePath: String,
        romBytes: ByteArray,
        maskOptions: JSONObject,
        peripherals: JSONObject
    ): E0C6200Core {
        val pullupMap = IntArray(E0C6200Core.PORT_COUNT)
        maskOptions.optJSONObject("port_pullup")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val p = E0C6200Core.portId(k)
                if (p in 0 until E0C6200Core.PORT_COUNT) {
                    pullupMap[p] = obj.optInt(k, 0) and 0xF
                }
            }
        }

        val pushpullOverride = IntArray(E0C6200Core.PORT_COUNT) { -1 }
        maskOptions.optJSONObject("port_pushpull")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val p = E0C6200Core.portId(k)
                if (p in 0 until E0C6200Core.PORT_COUNT) {
                    pushpullOverride[p] = obj.optInt(k, 0) and 0xF
                }
            }
        }

        val p3Dedicated = maskOptions.optInt("p3_dedicated", 0)
        val directInputs = parseDirectInputs(peripherals.optJSONObject("direct_input")) { E0C6200Core.portId(it) }
        val matrixInputs = parseMatrixInputs(peripherals.optJSONObject("matrix_input")) { E0C6200Core.portId(it) }

        var conDgmPort = -1
        var conDgmMask = 0
        peripherals.optJSONObject("CON_DGM")?.let { dgm ->
            conDgmPort = E0C6200Core.portId(dgm.optString("port", ""))
            conDgmMask = dgm.optInt("mask", 0) and 0xF
        }

        return E0C6200Core(
            rom = romBytes,
            clockHz = clockHz,
            gameId = gameId,
            facePath = facePath,
            pullupExt = pullupMap,
            pushpullOverride = pushpullOverride,
            p3Dedicated = p3Dedicated,
            directInputs = directInputs,
            matrixInputs = matrixInputs,
            conDgmPort = conDgmPort,
            conDgmMask = conDgmMask
        )
    }

    private fun createSPLB32(
        clockHz: Long,
        gameId: String,
        facePath: String,
        romBytes: ByteArray,
        maskOptions: JSONObject,
        peripherals: JSONObject
    ): SPLB32Core {
        val pullupExt = IntArray(SPLB32Core.PORT_COUNT)
        maskOptions.optJSONObject("port_pullup")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val p = SPLB32Core.portId(k)
                if (p in 0 until SPLB32Core.PORT_COUNT) {
                    pullupExt[p] = obj.optInt(k, 0) and 0xFF
                }
            }
        }

        val directInputs = parseDirectInputs(peripherals.optJSONObject("direct_input")) { SPLB32Core.portId(it) }
        val matrixInputs = parseMatrixInputs(peripherals.optJSONObject("matrix_input")) { SPLB32Core.portId(it) }

        val eepromConfig = peripherals.optJSONObject("HT24LCXX")?.let { ee ->
            val path = ee.optString("path", "").takeIf { it.isNotEmpty() && !ee.isNull("path") }
            val size = ee.optInt("size", 0)
            val port = SPLB32Core.portId(ee.optString("port", ""))
            if (size > 0 && port in 0 until SPLB32Core.PORT_COUNT) {
                SPLB32Core.EepromConfig(
                    path = path,
                    size = size,
                    hwAddress = ee.optInt("hw_address", 0xA0) and 0xFF,
                    hwMask = ee.optInt("hw_mask", 0xF0) and 0xFF,
                    port = port,
                    sdaMask = ee.optInt("SDA", 0) and 0xFF,
                    sclMask = ee.optInt("SCL", 0) and 0xFF
                )
            } else null
        }

        val irConfig = peripherals.optJSONObject("CON_V3_IR")?.let { ir ->
            val rx = ir.optJSONObject("receiver")
            val tx = ir.optJSONObject("transmitter")
            if (rx != null && tx != null) {
                val rxPort = SPLB32Core.portId(rx.optString("port", ""))
                val txPort = SPLB32Core.portId(tx.optString("port", ""))
                if (rxPort in 0 until SPLB32Core.PORT_COUNT && txPort in 0 until SPLB32Core.PORT_COUNT) {
                    SPLB32Core.IrConfig(
                        receiverPort = rxPort,
                        receiverMask = rx.optInt("mask", 0) and 0xFF,
                        receiverEnableMask = rx.optInt("enbl_mask", 0) and 0xFF,
                        transmitterPort = txPort,
                        transmitterMask = tx.optInt("mask", 0) and 0xFF
                    )
                } else null
            } else null
        }

        return SPLB32Core(
            rom = romBytes,
            clockHz = clockHz,
            gameId = gameId,
            facePath = facePath,
            pullupExt = pullupExt,
            directInputs = directInputs,
            matrixInputs = matrixInputs,
            eepromConfig = eepromConfig,
            irConfig = irConfig
        )
    }

    private fun createHT4Bit(
        variant: HT943Core.Variant,
        clockHz: Long,
        romBytes: ByteArray,
        maskOptions: JSONObject,
        peripherals: JSONObject
    ): HT943Core {
        val soundRomBytes = if (!maskOptions.isNull("sound_rom_path")) {
            val sp = maskOptions.optString("sound_rom_path", "")
            if (sp.isNotEmpty()) readFileBytesOrNull(sp) ?: ByteArray(0) else ByteArray(0)
        } else {
            ByteArray(0)
        }

        val pullupObj = maskOptions.optJSONObject("port_pullup")
        val wakeupObj = maskOptions.optJSONObject("port_wakeup")

        val ppPullup = (pullupObj?.optInt("PP", 0) ?: 0) and 0xF
        val pmPullup = (pullupObj?.optInt("PM", 0) ?: 0) and 0xF
        val psPullup = (pullupObj?.optInt("PS", 0) ?: 0) and 0xF

        val ppWakeup = (wakeupObj?.optInt("PP", 0) ?: 0) and 0xF
        val pmWakeup = (wakeupObj?.optInt("PM", 0) ?: 0) and 0xF
        val psWakeup = (wakeupObj?.optInt("PS", 0) ?: 0) and 0xF

        val timerClockDiv = maskOptions.optInt("timer_clock_div", 16).coerceAtLeast(1)
        val rtcClockDiv = maskOptions.optInt("rtc_clock_div", 16384).coerceAtLeast(1)
        val soundFreqDiv = maskOptions.optInt("sound_freq_div", 64).coerceAtLeast(1)

        val soundSpeedDiv = IntArray(16)
        maskOptions.optJSONArray("sound_speed_div")?.let { arr ->
            val n = minOf(arr.length(), 16)
            for (i in 0 until n) soundSpeedDiv[i] = arr.optInt(i, 0) and 0x7F
        }

        val soundEffect = IntArray(16)
        maskOptions.optJSONArray("sound_effect")?.let { arr ->
            val n = minOf(arr.length(), 16)
            for (i in 0 until n) soundEffect[i] = arr.optInt(i, 0) and 0xFF
        }

        val directInputs = parseDirectInputs(peripherals.optJSONObject("direct_input")) { HT943Core.portId(it) }
        val matrixInputs = parseMatrixInputs(peripherals.optJSONObject("matrix_input")) { HT943Core.portId(it) }

        return HT943Core(
            variant = variant,
            rom = romBytes,
            soundRom = soundRomBytes,
            clockHz = clockHz,
            timerClockDiv = timerClockDiv,
            rtcClockDiv = rtcClockDiv,
            ppPullupMask = ppPullup,
            pmPullupMask = pmPullup,
            psPullupMask = psPullup,
            ppWakeupMask = ppWakeup,
            pmWakeupMask = pmWakeup,
            psWakeupMask = psWakeup,
            soundFreqDiv = soundFreqDiv,
            soundSpeedDiv = soundSpeedDiv,
            soundEffect = soundEffect,
            directInputs = directInputs,
            matrixInputs = matrixInputs
        )
    }

    private fun parseDirectInputs(
        obj: JSONObject?,
        portResolver: (String) -> Int
    ): Map<String, DirectButtonBinding> {
        if (obj == null) return emptyMap()
        val out = HashMap<String, DirectButtonBinding>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val btn = keys.next()
            val entry = obj.optJSONObject(btn) ?: continue
            val port = portResolver(entry.optString("port", ""))
            if (port >= 0) {
                out[btn] = DirectButtonBinding(
                    port = port,
                    mask = entry.optInt("mask", 0),
                    level = entry.optInt("level", 0)
                )
            }
        }
        return out
    }

    private fun parseMatrixInputs(
        obj: JSONObject?,
        portResolver: (String) -> Int
    ): Map<String, MatrixButtonBinding> {
        if (obj == null) return emptyMap()
        val out = HashMap<String, MatrixButtonBinding>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val btn = keys.next()
            val entry = obj.optJSONObject(btn) ?: continue
            val levelObj = entry.optJSONObject("level") ?: continue
            val port = portResolver(entry.optString("port", ""))
            val levelPort = portResolver(levelObj.optString("port", ""))
            if (port >= 0 && levelPort >= 0) {
                out[btn] = MatrixButtonBinding(
                    port = port,
                    mask = entry.optInt("mask", 0),
                    levelPort = levelPort,
                    levelMask = levelObj.optInt("mask", 0)
                )
            }
        }
        return out
    }

    private fun parseLongFlexible(obj: JSONObject, key: String, defaultVal: Long): Long {
        if (!obj.has(key) || obj.isNull(key)) return defaultVal
        val raw = obj.opt(key)
        return when (raw) {
            is Number -> raw.toLong()
            is String -> raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong() ?: defaultVal
            else -> defaultVal
        }
    }

    private fun readFileBytesOrNull(path: String): ByteArray? {
        if (path.isEmpty()) return null
        return try {
            val f = File(path)
            if (f.isFile && f.canRead()) f.readBytes() else null
        } catch (_: Exception) {
            null
        }
    }
}

internal data class DirectButtonBinding(
    val port: Int,
    val mask: Int,
    val level: Int
)

internal data class MatrixButtonBinding(
    val port: Int,
    val mask: Int,
    val levelPort: Int,
    val levelMask: Int
)

/**
 * Zero-allocation matrix keypad controller matching BrickEmuPy's peripherals/matrix_input.py.
 */
internal class MatrixInputController(
    bindings: Map<String, MatrixButtonBinding>,
    portCount: Int,
    private val emitPin: (port: Int, mask: Int, level: Int) -> Unit
) {
    private val isEmpty: Boolean = bindings.isEmpty()
    private val nameToIndex: HashMap<String, Int> = HashMap(bindings.size * 2)
    private val btnPort: IntArray
    private val btnMask: IntArray
    private val btnLevelPort: IntArray
    private val btnLevelMask: IntArray
    private val pressed: BooleanArray

    // Unique (port, mask) target outputs
    private val targetPort: IntArray
    private val targetMask: IntArray
    private val btnToTarget: IntArray
    private val targetState: IntArray // -1 = released, 0 = low, 1 = high

    private val portStates = IntArray(portCount)

    init {
        val count = bindings.size
        btnPort = IntArray(count)
        btnMask = IntArray(count)
        btnLevelPort = IntArray(count)
        btnLevelMask = IntArray(count)
        pressed = BooleanArray(count)
        btnToTarget = IntArray(count)

        val uniqueKeys = ArrayList<Long>()
        var idx = 0
        for ((name, cfg) in bindings) {
            nameToIndex[name] = idx
            btnPort[idx] = cfg.port
            btnMask[idx] = cfg.mask
            btnLevelPort[idx] = cfg.levelPort
            btnLevelMask[idx] = cfg.levelMask
            val pairKey = (cfg.port.toLong() shl 32) or (cfg.mask.toLong() and 0xFFFFFFFFL)
            var tIdx = uniqueKeys.indexOf(pairKey)
            if (tIdx < 0) {
                tIdx = uniqueKeys.size
                uniqueKeys.add(pairKey)
            }
            btnToTarget[idx] = tIdx
            idx++
        }

        targetPort = IntArray(uniqueKeys.size) { (uniqueKeys[it] ushr 32).toInt() }
        targetMask = IntArray(uniqueKeys.size) { uniqueKeys[it].toInt() }
        targetState = IntArray(uniqueKeys.size) { -1 }
    }

    fun hasBindings(): Boolean = !isEmpty

    fun onPortChanged(port: Int, maskValue: Int) {
        if (isEmpty || port < 0 || port >= portStates.size) return
        if (portStates[port] != maskValue) {
            portStates[port] = maskValue
            updateMatrixInputs()
        }
    }

    fun setButton(buttonName: String, isPressed: Boolean): Boolean {
        if (isEmpty) return false
        val idx = nameToIndex[buttonName] ?: return false
        if (pressed[idx] != isPressed) {
            pressed[idx] = isPressed
            updateMatrixInputs()
        }
        return true
    }

    fun clearPressed() {
        if (isEmpty) return
        var any = false
        for (i in pressed.indices) {
            if (pressed[i]) {
                pressed[i] = false
                any = true
            }
        }
        if (any) updateMatrixInputs()
    }

    private fun updateMatrixInputs() {
        for (t in targetState.indices) targetState[t] = -1
        for (i in pressed.indices) {
            if (pressed[i]) {
                val t = btnToTarget[i]
                val lp = btnLevelPort[i]
                val levelHigh = if (lp in portStates.indices) {
                    (portStates[lp] and btnLevelMask[i]) != 0
                } else false
                val prev = targetState[t]
                targetState[t] = if (prev == 1 || levelHigh) 1 else 0
            }
        }
        for (t in targetState.indices) {
            emitPin(targetPort[t], targetMask[t], targetState[t])
        }
    }
}

/**
 * Primitive-array audio event queue that stamps each event with its exact CPU cycle timestamp
 * and packs them into 40-byte [KotlinAudioBatchBuilder] records when drained at frame end.
 */
internal class ClassicAudioQueue(
    private val clockHz: Long,
    initialCapacity: Int = 128
) {
    private val invClockHz = 1.0 / clockHz.coerceAtLeast(1L).toDouble()
    private val builder = KotlinAudioBatchBuilder(initialCapacity)

    private var channels = IntArray(initialCapacity)
    private var flags = IntArray(initialCapacity)
    private var freqs = DoubleArray(initialCapacity)
    private var amps = DoubleArray(initialCapacity)
    private var durs = DoubleArray(initialCapacity)
    private var cycleStamps = DoubleArray(initialCapacity)
    private var count = 0

    private fun ensureCapacity() {
        if (count >= channels.size) {
            if (channels.size >= MAX_QUEUED_EVENTS) {
                // Drop oldest half if host stopped draining
                val drop = count / 2
                val keep = count - drop
                System.arraycopy(channels, drop, channels, 0, keep)
                System.arraycopy(flags, drop, flags, 0, keep)
                System.arraycopy(freqs, drop, freqs, 0, keep)
                System.arraycopy(amps, drop, amps, 0, keep)
                System.arraycopy(durs, drop, durs, 0, keep)
                System.arraycopy(cycleStamps, drop, cycleStamps, 0, keep)
                count = keep
                return
            }
            val next = minOf(channels.size * 2, MAX_QUEUED_EVENTS)
            channels = channels.copyOf(next)
            flags = flags.copyOf(next)
            freqs = freqs.copyOf(next)
            amps = amps.copyOf(next)
            durs = durs.copyOf(next)
            cycleStamps = cycleStamps.copyOf(next)
        }
    }

    fun emitTone(
        channel: Int,
        freq: Double,
        amplitude: Double,
        cycleStamp: Double,
        durationSec: Double = 0.0,
        noise: Boolean = false,
        square: Boolean = false
    ) {
        ensureCapacity()
        val i = count++
        channels[i] = channel
        var f = 0
        if (noise) f = f or 2
        if (square) f = f or 4
        flags[i] = f
        freqs[i] = freq
        amps[i] = amplitude
        durs[i] = durationSec
        cycleStamps[i] = cycleStamp
    }

    fun emitStop(channel: Int, cycleStamp: Double) {
        ensureCapacity()
        val i = count++
        channels[i] = channel
        flags[i] = 1
        freqs[i] = 0.0
        amps[i] = 0.0
        durs[i] = 0.0
        cycleStamps[i] = cycleStamp
    }

    fun clear() {
        count = 0
        builder.clear()
    }

    fun drainToBatch(wallTimeSec: Double, currentCycles: Double): ByteArray {
        val n = count
        if (n == 0) return EMPTY_BYTES
        for (i in 0 until n) {
            val deltaCycles = (currentCycles - cycleStamps[i]).coerceAtLeast(0.0)
            val goalTimeSec = (wallTimeSec - deltaCycles * invClockHz).coerceAtLeast(0.0)
            val f = flags[i]
            if ((f and 1) != 0) {
                builder.emitStop(channels[i], goalTimeSec)
            } else {
                builder.emitTone(
                    channel = channels[i],
                    freq = freqs[i],
                    amplitude = amps[i],
                    goalTimeSec = goalTimeSec,
                    durationSec = durs[i],
                    noise = (f and 2) != 0,
                    square = (f and 4) != 0
                )
            }
        }
        count = 0
        return builder.drain()
    }

    companion object {
        private val EMPTY_BYTES = ByteArray(0)
        private const val MAX_QUEUED_EVENTS = 32768
    }
}

/**
 * Compact little-endian binary state serializer for zero-reflection save states.
 */
internal class StateWriter(initialCapacity: Int = 2048) {
    private var buf = ByteBuffer.allocate(initialCapacity).order(ByteOrder.LITTLE_ENDIAN)

    private fun ensure(bytes: Int) {
        if (buf.remaining() < bytes) {
            val pos = buf.position()
            val nextCap = maxOf(buf.capacity() * 2, pos + bytes)
            val next = ByteBuffer.allocate(nextCap).order(ByteOrder.LITTLE_ENDIAN)
            next.put(buf.array(), 0, pos)
            buf = next
        }
    }

    fun putMagic(ascii: String) {
        ensure(ascii.length)
        for (i in ascii.indices) buf.put(ascii[i].code.toByte())
    }

    fun putByte(v: Int) {
        ensure(1)
        buf.put(v.toByte())
    }

    fun putBool(v: Boolean) {
        ensure(1)
        buf.put(if (v) 1.toByte() else 0.toByte())
    }

    fun putInt(v: Int) {
        ensure(4)
        buf.putInt(v)
    }

    fun putLong(v: Long) {
        ensure(8)
        buf.putLong(v)
    }

    fun putDouble(v: Double) {
        ensure(8)
        buf.putDouble(v)
    }

    fun putBytes(arr: ByteArray) {
        ensure(arr.size)
        buf.put(arr)
    }

    fun putIntArray(arr: IntArray) {
        ensure(arr.size * 4)
        for (v in arr) buf.putInt(v)
    }

    fun putDoubleArray(arr: DoubleArray) {
        ensure(arr.size * 8)
        for (v in arr) buf.putDouble(v)
    }

    fun toByteArray(): ByteArray = buf.array().copyOf(buf.position())
}

internal class StateReader(private val data: ByteArray) {
    private val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)

    fun remaining(): Int = buf.remaining()

    fun checkMagic(ascii: String): Boolean {
        if (buf.remaining() < ascii.length) return false
        for (i in ascii.indices) {
            if (buf.get() != ascii[i].code.toByte()) return false
        }
        return true
    }

    fun getByte(): Int = buf.get().toInt() and 0xFF
    fun getBool(): Boolean = buf.get().toInt() != 0
    fun getInt(): Int = buf.int
    fun getLong(): Long = buf.long
    fun getDouble(): Double = buf.double

    fun readBytesInto(dest: ByteArray): Boolean {
        if (buf.remaining() < dest.size) return false
        buf.get(dest)
        return true
    }

    fun readIntArrayInto(dest: IntArray): Boolean {
        if (buf.remaining() < dest.size * 4) return false
        for (i in dest.indices) dest[i] = buf.int
        return true
    }

    fun readDoubleArrayInto(dest: DoubleArray): Boolean {
        if (buf.remaining() < dest.size * 8) return false
        for (i in dest.indices) dest[i] = buf.double
        return true
    }
}

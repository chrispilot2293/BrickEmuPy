package com.brickemupy.android.cores.capybara

import com.brickemupy.android.cores.KotlinColorCore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.ArrayDeque
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs

/**
 * Pure-Kotlin (ART) Tamagotchi Paradise (Sonix SNC73410 ARM Cortex-M3) emulator core implementing
 * [KotlinColorCore], faithfully ported from `infinition/capybara` (`emulator/mod.rs`,
 * `sauvegarde.rs`, `etat.rs`).
 */
class CapybaraColorCore private constructor(
    private val romPath: String,
    private val defaultSavPath: String?,
    val edition: CapybaraEdition,
    val bus: MemoryBus,
    private val loadReport: LoadReport,
    private val isMyLab: Boolean
) : KotlinColorCore {

    val cpu = CortexM3Cpu()
    val periph = Peripherals()
    private val audio = CapybaraAudio()

    override val panelWidth: Int
        get() = periph.display.width

    override val panelHeight: Int
        get() = periph.display.height

    override val coreTag: String = "capybara"

    private var isRunning: Boolean = false
    private var veilleWfiVu: Int = -1
    private var attenteTeDecalage: Int? = null
    private var attenteTe: AttenteTe? = null
    private var revisionEcrite: Long = 0L

    // Rotary zoom dial quadrature queue & dial click state
    private val encoderPhases = ArrayDeque<Int>()
    @Volatile
    private var dialPressed: Boolean = false
    private var prevBtnMask: Int = 0

    // Peer-to-peer virtual UART linking
    @Volatile
    private var linkPeer: KotlinColorCore? = null
    private val uartRxLock = Any()
    private val pendingPeerRx = ArrayDeque<ByteArray>()

    // Wall-clock baseline for syncClock delta catch-up
    private var lastSyncEpochSec: Long = -1L

    private fun finishInit(savPath: String?) {
        periph.fuses.deviceKey = loadReport.resolvedKey
        bus.flash.freezeReference()

        val tePin = if (isMyLab) 12 else GpioPort.TE_PIN
        periph.port1.hasPeriodique = true
        periph.port1.periodiquePin = tePin
        periph.port1.periodiqueDemi = GpioPort.TE_DEMI_PERIODE
        periph.display.reset(forMyLab = isMyLab)

        // Load persistent .sav / .tamasave if present
        if (!savPath.isNullOrBlank()) {
            val savFile = File(savPath)
            if (savFile.isFile && savFile.length() > 0L) {
                runCatching { loadTamaSave(savFile.readBytes()) }
            }
        }

        // Clear low-battery flag in Paradise save pages so factory dumps boot cleanly
        if (!isMyLab) {
            remplacerLaPile()
        }

        revisionEcrite = bus.flash.revision
        attenteTeDecalage = AttenteTe.chercher(bus.flash.data)
        attenteTe = null

        cpu.reset(bus, periph)
        periph.uart.reinitialiser()
        audio.reset(cpu.cycles)
        isRunning = loadReport.bootable
    }

    override fun reset() {
        cpu.reset(bus, periph)
        periph.uart.reinitialiser()
        periph.timers.buzzerRegs.fill(0)
        veilleWfiVu = -1
        synchronized(encoderPhases) {
            encoderPhases.clear()
        }
        audio.reset(cpu.cycles)
        isRunning = loadReport.bootable
    }

    override fun stepFrame(
        btnMask: Int,
        rtcMult: Int,
        stayAwake: Boolean,
        wallRelSec: Double,
        outPixels: IntArray
    ): ByteArray {
        applyInputs(btnMask)
        drainPendingPeerRx()
        if (stayAwake && (periph.pmu.deepSleepActive || periph.snsys.powerDownActive())) {
            periph.snsys.declencherReveil()
            periph.pmu.deepSleepActive = false
            periph.snsys.powerDownRequested = false
        }

        if (isRunning) {
            val mult = rtcMult.coerceIn(1, 8)
            val targetCycles = CYCLES_PER_FRAME * mult.toLong()
            val startCycles = cpu.cycles
            val deadlineNs = System.nanoTime() + FRAME_BUDGET_NS
            var chunks = 0

            while (chunks == 0 || ((cpu.cycles - startCycles) < targetCycles && System.nanoTime() < deadlineNs)) {
                val res = runChunk()
                chunks++
                forwardPeerUart()
                drainPendingPeerRx()
                audio.sampleAfterChunk(
                    cycles = cpu.cycles,
                    bus = bus,
                    periph = periph,
                    edition = edition,
                    entrySp = loadReport.entrySp,
                    entryPc = loadReport.entryPc,
                    hasReport = true
                )
                if (!StepCode.isOk(res)) break
                if (chunks >= MAX_CHUNKS_PER_FRAME * mult) break
            }
        }

        forwardPeerUart()
        audio.finishFrame(cpu.cycles, 1.0f / 60.0f)
        periph.display.renderArgb8888(outPixels)
        return EMPTY_AUDIO_EVENTS
    }

    override fun drainPcmSamples(): Pair<ShortArray, Int>? = audio.drainPcmSamples()

    override fun syncClock(
        year: Int,
        month: Int,
        day: Int,
        dow: Int,
        hour24: Int,
        minute: Int,
        second: Int
    ) {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.clear()
        cal.set(year, (month - 1).coerceIn(0, 11), day.coerceIn(1, 31), hour24.coerceIn(0, 23), minute.coerceIn(0, 59), second.coerceIn(0, 59))
        val nowEpoch = cal.timeInMillis / 1000L
        if (lastSyncEpochSec >= 0L) {
            val delta = nowEpoch - lastSyncEpochSec
            // Catch up moderate positive wall-clock drift (e.g. app backgrounded) without breaking RTC epoch
            if (delta in 2L..(365L * 86400L)) {
                val secU = (periph.snsys.secondes.toLong() and 0xFFFF_FFFFL) + delta
                periph.snsys.secondes = secU.coerceAtMost(0xFFFF_FFFFL).toInt()
                val alarm = periph.snsys.readReg(SnSysRegisters.ALARME)
                val status = periph.snsys.readReg(SnSysRegisters.STATUT_ALARME)
                val armed = (status and SnSysRegisters.ALARME_ARMEE) != 0
                if (armed && alarm != 0 && secU > (alarm.toLong() and 0xFFFF_FFFFL)) {
                    periph.snsys.declencherReveil()
                }
            }
        }
        lastSyncEpochSec = nowEpoch
    }

    override fun setDialEvent(delta: Int, pressed: Boolean) {
        dialPressed = pressed
        if (delta != 0 && !isMyLab) {
            periph.gpio.stepDial(delta)
            val steps = abs(delta).coerceAtMost(8)
            synchronized(encoderPhases) {
                for (s in 0 until steps) {
                    if (delta > 0) {
                        // Forward Gray quadrature: (0,1), (0,0), (1,0), (1,1)
                        encoderPhases.addLast(0b10)
                        encoderPhases.addLast(0b00)
                        encoderPhases.addLast(0b01)
                        encoderPhases.addLast(0b11)
                    } else {
                        // Reverse Gray quadrature: (1,0), (0,0), (0,1), (1,1)
                        encoderPhases.addLast(0b01)
                        encoderPhases.addLast(0b00)
                        encoderPhases.addLast(0b10)
                        encoderPhases.addLast(0b11)
                    }
                }
            }
        }
    }

    override fun setLinkPeer(peer: KotlinColorCore?) {
        val changed = linkPeer !== peer
        linkPeer = peer
        if (changed && peer != null) {
            periph.uart.viderLaLigne()
            synchronized(uartRxLock) {
                pendingPeerRx.clear()
            }
        }
    }

    override fun receiveUartBytes(data: ByteArray) {
        if (data.isEmpty()) return
        synchronized(uartRxLock) {
            pendingPeerRx.addLast(data.copyOf())
        }
    }

    override fun exportStateBytes(): ByteArray? {
        return runCatching {
            val baos = ByteArrayOutputStream(256 * 1024)
            val out = DataOutputStream(baos)
            out.write(STATE_MAGIC)
            out.writeInt(STATE_VERSION)
            out.writeBoolean(isRunning)
            out.writeInt(veilleWfiVu)
            out.writeLong(lastSyncEpochSec)
            cpu.writeState(out)
            bus.writeState(out)
            periph.writeState(out)
            out.flush()
            baos.toByteArray()
        }.getOrNull()
    }

    override fun importStateBytes(stateBytes: ByteArray): Boolean {
        if (stateBytes.size < STATE_MAGIC.size + 4) return false
        return runCatching {
            val inp = DataInputStream(ByteArrayInputStream(stateBytes))
            val magic = ByteArray(STATE_MAGIC.size)
            inp.readFully(magic)
            if (!magic.contentEquals(STATE_MAGIC)) return false
            val version = inp.readInt()
            if (version != STATE_VERSION) return false

            isRunning = inp.readBoolean()
            veilleWfiVu = inp.readInt()
            lastSyncEpochSec = inp.readLong()
            cpu.readState(inp)
            bus.readState(inp)
            periph.readState(inp)
            audio.reset(cpu.cycles)
            periph.display.dirty = true
            attenteTe = null
            synchronized(encoderPhases) {
                encoderPhases.clear()
            }
            true
        }.getOrDefault(false)
    }

    override fun flushSave(savPath: String?): Boolean {
        val targetPath = savPath?.takeIf { it.isNotBlank() } ?: defaultSavPath ?: return false
        return runCatching {
            val encoded = encodeTamaSave()
            val target = File(targetPath)
            target.parentFile?.mkdirs()
            val tmp = File("${target.absolutePath}.tmp")
            tmp.writeBytes(encoded)
            if (!tmp.renameTo(target)) {
                target.writeBytes(encoded)
                tmp.delete()
            }
            revisionEcrite = bus.flash.revision
            true
        }.getOrDefault(false)
    }

    override fun destroy() {
        linkPeer = null
        synchronized(uartRxLock) {
            pendingPeerRx.clear()
        }
        synchronized(encoderPhases) {
            encoderPhases.clear()
        }
    }

    // -------------------------------------------------------------------------
    // Input, Sleep/Wake, TE Skip, and Execution Chunk Loop
    // -------------------------------------------------------------------------

    private fun inputPin(id: Int): Int {
        if (!isMyLab) return id
        return when (id) {
            BOUTON_A -> 0x1F
            BOUTON_B -> 0x1E
            BOUTON_C -> 0x1D
            else -> id
        }
    }

    private fun portOf(id: Int): GpioPort? = when (id ushr 4) {
        0 -> periph.port0
        1 -> periph.port1
        2 -> periph.port2
        else -> null
    }

    private fun appuyer(id: Int) {
        val pinId = inputPin(id)
        if (reveillerParBroche()) return
        portOf(pinId)?.appuyer(pinId and 0xF)
    }

    private fun relacher(id: Int) {
        val pinId = inputPin(id)
        portOf(pinId)?.relacher(pinId and 0xF)
    }

    private fun enVeilleProfonde(): Boolean =
        periph.pmu.deepSleepActive || periph.snsys.powerDownActive()

    private fun reveillerParBroche(): Boolean {
        if (!enVeilleProfonde()) return false
        periph.snsys.declencherReveil()
        periph.pmu.declencherReveilBroche()
        periph.snsys.reveilDemande = false
        reset()
        isRunning = true
        return true
    }

    private fun reveilMateriel(): Boolean {
        if (!periph.snsys.reveilDemande) return false
        periph.snsys.reveilDemande = false
        if (!enVeilleProfonde()) return false
        reset()
        isRunning = true
        return true
    }

    private fun applyInputs(btnMask: Int) {
        val btnA = (btnMask and 1) != 0
        val btnB = (btnMask and 2) != 0
        val btnC = (btnMask and 4) != 0
        val btnDial = dialPressed || ((btnMask and 8) != 0)

        val nextPhase: Int
        val hasDialActivity: Boolean
        synchronized(encoderPhases) {
            hasDialActivity = encoderPhases.isNotEmpty()
            nextPhase = if (hasDialActivity) encoderPhases.removeFirst() else -1
        }

        val wakeRequested = btnA || btnB || btnC || btnDial || hasDialActivity
        if (wakeRequested && reveillerParBroche()) {
            synchronized(encoderPhases) { encoderPhases.clear() }
            relacher(BOUTON_A)
            relacher(BOUTON_B)
            relacher(BOUTON_C)
            relacher(BOUTON_MOLETTE)
            relacher(ENCODEUR_1)
            relacher(ENCODEUR_2)
            periph.gpio.btnA = false
            periph.gpio.btnB = false
            periph.gpio.btnC = false
            prevBtnMask = btnMask
            return
        }

        periph.gpio.btnA = btnA
        periph.gpio.btnB = btnB
        periph.gpio.btnC = btnC

        if (btnA) appuyer(BOUTON_A) else relacher(BOUTON_A)
        if (btnB) appuyer(BOUTON_B) else relacher(BOUTON_B)
        if (btnC) appuyer(BOUTON_C) else relacher(BOUTON_C)
        if (btnDial) appuyer(BOUTON_MOLETTE) else relacher(BOUTON_MOLETTE)

        if (nextPhase >= 0) {
            val ch1High = (nextPhase and 1) != 0
            val ch2High = (nextPhase and 2) != 0
            if (ch1High) relacher(ENCODEUR_1) else appuyer(ENCODEUR_1)
            if (ch2High) relacher(ENCODEUR_2) else appuyer(ENCODEUR_2)
        }
        prevBtnMask = btnMask
    }

    private fun actualiserAttenteTe() {
        val decalage = attenteTeDecalage ?: return
        val base = periph.xip.base
        val cur = attenteTe
        if (cur == null || cur.baseXip != base) {
            attenteTe = AttenteTe.placer(decalage, base)
        }
    }

    private fun attentePossible(): Boolean {
        if (periph.snsys.powerDownRequested || periph.pmu.deepSleepActive || veilleWfiVu >= 0) {
            return true
        }
        val te = attenteTe
        return te != null && te.boucle(cpu.regs.pc) >= 0
    }

    private fun sauterUneAttente(): Int {
        val sleepSkipped = sauterVeilleProfonde()
        if (sleepSkipped != 0) return sleepSkipped
        return sauterAttenteTe()
    }

    private fun sauterVeilleProfonde(): Int {
        if (!(periph.snsys.powerDownRequested || periph.pmu.deepSleepActive)) {
            if (veilleWfiVu >= 0) veilleWfiVu = -1
            return 0
        }
        val pc = cpu.regs.pc
        val packed = bus.fetchPairPacked(pc, periph)
        if (packed < 0L || (packed and 0xFFFFL).toInt() != WFI_OPCODE) {
            return 0
        }
        if (veilleWfiVu != pc) {
            veilleWfiVu = pc
            return 0
        }
        return cpu.laisserPasserLeTemps(periph, PLAFOND_ATTENTE) { p -> !p.snsys.reveilDemande }
    }

    private fun sauterAttenteTe(): Int {
        val attente = attenteTe ?: return 0
        val mode = attente.boucle(cpu.regs.pc)
        if (mode < 0) return 0
        val decalage = attenteTeDecalage ?: return 0
        if (!AttenteTe.correspond(bus.flash.data, decalage)) return 0
        val port = periph.port1
        if ((port.direction and (1 shl GpioPort.TE_PIN)) != 0 ||
            !port.hasPeriodique || port.periodiquePin != GpioPort.TE_PIN
        ) {
            return 0
        }
        val tantQueHaut = mode == 1
        val mask = 1 shl GpioPort.TE_PIN
        return cpu.laisserPasserLeTemps(periph, PLAFOND_ATTENTE) { p ->
            ((p.port1.readReg(GpioPort.DATA) and mask) != 0) == tantQueHaut
        }
    }

    private fun runChunk(): Int {
        actualiserAttenteTe()
        var executed = 0
        while (executed < INSTRUCTIONS_PER_CHUNK) {
            if (periph.snsys.reveilDemande && reveilMateriel()) {
                executed++
                continue
            }
            if (attentePossible()) {
                val skipped = sauterUneAttente()
                if (skipped != 0) {
                    executed += maxOf(skipped ushr 1, 1)
                    continue
                }
            }
            val res = cpu.step(bus, periph)
            if (res >= 0) {
                executed++
            } else {
                isRunning = false
                return res
            }
        }
        return executed
    }

    // -------------------------------------------------------------------------
    // Virtual UART Peer Linking
    // -------------------------------------------------------------------------

    private fun drainPendingPeerRx() {
        synchronized(uartRxLock) {
            while (pendingPeerRx.isNotEmpty()) {
                periph.uart.injectRxBytes(pendingPeerRx.removeFirst())
            }
        }
    }

    private fun forwardPeerUart() {
        val peer = linkPeer ?: return
        if (periph.uart.hasTxOut()) {
            val bytes = periph.uart.drainHost()
            if (bytes.isNotEmpty()) {
                peer.receiveUartBytes(bytes)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Paradise Battery Flag Fix & TAMASAVE v3 Flash Persistence (sauvegarde.rs)
    // -------------------------------------------------------------------------

    private fun sommeSauvegarde(pageOffset: Int): Int {
        var crc = 0
        for (i in 4 until TAILLE_PAGE_SAUVEGARDE) {
            crc = crc xor bus.flash.readU8(pageOffset + i)
            for (bit in 0 until 8) {
                crc = if ((crc and 1) != 0) ((crc ushr 1) xor POLYNOME_SAUVEGARDE) else (crc ushr 1)
            }
        }
        return crc and 0xFFFF
    }

    private fun remplacerLaPile() {
        for (page in PAGES_SAUVEGARDE) {
            val etat = bus.flash.readU8(page + 4)
            if ((etat and DRAPEAU_PILE_FAIBLE) == 0) continue
            bus.flash.writeU8(page + 4, etat and DRAPEAU_PILE_FAIBLE.inv())
            val somme = sommeSauvegarde(page)
            bus.flash.writeU8(page, somme and 0xFF)
            bus.flash.writeU8(page + 1, (somme ushr 8) and 0xFF)
            val comp = somme.inv() and 0xFFFF
            bus.flash.writeU8(page + 2, comp and 0xFF)
            bus.flash.writeU8(page + 3, (comp ushr 8) and 0xFF)
        }
    }

    private fun encodeTamaSave(): ByteArray {
        val dirty = bus.flash.dirtyPageIndices()
        val compteur = periph.snsys.secondes
        val compteurU = compteur.toLong() and 0xFFFF_FFFFL
        val alarme = if (compteurU == 0L) 0 else (compteurU - 1L).toInt()
        val statut = periph.snsys.readReg(SnSysRegisters.STATUT_ALARME) or SnSysRegisters.ALARME_ARMEE
        val sysRegs = periph.snsys.registresSorted().map { (off, v) ->
            when (off) {
                SnSysRegisters.ALARME -> off to alarme
                SnSysRegisters.STATUT_ALARME -> off to statut
                else -> off to v
            }
        }

        val baos = ByteArrayOutputStream(dirty.size * (MemoryMap.PAGE_FLASH + 8) + 64)
        fun writeU32Le(v: Int) {
            baos.write(v and 0xFF)
            baos.write((v ushr 8) and 0xFF)
            baos.write((v ushr 16) and 0xFF)
            baos.write((v ushr 24) and 0xFF)
        }
        fun writeU64Le(v: Long) {
            writeU32Le(v.toInt())
            writeU32Le((v ushr 32).toInt())
        }

        baos.write(TAMASAVE_MAGIC)
        writeU32Le(TAMASAVE_VERSION)
        writeU64Le(System.currentTimeMillis() / 1000L)
        writeU32Le(compteur)
        writeU32Le(alarme)
        writeU32Le(statut)
        writeU32Le(sysRegs.size)
        for ((off, v) in sysRegs) {
            writeU32Le(off)
            writeU32Le(v)
        }
        writeU32Le(dirty.size)
        for (page in dirty) {
            val start = page shl 12
            val len = minOf(MemoryMap.PAGE_FLASH, bus.flash.size - start)
            writeU32Le(page)
            writeU32Le(len)
            baos.write(bus.flash.data, start, len)
        }
        return baos.toByteArray()
    }

    private fun loadTamaSave(octets: ByteArray): Boolean {
        if (octets.size < 36) return false
        for (k in TAMASAVE_MAGIC.indices) {
            if (octets[k] != TAMASAVE_MAGIC[k]) return false
        }
        fun rd32(i: Int): Int = SonixLoadTable.rd32Le(octets, i)
        val version = rd32(8)
        if (version != TAMASAVE_VERSION) return false

        val horodatage = (rd32(12).toLong() and 0xFFFF_FFFFL) or ((rd32(16).toLong() and 0xFFFF_FFFFL) shl 32)
        val compteur = rd32(20)
        val alarme = rd32(24)
        val statutAlarme = rd32(28)
        val regCount = rd32(32)
        if (regCount < 0 || 36 + regCount * 8 + 4 > octets.size) return false

        val sysRegs = ArrayList<Pair<Int, Int>>(regCount)
        var i = 36
        for (r in 0 until regCount) {
            sysRegs.add(rd32(i) to rd32(i + 4))
            i += 8
        }
        if (i + 4 > octets.size) return false
        val pageCount = rd32(i)
        i += 4
        if (pageCount < 0) return false

        for (p in 0 until pageCount) {
            if (i + 8 > octets.size) return false
            val page = rd32(i)
            val len = rd32(i + 4)
            i += 8
            if (len < 0 || i + len > octets.size) return false
            val start = page shl 12
            if (start >= 0 && start < bus.flash.size) {
                val copyLen = minOf(len, bus.flash.size - start)
                System.arraycopy(octets, i, bus.flash.data, start, copyLen)
                bus.flash.markPageDirty(page)
            }
            i += len
        }

        // Restore console RTC advanced by elapsed wall-clock seconds
        if (horodatage != 0L || compteur != 0) {
            val nowSec = System.currentTimeMillis() / 1000L
            val elapsed = (nowSec - horodatage).coerceAtLeast(0L)
            val newSec = ((compteur.toLong() and 0xFFFF_FFFFL) + elapsed).coerceAtMost(0xFFFF_FFFFL)
            periph.snsys.secondes = newSec.toInt()
            periph.snsys.poserRegistres(sysRegs)
            periph.snsys.writeReg(SnSysRegisters.ALARME, alarme)
            periph.snsys.writeReg(SnSysRegisters.STATUT_ALARME, statutAlarme)
            val armed = (statutAlarme and SnSysRegisters.ALARME_ARMEE) != 0
            if (armed && alarme != 0 && newSec > (alarme.toLong() and 0xFFFF_FFFFL)) {
                periph.snsys.declencherReveil()
                periph.snsys.reveilDemande = false
            }
        }
        bus.flash.revision++
        return true
    }

    companion object {
        // GPIO pin IDs matching capybara/src/emulator/mod.rs
        const val BOUTON_MOLETTE: Int = 0x08
        const val BOUTON_A: Int = 0x09
        const val BOUTON_C: Int = 0x0A
        const val BOUTON_B: Int = 0x0B
        const val ENCODEUR_1: Int = 0x20
        const val ENCODEUR_2: Int = 0x21

        private val PAGES_SAUVEGARDE = intArrayOf(0xEFE000, 0xEFF000)
        private const val TAILLE_PAGE_SAUVEGARDE: Int = 0x1000
        private const val POLYNOME_SAUVEGARDE: Int = 0xA001
        private const val DRAPEAU_PILE_FAIBLE: Int = 1 shl 3

        private const val CYCLES_PER_FRAME: Long = 1_600_000L // 96 MHz / 60 Hz
        private const val INSTRUCTIONS_PER_CHUNK: Int = 20_000
        private const val MAX_CHUNKS_PER_FRAME: Int = 64
        private const val FRAME_BUDGET_NS: Long = 28_000_000L // 28 ms safety cap
        private const val PLAFOND_ATTENTE: Int = 4096
        private const val WFI_OPCODE: Int = 0xBF30

        private val TAMASAVE_MAGIC = "TAMASAVE".toByteArray(Charsets.US_ASCII)
        private const val TAMASAVE_VERSION: Int = 3

        private val STATE_MAGIC = "CAPYSTAT".toByteArray(Charsets.US_ASCII)
        private const val STATE_VERSION: Int = 1

        private val EMPTY_AUDIO_EVENTS = ByteArray(0)

        private val MY_LAB_DRIVER = byteArrayOf(
            0x81.toByte(), 0xB0.toByte(), 0x49.toByte(), 0xF2.toByte(),
            0x04.toByte(), 0x00.toByte(), 0xC4.toByte(), 0xF2.toByte(),
            0x02.toByte(), 0x00.toByte(), 0x00.toByte(), 0x68.toByte(),
            0x18.toByte(), 0xB1.toByte(), 0xFF.toByte(), 0xE7.toByte()
        )
        private val MY_LAB_EXCLUDE = "PXMLABP1".toByteArray(Charsets.US_ASCII)

        fun create(
            romPath: String,
            savPath: String,
            onProgress: ((percent: Int, message: String) -> Unit)? = null
        ): CapybaraColorCore? =
            create(romPath, savPath, null, onProgress)

        fun create(
            romPath: String,
            savPath: String,
            deviceKey: Int?,
            onProgress: ((percent: Int, message: String) -> Unit)? = null
        ): CapybaraColorCore? {
            val romFile = File(romPath)
            if (!romFile.isFile || romFile.length() < 8L) return null
            val romBytes = runCatching { romFile.readBytes() }.getOrNull() ?: return null

            val bus = MemoryBus()
            val report = FirmwareLoader.loadFlashBytes(bus, romBytes, romPath, deviceKey, onProgress)
            if (!report.bootable) return null

            val isMyLab = SonixLoadTable.startsWith(bus.flash.data, 0x11000, MY_LAB_DRIVER) &&
                !SonixLoadTable.startsWith(bus.flash.data, 0x19D100, MY_LAB_EXCLUDE)
            val edition = CapybaraEdition.fromFilename(romPath)

            val core = CapybaraColorCore(
                romPath = romPath,
                defaultSavPath = savPath.takeIf { it.isNotBlank() },
                edition = edition,
                bus = bus,
                loadReport = report,
                isMyLab = isMyLab
            )
            core.finishInit(savPath)
            return core
        }
    }
}

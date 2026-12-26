package com.brickemupy.android

import com.brickemupy.android.emulation.AudioEngine
import com.brickemupy.android.model.ControlDefaults
import com.brickemupy.android.model.GameCategory
import com.brickemupy.android.model.GameNameFormatter
import com.brickemupy.android.model.LcdColorPresets
import com.brickemupy.android.renderer.BrickSvgScene
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BrickEmuUnitTest {

    @Test
    fun gameNameFormatter_formatsAndCategorizesAccurately() {
        assertEquals("E23 Plus Mark II 96-in-1", GameNameFormatter.formatTitle("E23PlusMarkII96in1.brick"))
        assertEquals(GameCategory.BRICK_GAMES, GameNameFormatter.categorize("Keychain55in1.brick", false))
        assertEquals(GameCategory.BRICK_GAMES, GameNameFormatter.categorize("MameTamagotch.brick", false))
        assertEquals(GameCategory.TAMAGOTCHI, GameNameFormatter.categorize("Tamagotchi_v3_eu.brick", false))
        assertEquals(GameCategory.DIGIMON, GameNameFormatter.categorize("DigimonV1JA.brick", false))
        assertEquals(GameCategory.VIRTUAL_PETS, GameNameFormatter.categorize("PocketPikachu.brick", false))
        assertEquals(GameCategory.LCD_GAMES, GameNameFormatter.categorize("Pengo.brick", false))
        assertEquals(GameCategory.IMPORTED, GameNameFormatter.categorize("Custom.brick", true))
    }

    @Test
    fun lcdPresets_containsDistinctPresetsIncludingClassicAndMaterialYou() {
        assertTrue(LcdColorPresets.all.size >= 9)
        assertEquals("classic", LcdColorPresets.byId("classic").id)
        assertTrue(LcdColorPresets.byId("material_you").useDynamicMaterialColor)
        assertTrue(LcdColorPresets.byId("dmg_olive").useCustomReflector)
    }

    @Test
    fun controlDefaults_buildsCompleteErgonomicOverlayAndKeymap() {
        val ids = listOf("btnLeft", "btnRight", "btnDown", "btnRotate", "btnStart", "btnMute")
        val profile = ControlDefaults.buildDefaultProfile("test-game", ids)
        assertEquals(ids.size, profile.buttons.size)
        assertTrue(profile.keyBindings.containsKey("btnLeft"))
        assertTrue(profile.keyBindings.containsKey("btnRotate"))
        profile.buttons.forEach { b ->
            assertTrue(b.xFraction in 0f..1f)
            assertTrue(b.yFraction in 0f..1f)
        }
    }

    @Test
    fun svgSanitizer_injectsMissingXlinkNamespace() {
        val raw = """<svg width="100" height="100"><image xlink:href="data:image/png;base64,AA=="/></svg>"""
        val fixed = BrickSvgScene.sanitizeSvgXml(raw)
        assertTrue(fixed.contains("xmlns:xlink=\"http://www.w3.org/1999/xlink\""))
    }

    @Test
    fun audioEngine_splb32HighRateToggleProducesClean2048HzSquareWave() {
        // Simulate SPLB32sound.toggle(): 4096 polarity flips/sec -> 2048 Hz square wave for 0.25 s
        val channel = AudioEngine.Channel(AudioEngine.SAMPLE_RATE)
        val targetHz = 2048.0
        val halfPeriodSec = 1.0 / (targetHz * 2.0)
        val durationSec = 0.25
        val totalToggles = (durationSec / halfPeriodSec).toInt()

        var sign = 1.0
        for (i in 0 until totalToggles) {
            sign = -sign
            channel.start(
                freq = 0.0,
                noise = false,
                amplitude = sign,
                goalTimeSec = i * halfPeriodSec,
                durationSec = 0.0
            )
        }
        channel.stop(totalToggles * halfPeriodSec)

        // Advance past the lead-in buffer and render the tone window
        val leadBuf = DoubleArray(AudioEngine.QUEUE_LEAD_SAMPLES.toInt())
        channel.mixInto(leadBuf, leadBuf.size)

        val renderSamples = (AudioEngine.SAMPLE_RATE * 0.20).toInt()
        val rendered = DoubleArray(renderSamples)
        channel.mixInto(rendered, renderSamples)

        // Count zero crossings to verify rendered fundamental frequency matches 2048 Hz
        var zeroCrossings = 0
        for (i in 1 until rendered.size) {
            if ((rendered[i - 1] < 0.0 && rendered[i] > 0.0) ||
                (rendered[i - 1] > 0.0 && rendered[i] < 0.0)
            ) {
                zeroCrossings++
            }
        }
        val measuredHz = (zeroCrossings / 2.0) / 0.20
        assertTrue(
            "Expected clean ~2048 Hz SPLB32 tone, got $measuredHz Hz",
            abs(measuredHz - targetHz) < 25.0
        )
    }

    @Test
    fun lcdStyleConfig_jsonRoundTripPreservesPaletteForWearSync() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val original = LcdColorPresets.byId("indiglo_cyan").toConfig()
        val encoded = json.encodeToString(com.brickemupy.android.model.LcdStyleConfig.serializer(), original)
        val decoded = json.decodeFromString(com.brickemupy.android.model.LcdStyleConfig.serializer(), encoded)
        assertEquals(original.presetId, decoded.presetId)
        assertEquals(original.activePixelColor, decoded.activePixelColor)
        assertEquals(original.reflectorColor, decoded.reflectorColor)
        assertEquals(original.useCustomReflector, decoded.useCustomReflector)
    }

    @Test
    fun audioEngine_mildJitterDoesNotCutOffSplb32Beep() {
        val channel = AudioEngine.Channel(AudioEngine.SAMPLE_RATE)
        val halfPeriodSec = 1.0 / 4096.0 // 2048 Hz tone
        var sign = 1.0
        // Feed first 100 ms of toggles
        for (i in 0 until 410) {
            sign = -sign
            channel.start(0.0, false, sign, i * halfPeriodSec, 0.0)
        }
        // Drain slightly ahead to simulate mild 4 MHz SPLB32 CPU jitter
        val drainBuf = DoubleArray(AudioEngine.QUEUE_LEAD_SAMPLES.toInt() + 4500)
        channel.mixInto(drainBuf, drainBuf.size)
        // Feed next 100 ms of toggles — must NOT wipe the queue or silence the tone
        for (i in 410 until 820) {
            sign = -sign
            channel.start(0.0, false, sign, i * halfPeriodSec, 0.0)
        }
        val checkBuf = DoubleArray(4096)
        channel.mixInto(checkBuf, checkBuf.size)
        val peak = checkBuf.maxOf { abs(it) }
        assertTrue("Expected audible continuous SPLB32 tone after jitter, peak=$peak", peak > 1000.0)
    }

    @Test
    fun wireCodec_compactsSplb32ToggleBurstToSingleExactSquareWaveEvent() {
        val count = 160
        val buf = java.nio.ByteBuffer.allocate(count * AudioEngine.EVENT_RECORD_BYTES)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var sign = 1.0
        for (i in 0 until count) {
            sign = -sign
            buf.putInt(0)
            buf.putInt(0)
            buf.putDouble(0.0)
            buf.putDouble(sign)
            buf.putDouble(i / 4096.0)
            buf.putDouble(0.0)
        }
        val raw = buf.array()
        val encoded = AudioEngine.WireCodec.encode(raw)
        val decoded = AudioEngine.WireCodec.decode(encoded)
        assertTrue(
            "Expected >=100x compaction for SPLB32 2048Hz burst: ${encoded.size} vs ${raw.size}",
            encoded.size <= 48
        )
        assertEquals(AudioEngine.EVENT_RECORD_BYTES, decoded.size)
        val decBuf = java.nio.ByteBuffer.wrap(decoded).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val ch = decBuf.int
        val flags = decBuf.int
        val freq = decBuf.double
        val amp = decBuf.double
        val startT = decBuf.double
        val dur = decBuf.double
        assertEquals(0, ch)
        assertEquals(4, flags) // FLAG_SQUARE
        assertTrue("Expected ~2048 Hz, got $freq", abs(freq - 2048.0) < 1.0)
        assertTrue("Expected amp ~1.0, got $amp", abs(amp - 1.0) < 0.01)
        assertTrue("Expected startT ~0.0, got $startT", abs(startT) < 0.001)
        assertTrue("Expected dur ~${count / 4096.0}, got $dur", abs(dur - count / 4096.0) < 0.001)
    }

    @Test
    fun mirrorHub_routesAudioToWatchWhenWatchInputUsedAndBackOnPhoneInput() {
        val hub = com.brickemupy.android.wearsync.PhoneWearMirrorHub
        hub.removeMirrorWatch("watch-1")
        hub.setMainAppForeground(true)
        assertTrue(!hub.shouldRouteAudioToWatch())

        // Watch opens mirror -> audio routes to watch speaker
        hub.addMirrorWatch("watch-1")
        assertTrue(hub.shouldRouteAudioToWatch())

        // User interacts on phone -> audio switches back to phone speaker
        hub.setAudioRoutedToWatch(false)
        assertTrue(!hub.shouldRouteAudioToWatch())

        // User interacts on watch -> audio switches back to watch speaker
        hub.dispatchRemoteInput("P:btnCenter")
        assertTrue(hub.shouldRouteAudioToWatch())

        // Phone goes to background while watch is open -> stays on watch speaker
        hub.setMainAppForeground(false)
        assertTrue(hub.shouldRouteAudioToWatch())

        // Watch closes mirror -> audio routing resets cleanly
        hub.removeMirrorWatch("watch-1")
        assertTrue(!hub.shouldRouteAudioToWatch())
    }

    @Test
    fun resolveAbcButtons_mapsTamagotchiAndSkipsScreenFrame() {
        val uratama = ControlDefaults.resolveAbcButtons(listOf("btnLeft", "btnCenter", "btnRight"))
        assertEquals(Triple("btnLeft", "btnCenter", "btnRight"), uratama)

        val angel = ControlDefaults.resolveAbcButtons(listOf("screenFrame", "btnLeft", "btnCenter", "btnRight"))
        assertEquals(Triple("btnLeft", "btnCenter", "btnRight"), angel)

        val digimon = ControlDefaults.resolveAbcButtons(listOf("btnTop", "btnCenter", "btnBottom", "btnReset"))
        assertEquals(Triple("btnTop", "btnCenter", "btnBottom"), digimon)

        val dtector = ControlDefaults.resolveAbcButtons(listOf("btnA", "btnB", "btnC", "btnSensor"))
        assertEquals(Triple("btnA", "btnB", "btnC"), dtector)
    }

    @Test
    fun resolveShellTapSensor_detectsAngelUminoMorinoAndDtector() {
        assertEquals("screenFrame", ControlDefaults.resolveShellTapSensor(listOf("screenFrame", "btnLeft", "btnCenter", "btnRight")))
        assertEquals("btnSensor", ControlDefaults.resolveShellTapSensor(listOf("btnA", "btnB", "btnC", "btnSensor")))
        assertEquals(null, ControlDefaults.resolveShellTapSensor(listOf("btnLeft", "btnCenter", "btnRight")))
    }

    @Test
    fun svgScene_detectsAxisAlignedRectPixelPaths() {
        assertTrue(BrickSvgScene.isAxisAlignedRectPathData("M182.445 362.587H172.445V372.587H182.445V362.587Z"))
        assertTrue(!BrickSvgScene.isAxisAlignedRectPathData("M10 10C20 20 30 30 40 40Z"))
        assertTrue(!BrickSvgScene.isAxisAlignedRectPathData(null))
    }

    @Test
    fun mirrorHub_tracksDirectWifiClientsAndCloudNodes() {
        val hub = com.brickemupy.android.wearsync.PhoneWearMirrorHub
        hub.removeNetworkClient("test-wifi-1")
        hub.removeMirrorWatch("cloud-node-1")
        hub.setMainAppForeground(true)

        // Direct Wi-Fi TCP watch connects -> enables mirroring and watch audio routing
        hub.addNetworkClient("test-wifi-1")
        assertTrue(hub.hasMirrorWatches())
        assertTrue(hub.shouldRouteAudioToWatch())
        assertTrue("net:test-wifi-1" in hub.activeMirrorNodes())

        // Direct Wi-Fi disconnects, Cloud Sync (Wi-Fi/Mobile) node connects
        hub.removeNetworkClient("test-wifi-1")
        assertTrue(!hub.hasMirrorWatches())
        hub.addMirrorWatch("cloud-node-1", isNearby = false)
        assertTrue(hub.hasMirrorWatches())
        assertTrue(hub.shouldRouteAudioToWatch())

        // Clean up
        hub.removeMirrorWatch("cloud-node-1")
        assertTrue(!hub.hasMirrorWatches())
    }

    @Test
    fun gameNameFormatter_ordersTamagotchiChronologicallyThenDigimon() {
        val tamaOrdered = listOf(
            "TamagotchiP1J.brick",
            "TamagotchiP1.brick",
            "TamagotchiP2.brick",
            "TamagotchiMothra.brick",
            "TamagotchiAngel.brick",
            "TamagotchiGenjintch.brick",
            "TamagotchiMorino.brick",
            "TamagotchiUmino.brick",
            "TamagotchiYasashii.brick",
            "Tamagotchi_v3_us.brick",
            "Tamagotchi_v3_eu.brick",
            "TamagotchiUratama_v16.0.brick",
            "TamagotchiMini2017.brick"
        )
        val orders = tamaOrdered.map { GameNameFormatter.releaseInfo(it).first }
        assertEquals(orders.sorted(), orders)
        assertEquals(orders.size, orders.distinct().size)

        val digiOrdered = listOf(
            "DigimonV1JA.brick",
            "DigimonV1JB.brick",
            "DigimonV1ES.brick",
            "DigimonV2J.brick",
            "DigimonV3J.brick",
            "DigimonV4J.brick",
            "DPowerDigiviceEU101.brick",
            "DTectorDigiviceUSv2.brick"
        )
        val digiOrders = digiOrdered.map { GameNameFormatter.releaseInfo(it).first }
        assertEquals(digiOrders.sorted(), digiOrders)
        assertTrue(GameNameFormatter.categoryPriority(GameCategory.TAMAGOTCHI) < GameNameFormatter.categoryPriority(GameCategory.DIGIMON))
        assertTrue(GameNameFormatter.categoryPriority(GameCategory.DIGIMON) < GameNameFormatter.categoryPriority(GameCategory.VIRTUAL_PETS))
    }

    @Test
    fun mirrorHub_tracksWatchFaceSubscribersIndependently() {
        val hub = com.brickemupy.android.wearsync.PhoneWearMirrorHub
        hub.setWatchFaceSubscribed("wf-node-1", false)
        assertTrue(!hub.hasWatchFaceSubscribers())

        hub.setWatchFaceSubscribed("wf-node-1", true)
        assertTrue(hub.hasWatchFaceSubscribers())
        assertTrue(hub.hasAnyWearConsumers())

        hub.setWatchFaceSubscribed("wf-node-1", false)
        assertTrue(!hub.hasWatchFaceSubscribers())
    }

    @Test
    fun v3_titlesAndChronologicalOrderIncludeConnectionV3OnMeetsAndParadise() {
        assertEquals("Tamagotchi Connection V3", GameNameFormatter.formatTitle("Tamagotchi_v3_eu.brick"))
        assertEquals("Tamagotchi Connection V3 (US)", GameNameFormatter.formatTitle("Tamagotchi_v3_us.brick"))
        assertEquals("Tamagotchi ON / Meets", GameNameFormatter.formatTitle("TamagotchiON.brick"))
        assertEquals("Tamagotchi Paradise", GameNameFormatter.formatTitle("TamagotchiParadise.brick"))
        assertEquals(GameCategory.TAMAGOTCHI, GameNameFormatter.categorize("TamagotchiON.brick", false))
        assertEquals(GameCategory.TAMAGOTCHI, GameNameFormatter.categorize("TamagotchiParadise.brick", false))

        val onOrder = GameNameFormatter.releaseInfo("TamagotchiON.brick").first
        val paradiseOrder = GameNameFormatter.releaseInfo("TamagotchiParadise.brick").first
        val miniOrder = GameNameFormatter.releaseInfo("TamagotchiMini2017.brick").first
        assertTrue(miniOrder < onOrder && onOrder < paradiseOrder)
    }

    @Test
    fun v3_kotlinClassicCoreFactoryRunsBundledE23EndToEnd() {
        val factory = com.brickemupy.android.cores.classic.KotlinClassicCoreFactory
        assertTrue(factory.isSupportedCore("E0C6200"))
        assertTrue(factory.isSupportedCore("SPLB32"))
        assertTrue(factory.isSupportedCore("HT943"))
        assertTrue(factory.isSupportedCore("HT4BIT"))
        assertTrue(factory.isSupportedCore("HTG12N0"))

        val repoAssets = java.io.File("../assets").takeIf { it.isDirectory }
            ?: java.io.File("../../assets")
        val brickFile = java.io.File(repoAssets, "E23PlusMarkII96in1.brick")
        val romFile = java.io.File(repoAssets, "E23PlusMarkII96in1.bin")
        val sromFile = java.io.File(repoAssets, "E23PlusMarkII96in1.srom")
        assertTrue("Bundled E23 brick file missing", brickFile.isFile)
        assertTrue("Bundled E23 rom missing", romFile.isFile)

        val root = org.json.JSONObject(brickFile.readText())
        val mask = root.getJSONObject("mask_options")
        mask.put("rom_path", romFile.absolutePath)
        mask.put("sound_rom_path", sromFile.absolutePath)

        val core = factory.create(root.toString())
        assertTrue("KotlinClassicCoreFactory should instantiate HT943 for E23", core != null)
        core!!.stepCycles(core.clockHz / 10L)
        val vram = core.getVram()
        assertTrue("E23 VRAM should be non-empty", vram.isNotEmpty())

        val snap = core.exportStateBytes()
        assertTrue("E23 snapshot should be non-empty", snap.isNotEmpty())
        assertTrue("E23 snapshot import should succeed", core.importStateBytes(snap))
    }

    @Test
    fun v3_e23SvgOverhaulAnd76CustomShellsManifestIntegrity() {
        val repoAssets = java.io.File("../assets").takeIf { it.isDirectory }
            ?: java.io.File("../../assets")

        val e23Brick = org.json.JSONObject(java.io.File(repoAssets, "E23PlusMarkII96in1.brick").readText())
        assertEquals(0, e23Brick.getJSONObject("display").getInt("shadow"))

        val e23Svg = java.io.File(repoAssets, "E23PlusMarkII96in1.svg").readText()
        assertTrue("E23 SVG must define id=\"reflector\"", e23Svg.contains("id=\"reflector\""))
        assertTrue("E23 SVG must have compact 694px height", e23Svg.contains("viewBox=\"0 0 365 694\""))

        val manifestFile = java.io.File(repoAssets, "shells/shells_manifest.json")
        assertTrue("shells_manifest.json missing", manifestFile.isFile)
        val manifest = org.json.JSONObject(manifestFile.readText())
        val uniquePaths = mutableSetOf<String>()
        val keys = manifest.keys()
        while (keys.hasNext()) {
            val arr = manifest.getJSONArray(keys.next())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val ap = obj.getString("assetPath")
                val f = java.io.File(repoAssets, ap)
                assertTrue("Shell SVG missing: $ap", f.isFile && f.length() > 100L)
                uniquePaths.add(ap)
            }
        }
        assertEquals("Expected all 76 unique custom shells registered", 76, uniquePaths.size)
    }

    @Test
    fun v3_s1c33DeviceProfilesCoverAll8ColorTamagotchis() {
        val keys = listOf("plus-color", "plus-color-hexa", "id", "id-melody", "idl", "ps", "4u-plain", "4u")
        for (k in keys) {
            val profile = com.brickemupy.android.cores.s1c33.S1C33Devices.find(k)
            assertTrue("Missing S1C33 device profile for $k", profile != null)
        }
    }

    @Test
    fun v31_sonixKeyFinderRecoversKnownDeviceKeyAndDecrypts() {
        // Construct a synthetic encrypted Sonix V3 Paradise flash dump with known key 0x00001234
        val secretKey = 0x00001234
        val image = ByteArray(0x2000)
        fun putLe32(buf: ByteArray, off: Int, v: Int) {
            buf[off] = (v and 0xFF).toByte()
            buf[off + 1] = ((v ushr 8) and 0xFF).toByte()
            buf[off + 2] = ((v ushr 16) and 0xFF).toByte()
            buf[off + 3] = ((v ushr 24) and 0xFF).toByte()
        }
        // Sonix SNC7320 V3 load table at offset 0x0000
        val magic = "SNC7320".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, image, 0, magic.size)
        putLe32(image, 0x08, 1) // load_cfg bit 0 = encrypted
        putLe32(image, 0x1F8, 0x5A5A_0033) // VERSION_V3 (CBC)
        // AES key (32 bytes at 0x28..0x48)
        for (i in 0 until 32) image[0x28 + i] = ((i * 7 + 3) and 0xFF).toByte()
        // sramCode region at flash offset 0x1000 (XIP_UNCACHED 0x6000_1000), length 0x200
        putLe32(image, 0x90, 0x6000_1000)
        putLe32(image, 0x94, 0x200)

        // Plaintext Cortex-M3 vector table at offset 0x1000: SP = 0x20008000, Reset/NMI/HardFault odd Thumb
        val plain = ByteArray(16)
        putLe32(plain, 0, 0x20008000)
        putLe32(plain, 4, 0x00000101)
        putLe32(plain, 8, 0x00000105)
        putLe32(plain, 12, 0x00000109)
        assertTrue(com.brickemupy.android.cores.capybara.SonixKeyFinder.isPlausibleVectorBlock(plain, 0))

        // Encrypt plain using Sonix V3 CBC inverse: ct = AES_ENC(keyRev, rev(plain) XOR iv(secretKey)); flash = rev(ct)
        val keyRev = image.copyOfRange(0x28, 0x48).also { it.reverse() }
        val iv = keyRev.copyOfRange(0x10, 0x20)
        val dkBytes = byteArrayOf(
            ((secretKey ushr 24) and 0xFF).toByte(),
            ((secretKey ushr 16) and 0xFF).toByte(),
            ((secretKey ushr 8) and 0xFF).toByte(),
            (secretKey and 0xFF).toByte()
        )
        for (i in 0 until 16) {
            iv[i] = ((iv[i].toInt() and 0xFF) xor (dkBytes[i and 3].toInt() and 0xFF)).toByte()
        }
        val ivBlock = com.brickemupy.android.cores.capybara.CapybaraAes(keyRev.copyOfRange(0, 16)).encryptBlock(iv)
        val xored = plain.copyOf().also { it.reverse() }
        for (i in 0 until 16) {
            xored[i] = ((xored[i].toInt() and 0xFF) xor (ivBlock[i].toInt() and 0xFF)).toByte()
        }
        val ct = com.brickemupy.android.cores.capybara.CapybaraAes(keyRev).encryptBlock(xored)
        ct.reverse()
        System.arraycopy(ct, 0, image, 0x1000, 16)

        val recovered = com.brickemupy.android.cores.capybara.SonixKeyFinder.search(
            buf = image,
            threads = 2,
            startKey = 0L,
            endKeyExclusive = 0x4000L
        )
        assertEquals("SonixKeyFinder must recover exact 32-bit device key", secretKey, recovered)
    }

    @Test
    fun v31_s1c33VdpExtractsTamagoFromPngTrailerAndCombinesMultiPart() {
        val dev = com.brickemupy.android.cores.s1c33.S1C33Devices.find("ps")!!
        val state = com.brickemupy.android.cores.s1c33.S1C33State(dev).apply {
            rom.fill(0xFF.toByte())
        }
        // Minimal PNG header + IEND chunk
        val pngHeaderAndIend = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte()
        )
        // Plain PNG with no TAMAGO or SPI trailer must be rejected
        assertTrue(!state.vdp.attach(state, pngHeaderAndIend))
        assertTrue(!state.vdp.attached)
        assertTrue(!state.vdp.spiMode)

        // Build two authentic .png VDP parts with TAMAGO records appended after IEND
        fun makeTamagoRecord(catByte: Int, fill: Byte): ByteArray {
            val len = 0x80
            val out = ByteArray(len)
            val magic = "TAMAGO".toByteArray(Charsets.US_ASCII)
            System.arraycopy(magic, 0, out, 0, magic.size)
            // declared length at offset 0x48..0x4B (big-endian)
            out[0x48] = ((len ushr 24) and 0xFF).toByte()
            out[0x49] = ((len ushr 16) and 0xFF).toByte()
            out[0x4A] = ((len ushr 8) and 0xFF).toByte()
            out[0x4B] = (len and 0xFF).toByte()
            // Tamagotchi P's type (0x81) & category byte at dev.dlcCatOff
            out[0x4E] = 0x81.toByte()
            out[dev.dlcCatOff] = catByte.toByte()
            for (i in 0x54 until len - 2) out[i] = fill
            // 16-bit big-endian sum MAC in final 2 bytes
            var sum = 0
            for (i in 0 until len - 2) sum += out[i].toInt() and 0xFF
            out[len - 2] = ((sum ushr 8) and 0xFF).toByte()
            out[len - 1] = (sum and 0xFF).toByte()
            return out
        }

        val part1 = pngHeaderAndIend + makeTamagoRecord(0x02, 0x11)
        val part2 = pngHeaderAndIend + makeTamagoRecord(0x0D, 0x22)
        assertTrue(state.vdp.attach(state, part1))
        assertTrue(state.vdp.attached)
        assertTrue(!state.vdp.spiMode)
        assertTrue(state.vdp.attach(state, part2))
        assertTrue(state.vdp.attached)

        // Ejecting clears all parts and restores NOR flash cleanly
        state.vdp.attach(state, null)
        assertTrue(!state.vdp.attached)

        // PNG with >= 4 KiB raw SPI flash payload after IEND mounts cleanly in spiMode
        val spiPng = pngHeaderAndIend + ByteArray(8192) { 0x5A }
        assertTrue(state.vdp.attach(state, spiPng))
        assertTrue(state.vdp.attached)
        assertTrue(state.vdp.spiMode)
    }

    @Test
    fun v31_supportsLinkingMatchesOnlyLinkCapableDevices() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        fun makeEntry(core: String, periphsJson: String? = null): com.brickemupy.android.model.BrickGameEntry {
            val raw = periphsJson?.let { json.parseToJsonElement(it) as kotlinx.serialization.json.JsonObject }
            return com.brickemupy.android.model.BrickGameEntry(
                id = "test",
                fileName = "test.brick",
                displayName = "Test",
                core = core,
                clockHz = 32768L,
                category = GameCategory.TAMAGOTCHI,
                credits = "",
                facePathRaw = "",
                romPathRaw = null,
                soundRomPathRaw = null,
                hasBundledRom = true,
                hasExternalRom = false,
                isImported = false,
                rawConfigJson = raw
            )
        }
        // Non-linking devices (P1, P2, Angel, Morino, Umino, ON/Meets, Brick Games) must hide Link icon
        assertTrue(!makeEntry("E0C6200", """{"peripherals":{"direct_input":{}}}""").supportsLinking)
        assertTrue(!makeEntry("HT943").supportsLinking)
        assertTrue(!makeEntry("GPL191X").supportsLinking)
        assertTrue(!makeEntry("GPBT03").supportsLinking)

        // Link-capable devices (Connection V3 / Uratama, Color S1C33, Paradise, Digimon CON_DGM)
        assertTrue(makeEntry("SPLB32").supportsLinking)
        assertTrue(makeEntry("S1C33").supportsLinking)
        assertTrue(makeEntry("SONIX_CM3").supportsLinking)
        assertTrue(makeEntry("E0C6200", """{"peripherals":{"CON_DGM":{}}}""").supportsLinking)
    }
}

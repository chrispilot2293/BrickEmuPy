package com.brickemupy.wear

import android.content.Context
import com.brickemupy.android.model.LcdStyleConfig
import com.brickemupy.android.renderer.BrickSvgScene
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class WearGameItem(
    val id: String,
    val displayName: String,
    val core: String,
    val dir: File,
    val isSyncedFromPhone: Boolean
) {
    val isColorTama: Boolean
        get() = core.equals("S1C33", ignoreCase = true) ||
            core.equals("GPBT03", ignoreCase = true) ||
            core.equals("SONIX_CM3", ignoreCase = true)
}

data class WearPreparedGame(
    val item: WearGameItem,
    val resolvedConfigJson: String,
    val buttonIds: List<String>,
    val svgScene: BrickSvgScene,
    val initialStateBytes: ByteArray?,
    val colorDeviceKey: String? = null,
    val resolvedRomPath: String? = null,
    val colorSavePath: String? = null,
    val hasLocalRom: Boolean = false
)

data class WearRemoteGameEntry(
    val id: String,
    val displayName: String,
    val core: String
) {
    val isColorTama: Boolean
        get() = core.equals("S1C33", ignoreCase = true) ||
            core.equals("GPBT03", ignoreCase = true) ||
            core.equals("SONIX_CM3", ignoreCase = true)
}

/**
 * Lock-free in-memory cache of the newest live VRAM frame per handheld so BrickLcdComplicationService
 * ALWAYS renders the freshest frame immediately without waiting on flash I/O or losing throttled frames.
 */
object WearLiveVramCache {
    private val map = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    private val frameSeq = java.util.concurrent.atomic.AtomicLong(0L)

    fun put(gameId: String, vram: ByteArray): Long {
        map[gameId] = vram.copyOf()
        return frameSeq.incrementAndGet()
    }

    fun get(gameId: String): ByteArray? = map[gameId]?.copyOf()

    fun nextFrameSeq(): Long = frameSeq.incrementAndGet()
}

object WearLiveColorCache {
    private val map = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()

    fun put(gameId: String, encodedFrame: ByteArray) {
        map[gameId] = encodedFrame.copyOf()
        WearLiveVramCache.nextFrameSeq()
    }

    fun get(gameId: String): ByteArray? = map[gameId]

    fun clear(gameId: String? = null) {
        if (gameId == null) map.clear() else map.remove(gameId)
    }
}

object WearSyncBus {
    private val _bundleReceived = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val bundleReceived: SharedFlow<String> = _bundleReceived.asSharedFlow()

    private val _liveVramReceived = MutableSharedFlow<ByteArray>(extraBufferCapacity = 8)
    val liveVramReceived: SharedFlow<ByteArray> = _liveVramReceived.asSharedFlow()

    private val _liveColorReceived = MutableSharedFlow<ByteArray>(extraBufferCapacity = 4)
    val liveColorReceived: SharedFlow<ByteArray> = _liveColorReceived.asSharedFlow()

    private val _catalogUpdated = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
    val catalogUpdated: SharedFlow<Unit> = _catalogUpdated.asSharedFlow()

    fun notifyBundleReceived(gameId: String) {
        _bundleReceived.tryEmit(gameId)
    }

    fun notifyLiveVram(vram: ByteArray) {
        _liveVramReceived.tryEmit(vram)
    }

    fun notifyLiveColor(encodedFrame: ByteArray) {
        _liveColorReceived.tryEmit(encodedFrame)
    }

    fun notifyCatalogUpdated() {
        _catalogUpdated.tryEmit(Unit)
    }
}

class WearSyncedStore(private val context: Context) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val prefs = context.getSharedPreferences("wear_brickemupy_prefs", Context.MODE_PRIVATE)
    private val syncedRoot: File get() = File(context.filesDir, "synced_games").apply { mkdirs() }
    private val starterRoot: File get() = File(context.filesDir, "starter_games").apply { mkdirs() }

    private fun safeId(id: String): String = id.replace(Regex("[^A-Za-z0-9_-]"), "_")

    var swipeControlsEnabled: Boolean
        get() = prefs.getBoolean("swipe_controls_enabled", true)
        set(value) = prefs.edit().putBoolean("swipe_controls_enabled", value).apply()

    var attentionAlertsEnabled: Boolean
        get() = prefs.getBoolean("attention_alerts_enabled", true)
        set(value) = prefs.edit().putBoolean("attention_alerts_enabled", value).apply()

    /**
     * Manual transport selection for Live Phone Mirror mode:
     *  - "auto"        : Smart 3-tier fallback (Bluetooth -> Direct Wi-Fi TCP -> Cloud Wi-Fi/Mobile Data)
     *  - "bluetooth"   : Bluetooth nearby Wearable link only
     *  - "wifi_mobile" : Direct Wi-Fi TCP / Hotspot or Cloud Wi-Fi & Mobile Data (skips Bluetooth)
     */
    var mirrorTransportMode: String
        get() = prefs.getString("mirror_transport_mode", "auto") ?: "auto"
        set(value) = prefs.edit().putString("mirror_transport_mode", value).apply()

    fun mirrorTransportDisplayName(mode: String = mirrorTransportMode): String = when (mode) {
        "bluetooth" -> "Bluetooth"
        "wifi_mobile" -> "Wi-Fi / Mobile Data"
        else -> "Auto (BT → Wi-Fi)"
    }

    fun cycleMirrorTransportMode(): String {
        val order = listOf("auto", "bluetooth", "wifi_mobile")
        val next = order[(order.indexOf(mirrorTransportMode) + 1) % order.size]
        mirrorTransportMode = next
        return next
    }

    var watchFaceFullScreenLcd: Boolean
        get() = prefs.getBoolean("wf_full_screen_lcd", true)
        set(value) = prefs.edit().putBoolean("wf_full_screen_lcd", value).apply()

    /**
     * Curves top & bottom virtual-pet status icons around the circular watch display edges
     * so icons never get clipped when the display fills the round screen.
     */
    var watchFaceArcIcons: Boolean
        get() = prefs.getBoolean("wf_arc_icons", true)
        set(value) = prefs.edit().putBoolean("wf_arc_icons", value).apply()

    /**
     * Fills the entire circular watch face background with the LCD reflector in interactive mode.
     */
    var watchFaceFillCircle: Boolean
        get() = prefs.getBoolean("wf_fill_circle", true)
        set(value) = prefs.edit().putBoolean("wf_fill_circle", value).apply()

    /**
     * Keeps inverted AMOLED Always-On Display refreshing live in real time (~3 FPS) while dimmed.
     */
    var liveAodRefresh: Boolean
        get() = prefs.getBoolean("live_aod_refresh", true)
        set(value) = prefs.edit().putBoolean("live_aod_refresh", value).apply()

    /**
     * Shell Tap / Predator-Fend sensor trigger mode for Tamagotchi Angel, Umino, Morino, Genjintch:
     *  - "both"      : Finger+Thumb Double-Pinch / Shell Knock Gesture + Fast Center Display Taps
     *  - "pinch"     : Finger+Thumb Double-Pinch / Shell Knock Gesture only
     *  - "rapid_tap" : Fast Repetitive Center Display Taps only
     *  - "audio"     : Watch Microphone Acoustic Tap / Clap Detection
     *  - "off"       : Disabled
     */
    var shellTapSensorMode: String
        get() = prefs.getString("shell_tap_sensor_mode", "both") ?: "both"
        set(value) = prefs.edit().putString("shell_tap_sensor_mode", value).apply()

    fun shellTapModeDisplayName(mode: String = shellTapSensorMode): String = when (mode) {
        "both" -> "Pinch + Fast Tap"
        "pinch" -> "Pinch Gesture"
        "rapid_tap" -> "Fast Center Tap"
        "audio" -> "Mic Audio Tap"
        "off" -> "Off"
        else -> "Pinch + Fast Tap"
    }

    fun cycleShellTapMode(): String {
        val order = listOf("both", "pinch", "rapid_tap", "audio", "off")
        val next = order[(order.indexOf(shellTapSensorMode) + 1) % order.size]
        shellTapSensorMode = next
        return next
    }

    /**
     * Inverted AMOLED Always-On Display active pixel color mode:
     * "white" | "selected" | "cyan" | "mint" | "amber" | "pink"
     */
    var watchFaceAodColorId: String
        get() = prefs.getString("wf_aod_color_id", "white") ?: "white"
        set(value) = prefs.edit().putString("wf_aod_color_id", value).apply()

    fun resolveWatchFaceAodPixelColor(): Int {
        return when (watchFaceAodColorId) {
            "white" -> 0xFFFFFFFF.toInt()
            "cyan" -> 0xFF7CF7FF.toInt()
            "mint" -> 0xFF8FF7B8.toInt()
            "amber" -> 0xFFFFD166.toInt()
            "pink" -> 0xFFFF85D8.toInt()
            "selected" -> {
                // Brighten selected LCD color if it's a dark classic LCD ink so it glows cleanly on AMOLED black
                val base = lcdStyle.activePixelColor.toInt()
                val r = (base shr 16) and 0xFF
                val g = (base shr 8) and 0xFF
                val b = base and 0xFF
                val luma = (r * 299 + g * 587 + b * 114) / 1000
                if (luma < 90) {
                    // Invert dark ink color to bright complementary highlight or crisp white
                    val ir = (255 - r).coerceIn(180, 255)
                    val ig = (255 - g).coerceIn(180, 255)
                    val ib = (255 - b).coerceIn(180, 255)
                    (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
                } else {
                    (0xFF shl 24) or (base and 0x00FFFFFF)
                }
            }
            else -> 0xFFFFFFFF.toInt()
        }
    }

    fun aodColorDisplayName(id: String = watchFaceAodColorId): String = when (id) {
        "white" -> "Pure White"
        "selected" -> "Selected LCD Color"
        "cyan" -> "Indiglo Cyan"
        "mint" -> "Mint Phosphor"
        "amber" -> "Warm Amber"
        "pink" -> "Retro Pink"
        else -> "Pure White"
    }

    fun cycleWatchFaceAodColor(): String {
        val order = listOf("white", "selected", "cyan", "mint", "amber", "pink")
        val next = order[(order.indexOf(watchFaceAodColorId) + 1) % order.size]
        watchFaceAodColorId = next
        return next
    }

    fun saveLastVram(gameId: String, vram: ByteArray) {
        WearLiveVramCache.put(gameId, vram)
        runCatching {
            val dir = File(context.filesDir, "vram_cache").apply { mkdirs() }
            File(dir, "${safeId(gameId)}.vram").writeBytes(vram)
        }
    }

    fun loadLastVram(gameId: String): ByteArray? {
        WearLiveVramCache.get(gameId)?.let { return it }
        return runCatching {
            val f = File(File(context.filesDir, "vram_cache"), "${safeId(gameId)}.vram")
            if (f.exists()) f.readBytes().also { WearLiveVramCache.put(gameId, it) } else null
        }.getOrNull()
    }

    fun saveRemoteCatalog(payloadUtf8: String) {
        prefs.edit().putString("phone_playable_catalog", payloadUtf8).apply()
    }

    fun loadRemoteCatalog(): List<WearRemoteGameEntry> {
        val raw = prefs.getString("phone_playable_catalog", null) ?: return emptyList()
        return raw.lineSequence()
            .mapNotNull { line ->
                val parts = line.split('|')
                if (parts.size >= 3 && parts[0].isNotBlank()) {
                    WearRemoteGameEntry(id = parts[0], displayName = parts[1], core = parts[2])
                } else null
            }
            .toList()
    }

    var fullScreenLcdMode: Boolean
        get() = prefs.getBoolean("full_screen_lcd", true) // Default full-width LCD on watches!
        set(value) = prefs.edit().putBoolean("full_screen_lcd", value).apply()

    var liveMirrorMode: Boolean
        get() = prefs.getBoolean("live_mirror_mode", true) // Default real-time Phone Mirror when phone is connected!
        set(value) = prefs.edit().putBoolean("live_mirror_mode", value).apply()

    var audioMuted: Boolean
        get() = prefs.getBoolean("audio_muted", false)
        set(value) = prefs.edit().putBoolean("audio_muted", value).apply()

    var keepColorDisplayAwake: Boolean
        get() = prefs.getBoolean("keep_color_display_awake", false)
        set(value) = prefs.edit().putBoolean("keep_color_display_awake", value).apply()

    var activeGameId: String?
        get() = prefs.getString("active_game_id", null)
        set(value) = prefs.edit().putString("active_game_id", value).apply()

    var lastPhoneNetworkHost: String?
        get() = prefs.getString("last_phone_network_host", null)
        set(value) = prefs.edit().putString("last_phone_network_host", value).apply()

    var lcdStyle: LcdStyleConfig
        get() = prefs.getString("lcd_style", null)?.let {
            runCatching { json.decodeFromString<LcdStyleConfig>(it) }.getOrNull()
        } ?: LcdStyleConfig()
        set(value) = prefs.edit().putString("lcd_style", json.encodeToString(LcdStyleConfig.serializer(), value)).apply()

    /**
     * Extracts starter bundled games once so the watch works standalone immediately.
     */
    suspend fun ensureStarterGames() = withContext(Dispatchers.IO) {
        val starters = listOf(
            Triple("5309350f-016e-420a-b04d-38dca5d5a303", "E23 Plus Mark II 96-in-1", "E23PlusMarkII96in1"),
            Triple("baad6a16-cf0a-4605-a524-90d44abea6e7", "Keychain 55-in-1", "Keychain55in1")
        )
        for ((id, title, base) in starters) {
            val dir = File(starterRoot, safeId(id))
            val brickFile = File(dir, "game.brick")
            if (brickFile.exists()) continue
            dir.mkdirs()
            runCatching {
                context.assets.open("starter_bricks/$base.brick").use { it.copyTo(brickFile.outputStream()) }
                context.assets.open("starter_bricks/$base.svg").use { it.copyTo(File(dir, "faceplate.svg").outputStream()) }
                context.assets.open("starter_bricks/$base.bin").use { it.copyTo(File(dir, "rom.bin").outputStream()) }
                context.assets.open("starter_bricks/$base.srom").use { it.copyTo(File(dir, "sound.srom").outputStream()) }
                val manifest = buildJsonObject {
                    put("id", JsonPrimitive(id))
                    put("displayName", JsonPrimitive(title))
                    put("core", JsonPrimitive("HT943"))
                }.toString()
                File(dir, "manifest.json").writeText(manifest)
            }
        }
    }

    /**
     * Unpacks a sync ZIP received from the paired phone over Wearable ChannelClient.
     * In Standalone mode, state syncing is disabled so existing local state.bin / eeprom.bin / tama.sav files
     * are preserved intact and the active standalone handheld is not hijacked.
     */
    fun unpackSyncedBundle(zipBytes: ByteArray): String? {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            var ze = zis.nextEntry
            while (ze != null) {
                if (!ze.isDirectory) {
                    entries[ze.name] = zis.readBytes()
                }
                zis.closeEntry()
                ze = zis.nextEntry
            }
        }
        val manifestBytes = entries["manifest.json"] ?: return null
        val manifestObj = json.parseToJsonElement(manifestBytes.toString(Charsets.UTF_8)).jsonObject
        val id = manifestObj["id"]?.jsonPrimitive?.content ?: return null

        val isStandalone = !liveMirrorMode
        val dir = File(syncedRoot, safeId(id)).apply { mkdirs() }
        val existingState = File(dir, "state.bin").exists()
        val existingEeprom = File(dir, "eeprom.bin").exists()
        val existingSav = File(dir, "tama.sav").exists()
        for ((name, data) in entries) {
            if (name.contains("..") || name.contains('/')) continue
            if (isStandalone && name == "state.bin" && existingState) continue
            if (isStandalone && name == "eeprom.bin" && existingEeprom) continue
            if (isStandalone && name == "tama.sav" && existingSav) continue
            File(dir, name).writeBytes(data)
        }

        manifestObj["lcdStyleJson"]?.jsonPrimitive?.content?.let { styleJson ->
            runCatching { json.decodeFromString<LcdStyleConfig>(styleJson) }.getOrNull()?.let {
                lcdStyle = it
            }
        }
        manifestObj["fullScreenLcd"]?.jsonPrimitive?.booleanOrNull?.let { fs ->
            // Respect user's phone setting if explicitly synced, while preserving watch usability
            if (fs) fullScreenLcdMode = true
        }
        manifestObj["keepColorDisplayAwake"]?.jsonPrimitive?.booleanOrNull?.let { stay ->
            keepColorDisplayAwake = stay
        }
        manifestObj["phoneNetworkHost"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { host ->
            lastPhoneNetworkHost = host
        }
        if (liveMirrorMode || activeGameId == null) {
            activeGameId = id
        }
        return id
    }

    suspend fun listGames(): List<WearGameItem> = withContext(Dispatchers.IO) {
        ensureStarterGames()
        val items = mutableListOf<WearGameItem>()
        val seen = mutableSetOf<String>()

        fun scanDir(root: File, synced: Boolean) {
            root.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
                val manifestFile = File(dir, "manifest.json")
                if (!manifestFile.exists() || !File(dir, "game.brick").exists()) return@forEach
                runCatching {
                    val obj = json.parseToJsonElement(manifestFile.readText()).jsonObject
                    val id = obj["id"]?.jsonPrimitive?.content ?: dir.name
                    val name = obj["displayName"]?.jsonPrimitive?.content ?: id
                    val core = obj["core"]?.jsonPrimitive?.content ?: ""
                    if (seen.add(id)) {
                        items.add(WearGameItem(id, name, core, dir, synced))
                    }
                }
            }
        }

        scanDir(syncedRoot, synced = true)
        scanDir(starterRoot, synced = false)
        items.sortedWith(
            compareByDescending<WearGameItem> { it.id == activeGameId }
                .thenByDescending { it.isSyncedFromPhone }
                .thenBy { it.displayName.lowercase() }
        )
    }

    suspend fun prepareGame(item: WearGameItem): WearPreparedGame = withContext(Dispatchers.Default) {
        val rawText = withContext(Dispatchers.IO) { File(item.dir, "game.brick").readText() }
        val svgText = withContext(Dispatchers.IO) { File(item.dir, "faceplate.svg").readText() }
        val manifestObj = withContext(Dispatchers.IO) {
            val mf = File(item.dir, "manifest.json")
            if (mf.exists()) runCatching { json.parseToJsonElement(mf.readText()).jsonObject }.getOrNull() else null
        }
        val rawObj = json.parseToJsonElement(rawText).jsonObject

        val romFile = File(item.dir, "rom.bin")
        val sromFile = File(item.dir, "sound.srom")
        val eepromFile = File(item.dir, "eeprom.bin")
        val stateFile = File(item.dir, "state.bin")
        val colorSaveFile = File(item.dir, "tama.sav")

        val buttonIds = rawObj["buttons"]?.jsonObject?.keys?.toList() ?: emptyList()
        val svgOutputs = rawObj["peripherals"]?.jsonObject?.get("svg_output")?.jsonObject?.keys?.toSet() ?: emptySet()
        val colorDeviceKey = manifestObj?.get("colorDeviceKey")?.jsonPrimitive?.content
            ?: rawObj["mask_options"]?.jsonObject?.get("tamaemu_device")?.jsonPrimitive?.content
            ?: when {
                item.core.equals("GPBT03", ignoreCase = true) -> "on_meets"
                item.core.equals("SONIX_CM3", ignoreCase = true) -> "paradise"
                item.core.equals("S1C33", ignoreCase = true) -> "idl"
                else -> null
            }

        val rewritten = buildJsonObject {
            for ((k, v) in rawObj) {
                when (k) {
                    "mask_options" -> {
                        val mo = v.jsonObject
                        put("mask_options", buildJsonObject {
                            for ((mk, mv) in mo) {
                                when {
                                    mk == "rom_path" && romFile.exists() ->
                                        put(mk, JsonPrimitive(romFile.absolutePath))
                                    mk == "sound_rom_path" && sromFile.exists() ->
                                        put(mk, JsonPrimitive(sromFile.absolutePath))
                                    else -> put(mk, mv)
                                }
                            }
                        })
                    }
                    "peripherals" -> {
                        val periphs = v.jsonObject
                        put("peripherals", buildJsonObject {
                            for ((pk, pv) in periphs) {
                                if (pk == "HT24LCXX") {
                                    put(pk, buildJsonObject {
                                        for ((ek, ev) in pv.jsonObject) {
                                            if (ek == "path") put(ek, JsonPrimitive(eepromFile.absolutePath))
                                            else put(ek, ev)
                                        }
                                    })
                                } else {
                                    put(pk, pv)
                                }
                            }
                        })
                    }
                    "disasm_roots" -> {}
                    else -> put(k, v)
                }
            }
        }

        val scene = BrickSvgScene.parse(svgText, buttonIds.toSet(), svgOutputs)
        val initialState = if (stateFile.exists() && stateFile.length() > 0L) {
            runCatching { stateFile.readBytes() }.getOrNull()
        } else {
            null
        }

        WearPreparedGame(
            item = item,
            resolvedConfigJson = rewritten.toString(),
            buttonIds = buttonIds,
            svgScene = scene,
            initialStateBytes = initialState,
            colorDeviceKey = colorDeviceKey,
            resolvedRomPath = romFile.takeIf { it.exists() && it.length() > 0L }?.absolutePath,
            colorSavePath = colorSaveFile.absolutePath,
            hasLocalRom = romFile.exists() && romFile.length() > 0L
        )
    }

    fun saveLocalState(item: WearGameItem, stateBytes: ByteArray) {
        runCatching { File(item.dir, "state.bin").writeBytes(stateBytes) }
    }

    /**
     * Packages updated watch state + EEPROM to stream back to the phone over /brickemupy/sync/state_back.
     */
    fun buildStateBackZip(item: WearGameItem, stateBytes: ByteArray?): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun add(name: String, data: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
            val meta = buildJsonObject {
                put("id", JsonPrimitive(item.id))
                put("syncedAtMs", JsonPrimitive(System.currentTimeMillis()))
            }.toString()
            add("meta.json", meta.toByteArray(Charsets.UTF_8))
            if (stateBytes != null && stateBytes.isNotEmpty()) {
                add("state.bin", stateBytes)
            }
            val ee = File(item.dir, "eeprom.bin")
            if (ee.exists() && ee.length() > 0L) {
                add("eeprom.bin", ee.readBytes())
            }
        }
        return baos.toByteArray()
    }
}

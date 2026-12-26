package com.brickemupy.android.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import com.brickemupy.android.model.BrickButtonDef
import com.brickemupy.android.model.BrickDisplayDefaults
import com.brickemupy.android.model.BrickGameEntry
import com.brickemupy.android.model.GameNameFormatter
import com.brickemupy.android.renderer.BrickSvgScene
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class DeviceShellOption(
    val id: String,
    val name: String,
    val spec: String, // "" = default shell, "asset:shells/...", or "file:/abs/path.svg"
    val isCustomImported: Boolean = false
)

data class PreparedGameSession(
    val entry: BrickGameEntry,
    val resolvedConfigJson: String,
    val svgScene: BrickSvgScene,
    val resolvedRomPath: String? = null,
    val colorDeviceKey: String? = null,
    val colorSavePath: String? = null
)

/**
 * Discovers bundled BrickEmuPy games, SAF system-folder games, and user-imported .brick / ROM files.
 * Handles case-insensitive asset resolution (e.g. Apollo2in1.bin -> apollo2in1.bin), EEPROM saves,
 * Color Tamagotchi NOR flash saves, custom device shell SVGs, P's VDP pierces, and Wear OS sync bundles.
 */
class GameRepository(private val context: Context) {

    companion object {
        private val COLOR_ROM_ALIASES: Map<String, List<String>> = mapOf(
            "plus-color" to listOf("tamagotchipluscolor.bin", "plus-color.bin", "plus_color.bin", "pluscolor.bin", "tmgc+c.bin", "tmgc_plus_color.bin"),
            "plus-color-hexa" to listOf("tamagotchipluscolorhexagontchi.bin", "plus-color-hexa.bin", "hexagontchi.bin", "hexa.bin"),
            "id" to listOf("tamagotchiid.bin", "id.bin", "tamagotchi_id.bin"),
            "id-melody" to listOf("tamagotchiidmelody.bin", "id-melody.bin", "id_melody.bin", "idmelody.bin", "lovelymelody.bin"),
            "idl" to listOf("tamagotchiidl.bin", "idl.bin", "id_l.bin", "tamagotchi_idl.bin", "tamagotchi_id_l.bin"),
            "ps" to listOf("tamagotchips.bin", "ps.bin", "tamagotchi_ps.bin", "p's.bin"),
            "4u-plain" to listOf("tamagotchi4u.bin", "4u-plain.bin", "4u.bin", "tamagotchi_4u.bin"),
            "4u" to listOf("tamagotchi4uplus.bin", "4uplus.bin", "4u+.bin", "4u_plus.bin", "tamagotchi_4u_plus.bin", "tamagotchi_4u+.bin"),
            "on_meets" to listOf("tamagotchion.bin", "tamagotchimeets.bin", "on_fairy.bin", "on_magic.bin", "on_wondergarden.bin", "meets_fairy.bin", "meets_magical.bin", "meets_pastel.bin", "meets_sanrio.bin", "meets_sweets.bin", "meets_fantasy.bin"),
            "paradise" to listOf("tamagotchiparadise.bin", "paradise.bin", "paradise_land.bin", "paradise_water.bin", "paradise_sky.bin", "tamagotchi_paradise.bin")
        )
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val bundledAssetsDir = "bricks"
    private val importedDir: File get() = File(context.filesDir, "imported_games").apply { mkdirs() }
    private val userRomsDir: File get() = File(context.filesDir, "user_roms").apply { mkdirs() }
    private val customShellsDir: File get() = File(context.filesDir, "custom_shells").apply { mkdirs() }
    private val vdpDir: File get() = File(context.filesDir, "vdp_roms").apply { mkdirs() }
    private val extractedRomsDir: File get() = File(context.cacheDir, "extracted_roms").apply { mkdirs() }
    private val savesDir: File get() = File(context.filesDir, "saves").apply { mkdirs() }
    private val tamaSavesDir: File get() = File(context.filesDir, "tamaemu_saves").apply { mkdirs() }
    private val statesDir: File get() = File(context.filesDir, "states").apply { mkdirs() }
    private val vramDir: File get() = File(context.filesDir, "vram_snapshots").apply { mkdirs() }

    private var cachedBundledFileMap: Map<String, String>? = null

    private fun getBundledAssetMap(): Map<String, String> {
        cachedBundledFileMap?.let { return it }
        val files = context.assets.list(bundledAssetsDir) ?: emptyArray()
        val map = LinkedHashMap<String, String>(files.size)
        for (f in files) {
            map[f.lowercase()] = f
        }
        cachedBundledFileMap = map
        return map
    }

    private fun findBundledAsset(rawPath: String?): String? {
        if (rawPath.isNullOrBlank()) return null
        val fileName = rawPath.substringAfterLast('/').substringAfterLast('\\')
        return getBundledAssetMap()[fileName.lowercase()]
    }

    private fun listSafFiles(treeUriString: String?): Map<String, DocumentFile> {
        if (treeUriString.isNullOrBlank()) return emptyMap()
        return runCatching {
            val treeUri = Uri.parse(treeUriString)
            val root = DocumentFile.fromTreeUri(context, treeUri) ?: return emptyMap()
            val map = LinkedHashMap<String, DocumentFile>()
            fun scan(dir: DocumentFile, depth: Int) {
                if (depth > 2) return
                for (child in dir.listFiles()) {
                    val name = child.name ?: continue
                    if (child.isDirectory) {
                        scan(child, depth + 1)
                    } else {
                        map[name.lowercase()] = child
                    }
                }
            }
            scan(root, 0)
            map
        }.getOrDefault(emptyMap())
    }

    suspend fun loadCatalog(prefs: AppPreferencesState): List<BrickGameEntry> = withContext(Dispatchers.IO) {
        val results = mutableListOf<BrickGameEntry>()
        val seenIds = mutableSetOf<String>()
        val bundledMap = getBundledAssetMap()
        val safMap = listSafFiles(prefs.systemFolderUri)

        // 1. User-imported .brick files stored locally
        importedDir.listFiles { f -> f.extension.equals("brick", ignoreCase = true) }
            ?.sortedBy { it.name.lowercase() }
            ?.forEach { file ->
                runCatching {
                    val text = file.readText()
                    parseBrickEntry(
                        jsonText = text,
                        fileName = file.name,
                        isImported = true,
                        sourceUri = file.absolutePath,
                        bundledMap = bundledMap,
                        safMap = safMap,
                        prefs = prefs
                    )
                }.getOrNull()?.let { entry ->
                    if (seenIds.add(entry.id)) results.add(entry)
                }
            }

        // 2. .brick files discovered inside user's linked SAF System Folder
        safMap.values
            .filter { (it.name ?: "").endsWith(".brick", ignoreCase = true) }
            .sortedBy { (it.name ?: "").lowercase() }
            .forEach { doc ->
                runCatching {
                    val text = context.contentResolver.openInputStream(doc.uri)?.bufferedReader()?.use { it.readText() }
                        ?: return@runCatching null
                    parseBrickEntry(
                        jsonText = text,
                        fileName = doc.name ?: "custom.brick",
                        isImported = true,
                        sourceUri = doc.uri.toString(),
                        bundledMap = bundledMap,
                        safMap = safMap,
                        prefs = prefs
                    )
                }.getOrNull()?.let { entry ->
                    if (seenIds.add(entry.id)) results.add(entry)
                }
            }

        // 3. All 74 bundled BrickEmuPy .brick configs
        bundledMap.values
            .filter { it.endsWith(".brick", ignoreCase = true) }
            .sortedBy { it.lowercase() }
            .forEach { assetName ->
                runCatching {
                    val text = context.assets.open("$bundledAssetsDir/$assetName")
                        .bufferedReader().use { it.readText() }
                    parseBrickEntry(
                        jsonText = text,
                        fileName = assetName,
                        isImported = false,
                        sourceUri = null,
                        bundledMap = bundledMap,
                        safMap = safMap,
                        prefs = prefs
                    )
                }.getOrNull()?.let { entry ->
                    if (seenIds.add(entry.id)) results.add(entry)
                }
            }

        results.sortedWith(
            compareBy<BrickGameEntry> { GameNameFormatter.categoryPriority(it.category) }
                .thenBy { it.releaseOrder }
                .thenByDescending {
                    if (it.category == com.brickemupy.android.model.GameCategory.TAMAGOTCHI ||
                        it.category == com.brickemupy.android.model.GameCategory.DIGIMON
                    ) true else it.isPlayable
                }
                .thenBy { it.displayName.lowercase() }
        )
    }

    private fun parseBrickEntry(
        jsonText: String,
        fileName: String,
        isImported: Boolean,
        sourceUri: String?,
        bundledMap: Map<String, String>,
        safMap: Map<String, DocumentFile>,
        prefs: AppPreferencesState
    ): BrickGameEntry {
        val root = json.parseToJsonElement(jsonText).jsonObject
        val id = root["id"]?.jsonPrimitive?.content ?: fileName.removeSuffix(".brick")
        val core = root["core"]?.jsonPrimitive?.content ?: "UNKNOWN"
        val clockHz = root["clock"]?.jsonPrimitive?.longOrNull ?: 512000L
        val facePath = root["face_path"]?.jsonPrimitive?.content ?: ""
        val credits = root["credits"]?.jsonPrimitive?.content ?: ""

        val maskOpts = root["mask_options"]?.jsonObject
        val romPathRaw = maskOpts?.get("rom_path")?.jsonPrimitive?.content
        val soundRomPathRaw = maskOpts?.get("sound_rom_path")?.jsonPrimitive?.content
        val colorDeviceKey = maskOpts?.get("tamaemu_device")?.jsonPrimitive?.content

        val romKey = romPathRaw?.substringAfterLast('/')?.substringAfterLast('\\')?.lowercase()
        val aliasKeys = colorDeviceKey?.let { COLOR_ROM_ALIASES[it] } ?: emptyList()
        val hasBundledRom = romKey != null && bundledMap.containsKey(romKey)

        val overridePath = prefs.romOverrides[id]
        val hasOverrideFile = !overridePath.isNullOrBlank() && File(overridePath).exists()
        val hasSafRom = (romKey != null && safMap.containsKey(romKey)) || aliasKeys.any { safMap.containsKey(it) }
        val hasImportedLocalRom = (romKey != null && File(importedDir, romKey).exists()) ||
            aliasKeys.any { File(importedDir, it).exists() }
        val hasExternalRom = hasOverrideFile || hasSafRom || hasImportedLocalRom

        val buttons = mutableListOf<BrickButtonDef>()
        root["buttons"]?.jsonObject?.forEach { (btnName, btnVal) ->
            val hotKeys = btnVal.jsonObject["hot_keys"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.intOrNull } ?: emptyList()
            buttons.add(BrickButtonDef(btnName, hotKeys))
        }

        val displayObj = root["display"]?.jsonObject
        val displayDefaults = BrickDisplayDefaults(
            motionBlur = displayObj?.get("motion_blur")?.jsonPrimitive?.floatOrNull ?: 0.6f,
            ghostSegments = displayObj?.get("ghost_segments")?.jsonPrimitive?.floatOrNull ?: 0.02f,
            shadow = displayObj?.get("shadow")?.jsonPrimitive?.floatOrNull ?: 5f
        )

        val svgOutputs = root["peripherals"]?.jsonObject
            ?.get("svg_output")?.jsonObject?.keys?.toList() ?: emptyList()

        val (releaseOrder, releaseYear) = GameNameFormatter.releaseInfo(fileName)

        return BrickGameEntry(
            id = id,
            fileName = fileName,
            displayName = GameNameFormatter.formatTitle(fileName),
            core = core,
            clockHz = clockHz,
            category = GameNameFormatter.categorize(fileName, isImported),
            credits = credits,
            facePathRaw = facePath,
            romPathRaw = romPathRaw,
            soundRomPathRaw = soundRomPathRaw,
            hasBundledRom = hasBundledRom,
            hasExternalRom = hasExternalRom,
            isImported = isImported,
            sourceUri = sourceUri,
            buttons = buttons,
            displayDefaults = displayDefaults,
            svgOutputElements = svgOutputs,
            rawConfigJson = root,
            releaseOrder = releaseOrder,
            releaseYear = releaseYear
        )
    }

    /**
     * Copies a user-selected file (via SAF OpenDocument) into app storage.
     */
    suspend fun importUserRomForGame(gameId: String, uri: Uri, isSoundRom: Boolean): String = withContext(Dispatchers.IO) {
        val ext = if (isSoundRom) "srom" else "bin"
        val safe = safeId(gameId)
        val dest = File(userRomsDir, "${safe}_${if (isSoundRom) "sound" else "main"}.$ext")
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { out -> input.copyTo(out) }
        } ?: throw IllegalStateException("Cannot read selected file from system storage")
        dest.absolutePath
    }

    suspend fun importVdpFileForGame(gameId: String, uri: Uri): String = withContext(Dispatchers.IO) {
        val rawName = queryDisplayName(uri) ?: "pierce.vdp"
        val cleanName = rawName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val dest = File(vdpDir, "${safeId(gameId)}_$cleanName")
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { out -> input.copyTo(out) }
        } ?: throw IllegalStateException("Cannot read selected VDP file from system storage")
        dest.absolutePath
    }

    suspend fun importCustomShellSvg(gameId: String, uri: Uri): DeviceShellOption = withContext(Dispatchers.IO) {
        val rawName = queryDisplayName(uri) ?: "custom_shell_${System.currentTimeMillis()}.svg"
        val base = rawName.removeSuffix(".svg").removeSuffix(".SVG").replace(Regex("[^A-Za-z0-9 _-]"), "").ifBlank { "Custom Shell" }
        val gameShellDir = File(customShellsDir, safeId(gameId)).apply { mkdirs() }
        val safeFileName = "${base.replace(' ', '_')}_${System.currentTimeMillis() % 10000}.svg"
        val dest = File(gameShellDir, safeFileName)
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { out -> input.copyTo(out) }
        } ?: throw IllegalStateException("Cannot read selected SVG shell")
        DeviceShellOption(
            id = safeFileName,
            name = base,
            spec = "file:${dest.absolutePath}",
            isCustomImported = true
        )
    }

    suspend fun listShellOptionsForGame(gameId: String): List<DeviceShellOption> = withContext(Dispatchers.IO) {
        val out = mutableListOf(
            DeviceShellOption(id = "default", name = "Default Shell", spec = "")
        )
        runCatching {
            val manifestText = context.assets.open("$bundledAssetsDir/shells/shells_manifest.json")
                .bufferedReader().use { it.readText() }
            val root = json.parseToJsonElement(manifestText).jsonObject
            root[gameId]?.jsonArray?.forEach { elem ->
                val obj = elem.jsonObject
                val sid = obj["id"]?.jsonPrimitive?.content ?: return@forEach
                val sname = obj["name"]?.jsonPrimitive?.content ?: sid
                val ap = obj["assetPath"]?.jsonPrimitive?.content ?: return@forEach
                out.add(DeviceShellOption(id = sid, name = sname, spec = "asset:$ap"))
            }
        }
        val gameShellDir = File(customShellsDir, safeId(gameId))
        gameShellDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".svg", ignoreCase = true) }
            ?.sortedBy { it.name.lowercase() }
            ?.forEach { f ->
                val label = f.nameWithoutExtension.replace('_', ' ')
                out.add(
                    DeviceShellOption(
                        id = f.name,
                        name = label,
                        spec = "file:${f.absolutePath}",
                        isCustomImported = true
                    )
                )
            }
        out
    }

    private fun readFaceplateSvg(
        entry: BrickGameEntry,
        prefs: AppPreferencesState,
        safMap: Map<String, DocumentFile>
    ): String? {
        val overrideSpec = prefs.deviceShellOverrides[entry.id]
        if (!overrideSpec.isNullOrBlank()) {
            when {
                overrideSpec.startsWith("asset:") -> {
                    val rel = overrideSpec.removePrefix("asset:")
                    runCatching {
                        context.assets.open("$bundledAssetsDir/$rel").bufferedReader().use { it.readText() }
                    }.getOrNull()?.let { return it }
                }
                overrideSpec.startsWith("file:") -> {
                    val f = File(overrideSpec.removePrefix("file:"))
                    if (f.exists()) {
                        runCatching { f.readText() }.getOrNull()?.let { return it }
                    }
                }
            }
        }
        return readTextResource(entry.facePathRaw, safMap)
    }

    /**
     * Re-parses ONLY the SVG shell scene (e.g. after switching device shell in Play tab)
     * without stopping or resetting the running emulator!
     */
    suspend fun reloadShellScene(
        entry: BrickGameEntry,
        prefs: AppPreferencesState
    ): BrickSvgScene? = withContext(Dispatchers.Default) {
        val safMap = withContext(Dispatchers.IO) { listSafFiles(prefs.systemFolderUri) }
        val svgText = withContext(Dispatchers.IO) { readFaceplateSvg(entry, prefs, safMap) } ?: return@withContext null
        BrickSvgScene.parse(
            rawSvgXml = svgText,
            buttonIds = entry.buttons.map { it.name }.toSet(),
            svgOutputIds = entry.svgOutputElements.toSet()
        )
    }

    /**
     * Imports a user-selected .brick, .svg, .bin, or .srom file from SAF into imported_games/.
     * Returns the parsed BrickGameEntry if it was a .brick file, or null if it was a supporting asset/ROM.
     */
    suspend fun importDocumentFile(uri: Uri, prefs: AppPreferencesState): BrickGameEntry? = withContext(Dispatchers.IO) {
        val name = queryDisplayName(uri) ?: "imported_${System.currentTimeMillis()}.brick"
        val dest = File(importedDir, name)
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { out -> input.copyTo(out) }
        } ?: throw IllegalStateException("Unable to open selected document")

        if (name.endsWith(".brick", ignoreCase = true)) {
            val bundledMap = getBundledAssetMap()
            val safMap = listSafFiles(prefs.systemFolderUri)
            parseBrickEntry(
                jsonText = dest.readText(),
                fileName = name,
                isImported = true,
                sourceUri = dest.absolutePath,
                bundledMap = bundledMap,
                safMap = safMap,
                prefs = prefs
            )
        } else {
            null
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    /**
     * Resolves all ROMs, EEPROM save paths, and parses the SVG faceplate into a ready-to-run session.
     */
    suspend fun prepareSession(
        entry: BrickGameEntry,
        prefs: AppPreferencesState
    ): PreparedGameSession = withContext(Dispatchers.Default) {
        val rawObj = entry.rawConfigJson
            ?: throw IllegalStateException("Game configuration is missing")
        val safMap = withContext(Dispatchers.IO) { listSafFiles(prefs.systemFolderUri) }

        // 1. Resolve SVG faceplate text (honoring per-device shell selection!)
        val svgText = withContext(Dispatchers.IO) {
            readFaceplateSvg(entry, prefs, safMap)
        } ?: throw IllegalStateException("Faceplate SVG not found: ${entry.facePathRaw}")

        val colorDeviceKey = rawObj["mask_options"]?.jsonObject
            ?.get("tamaemu_device")?.jsonPrimitive?.content
        val aliasKeys = colorDeviceKey?.let { COLOR_ROM_ALIASES[it] } ?: emptyList()

        // 2. Resolve main ROM & optional sound ROM into real filesystem paths for Python / native C cores
        val resolvedRomPath = entry.romPathRaw?.let { rawRom ->
            withContext(Dispatchers.IO) {
                resolveBinaryToFilePath(
                    rawPath = rawRom,
                    overridePath = prefs.romOverrides[entry.id],
                    safMap = safMap,
                    aliasNames = aliasKeys
                )
            } ?: throw MissingRomException(
                gameEntry = entry,
                missingFileName = rawRom.substringAfterLast('/').substringAfterLast('\\')
            )
        }

        val resolvedSoundRomPath = entry.soundRomPathRaw?.let { rawSrom ->
            withContext(Dispatchers.IO) {
                resolveBinaryToFilePath(
                    rawPath = rawSrom,
                    overridePath = prefs.soundRomOverrides[entry.id],
                    safMap = safMap
                )
            }
        }

        // 3. Rewrite mask_options & peripherals (EEPROM path) cleanly in config JSON
        val rewrittenObj = buildJsonObject {
            for ((k, v) in rawObj) {
                when (k) {
                    "mask_options" -> {
                        val mo = v.jsonObject
                        put("mask_options", buildJsonObject {
                            for ((mk, mv) in mo) {
                                when {
                                    mk == "rom_path" && resolvedRomPath != null ->
                                        put(mk, JsonPrimitive(resolvedRomPath))
                                    mk == "sound_rom_path" && resolvedSoundRomPath != null ->
                                        put(mk, JsonPrimitive(resolvedSoundRomPath))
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
                                    val eepromObj = pv.jsonObject
                                    val safeId = entry.id.replace(Regex("[^A-Za-z0-9_-]"), "_")
                                    val eepromFile = File(savesDir, "${safeId}_eeprom.bin")
                                    put(pk, buildJsonObject {
                                        for ((ek, ev) in eepromObj) {
                                            if (ek == "path") {
                                                put(ek, JsonPrimitive(eepromFile.absolutePath))
                                            } else {
                                                put(ek, ev)
                                            }
                                        }
                                    })
                                } else {
                                    put(pk, pv)
                                }
                            }
                        })
                    }
                    "disasm_roots" -> {
                        // Skip large disassembly tables on Android runtime for instant startup
                    }
                    else -> put(k, v)
                }
            }
        }

        val scene = BrickSvgScene.parse(
            rawSvgXml = svgText,
            buttonIds = entry.buttons.map { it.name }.toSet(),
            svgOutputIds = entry.svgOutputElements.toSet()
        )

        val colorSavePath = if (entry.isColorTama) {
            File(tamaSavesDir, "${safeId(entry.id)}.sav").absolutePath
        } else null

        PreparedGameSession(
            entry = entry,
            resolvedConfigJson = rewrittenObj.toString(),
            svgScene = scene,
            resolvedRomPath = resolvedRomPath,
            colorDeviceKey = colorDeviceKey,
            colorSavePath = colorSavePath
        )
    }

    private fun readTextResource(rawPath: String, safMap: Map<String, DocumentFile>): String? {
        val fileName = rawPath.substringAfterLast('/').substringAfterLast('\\')
        val lower = fileName.lowercase()

        // Priority 1: imported_games/
        importedDir.listFiles()?.firstOrNull { it.name.equals(fileName, ignoreCase = true) }?.let {
            return it.readText()
        }
        // Priority 2: user's linked SAF System Folder
        safMap[lower]?.let { doc ->
            context.contentResolver.openInputStream(doc.uri)?.bufferedReader()?.use { return it.readText() }
        }
        // Priority 3: bundled assets/bricks/
        findBundledAsset(rawPath)?.let { assetName ->
            context.assets.open("$bundledAssetsDir/$assetName").bufferedReader().use { return it.readText() }
        }
        return null
    }

    private fun resolveBinaryToFilePath(
        rawPath: String,
        overridePath: String?,
        safMap: Map<String, DocumentFile>,
        aliasNames: List<String> = emptyList()
    ): String? {
        // Priority 1: explicit per-game user-picked ROM override
        if (!overridePath.isNullOrBlank()) {
            val f = File(overridePath)
            if (f.exists() && f.length() > 0L) return f.absolutePath
        }

        val fileName = rawPath.substringAfterLast('/').substringAfterLast('\\')
        val candidateNames = (listOf(fileName.lowercase()) + aliasNames).distinct()

        // Priority 2: local imported_games/
        val importedFiles = importedDir.listFiles()
        for (cand in candidateNames) {
            importedFiles?.firstOrNull { it.name.equals(cand, ignoreCase = true) }?.let {
                return it.absolutePath
            }
        }

        // Priority 3: SAF System Folder (cached into extractedRomsDir for Python / native C open())
        for (cand in candidateNames) {
            safMap[cand]?.let { doc ->
                val target = File(extractedRomsDir, "saf_${doc.name ?: cand}")
                if (!target.exists() || target.length() != doc.length()) {
                    context.contentResolver.openInputStream(doc.uri)?.use { input ->
                        copyStreamToFile(input, target)
                    }
                }
                if (target.exists() && target.length() > 0L) return target.absolutePath
            }
        }

        // Priority 4: bundled APK assets/bricks/ (case-insensitive)
        findBundledAsset(rawPath)?.let { assetName ->
            val target = File(extractedRomsDir, assetName)
            if (!target.exists() || target.length() == 0L) {
                context.assets.open("$bundledAssetsDir/$assetName").use { input ->
                    copyStreamToFile(input, target)
                }
            }
            return target.absolutePath
        }

        return null
    }

    private fun copyStreamToFile(input: InputStream, dest: File) {
        dest.parentFile?.mkdirs()
        dest.outputStream().use { out -> input.copyTo(out) }
    }

    private fun safeId(gameId: String): String = gameId.replace(Regex("[^A-Za-z0-9_-]"), "_")

    fun eepromFileFor(gameId: String): File = File(savesDir, "${safeId(gameId)}_eeprom.bin")

    fun saveStateBytes(gameId: String, bytes: ByteArray) {
        runCatching {
            val f = File(statesDir, "${safeId(gameId)}.state")
            f.writeBytes(bytes)
        }
    }

    fun loadStateBytes(gameId: String): ByteArray? {
        val f = File(statesDir, "${safeId(gameId)}.state")
        return if (f.exists() && f.length() > 0L) runCatching { f.readBytes() }.getOrNull() else null
    }

    fun deleteStateBytes(gameId: String) {
        runCatching {
            File(statesDir, "${safeId(gameId)}.state").delete()
            File(vramDir, "${safeId(gameId)}.vram").delete()
        }
    }

    fun saveVramSnapshot(gameId: String, vram: ByteArray) {
        runCatching {
            val f = File(vramDir, "${safeId(gameId)}.vram")
            f.writeBytes(vram)
        }
    }

    fun loadVramSnapshot(gameId: String): ByteArray? {
        val f = File(vramDir, "${safeId(gameId)}.vram")
        return if (f.exists() && f.length() > 0L) runCatching { f.readBytes() }.getOrNull() else null
    }

    /**
     * Packages a complete self-contained ZIP bundle (config, SVG faceplate, ROMs, EEPROM, live CPU state,
     * and LCD style settings) for streaming over Wear OS ChannelClient to paired watches.
     */
    suspend fun buildWearSyncBundle(
        entry: BrickGameEntry,
        prefs: AppPreferencesState,
        liveStateBytes: ByteArray?
    ): ByteArray = withContext(Dispatchers.IO) {
        val safMap = listSafFiles(prefs.systemFolderUri)
        val rawObj = entry.rawConfigJson
            ?: throw IllegalStateException("Game configuration missing")
        val svgText = readFaceplateSvg(entry, prefs, safMap)
            ?: throw IllegalStateException("SVG faceplate missing")
        val romPath = entry.romPathRaw?.let {
            resolveBinaryToFilePath(it, prefs.romOverrides[entry.id], safMap)
        }
        val sromPath = entry.soundRomPathRaw?.let {
            resolveBinaryToFilePath(it, prefs.soundRomOverrides[entry.id], safMap)
        }

        val stateBytes = liveStateBytes ?: loadStateBytes(entry.id)
        val eepromFile = eepromFileFor(entry.id)

        val hostIp = com.brickemupy.android.wearsync.NetworkMirrorServer.getLocalIpAddresses().firstOrNull()
        val hostPort = com.brickemupy.android.wearsync.NetworkMirrorServer.currentPort()
        val manifestJson = buildJsonObject {
            put("id", JsonPrimitive(entry.id))
            put("fileName", JsonPrimitive(entry.fileName))
            put("displayName", JsonPrimitive(entry.displayName))
            put("core", JsonPrimitive(entry.core))
            put("hasRom", JsonPrimitive(romPath != null))
            if (!hostIp.isNullOrBlank()) {
                put("phoneNetworkHost", JsonPrimitive("$hostIp:$hostPort"))
            }
            put("hasSoundRom", JsonPrimitive(sromPath != null))
            put("hasState", JsonPrimitive(stateBytes != null))
            put("hasEeprom", JsonPrimitive(eepromFile.exists()))
            put("fullScreenLcd", JsonPrimitive(prefs.fullScreenLcdMode))
            put("lcdStyleJson", JsonPrimitive(json.encodeToString(prefs.lcdStyleFor(entry.id))))
            put("syncedAtMs", JsonPrimitive(System.currentTimeMillis()))
        }.toString()

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun addEntry(name: String, data: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
            addEntry("manifest.json", manifestJson.toByteArray(Charsets.UTF_8))
            addEntry("game.brick", rawObj.toString().toByteArray(Charsets.UTF_8))
            addEntry("faceplate.svg", svgText.toByteArray(Charsets.UTF_8))
            if (!entry.isColorTama) {
                if (romPath != null) {
                    val rf = File(romPath)
                    if (rf.exists()) addEntry("rom.bin", rf.readBytes())
                }
                if (sromPath != null) {
                    val sf = File(sromPath)
                    if (sf.exists()) addEntry("sound.srom", sf.readBytes())
                }
                if (stateBytes != null && stateBytes.isNotEmpty()) {
                    addEntry("state.bin", stateBytes)
                }
                if (eepromFile.exists() && eepromFile.length() > 0L) {
                    addEntry("eeprom.bin", eepromFile.readBytes())
                }
            }
        }
        baos.toByteArray()
    }
}

class MissingRomException(
    val gameEntry: BrickGameEntry,
    val missingFileName: String
) : Exception("ROM file required: $missingFileName")

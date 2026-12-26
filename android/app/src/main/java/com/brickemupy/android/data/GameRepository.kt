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

    private data class ShellDefaultSpec(
        val label: String,
        val overrideAssetPath: String? = null
    )

    private data class ModelGroupMeta(
        val groupId: String,
        val groupTitle: String,
        val releaseOrder: Int,
        val releaseYear: String,
        val primaryVariantLabel: String
    )

    private data class BuiltinVariantSpec(
        val variantId: String,
        val baseEntryId: String,
        val modelGroupId: String,
        val modelGroupTitle: String,
        val variantLabel: String,
        val releaseOrder: Int,
        val releaseYear: String,
        val defaultShellName: String? = null,
        val defaultShellAssetOverride: String? = null,
        val colorDeviceKeyOverride: String? = null,
        val romAliases: List<String> = emptyList()
    )

    companion object {
        const val ID_P1_EN = "49236f71-6338-4284-8aa0-93e250739d38"
        const val ID_P1_JP = "5864af73-ddd9-4dcd-a5e7-2fa64a4a6c5a"
        const val ID_P2 = "caf3dcea-a286-493e-a7bb-0072c2cbdc26"
        const val ID_MOTHRA = "36991475-506f-4b27-b3e1-f90f4374df75"
        const val ID_ANGEL = "d7b4a30e-29a3-4d4b-ab6a-dcdd66fc01e8"
        const val ID_GENJINTCH = "26aef5d0-ed06-4c3e-be88-cfbd62da37b3"
        const val ID_MORINO = "3a513c02-f598-419e-bd5a-2ff0f6a23f98"
        const val ID_UMINO = "099fee90-a419-4595-8618-694806fb1721"
        const val ID_YASASHII = "fbdd6952-910b-41fc-b93d-55315ed4aa14"
        const val ID_V3_US = "cde2b25c-26ab-4255-af68-8c860d61e17d"
        const val ID_V3_EU = "89825286-9f23-4eb8-94c8-8eac22461378"
        const val ID_URATAMA = "89fe2277-319d-41a1-b7c7-b568a8e64727"
        const val ID_PLUS_COLOR = "c0100001-51c3-4a01-9001-000000000001"
        const val ID_HEXAGONTCHI = "c0100002-51c3-4a02-9002-000000000002"
        const val ID_ID = "c0100003-51c3-4a03-9003-000000000003"
        const val ID_ID_MELODY = "c0100004-51c3-4a04-9004-000000000004"
        const val ID_IDL = "c0100005-51c3-4a05-9005-000000000005"
        const val ID_PS = "c0100006-51c3-4a06-9006-000000000006"
        const val ID_4U = "c0100007-51c3-4a07-9007-000000000007"
        const val ID_4U_PLUS = "c0100008-51c3-4a08-9008-000000000008"
        const val ID_MINI_2017 = "b72ad273-191f-4dec-893c-ef9f7ca14679"
        const val ID_ON_MEETS = "c0200001-926a-4b01-a001-000000000001"
        const val ID_PARADISE = "c0300001-c3a0-4c01-b001-000000000001"

        private val SHELL_DEFAULTS: Map<String, ShellDefaultSpec> = mapOf(
            ID_P1_EN to ShellDefaultSpec("White/Black"),
            ID_P1_JP to ShellDefaultSpec("White/Black"),
            ID_P2 to ShellDefaultSpec("White", "shells/P2White.svg"),
            ID_ANGEL to ShellDefaultSpec("White", "shells/AngelWhite.svg"),
            ID_V3_EU to ShellDefaultSpec("Blue Surf"),
            ID_V3_US to ShellDefaultSpec("Blue Surf"),
            ID_URATAMA to ShellDefaultSpec("Frog"),
            ID_PLUS_COLOR to ShellDefaultSpec("White", "shells/TMGC_PlusColor_White.svg"),
            ID_HEXAGONTCHI to ShellDefaultSpec("Hexagontchi"),
            ID_ID to ShellDefaultSpec("Green"),
            ID_ID_MELODY to ShellDefaultSpec("Melody"),
            ID_IDL to ShellDefaultSpec("Green"),
            ID_PS to ShellDefaultSpec("Green"),
            ID_4U to ShellDefaultSpec("Blue", "shells/Tamagotchi_4U_Blue.svg"),
            ID_4U_PLUS to ShellDefaultSpec("Lime Green", "shells/Tamagotchi_4U_Plus_LimeGreen.svg")
        )

        private val MODEL_GROUPS: Map<String, ModelGroupMeta> = mapOf(
            ID_P1_JP to ModelGroupMeta(ID_P1_EN, "Tamagotchi P1", 101, "Nov 1996", "Japanese"),
            ID_P1_EN to ModelGroupMeta(ID_P1_EN, "Tamagotchi P1", 101, "May 1997", "English"),
            ID_P2 to ModelGroupMeta(ID_P2, "Tamagotchi P2", 103, "1997 (Gen 2)", "English"),
            ID_MOTHRA to ModelGroupMeta(ID_MOTHRA, "Tamagotchi Mothra", 104, "Jul 1997", "Japanese"),
            ID_ANGEL to ModelGroupMeta(ID_ANGEL, "Tamagotchi Angel", 105, "Aug 1997", "Japanese"),
            ID_GENJINTCH to ModelGroupMeta(ID_GENJINTCH, "Tamagotchi Genjintch", 106, "Nov 1997", "Japanese"),
            ID_MORINO to ModelGroupMeta(ID_MORINO, "Tamagotchi Morino", 107, "Feb 1998", "Japanese"),
            ID_UMINO to ModelGroupMeta(ID_UMINO, "Tamagotchi Umino", 108, "Mar 1998", "Japanese"),
            ID_YASASHII to ModelGroupMeta(ID_YASASHII, "Tamagotchi Yasashii", 109, "May 1998", "Japanese"),
            ID_V3_US to ModelGroupMeta(ID_V3_EU, "Tamagotchi Connection V3", 110, "Feb 2006", "US"),
            ID_V3_EU to ModelGroupMeta(ID_V3_EU, "Tamagotchi Connection V3", 110, "Feb 2006", "EU"),
            ID_URATAMA to ModelGroupMeta(ID_URATAMA, "Tamagotchi Uratama", 112, "Jul 2006", "Japanese"),
            ID_PLUS_COLOR to ModelGroupMeta(ID_PLUS_COLOR, "Tamagotchi Plus Color", 113, "Nov 2008 • Color", "Japanese"),
            ID_HEXAGONTCHI to ModelGroupMeta(ID_PLUS_COLOR, "Tamagotchi Plus Color", 113, "Jul 2009 • Color", "Hexagontchi (JP)"),
            ID_ID to ModelGroupMeta(ID_ID, "Tamagotchi iD", 115, "Nov 2009 • Color", "Japanese"),
            ID_ID_MELODY to ModelGroupMeta(ID_ID, "Tamagotchi iD", 115, "Jul 2010 • Color", "Lovely / Melody (JP)"),
            ID_IDL to ModelGroupMeta(ID_IDL, "Tamagotchi iD L", 117, "Mar 2011 • Color", "Japanese"),
            ID_PS to ModelGroupMeta(ID_PS, "Tamagotchi P's", 118, "Nov 2012 • Color", "Japanese"),
            ID_4U to ModelGroupMeta(ID_4U, "Tamagotchi 4U", 119, "Sep 2014 • Color", "Japanese"),
            ID_4U_PLUS to ModelGroupMeta(ID_4U_PLUS, "Tamagotchi 4U+", 120, "Jul 2015 • Color", "Japanese"),
            ID_MINI_2017 to ModelGroupMeta(ID_MINI_2017, "Tamagotchi Mini 2017", 121, "Oct 2017", "Standard"),
            ID_ON_MEETS to ModelGroupMeta(ID_ON_MEETS, "Tamagotchi ON / Meets", 122, "Nov 2018 • Color", "Magic (JP)"),
            ID_PARADISE to ModelGroupMeta(ID_PARADISE, "Tamagotchi Paradise", 123, "Jul 2025 • Color", "Land")
        )

        private val BUILTIN_VARIANTS: List<BuiltinVariantSpec> = listOf(
            // P2, Angel, Umino JP/EN variants
            BuiltinVariantSpec("${ID_P2}__jp", ID_P2, ID_P2, "Tamagotchi P2", "Japanese", 103, "1997 (Gen 2)", "White", "shells/P2White.svg"),
            BuiltinVariantSpec("${ID_ANGEL}__en", ID_ANGEL, ID_ANGEL, "Tamagotchi Angel", "English", 105, "Aug 1997", "White", "shells/AngelWhite.svg"),
            BuiltinVariantSpec("${ID_UMINO}__en", ID_UMINO, ID_UMINO, "Tamagotchi Umino", "English (Ocean)", 108, "Mar 1998"),

            // Plus Color: Japanese (base), English, Hexagontchi (JP, base), Hexagontchi (EN)
            BuiltinVariantSpec(
                "${ID_PLUS_COLOR}__en", ID_PLUS_COLOR, ID_PLUS_COLOR, "Tamagotchi Plus Color",
                "English", 113, "Nov 2008 • Color", "White", "shells/TMGC_PlusColor_White.svg", "plus-color",
                listOf("plus-color-en.bin", "plus_color_en.bin", "tamagotchipluscolor_en.bin")
            ),
            BuiltinVariantSpec(
                "${ID_HEXAGONTCHI}__en", ID_HEXAGONTCHI, ID_PLUS_COLOR, "Tamagotchi Plus Color",
                "Hexagontchi (EN)", 113, "Jul 2009 • Color", "Hexagontchi", null, "plus-color-hexa",
                listOf("hexagontchi_en.bin", "plus-color-hexa-en.bin")
            ),

            // iD: Japanese (base), English, Lovely/Melody (JP, base), Lovely/Melody (EN)
            BuiltinVariantSpec(
                "${ID_ID}__en", ID_ID, ID_ID, "Tamagotchi iD",
                "English", 115, "Nov 2009 • Color", "Green", null, "id",
                listOf("tamagotchiid_en.bin", "id_en.bin")
            ),
            BuiltinVariantSpec(
                "${ID_ID_MELODY}__en", ID_ID_MELODY, ID_ID, "Tamagotchi iD",
                "Lovely / Melody (EN)", 115, "Jul 2010 • Color", "Melody", null, "id-melody",
                listOf("id_melody_en.bin", "lovelymelody_en.bin")
            ),

            // iD L: Japanese (base), English, 15th Anniversary (JP), 15th Anniversary (EN)
            BuiltinVariantSpec(
                "${ID_IDL}__en", ID_IDL, ID_IDL, "Tamagotchi iD L",
                "English", 117, "Mar 2011 • Color", "Green", null, "idl",
                listOf("tamagotchiidl_en.bin", "idl_en.bin", "id_l_en.bin")
            ),
            BuiltinVariantSpec(
                "${ID_IDL}__15th_jp", ID_IDL, ID_IDL, "Tamagotchi iD L",
                "15th Anniversary (JP)", 117, "Nov 2011 • Color", "15th Royal Purple",
                "shells/Tamagotchi_iD_L_15th_RoyalPurple.svg", "idl",
                listOf("idl_15th.bin", "idl_15th_jp.bin", "tamagotchiidl15th.bin")
            ),
            BuiltinVariantSpec(
                "${ID_IDL}__15th_en", ID_IDL, ID_IDL, "Tamagotchi iD L",
                "15th Anniversary (EN)", 117, "Nov 2011 • Color", "15th Royal Purple",
                "shells/Tamagotchi_iD_L_15th_RoyalPurple.svg", "idl",
                listOf("idl_15th_en.bin", "tamagotchiidl15th_en.bin")
            ),

            // P's, 4U, 4U+ English variants
            BuiltinVariantSpec(
                "${ID_PS}__en", ID_PS, ID_PS, "Tamagotchi P's",
                "English", 118, "Nov 2012 • Color", "Green", null, "ps",
                listOf("tamagotchips_en.bin", "ps_en.bin")
            ),
            BuiltinVariantSpec(
                "${ID_4U}__en", ID_4U, ID_4U, "Tamagotchi 4U",
                "English", 119, "Sep 2014 • Color", "Blue", "shells/Tamagotchi_4U_Blue.svg", "4u-plain",
                listOf("tamagotchi4u_en.bin", "4u_en.bin")
            ),
            BuiltinVariantSpec(
                "${ID_4U_PLUS}__en", ID_4U_PLUS, ID_4U_PLUS, "Tamagotchi 4U+",
                "English", 120, "Jul 2015 • Color", "Lime Green", "shells/Tamagotchi_4U_Plus_LimeGreen.svg", "4u",
                listOf("tamagotchi4uplus_en.bin", "4uplus_en.bin")
            ),

            // ON / Meets: Magic (JP base + EN), Fairy, Fantasy, Pastel, Sanrio, Sweets (JP & EN), Wonder Garden (EN only)
            BuiltinVariantSpec("${ID_ON_MEETS}__magic_en", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Magic (EN)", 122, "Nov 2018 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("on_magic.bin", "meets_magic_en.bin")),
            BuiltinVariantSpec("${ID_ON_MEETS}__fairy_jp", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Fairy (JP)", 122, "Nov 2018 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("meets_fairy.bin", "meets_fairy_jp.bin")),
            BuiltinVariantSpec("${ID_ON_MEETS}__fairy_en", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Fairy (EN)", 122, "Nov 2018 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("on_fairy.bin", "meets_fairy_en.bin")),
            BuiltinVariantSpec("${ID_ON_MEETS}__fantasy_jp", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Fantasy (JP)", 122, "Jul 2019 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("meets_fantasy.bin", "meets_fantasy_jp.bin")),
            BuiltinVariantSpec("${ID_ON_MEETS}__fantasy_en", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Fantasy (EN)", 122, "Jul 2019 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("meets_fantasy_en.bin", "on_fantasy.bin")),
            BuiltinVariantSpec("${ID_ON_MEETS}__pastel_jp", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Pastel (JP)", 122, "Mar 2019 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("meets_pastel.bin", "meets_pastel_jp.bin")),
            BuiltinVariantSpec("${ID_ON_MEETS}__pastel_en", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Pastel (EN)", 122, "Mar 2019 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("meets_pastel_en.bin", "on_pastel.bin")),
            BuiltinVariantSpec("${ID_ON_MEETS}__sanrio_jp", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Sanrio (JP)", 122, "Jun 2019 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("meets_sanrio.bin", "meets_sanrio_jp.bin")),
            BuiltinVariantSpec("${ID_ON_MEETS}__sanrio_en", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Sanrio (EN)", 122, "Jun 2019 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("meets_sanrio_en.bin", "on_sanrio.bin")),
            BuiltinVariantSpec("${ID_ON_MEETS}__sweets_jp", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Sweets (JP)", 122, "Nov 2019 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("meets_sweets.bin", "meets_sweets_jp.bin")),
            BuiltinVariantSpec("${ID_ON_MEETS}__sweets_en", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Sweets (EN)", 122, "Nov 2019 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("meets_sweets_en.bin", "on_sweets.bin")),
            BuiltinVariantSpec("${ID_ON_MEETS}__wondergarden_en", ID_ON_MEETS, ID_ON_MEETS, "Tamagotchi ON / Meets", "Wonder Garden (EN)", 122, "Jul 2020 • Color", colorDeviceKeyOverride = "on_meets", romAliases = listOf("on_wondergarden.bin", "wondergarden.bin")),

            // Paradise: Land (base), Water, Sky, Jade Forest, Tropical, Glacier, Neon Planets
            BuiltinVariantSpec("${ID_PARADISE}__water", ID_PARADISE, ID_PARADISE, "Tamagotchi Paradise", "Water", 123, "Jul 2025 • Color", colorDeviceKeyOverride = "paradise", romAliases = listOf("paradise_water.bin", "tamagotchiparadise_water.bin")),
            BuiltinVariantSpec("${ID_PARADISE}__sky", ID_PARADISE, ID_PARADISE, "Tamagotchi Paradise", "Sky", 123, "Jul 2025 • Color", colorDeviceKeyOverride = "paradise", romAliases = listOf("paradise_sky.bin", "tamagotchiparadise_sky.bin")),
            BuiltinVariantSpec("${ID_PARADISE}__jade_forest", ID_PARADISE, ID_PARADISE, "Tamagotchi Paradise", "Jade Forest", 123, "Jul 2025 • Color", colorDeviceKeyOverride = "paradise", romAliases = listOf("paradise_jade_forest.bin", "paradise_jadeforest.bin")),
            BuiltinVariantSpec("${ID_PARADISE}__tropical", ID_PARADISE, ID_PARADISE, "Tamagotchi Paradise", "Tropical", 123, "Jul 2025 • Color", colorDeviceKeyOverride = "paradise", romAliases = listOf("paradise_tropical.bin")),
            BuiltinVariantSpec("${ID_PARADISE}__glacier", ID_PARADISE, ID_PARADISE, "Tamagotchi Paradise", "Glacier", 123, "Jul 2025 • Color", colorDeviceKeyOverride = "paradise", romAliases = listOf("paradise_glacier.bin")),
            BuiltinVariantSpec("${ID_PARADISE}__neon_planets", ID_PARADISE, ID_PARADISE, "Tamagotchi Paradise", "Neon Planets", 123, "Jul 2025 • Color", colorDeviceKeyOverride = "paradise", romAliases = listOf("paradise_neon_planets.bin", "paradise_neonplanets.bin"))
        )

        private val VARIANT_ROM_ALIASES: Map<String, List<String>> =
            BUILTIN_VARIANTS.associate { it.variantId to it.romAliases }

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

        // 3. All bundled BrickEmuPy .brick configs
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

        // 4. Built-in Tamagotchi edition & language sub-variants (Plus Color, iD, iD L, ON/Meets, Paradise, etc.)
        val byId = results.associateBy { it.id }
        for (spec in BUILTIN_VARIANTS) {
            val base = byId[spec.baseEntryId] ?: continue
            if (!seenIds.add(spec.variantId)) continue
            val overridePath = prefs.romOverrides[spec.variantId]
            val hasOverride = !overridePath.isNullOrBlank() && File(overridePath).exists()
            val hasAliasSaf = spec.romAliases.any { safMap.containsKey(it) }
            val hasAliasImported = spec.romAliases.any { File(importedDir, it).exists() }
            val hasExternal = hasOverride || hasAliasSaf || hasAliasImported
            val shellSpec = SHELL_DEFAULTS[spec.baseEntryId]
            results.add(
                base.copy(
                    id = spec.variantId,
                    displayName = "${spec.modelGroupTitle} • ${spec.variantLabel}",
                    hasExternalRom = hasExternal,
                    releaseOrder = spec.releaseOrder,
                    releaseYear = spec.releaseYear,
                    baseEntryId = spec.baseEntryId,
                    modelGroupId = spec.modelGroupId,
                    modelGroupTitle = spec.modelGroupTitle,
                    variantLabel = spec.variantLabel,
                    isCustomSession = false,
                    parentRomFallbackId = null,
                    defaultShellName = spec.defaultShellName ?: shellSpec?.label ?: base.defaultShellName,
                    defaultShellAssetOverride = spec.defaultShellAssetOverride ?: shellSpec?.overrideAssetPath ?: base.defaultShellAssetOverride,
                    colorDeviceKeyOverride = spec.colorDeviceKeyOverride ?: base.colorDeviceKeyOverride
                )
            )
        }

        // 5. User-created co-current Tamagotchi multi-sessions ("+ Start New Tama")
        val allById = results.associateBy { it.id }
        for (sess in prefs.customSessions) {
            val base = allById[sess.baseEntryId] ?: continue
            if (!seenIds.add(sess.sessionId)) continue
            val ownOverride = prefs.romOverrides[sess.sessionId]
            val baseOverride = prefs.romOverrides[sess.baseEntryId]
            val hasOwnRom = !ownOverride.isNullOrBlank() && File(ownOverride).exists()
            val hasBaseRom = (!baseOverride.isNullOrBlank() && File(baseOverride).exists()) || base.hasExternalRom
            results.add(
                base.copy(
                    id = sess.sessionId,
                    displayName = "${base.modelGroupTitle} • ${sess.label}",
                    hasExternalRom = hasOwnRom || hasBaseRom,
                    baseEntryId = base.baseEntryId,
                    modelGroupId = sess.modelGroupId.ifBlank { base.modelGroupId },
                    modelGroupTitle = base.modelGroupTitle,
                    variantLabel = sess.label,
                    isCustomSession = true,
                    parentRomFallbackId = sess.baseEntryId,
                    defaultShellAssetOverride = sess.defaultShellAsset ?: base.defaultShellAssetOverride,
                    colorDeviceKeyOverride = sess.colorDeviceKey ?: base.colorDeviceKeyOverride
                )
            )
        }

        results.sortedWith(
            compareBy<BrickGameEntry> { GameNameFormatter.categoryPriority(it.category) }
                .thenBy { it.releaseOrder }
                .thenBy { it.isCustomSession }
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

        val (defaultReleaseOrder, defaultReleaseYear) = GameNameFormatter.releaseInfo(fileName)
        val groupMeta = MODEL_GROUPS[id]
        val shellDefault = SHELL_DEFAULTS[id]
        val formattedTitle = GameNameFormatter.formatTitle(fileName)
        val displayTitle = if (groupMeta != null) {
            "${groupMeta.groupTitle} • ${groupMeta.primaryVariantLabel}"
        } else {
            formattedTitle
        }

        return BrickGameEntry(
            id = id,
            fileName = fileName,
            displayName = displayTitle,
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
            releaseOrder = groupMeta?.releaseOrder ?: defaultReleaseOrder,
            releaseYear = groupMeta?.releaseYear ?: defaultReleaseYear,
            baseEntryId = id,
            modelGroupId = groupMeta?.groupId ?: id,
            modelGroupTitle = groupMeta?.groupTitle ?: formattedTitle,
            variantLabel = groupMeta?.primaryVariantLabel,
            isCustomSession = false,
            parentRomFallbackId = null,
            defaultShellName = shellDefault?.label ?: "Default Shell",
            defaultShellAssetOverride = shellDefault?.overrideAssetPath,
            colorDeviceKeyOverride = colorDeviceKey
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

    suspend fun listShellOptionsForGame(entry: BrickGameEntry): List<DeviceShellOption> =
        listShellOptionsForGame(
            gameId = entry.id,
            manifestLookupId = entry.baseEntryId,
            defaultName = entry.defaultShellName,
            defaultAssetOverride = entry.defaultShellAssetOverride
        )

    suspend fun listShellOptionsForGame(
        gameId: String,
        manifestLookupId: String = gameId,
        defaultName: String? = null,
        defaultAssetOverride: String? = null
    ): List<DeviceShellOption> = withContext(Dispatchers.IO) {
        val baseId = manifestLookupId.substringBefore("__")
        val shellSpec = SHELL_DEFAULTS[gameId] ?: SHELL_DEFAULTS[baseId]
        val resolvedDefaultName = defaultName?.takeIf { it.isNotBlank() && it != "Default Shell" }
            ?: shellSpec?.label
            ?: "Default Shell"
        val resolvedDefaultAsset = defaultAssetOverride ?: shellSpec?.overrideAssetPath

        val out = mutableListOf(
            DeviceShellOption(id = "default", name = resolvedDefaultName, spec = "")
        )
        runCatching {
            val manifestText = context.assets.open("$bundledAssetsDir/shells/shells_manifest.json")
                .bufferedReader().use { it.readText() }
            val root = json.parseToJsonElement(manifestText).jsonObject
            val arr = root[gameId]?.jsonArray ?: root[manifestLookupId]?.jsonArray ?: root[baseId]?.jsonArray
            arr?.forEach { elem ->
                val obj = elem.jsonObject
                val sid = obj["id"]?.jsonPrimitive?.content ?: return@forEach
                val sname = obj["name"]?.jsonPrimitive?.content ?: sid
                val ap = obj["assetPath"]?.jsonPrimitive?.content ?: return@forEach
                // Skip duplicates when a new SVG shell has replaced the old default or shares the default's exact name
                if (resolvedDefaultAsset != null && ap.equals(resolvedDefaultAsset, ignoreCase = true)) {
                    return@forEach
                }
                if (resolvedDefaultName != "Default Shell" && sname.equals(resolvedDefaultName, ignoreCase = true)) {
                    return@forEach
                }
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
        val defaultAsset = entry.defaultShellAssetOverride
            ?: SHELL_DEFAULTS[entry.baseEntryId]?.overrideAssetPath
        if (!defaultAsset.isNullOrBlank()) {
            runCatching {
                context.assets.open("$bundledAssetsDir/$defaultAsset").bufferedReader().use { it.readText() }
            }.getOrNull()?.let { return it }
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

    private fun resolveRomPathForEntry(
        entry: BrickGameEntry,
        prefs: AppPreferencesState,
        safMap: Map<String, DocumentFile>,
        colorDeviceKey: String?
    ): String? {
        val rawRom = entry.romPathRaw ?: return null
        val directOverride = prefs.romOverrides[entry.id]
            ?: entry.parentRomFallbackId?.let { prefs.romOverrides[it] }
        if (!directOverride.isNullOrBlank()) {
            val f = File(directOverride)
            if (f.exists() && f.length() > 0L) return f.absolutePath
        }
        val variantAliases = VARIANT_ROM_ALIASES[entry.id]
        if (variantAliases != null) {
            // Built-in edition/language sub-variant: only match its own explicit override or edition-specific filename aliases
            val importedFiles = importedDir.listFiles()
            for (cand in variantAliases) {
                importedFiles?.firstOrNull { it.name.equals(cand, ignoreCase = true) }?.let { return it.absolutePath }
                safMap[cand]?.let { doc ->
                    val target = File(extractedRomsDir, "saf_${doc.name ?: cand}")
                    if (!target.exists() || target.length() != doc.length()) {
                        context.contentResolver.openInputStream(doc.uri)?.use { input -> copyStreamToFile(input, target) }
                    }
                    if (target.exists() && target.length() > 0L) return target.absolutePath
                }
            }
            return null
        }
        val aliasKeys = colorDeviceKey?.let { COLOR_ROM_ALIASES[it] } ?: emptyList()
        return resolveBinaryToFilePath(
            rawPath = rawRom,
            overridePath = directOverride,
            safMap = safMap,
            aliasNames = aliasKeys
        )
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

        // 1. Resolve SVG faceplate text (honoring per-device shell selection and updated default shells!)
        val svgText = withContext(Dispatchers.IO) {
            readFaceplateSvg(entry, prefs, safMap)
        } ?: throw IllegalStateException("Faceplate SVG not found: ${entry.facePathRaw}")

        val colorDeviceKey = entry.colorDeviceKeyOverride
            ?: rawObj["mask_options"]?.jsonObject?.get("tamaemu_device")?.jsonPrimitive?.content

        // 2. Resolve main ROM & optional sound ROM into real filesystem paths
        val resolvedRomPath = entry.romPathRaw?.let { rawRom ->
            withContext(Dispatchers.IO) {
                resolveRomPathForEntry(entry, prefs, safMap, colorDeviceKey)
            } ?: throw MissingRomException(
                gameEntry = entry,
                missingFileName = rawRom.substringAfterLast('/').substringAfterLast('\\')
            )
        }

        val resolvedSoundRomPath = entry.soundRomPathRaw?.let { rawSrom ->
            withContext(Dispatchers.IO) {
                resolveBinaryToFilePath(
                    rawPath = rawSrom,
                    overridePath = prefs.soundRomOverrides[entry.id]
                        ?: entry.parentRomFallbackId?.let { prefs.soundRomOverrides[it] },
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

        // Priority 3: SAF System Folder (cached into extractedRomsDir)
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

    fun colorSaveFileFor(gameId: String): File = File(tamaSavesDir, "${safeId(gameId)}.sav")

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

    fun deleteColorSaveFile(gameId: String) {
        runCatching {
            colorSaveFileFor(gameId).delete()
            eepromFileFor(gameId).delete()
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
     * Packages a complete self-contained ZIP bundle (config, SVG faceplate, ROMs, EEPROM / Color NOR save,
     * Paradise cached device key, live CPU state, and LCD style settings) for streaming over Wear OS
     * ChannelClient or Wi-Fi Direct to paired watches so BOTH classic AND Color Tamagotchis run standalone!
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
        val colorDeviceKey = entry.colorDeviceKeyOverride
            ?: rawObj["mask_options"]?.jsonObject?.get("tamaemu_device")?.jsonPrimitive?.content
        val romPath = resolveRomPathForEntry(entry, prefs, safMap, colorDeviceKey)
        val sromPath = entry.soundRomPathRaw?.let {
            resolveBinaryToFilePath(it, prefs.soundRomOverrides[entry.id], safMap)
        }

        val stateBytes = liveStateBytes ?: loadStateBytes(entry.id)
        val eepromFile = eepromFileFor(entry.id)
        val colorSaveFile = colorSaveFileFor(entry.id)

        val hostIp = com.brickemupy.android.wearsync.NetworkMirrorServer.getLocalIpAddresses().firstOrNull()
        val hostPort = com.brickemupy.android.wearsync.NetworkMirrorServer.currentPort()
        val manifestJson = buildJsonObject {
            put("id", JsonPrimitive(entry.id))
            put("fileName", JsonPrimitive(entry.fileName))
            put("displayName", JsonPrimitive(entry.displayName))
            put("core", JsonPrimitive(entry.core))
            if (!colorDeviceKey.isNullOrBlank()) {
                put("colorDeviceKey", JsonPrimitive(colorDeviceKey))
            }
            put("hasRom", JsonPrimitive(romPath != null))
            if (!hostIp.isNullOrBlank()) {
                put("phoneNetworkHost", JsonPrimitive("$hostIp:$hostPort"))
            }
            put("hasSoundRom", JsonPrimitive(sromPath != null))
            put("hasState", JsonPrimitive(stateBytes != null))
            put("hasEeprom", JsonPrimitive(eepromFile.exists()))
            put("fullScreenLcd", JsonPrimitive(prefs.fullScreenLcdMode))
            put("keepColorDisplayAwake", JsonPrimitive(prefs.keepColorDisplayAwake))
            put("lcdStyleJson", JsonPrimitive(json.encodeToString(prefs.lcdStyleFor(entry.id))))
            put("syncedAtMs", JsonPrimitive(System.currentTimeMillis()))
        }.toString()

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.setLevel(1)
            fun addEntry(name: String, data: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
            addEntry("manifest.json", manifestJson.toByteArray(Charsets.UTF_8))
            addEntry("game.brick", rawObj.toString().toByteArray(Charsets.UTF_8))
            addEntry("faceplate.svg", svgText.toByteArray(Charsets.UTF_8))
            if (romPath != null) {
                val rf = File(romPath)
                if (rf.exists() && rf.length() > 0L) {
                    addEntry("rom.bin", rf.readBytes())
                    // Also include cached Paradise device key next to rom.bin so the watch boots instantaneously!
                    val keyFile = File("${rf.absolutePath}.key")
                        .takeIf { it.exists() && it.length() > 0L }
                        ?: rf.parentFile?.let { File(it, "cle-device.txt") }
                            ?.takeIf { it.exists() && it.length() > 0L }
                    if (keyFile != null) {
                        addEntry("rom.bin.key", keyFile.readBytes())
                    }
                }
            }
            if (sromPath != null) {
                val sf = File(sromPath)
                if (sf.exists() && sf.length() > 0L) addEntry("sound.srom", sf.readBytes())
            }
            if (stateBytes != null && stateBytes.isNotEmpty()) {
                addEntry("state.bin", stateBytes)
            }
            if (eepromFile.exists() && eepromFile.length() > 0L) {
                addEntry("eeprom.bin", eepromFile.readBytes())
            }
            if (entry.isColorTama && colorSaveFile.exists() && colorSaveFile.length() > 0L) {
                addEntry("tama.sav", colorSaveFile.readBytes())
            }
        }
        baos.toByteArray()
    }
}

class MissingRomException(
    val gameEntry: BrickGameEntry,
    val missingFileName: String
) : Exception("ROM file required: $missingFileName")

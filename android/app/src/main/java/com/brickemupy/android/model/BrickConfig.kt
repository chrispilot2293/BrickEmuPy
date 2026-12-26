package com.brickemupy.android.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

enum class GameCategory(val displayName: String) {
    ALL("All"),
    TAMAGOTCHI("Tamagotchi"),
    DIGIMON("Digimon"),
    VIRTUAL_PETS("Other Virtual Pets"),
    BRICK_GAMES("Brick Games"),
    LCD_GAMES("LCD Games"),
    IMPORTED("Imported")
}

@Serializable
data class BrickButtonDef(
    val name: String,
    val qtHotKeys: List<Int> = emptyList()
)

@Serializable
data class BrickDisplayDefaults(
    val motionBlur: Float = 0.6f,
    val ghostSegments: Float = 0.02f,
    val shadow: Float = 5f
)

data class BrickGameEntry(
    val id: String,
    val fileName: String,
    val displayName: String,
    val core: String,
    val clockHz: Long,
    val category: GameCategory,
    val credits: String,
    val facePathRaw: String,
    val romPathRaw: String?,
    val soundRomPathRaw: String?,
    val hasBundledRom: Boolean,
    val hasExternalRom: Boolean,
    val isImported: Boolean,
    val sourceUri: String? = null,
    val buttons: List<BrickButtonDef> = emptyList(),
    val displayDefaults: BrickDisplayDefaults = BrickDisplayDefaults(),
    val svgOutputElements: List<String> = emptyList(),
    val rawConfigJson: JsonObject? = null,
    val releaseOrder: Int = Int.MAX_VALUE,
    val releaseYear: String = "",
    val baseEntryId: String = id,
    val modelGroupId: String = id,
    val modelGroupTitle: String = displayName,
    val variantLabel: String? = null,
    val isCustomSession: Boolean = false,
    val parentRomFallbackId: String? = null,
    val defaultShellName: String = "Default Shell",
    val defaultShellAssetOverride: String? = null,
    val colorDeviceKeyOverride: String? = null
) {
    val isPlayable: Boolean
        get() = romPathRaw == null || hasBundledRom || hasExternalRom

    val isColorTama: Boolean
        get() = core.equals("S1C33", ignoreCase = true) ||
            core.equals("GPBT03", ignoreCase = true) ||
            core.equals("SONIX_CM3", ignoreCase = true)

    val isPsTama: Boolean
        get() = fileName.equals("TamagotchiPs.brick", ignoreCase = true) ||
            id.equals("tamaemu-ps", ignoreCase = true) ||
            id.equals("c0100006-51c3-4a06-9006-000000000006", ignoreCase = true) ||
            baseEntryId.equals("c0100006-51c3-4a06-9006-000000000006", ignoreCase = true) ||
            colorDeviceKeyOverride.equals("ps", ignoreCase = true)

    val isParadiseTama: Boolean
        get() = core.equals("SONIX_CM3", ignoreCase = true)

    /**
     * Hardware link protocol family supported by this handheld, or null if the device
     * has no hardware linking capability (e.g. Tamagotchi P1, P2, Angel, Morino, Umino,
     * Mothra, Genjintch, Yasashii, Mini, ON/Meets BLE, Brick Games, LCD Games).
     */
    val linkProtocolKey: String?
        get() = when {
            core.equals("S1C33", ignoreCase = true) -> "S1C33"
            core.equals("SPLB32", ignoreCase = true) -> "SPLB32"
            core.equals("SONIX_CM3", ignoreCase = true) -> "SONIX_CM3"
            rawConfigJson?.get("peripherals")?.let { p ->
                runCatching { p.jsonObject.containsKey("CON_DGM") }.getOrDefault(false)
            } == true -> "CON_DGM"
            else -> null
        }

    val supportsLinking: Boolean
        get() = linkProtocolKey != null
}

object GameNameFormatter {
    private val tamagotchiReleaseSchedule: Map<String, Pair<Int, String>> = mapOf(
        "tamagotchip1j" to (101 to "Nov 1996"),
        "tamagotchip1" to (102 to "May 1997"),
        "tamagotchip2" to (103 to "1997 (Gen 2)"),
        "tamagotchimothra" to (104 to "Jul 1997"),
        "tamagotchiangel" to (105 to "Aug 1997"),
        "tamagotchigenjintch" to (106 to "Nov 1997"),
        "tamagotchimorino" to (107 to "Feb 1998"),
        "tamagotchiumino" to (108 to "Mar 1998"),
        "tamagotchiyasashii" to (109 to "May 1998"),
        "tamagotchiv3us" to (110 to "Feb 2006"),
        "tamagotchiv3eu" to (111 to "Feb 2006"),
        "tamagotchiuratamav160" to (112 to "Jul 2006"),
        "tamagotchipluscolor" to (113 to "Nov 2008 • Color"),
        "tamagotchipluscolorhexagontchi" to (114 to "Jul 2009 • Color"),
        "tamagotchiid" to (115 to "Nov 2009 • Color"),
        "tamagotchiidmelody" to (116 to "Jul 2010 • Color"),
        "tamagotchiidl" to (117 to "Mar 2011 • Color"),
        "tamagotchips" to (118 to "Nov 2012 • Color"),
        "tamagotchi4u" to (119 to "Sep 2014 • Color"),
        "tamagotchi4uplus" to (120 to "Jul 2015 • Color"),
        "tamagotchimini2017" to (121 to "Oct 2017"),
        "tamagotchion" to (122 to "Nov 2018 • Color"),
        "tamagotchiparadise" to (123 to "Jul 2025 • Color")
    )

    private val prettyTitles: Map<String, String> = mapOf(
        "tamagotchiv3eu" to "Tamagotchi Connection V3",
        "tamagotchiv3us" to "Tamagotchi Connection V3 (US)",
        "tamagotchipluscolor" to "Tamagotchi Plus Color",
        "tamagotchipluscolorhexagontchi" to "Tamagotchi Plus Color Hexagontchi",
        "tamagotchiid" to "Tamagotchi iD",
        "tamagotchiidmelody" to "Tamagotchi iD Melody",
        "tamagotchiidl" to "Tamagotchi iD L",
        "tamagotchips" to "Tamagotchi P's",
        "tamagotchi4u" to "Tamagotchi 4U",
        "tamagotchi4uplus" to "Tamagotchi 4U+",
        "tamagotchion" to "Tamagotchi ON / Meets",
        "tamagotchiparadise" to "Tamagotchi Paradise"
    )

    private val digimonReleaseSchedule: Map<String, Pair<Int, String>> = mapOf(
        "digimonv1ja" to (201 to "Jun 1997"),
        "digimonv1jb" to (202 to "Jun 1997"),
        "digimonv1es" to (203 to "Dec 1997"),
        "digimonv2j" to (204 to "Dec 1997"),
        "digimonv3j" to (205 to "Mar 1998"),
        "digimonv4j" to (206 to "May 1998"),
        "dpowerdigiviceeu101" to (207 to "2001"),
        "dtectordigiviceusv2" to (208 to "2002")
    )

    private val otherVirtualPetKeywords = listOf(
        "pikachu", "mickey",
        "apollo2in1", "apolloprince", "apollo8in1", "elfin", "puppy",
        "bigcat", "gyaoppi", "hitorikko", "minipets", "nikko"
    )

    private val brickGameKeywords = listOf(
        "e23", "e33", "e88", "es88", "keychain55", "ga878", "ga888",
        "micon", "kc32", "apollo126", "apollo18", "nugget", "brick", "mametamagotch"
    )

    private fun normalizeKey(fileName: String): String =
        fileName.removeSuffix(".brick").lowercase().replace(Regex("[^a-z0-9]"), "")

    fun formatTitle(fileName: String): String {
        val key = normalizeKey(fileName)
        prettyTitles[key]?.let { return it }
        val base = fileName.removeSuffix(".brick")
            .replace('_', ' ')
            .replace('&', ' ')
            .replace(Regex("(?<=[a-z])(?=[A-Z])"), " ")
            .replace(Regex("(?<=[0-9])(?=[A-Z])"), " ")
            .replace(Regex("(?<=[A-Za-z])(?=[0-9]+in[0-9]+)"), " ")
            .replace(Regex("([0-9]+)in([0-9]+)"), "$1-in-$2")
            .replace(Regex("\\s+"), " ")
            .trim()
        return base.replaceFirstChar { it.uppercase() }
    }

    fun categorize(fileName: String, isImported: Boolean): GameCategory {
        if (isImported) return GameCategory.IMPORTED
        val key = normalizeKey(fileName)
        if (key == "mametamagotch") return GameCategory.BRICK_GAMES
        if (key in tamagotchiReleaseSchedule || key.contains("tamagotchi")) return GameCategory.TAMAGOTCHI
        if (key in digimonReleaseSchedule || key.contains("digimon") || key.contains("digivice")) return GameCategory.DIGIMON
        if (otherVirtualPetKeywords.any { key.contains(it) }) return GameCategory.VIRTUAL_PETS
        if (brickGameKeywords.any { key.contains(it) }) return GameCategory.BRICK_GAMES
        return GameCategory.LCD_GAMES
    }

    fun releaseInfo(fileName: String): Pair<Int, String> {
        val key = normalizeKey(fileName)
        tamagotchiReleaseSchedule[key]?.let { return it }
        digimonReleaseSchedule[key]?.let { return it }
        if (key != "mametamagotch" && key.contains("tamagotchi")) return 199 to ""
        if (key.contains("digimon") || key.contains("digivice")) return 299 to ""
        return Int.MAX_VALUE to ""
    }

    fun categoryPriority(category: GameCategory): Int = when (category) {
        GameCategory.TAMAGOTCHI -> 0
        GameCategory.DIGIMON -> 1
        GameCategory.VIRTUAL_PETS -> 2
        GameCategory.BRICK_GAMES -> 3
        GameCategory.LCD_GAMES -> 4
        GameCategory.IMPORTED -> 5
        GameCategory.ALL -> 6
    }
}

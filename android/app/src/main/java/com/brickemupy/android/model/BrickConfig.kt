package com.brickemupy.android.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

enum class GameCategory(val displayName: String) {
    ALL("All"),
    BRICK_GAMES("Brick Games"),
    VIRTUAL_PETS("Virtual Pets"),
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
    val rawConfigJson: JsonObject? = null
) {
    val isPlayable: Boolean
        get() = romPathRaw == null || hasBundledRom || hasExternalRom
}

object GameNameFormatter {
    private val virtualPetKeywords = listOf(
        "tamagotchi", "digimon", "digivice", "pikachu", "mickey",
        "apollo2in1", "apolloprince", "apollo8in1", "elfin", "puppy",
        "bigcat", "gyaoppi", "hitorikko", "minipets", "nikko"
    )

    private val brickGameKeywords = listOf(
        "e23", "e88", "es88", "keychain55", "ga878", "ga888",
        "micon", "kc32", "apollo126", "apollo18", "nugget", "brick"
    )

    fun formatTitle(fileName: String): String {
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
        val lower = fileName.removeSuffix(".brick").lowercase().replace("_", "").replace("-", "")
        if (virtualPetKeywords.any { lower.contains(it) }) return GameCategory.VIRTUAL_PETS
        if (brickGameKeywords.any { lower.contains(it) }) return GameCategory.BRICK_GAMES
        return GameCategory.LCD_GAMES
    }
}

package com.brickemupy.android.model

import androidx.compose.ui.graphics.Color
import kotlinx.serialization.Serializable

@Serializable
data class LcdStyleConfig(
    val presetId: String = "classic",
    val activePixelColor: Long = 0xFF141816L,
    val ghostPixelColor: Long = 0xFF141816L,
    val useCustomGhostColor: Boolean = false,
    val useCustomReflector: Boolean = false,
    val reflectorColor: Long = 0xFFB8C4A8L,
    val shadowColor: Long = 0xFF0A0F0CL,
    val motionBlur: Float = 0.55f,
    val ghostOpacity: Float = 0.05f,
    val shadowEnabled: Boolean = true,
    val shadowOffset: Float = 4.5f,
    val shadowOpacity: Float = 0.16f,
    val pixelContrast: Float = 0.94f,
    val useDynamicMaterialColor: Boolean = false
)

data class LcdColorPreset(
    val id: String,
    val name: String,
    val subtitle: String,
    val activePixelColor: Long,
    val ghostPixelColor: Long,
    val useCustomReflector: Boolean,
    val reflectorColor: Long,
    val shadowColor: Long,
    val ghostOpacity: Float = 0.05f,
    val shadowOpacity: Float = 0.16f,
    val useDynamicMaterialColor: Boolean = false
) {
    fun toConfig(base: LcdStyleConfig = LcdStyleConfig()): LcdStyleConfig = base.copy(
        presetId = id,
        activePixelColor = activePixelColor,
        ghostPixelColor = ghostPixelColor,
        useCustomGhostColor = false,
        useCustomReflector = useCustomReflector,
        reflectorColor = reflectorColor,
        shadowColor = shadowColor,
        ghostOpacity = ghostOpacity,
        shadowOpacity = shadowOpacity,
        useDynamicMaterialColor = useDynamicMaterialColor
    )
}

object LcdColorPresets {
    val all: List<LcdColorPreset> = listOf(
        LcdColorPreset(
            id = "classic",
            name = "Classic Ink",
            subtitle = "Authentic faceplate reflector & crisp black LCD",
            activePixelColor = 0xFF141816L,
            ghostPixelColor = 0xFF141816L,
            useCustomReflector = false,
            reflectorColor = 0xFFB8C4A8L,
            shadowColor = 0xFF0A0F0CL,
            ghostOpacity = 0.045f
        ),
        LcdColorPreset(
            id = "dmg_olive",
            name = "DMG Olive",
            subtitle = "Iconic 1989 pea-soup green matrix",
            activePixelColor = 0xFF0F380FL,
            ghostPixelColor = 0xFF306230L,
            useCustomReflector = true,
            reflectorColor = 0xFF8BAC0FL,
            shadowColor = 0xFF0B290BL,
            ghostOpacity = 0.08f
        ),
        LcdColorPreset(
            id = "pocket_silver",
            name = "Pocket Silver",
            subtitle = "High-contrast monochrome gray-sage",
            activePixelColor = 0xFF161A16L,
            ghostPixelColor = 0xFF3D453DL,
            useCustomReflector = true,
            reflectorColor = 0xFFC4CFA1L,
            shadowColor = 0xFF101410L,
            ghostOpacity = 0.06f
        ),
        LcdColorPreset(
            id = "amber_glow",
            name = "Amber Backlight",
            subtitle = "Warm retro phosphor amber screen",
            activePixelColor = 0xFF2B1600L,
            ghostPixelColor = 0xFF5E3304L,
            useCustomReflector = true,
            reflectorColor = 0xFFFFB238L,
            shadowColor = 0xFF2B1600L,
            ghostOpacity = 0.07f
        ),
        LcdColorPreset(
            id = "indiglo_cyan",
            name = "Indiglo Cyan",
            subtitle = "Electroluminescent teal backlight",
            activePixelColor = 0xFF042636L,
            ghostPixelColor = 0xFF0B4B63L,
            useCustomReflector = true,
            reflectorColor = 0xFF56E8D8L,
            shadowColor = 0xFF03202EL,
            ghostOpacity = 0.07f
        ),
        LcdColorPreset(
            id = "oled_mint",
            name = "Night Mint",
            subtitle = "Inverted OLED dark screen & neon mint pixels",
            activePixelColor = 0xFF7CFFB2L,
            ghostPixelColor = 0xFF1F4F35L,
            useCustomReflector = true,
            reflectorColor = 0xFF0A140FL,
            shadowColor = 0xFF000000L,
            ghostOpacity = 0.09f,
            shadowOpacity = 0.05f
        ),
        LcdColorPreset(
            id = "virtual_crimson",
            name = "Crimson Virtual",
            subtitle = "Glowing red LED-style segments on obsidian",
            activePixelColor = 0xFFFF2A3CL,
            ghostPixelColor = 0xFF520B13L,
            useCustomReflector = true,
            reflectorColor = 0xFF140305L,
            shadowColor = 0xFF000000L,
            ghostOpacity = 0.09f,
            shadowOpacity = 0.05f
        ),
        LcdColorPreset(
            id = "eink_paper",
            name = "Paper e-Ink",
            subtitle = "Clean warm-white daylight paper contrast",
            activePixelColor = 0xFF1A1A1AL,
            ghostPixelColor = 0xFF555555L,
            useCustomReflector = true,
            reflectorColor = 0xFFF2EFE4L,
            shadowColor = 0xFF141414L,
            ghostOpacity = 0.04f
        ),
        LcdColorPreset(
            id = "material_you",
            name = "Material You",
            subtitle = "Adaptive wallpaper colors from Material 3 Expressive",
            activePixelColor = 0xFF0B4840L,
            ghostPixelColor = 0xFF0B4840L,
            useCustomReflector = true,
            reflectorColor = 0xFFC5ECE4L,
            shadowColor = 0xFF072E29L,
            ghostOpacity = 0.06f,
            useDynamicMaterialColor = true
        )
    )

    fun byId(id: String): LcdColorPreset = all.firstOrNull { it.id == id } ?: all.first()
}

fun Long.toComposeColor(): Color = Color(this.toInt())

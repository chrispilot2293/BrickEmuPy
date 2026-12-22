package com.brickemupy.android

import com.brickemupy.android.model.ControlDefaults
import com.brickemupy.android.model.GameCategory
import com.brickemupy.android.model.GameNameFormatter
import com.brickemupy.android.model.LcdColorPresets
import com.brickemupy.android.renderer.BrickSvgScene
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrickEmuUnitTest {

    @Test
    fun gameNameFormatter_formatsAndCategorizesAccurately() {
        assertEquals("E23 Plus Mark II 96-in-1", GameNameFormatter.formatTitle("E23PlusMarkII96in1.brick"))
        assertEquals(GameCategory.BRICK_GAMES, GameNameFormatter.categorize("Keychain55in1.brick", false))
        assertEquals(GameCategory.VIRTUAL_PETS, GameNameFormatter.categorize("Tamagotchi_v3_eu.brick", false))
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
}

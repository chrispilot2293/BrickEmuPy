package com.brickemupy.android.ui.screens

import android.graphics.Color as AndroidColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.brickemupy.android.model.LcdColorPresets
import com.brickemupy.android.model.LcdStyleConfig
import com.brickemupy.android.model.toComposeColor
import com.brickemupy.android.ui.EmulatorUiState
import com.brickemupy.android.ui.EmulatorViewModel
import kotlin.math.roundToInt

private enum class EditableColorSlot(val label: String) {
    ACTIVE_PIXEL("Active Pixels"),
    REFLECTOR("LCD Backlight"),
    GHOST_PIXEL("Ghost Pixels"),
    SHADOW("Drop Shadow")
}

private val QUICK_SWATCHES = listOf(
    0xFF141816L, 0xFF0F380FL, 0xFF0B4840L, 0xFF042636L,
    0xFF2B1600L, 0xFF4A0E2EL, 0xFF1B2A6BL, 0xFF7CFFB2L,
    0xFFFF2A3CL, 0xFFFFB238L, 0xFF56E8D8L, 0xFF8BAC0FL,
    0xFFC4CFA1L, 0xFFB8C4A8L, 0xFFF2EFE4L, 0xFF0A140FL
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LcdColorsScreen(
    uiState: EmulatorUiState,
    viewModel: EmulatorViewModel,
    modifier: Modifier = Modifier
) {
    val activeGame = uiState.activeGame
    var editGlobalDefault by remember(activeGame?.id) { mutableStateOf(activeGame == null) }
    val style = if (editGlobalDefault) uiState.prefs.lcdStyle else uiState.activeLcdStyle
    val hasPerDeviceOverride = activeGame != null && uiState.prefs.hasCustomLcdStyle(activeGame.id)
    val cs = MaterialTheme.colorScheme
    var selectedSlotIndex by remember { mutableIntStateOf(0) }
    val selectedSlot = EditableColorSlot.entries[selectedSlotIndex]

    fun updateStyle(transform: (LcdStyleConfig) -> LcdStyleConfig) {
        viewModel.updateLcdStyle(forGlobalDefault = editGlobalDefault, transform = transform)
    }

    val effectiveActiveColor = if (style.useDynamicMaterialColor) {
        cs.onPrimaryContainer
    } else {
        style.activePixelColor.toComposeColor()
    }
    val effectiveReflectorColor = if (style.useDynamicMaterialColor) {
        cs.primaryContainer
    } else if (style.useCustomReflector) {
        style.reflectorColor.toComposeColor()
    } else {
        Color(0xFFB8C4A8)
    }
    val effectiveGhostColor = if (style.useCustomGhostColor) {
        style.ghostPixelColor.toComposeColor()
    } else {
        effectiveActiveColor
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Column {
                Text("LCD Pixel Colors", style = MaterialTheme.typography.headlineMedium)
                Text(
                    text = if (!editGlobalDefault && activeGame != null) {
                        "Editing colors for ${activeGame.displayName} only."
                    } else {
                        "Editing default colors used by devices without custom settings."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurfaceVariant
                )
            }
        }

        // Per-Device vs Global Default Scope Card
        if (activeGame != null) {
            item {
                Card(
                    shape = MaterialTheme.shapes.extraLarge,
                    colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text("Color Profile Scope", style = MaterialTheme.typography.titleSmall)
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            FilterChip(
                                selected = !editGlobalDefault,
                                onClick = { editGlobalDefault = false },
                                label = {
                                    Text(
                                        if (hasPerDeviceOverride) "${activeGame.displayName} (Custom)"
                                        else activeGame.displayName
                                    )
                                }
                            )
                            FilterChip(
                                selected = editGlobalDefault,
                                onClick = { editGlobalDefault = true },
                                label = { Text("Default (Other Devices)") }
                            )
                        }
                        if (!editGlobalDefault) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (hasPerDeviceOverride) {
                                    androidx.compose.material3.OutlinedButton(
                                        onClick = { viewModel.resetActiveDeviceLcdStyle() }
                                    ) {
                                        Text("Use Default Colors")
                                    }
                                }
                                androidx.compose.material3.FilledTonalButton(
                                    onClick = { viewModel.applyActiveLcdStyleToDefault() }
                                ) {
                                    Text("Set as Default")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Live Brick LCD Preview Card
        item {
            LcdLivePreviewCard(
                activeColor = effectiveActiveColor,
                ghostColor = effectiveGhostColor,
                reflectorColor = effectiveReflectorColor,
                shadowColor = style.shadowColor.toComposeColor(),
                style = style
            )
        }

        // Curated Expressive Presets Grid
        item {
            Card(
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("LCD Color Presets", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(10.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        LcdColorPresets.all.forEach { preset ->
                            val selected = style.presetId == preset.id
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = if (selected) cs.primaryContainer else cs.surfaceContainerHigh,
                                border = if (selected) BorderStroke(2.dp, cs.primary) else null,
                                modifier = Modifier.clickable {
                                    updateStyle { cur -> preset.toConfig(cur) }
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(22.dp)
                                            .clip(CircleShape)
                                            .background(preset.reflectorColor.toComposeColor())
                                            .border(2.dp, preset.activePixelColor.toComposeColor(), CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(9.dp)
                                                .clip(RoundedCornerShape(2.dp))
                                                .background(preset.activePixelColor.toComposeColor())
                                        )
                                    }
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        text = preset.name,
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Full Custom HSV Color Picker Card
        item {
            val currentSlotArgb = when (selectedSlot) {
                EditableColorSlot.ACTIVE_PIXEL -> style.activePixelColor.toInt()
                EditableColorSlot.REFLECTOR -> style.reflectorColor.toInt()
                EditableColorSlot.GHOST_PIXEL -> style.ghostPixelColor.toInt()
                EditableColorSlot.SHADOW -> style.shadowColor.toInt()
            }

            fun applySlotColor(newArgb: Int) {
                val packed = (newArgb.toLong() and 0xFFFFFFFFL) or 0xFF000000L
                updateStyle { cur ->
                    when (selectedSlot) {
                        EditableColorSlot.ACTIVE_PIXEL -> cur.copy(
                            presetId = "custom",
                            useDynamicMaterialColor = false,
                            activePixelColor = packed
                        )
                        EditableColorSlot.REFLECTOR -> cur.copy(
                            presetId = "custom",
                            useDynamicMaterialColor = false,
                            useCustomReflector = true,
                            reflectorColor = packed
                        )
                        EditableColorSlot.GHOST_PIXEL -> cur.copy(
                            presetId = "custom",
                            useCustomGhostColor = true,
                            ghostPixelColor = packed
                        )
                        EditableColorSlot.SHADOW -> cur.copy(
                            presetId = "custom",
                            shadowColor = packed
                        )
                    }
                }
            }

            val hsv = remember(currentSlotArgb) {
                FloatArray(3).also { AndroidColor.colorToHSV(currentSlotArgb, it) }
            }

            Card(
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Custom Color Mixer", style = MaterialTheme.typography.titleMedium)
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Color(currentSlotArgb),
                            border = BorderStroke(1.dp, cs.outline)
                        ) {
                            val hex = String.format("#%06X", currentSlotArgb and 0xFFFFFF)
                            val isDark = AndroidColor.luminance(currentSlotArgb) < 0.45f
                            Text(
                                text = hex,
                                style = MaterialTheme.typography.labelLarge.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold
                                ),
                                color = if (isDark) Color.White else Color.Black,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        EditableColorSlot.entries.forEachIndexed { idx, slot ->
                            FilterChip(
                                selected = selectedSlotIndex == idx,
                                onClick = { selectedSlotIndex = idx },
                                label = { Text(slot.label) }
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    // Quick swatches
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        QUICK_SWATCHES.forEach { sw ->
                            val swInt = sw.toInt()
                            val isSelected = (currentSlotArgb and 0xFFFFFF) == (swInt and 0xFFFFFF)
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(Color(swInt))
                                    .border(
                                        width = if (isSelected) 3.dp else 1.dp,
                                        color = if (isSelected) cs.primary else cs.outlineVariant,
                                        shape = CircleShape
                                    )
                                    .clickable { applySlotColor(swInt) }
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    Text("Hue (${hsv[0].roundToInt()}°)", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = hsv[0],
                        onValueChange = { h ->
                            applySlotColor(AndroidColor.HSVToColor(floatArrayOf(h, hsv[1].coerceAtLeast(0.15f), hsv[2].coerceAtLeast(0.15f))))
                        },
                        valueRange = 0f..360f
                    )

                    Text("Saturation (${(hsv[1] * 100).roundToInt()}%)", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = hsv[1],
                        onValueChange = { s ->
                            applySlotColor(AndroidColor.HSVToColor(floatArrayOf(hsv[0], s, hsv[2])))
                        },
                        valueRange = 0f..1f
                    )

                    Text("Brightness (${(hsv[2] * 100).roundToInt()}%)", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = hsv[2],
                        onValueChange = { v ->
                            applySlotColor(AndroidColor.HSVToColor(floatArrayOf(hsv[0], hsv[1], v)))
                        },
                        valueRange = 0f..1f
                    )
                }
            }
        }

        // Optical LCD Effects Card
        item {
            Card(
                shape = MaterialTheme.shapes.extraLarge,
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("LCD Optics & Physics", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(10.dp))

                    SettingToggleRow(
                        title = "Full-Screen LCD Mode",
                        subtitle = "Expand the LCD display to fill the screen width without the device casing",
                        checked = uiState.prefs.fullScreenLcdMode,
                        onCheckedChange = { checked -> viewModel.setFullScreenLcdMode(checked) }
                    )

                    SettingToggleRow(
                        title = "Custom LCD Backlight Tint",
                        subtitle = "Tint the faceplate reflector with your chosen backlight color",
                        checked = style.useCustomReflector,
                        onCheckedChange = { checked ->
                            updateStyle { it.copy(useCustomReflector = checked) }
                        }
                    )

                    SettingToggleRow(
                        title = "LCD Drop Shadow",
                        subtitle = "Authentic liquid-crystal shadow depth on reflector",
                        checked = style.shadowEnabled,
                        onCheckedChange = { checked ->
                            updateStyle { it.copy(shadowEnabled = checked) }
                        }
                    )

                    Spacer(Modifier.height(6.dp))
                    Text("Motion Blur (${(style.motionBlur * 100).roundToInt()}%)", style = MaterialTheme.typography.labelLarge)
                    Slider(
                        value = style.motionBlur,
                        onValueChange = { v -> updateStyle { it.copy(motionBlur = v) } },
                        valueRange = 0f..0.90f
                    )

                    Text("Ghost Segment Visibility (${(style.ghostOpacity * 100).roundToInt()}%)", style = MaterialTheme.typography.labelLarge)
                    Slider(
                        value = style.ghostOpacity,
                        onValueChange = { v -> updateStyle { it.copy(ghostOpacity = v) } },
                        valueRange = 0f..0.35f
                    )

                    Text("Pixel Ink Contrast (${(style.pixelContrast * 100).roundToInt()}%)", style = MaterialTheme.typography.labelLarge)
                    Slider(
                        value = style.pixelContrast,
                        onValueChange = { v -> updateStyle { it.copy(pixelContrast = v) } },
                        valueRange = 0.55f..1.0f
                    )

                    if (style.shadowEnabled) {
                        Text("Shadow Depth (${style.shadowOffset.roundToInt()} px)", style = MaterialTheme.typography.labelLarge)
                        Slider(
                            value = style.shadowOffset,
                            onValueChange = { v -> updateStyle { it.copy(shadowOffset = v) } },
                            valueRange = 1f..14f
                        )
                    }
                }
            }
        }

        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun LcdLivePreviewCard(
    activeColor: Color,
    ghostColor: Color,
    reflectorColor: Color,
    shadowColor: Color,
    style: LcdStyleConfig
) {
    // Classic tetromino / brick matrix pattern for instant visual preview
    val pattern = remember {
        listOf(
            "000100000100",
            "001110001110",
            "000000000100",
            "110001100000",
            "110011000011",
            "111111101111"
        )
    }

    Card(
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Live LCD Matrix Preview",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(148.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(reflectorColor)
                    .border(2.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(18.dp))
                    .padding(12.dp)
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val cols = 12
                    val rows = 6
                    val cellW = size.width / cols
                    val cellH = size.height / rows
                    val cell = minOf(cellW, cellH)
                    val startX = (size.width - cell * cols) * 0.5f
                    val startY = (size.height - cell * rows) * 0.5f
                    val pad = cell * 0.10f
                    val outerSize = cell - pad * 2f
                    val innerInset = outerSize * 0.22f
                    val shadowDx = if (style.shadowEnabled) style.shadowOffset * 0.55f else 0f

                    for (r in 0 until rows) {
                        for (c in 0 until cols) {
                            val isLit = pattern[r][c] == '1'
                            val x = startX + c * cell + pad
                            val y = startY + r * cell + pad

                            if (isLit) {
                                if (shadowDx > 0.2f) {
                                    drawRoundRect(
                                        color = shadowColor.copy(alpha = style.shadowOpacity),
                                        topLeft = Offset(x + shadowDx, y + shadowDx),
                                        size = Size(outerSize, outerSize),
                                        cornerRadius = CornerRadius(3f, 3f)
                                    )
                                }
                                drawRoundRect(
                                    color = activeColor.copy(alpha = style.pixelContrast),
                                    topLeft = Offset(x, y),
                                    size = Size(outerSize, outerSize),
                                    cornerRadius = CornerRadius(3f, 3f),
                                    style = Stroke(width = outerSize * 0.13f)
                                )
                                drawRoundRect(
                                    color = activeColor.copy(alpha = style.pixelContrast),
                                    topLeft = Offset(x + innerInset, y + innerInset),
                                    size = Size(outerSize - innerInset * 2f, outerSize - innerInset * 2f),
                                    cornerRadius = CornerRadius(2f, 2f)
                                )
                            } else if (style.ghostOpacity > 0.005f) {
                                drawRoundRect(
                                    color = ghostColor.copy(alpha = style.ghostOpacity),
                                    topLeft = Offset(x, y),
                                    size = Size(outerSize, outerSize),
                                    cornerRadius = CornerRadius(3f, 3f),
                                    style = Stroke(width = outerSize * 0.12f)
                                )
                                drawRoundRect(
                                    color = ghostColor.copy(alpha = style.ghostOpacity),
                                    topLeft = Offset(x + innerInset, y + innerInset),
                                    size = Size(outerSize - innerInset * 2f, outerSize - innerInset * 2f),
                                    cornerRadius = CornerRadius(2f, 2f)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

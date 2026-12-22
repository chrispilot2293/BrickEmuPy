package com.brickemupy.android.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.OpenWith
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.brickemupy.android.model.ButtonOverlaySpec
import com.brickemupy.android.model.ControlShape
import com.brickemupy.android.model.GameControlProfile
import com.brickemupy.android.model.GlobalControlSettings
import kotlin.math.roundToInt

/**
 * Floating customizable on-screen gamepad overlay with both multi-touch Play Mode
 * and interactive drag-and-drop Layout Editor Mode.
 */
@Composable
fun CustomizableOverlayControls(
    profile: GameControlProfile,
    settings: GlobalControlSettings,
    pressedButtonIds: Set<String>,
    isEditMode: Boolean,
    selectedButtonId: String?,
    onPress: (String) -> Unit,
    onRelease: (String) -> Unit,
    onSelectEditButton: (String) -> Unit,
    onUpdateButton: (String, (ButtonOverlaySpec) -> ButtonOverlaySpec) -> Unit,
    onFinishEdit: () -> Unit,
    onResetLayout: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val parentWidthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val parentHeightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)

        val visibleButtons = if (isEditMode) profile.buttons else profile.buttons.filter { it.visible }

        for (btn in visibleButtons) {
            val baseDp = 58.dp
            val totalScale = (btn.sizeScale * settings.overlayScale).coerceIn(0.55f, 2.1f)
            val widthDp = if (btn.shape == ControlShape.PILL) baseDp * 1.48f * totalScale else baseDp * totalScale
            val heightDp = if (btn.shape == ControlShape.PILL) baseDp * 0.68f * totalScale else baseDp * totalScale

            val widthPx = with(density) { widthDp.toPx() }
            val heightPx = with(density) { heightDp.toPx() }

            val offsetX = (btn.xFraction * parentWidthPx - widthPx * 0.5f)
                .coerceIn(0f, (parentWidthPx - widthPx).coerceAtLeast(0f))
            val offsetY = (btn.yFraction * parentHeightPx - heightPx * 0.5f)
                .coerceIn(0f, (parentHeightPx - heightPx).coerceAtLeast(0f))

            val isPressed = btn.buttonId in pressedButtonIds
            val isSelected = isEditMode && btn.buttonId == selectedButtonId

            val animatedScale by animateFloatAsState(
                targetValue = when {
                    isPressed -> 0.89f
                    isSelected -> 1.07f
                    else -> 1.0f
                },
                animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
                label = "btnScale"
            )

            val shape = controlShapeToCompose(btn.shape)
            val alpha = when {
                isEditMode && !btn.visible -> 0.35f
                isEditMode -> 0.92f
                else -> settings.overlayOpacity.coerceIn(0.2f, 1.0f)
            }

            val containerColor = when {
                isSelected -> MaterialTheme.colorScheme.tertiaryContainer
                isPressed -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.surfaceContainerHigh
            }
            val contentColor = when {
                isSelected -> MaterialTheme.colorScheme.onTertiaryContainer
                isPressed -> MaterialTheme.colorScheme.onPrimary
                else -> MaterialTheme.colorScheme.onSurface
            }
            val borderColor = when {
                isSelected -> MaterialTheme.colorScheme.tertiary
                isPressed -> MaterialTheme.colorScheme.primaryContainer
                else -> MaterialTheme.colorScheme.outline.copy(alpha = 0.65f)
            }

            val interactionModifier = if (isEditMode) {
                Modifier.pointerInput(btn.buttonId, parentWidthPx, parentHeightPx) {
                    detectDragGestures(
                        onDragStart = { onSelectEditButton(btn.buttonId) },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            onUpdateButton(btn.buttonId) { cur ->
                                val nx = (cur.xFraction + dragAmount.x / parentWidthPx).coerceIn(0.06f, 0.94f)
                                val ny = (cur.yFraction + dragAmount.y / parentHeightPx).coerceIn(0.10f, 0.94f)
                                cur.copy(xFraction = nx, yFraction = ny)
                            }
                        }
                    )
                }
            } else {
                Modifier.pointerInput(btn.buttonId) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        onPress(btn.buttonId)
                        try {
                            waitForUpOrCancellation()
                        } finally {
                            onRelease(btn.buttonId)
                        }
                    }
                }
            }

            Surface(
                modifier = Modifier
                    .offset { IntOffset(offsetX.roundToInt(), offsetY.roundToInt()) }
                    .size(width = widthDp, height = heightDp)
                    .scale(animatedScale)
                    .alpha(alpha)
                    .clip(shape)
                    .then(interactionModifier),
                shape = shape,
                color = containerColor,
                contentColor = contentColor,
                tonalElevation = if (isPressed) 8.dp else 4.dp,
                shadowElevation = if (isPressed) 2.dp else 6.dp,
                border = BorderStroke(if (isSelected) 2.5.dp else 1.5.dp, borderColor),
                onClick = if (isEditMode) {
                    { onSelectEditButton(btn.buttonId) }
                } else {
                    {}
                },
                enabled = isEditMode
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                    Text(
                        text = btn.label,
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontSize = (13f * totalScale).coerceIn(10f, 20f).sp,
                            fontWeight = FontWeight.ExtraBold
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Floating Expressive Editor Card at top during Drag-to-Edit Layout Mode
        if (isEditMode) {
            val selected = profile.buttons.firstOrNull { it.buttonId == selectedButtonId }
                ?: profile.buttons.firstOrNull()

            Card(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 12.dp, vertical = 10.dp)
                    .fillMaxWidth(),
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.96f)
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.OpenWith,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(
                                    text = "Edit Controls Layout",
                                    style = MaterialTheme.typography.titleSmall
                                )
                                Text(
                                    text = if (selected != null) "Selected: ${selected.buttonId} — drag any button" else "Drag any button to reposition",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilledTonalIconButton(onClick = onResetLayout) {
                                Icon(Icons.Rounded.RestartAlt, contentDescription = "Reset layout")
                            }
                            FilledTonalButton(onClick = onFinishEdit) {
                                Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Done")
                            }
                        }
                    }

                    if (selected != null) {
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "Size ${(selected.sizeScale * 100).roundToInt()}%",
                                style = MaterialTheme.typography.labelMedium
                            )
                            Slider(
                                value = selected.sizeScale,
                                onValueChange = { v ->
                                    onUpdateButton(selected.buttonId) { it.copy(sizeScale = v) }
                                },
                                valueRange = 0.6f..1.8f,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(horizontal = 10.dp)
                            )
                            FilledTonalIconButton(
                                onClick = {
                                    onUpdateButton(selected.buttonId) { it.copy(visible = !it.visible) }
                                }
                            ) {
                                Icon(
                                    imageVector = if (selected.visible) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                                    contentDescription = "Toggle visibility"
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            ControlShape.entries.forEach { shapeOpt ->
                                FilterChip(
                                    selected = selected.shape == shapeOpt,
                                    onClick = {
                                        onUpdateButton(selected.buttonId) { it.copy(shape = shapeOpt) }
                                    },
                                    label = { Text(shapeOpt.displayName, maxLines = 1) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

fun controlShapeToCompose(shape: ControlShape): Shape = when (shape) {
    ControlShape.CIRCLE -> CircleShape
    ControlShape.ROUNDED_SQUARE -> RoundedCornerShape(14.dp)
    ControlShape.PILL -> RoundedCornerShape(50)
    ControlShape.SQUIRCLE -> RoundedCornerShape(22.dp)
}

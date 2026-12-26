package com.brickemupy.android.model

import android.view.KeyEvent
import kotlinx.serialization.Serializable

@Serializable
enum class ControlShape(val displayName: String) {
    CIRCLE("Circle"),
    ROUNDED_SQUARE("Rounded"),
    PILL("Pill"),
    SQUIRCLE("Expressive")
}

@Serializable
enum class HapticStrength(val displayName: String, val durationMs: Long, val amplitude: Int) {
    OFF("Off", 0L, 0),
    LIGHT("Light", 10L, 70),
    MEDIUM("Crisp", 16L, 145),
    STRONG("Strong", 26L, 235)
}

@Serializable
data class ButtonOverlaySpec(
    val buttonId: String,
    val label: String,
    val xFraction: Float,
    val yFraction: Float,
    val sizeScale: Float = 1.0f,
    val shape: ControlShape = ControlShape.CIRCLE,
    val visible: Boolean = true
)

@Serializable
data class GameControlProfile(
    val gameId: String,
    val buttons: List<ButtonOverlaySpec> = emptyList(),
    val keyBindings: Map<String, Int> = emptyMap()
)

@Serializable
data class GlobalControlSettings(
    val directFaceplateTouch: Boolean = true,
    val showOverlayControls: Boolean = false,
    val showFaceplateHitboxes: Boolean = false,
    val faceplateHitboxPadding: Float = 0.18f,
    val overlayOpacity: Float = 0.80f,
    val overlayScale: Float = 1.0f,
    val hapticStrength: HapticStrength = HapticStrength.MEDIUM,
    val slideAcrossButtons: Boolean = true
)

object ControlDefaults {

    fun friendlyLabel(buttonId: String): String {
        val clean = buttonId.removePrefix("btn").removePrefix("BTN").removePrefix("_")
        val lower = clean.lowercase()
        return when {
            lower == "left" -> "◀"
            lower == "right" -> "▶"
            lower == "up" -> "▲"
            lower == "down" -> "▼"
            lower.contains("rotate") || lower.contains("action") -> "ROT"
            lower.contains("start") && lower.contains("pause") -> "P/S"
            lower.contains("on") && lower.contains("off") -> "PWR"
            lower.contains("on") && lower.contains("pause") -> "P/O"
            lower.contains("pause") -> "PAUSE"
            lower.contains("start") -> "START"
            lower.contains("reset") -> "RST"
            lower.contains("sound") || lower.contains("mute") -> "SND"
            lower.contains("select") -> "SEL"
            lower.contains("mode") -> "MODE"
            lower.contains("time") || lower.contains("clock") -> "CLK"
            lower == "dialup" -> "DIAL+"
            lower == "dialdown" -> "DIAL-"
            lower == "dialpress" -> "DIAL"
            lower == "nfc" -> "NFC"
            lower.contains("fire") || lower.contains("shoot") -> "FIRE"
            lower.contains("jump") -> "JMP"
            clean.length <= 4 -> clean.uppercase()
            else -> clean.take(4).uppercase()
        }
    }

    fun buildDefaultProfile(gameId: String, buttonIds: List<String>): GameControlProfile {
        val dpad = mutableListOf<String>()
        val actions = mutableListOf<String>()
        val utility = mutableListOf<String>()

        for (id in buttonIds) {
            val l = id.lowercase()
            when {
                l.contains("left") || l.contains("right") || l.contains("up") || l.contains("down") -> dpad.add(id)
                l.contains("reset") || l.contains("sound") || l.contains("mute") ||
                    l.contains("onoff") || l.contains("power") || l.contains("pause") ||
                    l.contains("time") || l.contains("clock") || l.contains("mode") ||
                    l.contains("select") || l.contains("game") || l.contains("level") ||
                    l.contains("speed") -> utility.add(id)
                else -> actions.add(id)
            }
        }

        val specs = mutableListOf<ButtonOverlaySpec>()

        // Ergonomic left-hand D-pad cluster
        val dpadCenterX = 0.21f
        val dpadCenterY = 0.78f
        val dpadSpreadX = 0.12f
        val dpadSpreadY = 0.085f
        for (id in dpad) {
            val l = id.lowercase()
            val (x, y) = when {
                l.contains("left") -> dpadCenterX - dpadSpreadX to dpadCenterY
                l.contains("right") -> dpadCenterX + dpadSpreadX to dpadCenterY
                l.contains("up") -> dpadCenterX to dpadCenterY - dpadSpreadY
                l.contains("down") -> dpadCenterX to dpadCenterY + dpadSpreadY
                else -> dpadCenterX to dpadCenterY
            }
            specs.add(
                ButtonOverlaySpec(
                    buttonId = id,
                    label = friendlyLabel(id),
                    xFraction = x.coerceIn(0.08f, 0.92f),
                    yFraction = y.coerceIn(0.15f, 0.92f),
                    sizeScale = 1.05f,
                    shape = ControlShape.SQUIRCLE
                )
            )
        }

        // Ergonomic right-hand Action buttons
        val actCount = actions.size
        actions.forEachIndexed { idx, id ->
            val (x, y, scale) = when (actCount) {
                1 -> Triple(0.80f, 0.78f, 1.35f)
                2 -> if (idx == 0) Triple(0.72f, 0.82f, 1.15f) else Triple(0.86f, 0.73f, 1.15f)
                3 -> when (idx) {
                    0 -> Triple(0.67f, 0.83f, 1.05f)
                    1 -> Triple(0.79f, 0.76f, 1.05f)
                    else -> Triple(0.89f, 0.83f, 1.05f)
                }
                else -> {
                    val col = idx % 2
                    val row = idx / 2
                    Triple(0.71f + col * 0.16f, 0.71f + row * 0.10f, 0.95f)
                }
            }
            specs.add(
                ButtonOverlaySpec(
                    buttonId = id,
                    label = friendlyLabel(id),
                    xFraction = x.coerceIn(0.08f, 0.92f),
                    yFraction = y.coerceIn(0.15f, 0.92f),
                    sizeScale = scale,
                    shape = ControlShape.CIRCLE
                )
            )
        }

        // Top/bottom utility pill row
        val utilCount = utility.size.coerceAtLeast(1)
        utility.forEachIndexed { idx, id ->
            val spacing = 0.76f / utilCount.coerceAtLeast(1)
            val x = if (utilCount == 1) 0.50f else (0.14f + spacing * (idx + 0.5f))
            specs.add(
                ButtonOverlaySpec(
                    buttonId = id,
                    label = friendlyLabel(id),
                    xFraction = x.coerceIn(0.10f, 0.90f),
                    yFraction = 0.92f,
                    sizeScale = 0.78f,
                    shape = ControlShape.PILL
                )
            )
        }

        // Default hardware keyboard + Bluetooth/USB gamepad bindings
        val keyBindings = mutableMapOf<String, Int>()
        val fallbackActionKeys = listOf(
            KeyEvent.KEYCODE_BUTTON_A,
            KeyEvent.KEYCODE_BUTTON_B,
            KeyEvent.KEYCODE_BUTTON_X,
            KeyEvent.KEYCODE_BUTTON_Y,
            KeyEvent.KEYCODE_SPACE,
            KeyEvent.KEYCODE_ENTER
        )
        var actionKeyIdx = 0
        for (id in buttonIds) {
            val l = id.lowercase()
            val code = when {
                l.contains("left") -> KeyEvent.KEYCODE_DPAD_LEFT
                l.contains("right") -> KeyEvent.KEYCODE_DPAD_RIGHT
                l.contains("up") -> KeyEvent.KEYCODE_DPAD_UP
                l.contains("down") -> KeyEvent.KEYCODE_DPAD_DOWN
                l.contains("rotate") || l.contains("fire") || l.contains("jump") || l.contains("action") ->
                    KeyEvent.KEYCODE_BUTTON_A
                l.contains("start") || l.contains("pause") -> KeyEvent.KEYCODE_BUTTON_START
                l.contains("select") || l.contains("mode") -> KeyEvent.KEYCODE_BUTTON_SELECT
                l.contains("reset") -> KeyEvent.KEYCODE_R
                l.contains("sound") || l.contains("mute") -> KeyEvent.KEYCODE_M
                l.contains("onoff") || l.contains("power") -> KeyEvent.KEYCODE_P
                l == "btna" || l == "a" -> KeyEvent.KEYCODE_BUTTON_A
                l == "btnb" || l == "b" -> KeyEvent.KEYCODE_BUTTON_B
                l == "btnc" || l == "c" -> KeyEvent.KEYCODE_BUTTON_X
                else -> fallbackActionKeys.getOrElse(actionKeyIdx++) { KeyEvent.KEYCODE_UNKNOWN }
            }
            if (code != KeyEvent.KEYCODE_UNKNOWN) {
                keyBindings[id] = code
            }
        }

        return GameControlProfile(
            gameId = gameId,
            buttons = specs,
            keyBindings = keyBindings
        )
    }

    fun keyCodeDisplayName(keyCode: Int): String {
        if (keyCode == KeyEvent.KEYCODE_UNKNOWN || keyCode == 0) return "Unbound"
        return KeyEvent.keyCodeToString(keyCode)
            .removePrefix("KEYCODE_")
            .replace("BUTTON_", "PAD ")
            .replace("DPAD_", "D-PAD ")
            .replace('_', ' ')
    }

    /**
     * Maps any handheld's button list to classic 3-button (A, B, C) roles for Wear OS swipe/tap
     * controls and Watch Face interaction, skipping non-tactile screen tap sensors (screenFrame).
     */
    fun resolveAbcButtons(buttonIds: List<String>): Triple<String?, String?, String?> {
        val candidates = buttonIds.filterNot { it.equals("screenFrame", ignoreCase = true) }
        if (candidates.isEmpty()) return Triple(null, null, null)

        val used = mutableSetOf<String>()
        fun pickExactOrContains(exact: List<String>, contains: List<String>): String? {
            exact.forEach { key ->
                candidates.firstOrNull { it.equals(key, ignoreCase = true) && it !in used }?.let {
                    used.add(it)
                    return it
                }
            }
            contains.forEach { key ->
                candidates.firstOrNull { it.lowercase().contains(key) && it !in used }?.let {
                    used.add(it)
                    return it
                }
            }
            return null
        }

        val btnA = pickExactOrContains(
            exact = listOf("btnA", "btnLeft", "btnTop", "btnSelect", "btnMode"),
            contains = listOf("left", "select", "mode", "top")
        )
        val btnB = pickExactOrContains(
            exact = listOf("btnB", "btnCenter", "btnEnter", "btnRotate", "btnAction", "btnStart"),
            contains = listOf("center", "middle", "enter", "rotate", "action", "fire", "start", "down")
        )
        val btnC = pickExactOrContains(
            exact = listOf("btnC", "btnRight", "btnBottom", "btnCancel", "btnExit", "btnEsc"),
            contains = listOf("right", "cancel", "exit", "esc", "bottom", "reset")
        )

        val remaining = candidates.filter { it !in used }
        var remIdx = 0
        val finalA = btnA ?: remaining.getOrNull(remIdx++)
        val finalB = btnB ?: remaining.getOrNull(remIdx++)
        val finalC = btnC ?: remaining.getOrNull(remIdx)
        return Triple(finalA, finalB, finalC)
    }

    /**
     * Resolves the shell tap / piezo vibration sensor button ID on supported virtual pets
     * (e.g. Tamagotchi Angel, Umino/Ocean, Morino/Forest, Genjintch -> "screenFrame",
     * D-Tector -> "btnSensor").
     */
    fun resolveShellTapSensor(buttonIds: List<String>): String? {
        return buttonIds.firstOrNull { it.equals("screenFrame", ignoreCase = true) }
            ?: buttonIds.firstOrNull { it.equals("btnSensor", ignoreCase = true) }
    }
}

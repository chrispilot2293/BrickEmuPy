package com.brickemupy.android.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.brickemupy.android.model.ControlDefaults
import com.brickemupy.android.model.GameControlProfile
import com.brickemupy.android.model.GlobalControlSettings
import com.brickemupy.android.model.LcdStyleConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val Context.dataStore by preferencesDataStore(name = "brickemupy_settings")

@Serializable
data class CustomTamaSession(
    val sessionId: String,
    val baseEntryId: String,
    val modelGroupId: String,
    val label: String,
    val variantKey: String = "",
    val colorDeviceKey: String? = null,
    val defaultShellAsset: String? = null
)

data class AppPreferencesState(
    val lastGameId: String = "5309350f-016e-420a-b04d-38dca5d5a303",
    val lcdStyle: LcdStyleConfig = LcdStyleConfig(),
    val deviceLcdStyles: Map<String, LcdStyleConfig> = emptyMap(),
    val globalControls: GlobalControlSettings = GlobalControlSettings(),
    val controlProfiles: Map<String, GameControlProfile> = emptyMap(),
    val audioMuted: Boolean = false,
    val audioVolume: Float = 0.85f,
    val emulationSpeed: Float = 1.0f,
    val romOverrides: Map<String, String> = emptyMap(),
    val soundRomOverrides: Map<String, String> = emptyMap(),
    val deviceShellOverrides: Map<String, String> = emptyMap(),
    val deviceVdpPaths: Map<String, String> = emptyMap(),
    val systemFolderUri: String? = null,
    val importedBrickIds: Set<String> = emptySet(),
    val themeMode: String = "system",
    val useDynamicColor: Boolean = true,
    val autoSyncClock: Boolean = true,
    val fullScreenLcdMode: Boolean = false,
    val autoSyncWearOs: Boolean = true,
    val playUiCollapsed: Boolean = false,
    val keepRunningScreenOff: Boolean = false,
    val keepColorDisplayAwake: Boolean = false,
    val attentionCallNotifications: Boolean = false,
    val customSessions: List<CustomTamaSession> = emptyList()
) {
    companion object {
        const val E23_BRICK_GAME_ID = "5309350f-016e-420a-b04d-38dca5d5a303"
    }

    fun vdpPathsFor(gameId: String?): List<String> {
        if (gameId.isNullOrBlank()) return emptyList()
        val raw = deviceVdpPaths[gameId] ?: return emptyList()
        return raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun lcdStyleFor(gameId: String?): LcdStyleConfig {
        if (gameId != null) {
            deviceLcdStyles[gameId]?.let { return it }
            if (gameId == E23_BRICK_GAME_ID) {
                return lcdStyle.copy(shadowEnabled = false)
            }
        }
        return lcdStyle
    }

    fun hasCustomLcdStyle(gameId: String?): Boolean =
        gameId != null && gameId in deviceLcdStyles

    fun profileFor(gameId: String, buttonIds: List<String>): GameControlProfile {
        val saved = controlProfiles[gameId]
        if (saved != null && saved.buttons.isNotEmpty()) {
            // Ensure any newly discovered buttons are also included
            val existingIds = saved.buttons.map { it.buttonId }.toSet()
            val missing = buttonIds.filter { it !in existingIds }
            if (missing.isEmpty()) return saved
            val defaults = ControlDefaults.buildDefaultProfile(gameId, buttonIds)
            val added = defaults.buttons.filter { it.buttonId in missing }
            return saved.copy(buttons = saved.buttons + added)
        }
        return ControlDefaults.buildDefaultProfile(gameId, buttonIds)
    }
}

class SettingsStore(private val context: Context) {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private object Keys {
        val LAST_GAME_ID = stringPreferencesKey("last_game_id")
        val LCD_STYLE_JSON = stringPreferencesKey("lcd_style_json")
        val DEVICE_LCD_STYLES_JSON = stringPreferencesKey("device_lcd_styles_json")
        val GLOBAL_CONTROLS_JSON = stringPreferencesKey("global_controls_json")
        val CONTROL_PROFILES_JSON = stringPreferencesKey("control_profiles_json")
        val AUDIO_MUTED = booleanPreferencesKey("audio_muted")
        val AUDIO_VOLUME = floatPreferencesKey("audio_volume")
        val EMULATION_SPEED = floatPreferencesKey("emulation_speed")
        val ROM_OVERRIDES_JSON = stringPreferencesKey("rom_overrides_json")
        val SOUND_ROM_OVERRIDES_JSON = stringPreferencesKey("sound_rom_overrides_json")
        val DEVICE_SHELL_OVERRIDES_JSON = stringPreferencesKey("device_shell_overrides_json")
        val DEVICE_VDP_PATHS_JSON = stringPreferencesKey("device_vdp_paths_json")
        val SYSTEM_FOLDER_URI = stringPreferencesKey("system_folder_uri")
        val IMPORTED_BRICK_IDS = stringSetPreferencesKey("imported_brick_ids")
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val USE_DYNAMIC_COLOR = booleanPreferencesKey("use_dynamic_color")
        val AUTO_SYNC_CLOCK = booleanPreferencesKey("auto_sync_clock")
        val FULL_SCREEN_LCD = booleanPreferencesKey("full_screen_lcd")
        val AUTO_SYNC_WEAR_OS = booleanPreferencesKey("auto_sync_wear_os")
        val PLAY_UI_COLLAPSED = booleanPreferencesKey("play_ui_collapsed")
        val KEEP_RUNNING_SCREEN_OFF = booleanPreferencesKey("keep_running_screen_off")
        val KEEP_COLOR_DISPLAY_AWAKE = booleanPreferencesKey("keep_color_display_awake")
        val ATTENTION_CALL_NOTIFICATIONS = booleanPreferencesKey("attention_call_notifications")
        val CUSTOM_SESSIONS_JSON = stringPreferencesKey("custom_sessions_json")
    }

    val stateFlow: Flow<AppPreferencesState> = context.dataStore.data.map { prefs ->
        val lcdStyle = prefs[Keys.LCD_STYLE_JSON]?.let {
            runCatching { json.decodeFromString<LcdStyleConfig>(it) }.getOrNull()
        } ?: LcdStyleConfig()

        val deviceLcdStyles = prefs[Keys.DEVICE_LCD_STYLES_JSON]?.let {
            runCatching { json.decodeFromString<Map<String, LcdStyleConfig>>(it) }.getOrNull()
        } ?: emptyMap()

        val globalControls = prefs[Keys.GLOBAL_CONTROLS_JSON]?.let {
            runCatching { json.decodeFromString<GlobalControlSettings>(it) }.getOrNull()
        } ?: GlobalControlSettings()

        val profiles = prefs[Keys.CONTROL_PROFILES_JSON]?.let {
            runCatching { json.decodeFromString<Map<String, GameControlProfile>>(it) }.getOrNull()
        } ?: emptyMap()

        val romOverrides = prefs[Keys.ROM_OVERRIDES_JSON]?.let {
            runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
        } ?: emptyMap()

        val soundRomOverrides = prefs[Keys.SOUND_ROM_OVERRIDES_JSON]?.let {
            runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
        } ?: emptyMap()

        val deviceShellOverrides = prefs[Keys.DEVICE_SHELL_OVERRIDES_JSON]?.let {
            runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
        } ?: emptyMap()

        val deviceVdpPaths = prefs[Keys.DEVICE_VDP_PATHS_JSON]?.let {
            runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
        } ?: emptyMap()

        val customSessions = prefs[Keys.CUSTOM_SESSIONS_JSON]?.let {
            runCatching { json.decodeFromString<List<CustomTamaSession>>(it) }.getOrNull()
        } ?: emptyList()

        AppPreferencesState(
            lastGameId = prefs[Keys.LAST_GAME_ID] ?: "5309350f-016e-420a-b04d-38dca5d5a303",
            lcdStyle = lcdStyle,
            deviceLcdStyles = deviceLcdStyles,
            globalControls = globalControls,
            controlProfiles = profiles,
            audioMuted = prefs[Keys.AUDIO_MUTED] ?: false,
            audioVolume = prefs[Keys.AUDIO_VOLUME] ?: 0.85f,
            emulationSpeed = prefs[Keys.EMULATION_SPEED] ?: 1.0f,
            romOverrides = romOverrides,
            soundRomOverrides = soundRomOverrides,
            deviceShellOverrides = deviceShellOverrides,
            deviceVdpPaths = deviceVdpPaths,
            systemFolderUri = prefs[Keys.SYSTEM_FOLDER_URI],
            importedBrickIds = prefs[Keys.IMPORTED_BRICK_IDS] ?: emptySet(),
            themeMode = prefs[Keys.THEME_MODE] ?: "system",
            useDynamicColor = prefs[Keys.USE_DYNAMIC_COLOR] ?: true,
            autoSyncClock = prefs[Keys.AUTO_SYNC_CLOCK] ?: true,
            fullScreenLcdMode = prefs[Keys.FULL_SCREEN_LCD] ?: false,
            autoSyncWearOs = prefs[Keys.AUTO_SYNC_WEAR_OS] ?: true,
            playUiCollapsed = prefs[Keys.PLAY_UI_COLLAPSED] ?: false,
            keepRunningScreenOff = prefs[Keys.KEEP_RUNNING_SCREEN_OFF] ?: false,
            keepColorDisplayAwake = prefs[Keys.KEEP_COLOR_DISPLAY_AWAKE] ?: false,
            attentionCallNotifications = prefs[Keys.ATTENTION_CALL_NOTIFICATIONS] ?: false,
            customSessions = customSessions
        )
    }

    suspend fun setLastGameId(gameId: String) {
        context.dataStore.edit { it[Keys.LAST_GAME_ID] = gameId }
    }

    suspend fun updateLcdStyle(style: LcdStyleConfig) {
        context.dataStore.edit { it[Keys.LCD_STYLE_JSON] = json.encodeToString(style) }
    }

    suspend fun updateDeviceLcdStyle(gameId: String, style: LcdStyleConfig) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.DEVICE_LCD_STYLES_JSON]?.let {
                runCatching { json.decodeFromString<Map<String, LcdStyleConfig>>(it) }.getOrNull()
            }?.toMutableMap() ?: mutableMapOf()
            current[gameId] = style
            prefs[Keys.DEVICE_LCD_STYLES_JSON] = json.encodeToString(current)
        }
    }

    suspend fun resetDeviceLcdStyle(gameId: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.DEVICE_LCD_STYLES_JSON]?.let {
                runCatching { json.decodeFromString<Map<String, LcdStyleConfig>>(it) }.getOrNull()
            }?.toMutableMap() ?: mutableMapOf()
            current.remove(gameId)
            prefs[Keys.DEVICE_LCD_STYLES_JSON] = json.encodeToString(current)
        }
    }

    suspend fun updateGlobalControls(settings: GlobalControlSettings) {
        context.dataStore.edit { it[Keys.GLOBAL_CONTROLS_JSON] = json.encodeToString(settings) }
    }

    suspend fun saveControlProfile(profile: GameControlProfile) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.CONTROL_PROFILES_JSON]?.let {
                runCatching { json.decodeFromString<Map<String, GameControlProfile>>(it) }.getOrNull()
            }?.toMutableMap() ?: mutableMapOf()
            current[profile.gameId] = profile
            prefs[Keys.CONTROL_PROFILES_JSON] = json.encodeToString(current)
        }
    }

    suspend fun resetControlProfile(gameId: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.CONTROL_PROFILES_JSON]?.let {
                runCatching { json.decodeFromString<Map<String, GameControlProfile>>(it) }.getOrNull()
            }?.toMutableMap() ?: mutableMapOf()
            current.remove(gameId)
            prefs[Keys.CONTROL_PROFILES_JSON] = json.encodeToString(current)
        }
    }

    suspend fun setAudioMuted(muted: Boolean) {
        context.dataStore.edit { it[Keys.AUDIO_MUTED] = muted }
    }

    suspend fun setAudioVolume(volume: Float) {
        context.dataStore.edit { it[Keys.AUDIO_VOLUME] = volume.coerceIn(0f, 1f) }
    }

    suspend fun setEmulationSpeed(speed: Float) {
        context.dataStore.edit { it[Keys.EMULATION_SPEED] = speed.coerceIn(0.25f, 4f) }
    }

    suspend fun setRomOverride(gameId: String, filePath: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.ROM_OVERRIDES_JSON]?.let {
                runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
            }?.toMutableMap() ?: mutableMapOf()
            current[gameId] = filePath
            prefs[Keys.ROM_OVERRIDES_JSON] = json.encodeToString(current)
        }
    }

    suspend fun setSoundRomOverride(gameId: String, filePath: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.SOUND_ROM_OVERRIDES_JSON]?.let {
                runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
            }?.toMutableMap() ?: mutableMapOf()
            current[gameId] = filePath
            prefs[Keys.SOUND_ROM_OVERRIDES_JSON] = json.encodeToString(current)
        }
    }

    suspend fun setSystemFolderUri(uriString: String?) {
        context.dataStore.edit { prefs ->
            if (uriString.isNullOrBlank()) {
                prefs.remove(Keys.SYSTEM_FOLDER_URI)
            } else {
                prefs[Keys.SYSTEM_FOLDER_URI] = uriString
            }
        }
    }

    suspend fun setThemeMode(mode: String) {
        context.dataStore.edit { it[Keys.THEME_MODE] = mode }
    }

    suspend fun setUseDynamicColor(enabled: Boolean) {
        context.dataStore.edit { it[Keys.USE_DYNAMIC_COLOR] = enabled }
    }

    suspend fun setAutoSyncClock(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_SYNC_CLOCK] = enabled }
    }

    suspend fun setFullScreenLcdMode(enabled: Boolean) {
        context.dataStore.edit { it[Keys.FULL_SCREEN_LCD] = enabled }
    }

    suspend fun setAutoSyncWearOs(enabled: Boolean) {
        context.dataStore.edit { it[Keys.AUTO_SYNC_WEAR_OS] = enabled }
    }

    suspend fun setPlayUiCollapsed(collapsed: Boolean) {
        context.dataStore.edit { it[Keys.PLAY_UI_COLLAPSED] = collapsed }
    }

    suspend fun setKeepRunningScreenOff(enabled: Boolean) {
        context.dataStore.edit { it[Keys.KEEP_RUNNING_SCREEN_OFF] = enabled }
    }

    suspend fun setKeepColorDisplayAwake(enabled: Boolean) {
        context.dataStore.edit { it[Keys.KEEP_COLOR_DISPLAY_AWAKE] = enabled }
    }

    suspend fun setAttentionCallNotifications(enabled: Boolean) {
        context.dataStore.edit { it[Keys.ATTENTION_CALL_NOTIFICATIONS] = enabled }
    }

    suspend fun setDeviceShellOverride(gameId: String, shellSpec: String?) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.DEVICE_SHELL_OVERRIDES_JSON]?.let {
                runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
            }?.toMutableMap() ?: mutableMapOf()
            if (shellSpec.isNullOrBlank()) {
                current.remove(gameId)
            } else {
                current[gameId] = shellSpec
            }
            prefs[Keys.DEVICE_SHELL_OVERRIDES_JSON] = json.encodeToString(current)
        }
    }

    suspend fun setDeviceVdpPath(gameId: String, vdpPath: String?) {
        setDeviceVdpPaths(gameId, if (vdpPath.isNullOrBlank()) emptyList() else listOf(vdpPath))
    }

    suspend fun setDeviceVdpPaths(gameId: String, vdpPaths: List<String>) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.DEVICE_VDP_PATHS_JSON]?.let {
                runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
            }?.toMutableMap() ?: mutableMapOf()
            val cleaned = vdpPaths.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            if (cleaned.isEmpty()) {
                current.remove(gameId)
            } else {
                current[gameId] = cleaned.joinToString("\n")
            }
            prefs[Keys.DEVICE_VDP_PATHS_JSON] = json.encodeToString(current)
        }
    }

    suspend fun addDeviceVdpPaths(gameId: String, newPaths: List<String>) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.DEVICE_VDP_PATHS_JSON]?.let {
                runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
            }?.toMutableMap() ?: mutableMapOf()
            val existing = current[gameId]?.split('\n')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
            val merged = (existing + newPaths.map { it.trim() }.filter { it.isNotEmpty() }).distinct()
            if (merged.isEmpty()) {
                current.remove(gameId)
            } else {
                current[gameId] = merged.joinToString("\n")
            }
            prefs[Keys.DEVICE_VDP_PATHS_JSON] = json.encodeToString(current)
        }
    }

    suspend fun addCustomSession(session: CustomTamaSession) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.CUSTOM_SESSIONS_JSON]?.let {
                runCatching { json.decodeFromString<List<CustomTamaSession>>(it) }.getOrNull()
            }?.toMutableList() ?: mutableListOf()
            current.removeAll { it.sessionId == session.sessionId }
            current.add(session)
            prefs[Keys.CUSTOM_SESSIONS_JSON] = json.encodeToString(current)
        }
    }

    suspend fun removeCustomSession(sessionId: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.CUSTOM_SESSIONS_JSON]?.let {
                runCatching { json.decodeFromString<List<CustomTamaSession>>(it) }.getOrNull()
            }?.toMutableList() ?: mutableListOf()
            current.removeAll { it.sessionId == sessionId }
            prefs[Keys.CUSTOM_SESSIONS_JSON] = json.encodeToString(current)
        }
    }

    suspend fun renameCustomSession(sessionId: String, newLabel: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.CUSTOM_SESSIONS_JSON]?.let {
                runCatching { json.decodeFromString<List<CustomTamaSession>>(it) }.getOrNull()
            }?.map { if (it.sessionId == sessionId) it.copy(label = newLabel) else it } ?: emptyList()
            prefs[Keys.CUSTOM_SESSIONS_JSON] = json.encodeToString(current)
        }
    }

    suspend fun clearRomOverride(gameId: String) {
        context.dataStore.edit { prefs ->
            val current = prefs[Keys.ROM_OVERRIDES_JSON]?.let {
                runCatching { json.decodeFromString<Map<String, String>>(it) }.getOrNull()
            }?.toMutableMap() ?: mutableMapOf()
            current.remove(gameId)
            prefs[Keys.ROM_OVERRIDES_JSON] = json.encodeToString(current)
        }
    }
}

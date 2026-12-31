package com.photodigitizer.app.config

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "photo_digitizer_settings"
)

class SettingsRepository(private val context: Context) {

    // Stable per-install fallback until persisted; distinct across two identical phone models.
    private val fallbackDeviceId: String by lazy {
        val prefs = context.getSharedPreferences("device_identity", Context.MODE_PRIVATE)
        prefs.getString("device_id", null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit().putString("device_id", it).apply()
        }
    }

    private object Keys {
        val SERVER_HOST = stringPreferencesKey("server_host")
        val SERVER_PORT = intPreferencesKey("server_port")
        val API_TOKEN = stringPreferencesKey("api_token")
        val SESSION_ID = stringPreferencesKey("session_id")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val STRICT_LOCAL_ONLY = booleanPreferencesKey("strict_local_only")
        val MANUAL_CAM2_LOCK = booleanPreferencesKey("use_manual_cam2_lock")
        val SOUND_ENABLED = booleanPreferencesKey("sound_enabled")
        val VIBRATION_ENABLED = booleanPreferencesKey("vibration_enabled")
        val REQUIRE_GREY_CARD = booleanPreferencesKey("require_grey_card")

        val SETTLING_HOLD_MS = longPreferencesKey("settling_hold_ms")
        val STUCK_WARNING_MS = longPreferencesKey("stuck_warning_ms")
        val MOTION_STILL_THRESHOLD = doublePreferencesKey("motion_still_threshold")
        val MAT_PRESENCE_THRESHOLD = doublePreferencesKey("mat_presence_threshold")
        val MAT_EMPTY_THRESHOLD = doublePreferencesKey("mat_empty_threshold")
        val MAX_CORNER_JITTER = doublePreferencesKey("max_corner_jitter")
        val MIN_PREVIEW_SHARPNESS = doublePreferencesKey("min_preview_sharpness")
        val MIN_STILL_SHARPNESS = doublePreferencesKey("min_still_sharpness")
        val EDGE_CROSSING_THRESHOLD = doublePreferencesKey("edge_crossing_threshold")
        val REPLACEMENT_DIFF_THRESHOLD = doublePreferencesKey("replacement_diff_threshold")
        val DUPLICATE_DHASH_THRESHOLD = intPreferencesKey("duplicate_dhash_threshold")
        val HAND_CONFIDENCE_THRESHOLD = floatPreferencesKey("hand_confidence_threshold")
        val GATE_HAND_DETECTION = booleanPreferencesKey("gate_hand_detection")
        val SHOW_DEBUG_OVERLAY = booleanPreferencesKey("show_debug_overlay")
    }

    val settingsFlow: Flow<AppSettings> = context.settingsDataStore.data.map { prefs ->
        val d = CaptureConfig()
        val fallbackModel = android.os.Build.MODEL ?: "Android phone"
        AppSettings(
            serverHost = prefs[Keys.SERVER_HOST] ?: "",
            serverPort = prefs[Keys.SERVER_PORT] ?: 8000,
            apiToken = prefs[Keys.API_TOKEN] ?: "",
            sessionId = prefs[Keys.SESSION_ID] ?: "default",
            deviceId = prefs[Keys.DEVICE_ID] ?: fallbackDeviceId,
            deviceName = prefs[Keys.DEVICE_NAME] ?: fallbackModel,
            strictLocalOnly = prefs[Keys.STRICT_LOCAL_ONLY] ?: true,
            useManualCamera2Lock = prefs[Keys.MANUAL_CAM2_LOCK] ?: true,
            soundEnabled = prefs[Keys.SOUND_ENABLED] ?: true,
            vibrationEnabled = prefs[Keys.VIBRATION_ENABLED] ?: true,
            requireGreyCard = prefs[Keys.REQUIRE_GREY_CARD] ?: false,
            captureConfig = CaptureConfig(
                settlingHoldMs = prefs[Keys.SETTLING_HOLD_MS] ?: d.settlingHoldMs,
                stuckWarningMs = prefs[Keys.STUCK_WARNING_MS] ?: d.stuckWarningMs,
                motionStillThreshold = prefs[Keys.MOTION_STILL_THRESHOLD] ?: d.motionStillThreshold,
                matPresenceThreshold = prefs[Keys.MAT_PRESENCE_THRESHOLD] ?: d.matPresenceThreshold,
                matEmptyThreshold = prefs[Keys.MAT_EMPTY_THRESHOLD] ?: d.matEmptyThreshold,
                maxCornerJitter = prefs[Keys.MAX_CORNER_JITTER] ?: d.maxCornerJitter,
                minPreviewSharpness = prefs[Keys.MIN_PREVIEW_SHARPNESS] ?: d.minPreviewSharpness,
                minStillSharpness = prefs[Keys.MIN_STILL_SHARPNESS] ?: d.minStillSharpness,
                edgeCrossingThreshold = prefs[Keys.EDGE_CROSSING_THRESHOLD] ?: d.edgeCrossingThreshold,
                replacementDiffThreshold = prefs[Keys.REPLACEMENT_DIFF_THRESHOLD] ?: d.replacementDiffThreshold,
                duplicateDhashThreshold = prefs[Keys.DUPLICATE_DHASH_THRESHOLD] ?: d.duplicateDhashThreshold,
                handConfidenceThreshold = prefs[Keys.HAND_CONFIDENCE_THRESHOLD] ?: d.handConfidenceThreshold,
                gateHandDetection = prefs[Keys.GATE_HAND_DETECTION] ?: d.gateHandDetection,
                showDebugOverlay = prefs[Keys.SHOW_DEBUG_OVERLAY] ?: d.showDebugOverlay,
            ),
        )
    }

    suspend fun currentSettings(): AppSettings = settingsFlow.first()

    suspend fun updateSettings(settings: AppSettings) {
        val c = settings.captureConfig
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.SERVER_HOST] = settings.serverHost.trim()
            prefs[Keys.SERVER_PORT] = settings.serverPort
            prefs[Keys.API_TOKEN] = settings.apiToken.trim()
            prefs[Keys.SESSION_ID] = settings.sessionId.trim().ifEmpty { "default" }
            prefs[Keys.DEVICE_ID] = settings.deviceId.trim().ifEmpty { android.os.Build.MODEL ?: "android-device" }
            prefs[Keys.DEVICE_NAME] = settings.deviceName.trim().ifEmpty { android.os.Build.MODEL ?: "Android phone" }
            prefs[Keys.STRICT_LOCAL_ONLY] = settings.strictLocalOnly
            prefs[Keys.MANUAL_CAM2_LOCK] = settings.useManualCamera2Lock
            prefs[Keys.SOUND_ENABLED] = settings.soundEnabled
            prefs[Keys.VIBRATION_ENABLED] = settings.vibrationEnabled
            prefs[Keys.REQUIRE_GREY_CARD] = settings.requireGreyCard

            prefs[Keys.SETTLING_HOLD_MS] = c.settlingHoldMs
            prefs[Keys.STUCK_WARNING_MS] = c.stuckWarningMs
            prefs[Keys.MOTION_STILL_THRESHOLD] = c.motionStillThreshold
            prefs[Keys.MAT_PRESENCE_THRESHOLD] = c.matPresenceThreshold
            prefs[Keys.MAT_EMPTY_THRESHOLD] = c.matEmptyThreshold
            prefs[Keys.MAX_CORNER_JITTER] = c.maxCornerJitter
            prefs[Keys.MIN_PREVIEW_SHARPNESS] = c.minPreviewSharpness
            prefs[Keys.MIN_STILL_SHARPNESS] = c.minStillSharpness
            prefs[Keys.EDGE_CROSSING_THRESHOLD] = c.edgeCrossingThreshold
            prefs[Keys.REPLACEMENT_DIFF_THRESHOLD] = c.replacementDiffThreshold
            prefs[Keys.DUPLICATE_DHASH_THRESHOLD] = c.duplicateDhashThreshold
            prefs[Keys.HAND_CONFIDENCE_THRESHOLD] = c.handConfidenceThreshold
            prefs[Keys.GATE_HAND_DETECTION] = c.gateHandDetection
            prefs[Keys.SHOW_DEBUG_OVERLAY] = c.showDebugOverlay
        }
    }
}

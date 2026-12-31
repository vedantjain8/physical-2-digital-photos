package com.photodigitizer.app.config

import java.util.UUID

/**
 * Editable runtime configuration stored in DataStore.
 * Public repo ships zero hardcoded IPs, tokens, or hostnames.
 */
data class AppSettings(
    val serverHost: String = "",
    val serverPort: Int = 8000,
    val apiToken: String = "",
    val sessionId: String = "default",
    val deviceId: String = UUID.randomUUID().toString(),
    val deviceName: String = "Android phone",
    /** Block any non-local / public internet server host. */
    val strictLocalOnly: Boolean = true,
    /** Use full Camera2 manual OFF+values lock; disable to fall back to AE_LOCK/AWB_LOCK. */
    val useManualCamera2Lock: Boolean = true,
    val soundEnabled: Boolean = true,
    val vibrationEnabled: Boolean = true,
    val requireGreyCard: Boolean = false,
    val captureConfig: CaptureConfig = CaptureConfig(),
) {
    val isServerConfigured: Boolean
        get() = serverHost.trim().isNotEmpty() && serverPort in 1..65535

    val baseUrl: String
        get() {
            val cleaned = serverHost.trim()
                .removePrefix("http://")
                .removePrefix("https://")
                .trimEnd('/')
            return if (cleaned.isEmpty()) "" else "http://$cleaned:$serverPort"
        }
}

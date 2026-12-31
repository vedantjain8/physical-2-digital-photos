package com.photodigitizer.app.network

import com.photodigitizer.app.config.AppSettings
import com.photodigitizer.app.data.CaptureEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.net.Proxy
import java.util.concurrent.TimeUnit

data class HealthResult(
    val ok: Boolean,
    val message: String,
    val immichConfigured: Boolean = false,
    val pendingJobs: Int = 0,
)

data class UploadAck(
    val captureId: String,
    val sha256: String,
    val status: String,
    val duplicate: Boolean,
)

sealed class UploadResult {
    data class Success(val ack: UploadAck) : UploadResult()
    data class Failure(val message: String, val isAuthError: Boolean = false) : UploadResult()
}

/**
 * OkHttp client implementing docs/api.md.
 */
class ApiClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build(),
) {

    suspend fun testConnection(settings: AppSettings): HealthResult = withContext(Dispatchers.IO) {
        if (!settings.isServerConfigured) {
            return@withContext HealthResult(false, "Server host/port not configured")
        }
        if (settings.strictLocalOnly && !LocalNetworkGuard.isOwnedHost(settings.serverHost)) {
            return@withContext HealthResult(
                false,
                "Blocked non-local host '${settings.serverHost}' (Strict local-only mode is ON)",
            )
        }
        val url = "${settings.baseUrl}/api/v1/health"
        val request = Request.Builder().url(url).get().build()
        try {
            httpClient.newCall(request).execute().use { resp ->
                val bodyStr = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext HealthResult(false, "HTTP ${resp.code}: ${bodyStr.take(200)}")
                }
                val json = JSONObject(bodyStr)
                val status = json.optString("status", "unknown")
                val authRequired = json.optBoolean("auth_configured", false)
                val immichReady = json.optBoolean("immich_configured", false)
                val pending = json.optInt("pending_jobs", 0)
                val summary = "Connected ($status) · auth=${if (authRequired) "on" else "off"} · immich=${if (immichReady) "ok" else "off"} · pending=$pending"
                HealthResult(true, summary, immichConfigured = immichReady, pendingJobs = pending)
            }
        } catch (e: Exception) {
            HealthResult(false, "Connection failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    suspend fun uploadCapture(entity: CaptureEntity, settings: AppSettings): UploadResult =
        withContext(Dispatchers.IO) {
            if (!settings.isServerConfigured) {
                return@withContext UploadResult.Failure("Server not configured")
            }
            if (settings.strictLocalOnly && !LocalNetworkGuard.isOwnedHost(settings.serverHost)) {
                return@withContext UploadResult.Failure(
                    "Blocked non-local host '${settings.serverHost}' (Strict local-only mode is ON)"
                )
            }
            val file = File(entity.localPath)
            if (!file.exists()) {
                return@withContext UploadResult.Failure("Local file missing: ${entity.localPath}")
            }

            val bodyBuilder = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", "${entity.captureId}.jpg", file.asRequestBody("image/jpeg".toMediaType()))
                .addFormDataPart("capture_id", entity.captureId)
                .addFormDataPart("media_id", entity.mediaId)
                .addFormDataPart("captured_at", entity.capturedAt)
                .addFormDataPart("sha256", entity.sha256)
                .addFormDataPart("type", entity.type)
                .addFormDataPart("session_id", entity.sessionId)
                .addFormDataPart("device_id", settings.deviceId)
                .addFormDataPart("device_name", settings.deviceName)
                .addFormDataPart("is_retake", entity.isRetake.toString())
                .addFormDataPart("duplicate_warning", entity.duplicateWarning.toString())

            if (entity.type == "calibration" && !entity.calibrationKind.isNullOrBlank()) {
                bodyBuilder.addFormDataPart("calibration_kind", entity.calibrationKind)
            }

            val reqBuilder = Request.Builder()
                .url("${settings.baseUrl}/api/v1/captures")
                .post(bodyBuilder.build())

            val token = settings.apiToken.trim()
            if (token.isNotEmpty()) {
                reqBuilder.header("Authorization", "Bearer $token")
            }

            try {
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    val raw = resp.body?.string().orEmpty()
                    if (resp.code == 401) {
                        return@withContext UploadResult.Failure("Unauthorized (check API token)", isAuthError = true)
                    }
                    if (!resp.isSuccessful) {
                        return@withContext UploadResult.Failure("HTTP ${resp.code}: ${raw.take(200)}")
                    }
                    val json = JSONObject(raw)
                    UploadResult.Success(
                        UploadAck(
                            captureId = json.getString("capture_id"),
                            sha256 = json.getString("sha256"),
                            status = json.optString("status", "queued"),
                            duplicate = json.optBoolean("duplicate", false),
                        )
                    )
                }
            } catch (e: Exception) {
                UploadResult.Failure(e.message ?: e.javaClass.simpleName)
            }
        }
}

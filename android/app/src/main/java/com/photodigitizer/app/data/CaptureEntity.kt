package com.photodigitizer.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

object UploadStatus {
    const val PENDING = "PENDING"
    const val UPLOADING = "UPLOADING"
    const val SENT = "SENT"
    const val FAILED = "FAILED"
}

@Entity(tableName = "captures")
data class CaptureEntity(
    @PrimaryKey val captureId: String,
    val mediaId: String,
    val sessionId: String,
    val type: String, // "photo" | "calibration"
    val calibrationKind: String?, // "empty_mat" | "white_sheet" | "grey_card" | null
    val capturedAt: String,
    val sha256: String,
    val sizeBytes: Long,
    val localPath: String,
    val isRetake: Boolean = false,
    val duplicateWarning: Boolean = false,
    val status: String = UploadStatus.PENDING,
    val attemptCount: Int = 0,
    val nextAttemptAtMs: Long = 0L,
    val lastError: String? = null,
    val serverStatus: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
)

data class QueueCounts(
    val captured: Int = 0,
    val pending: Int = 0,
    val sent: Int = 0,
    val failed: Int = 0,
)

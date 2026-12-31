package com.photodigitizer.app.data

import android.content.Context
import com.photodigitizer.app.capture.CalibrationKind
import com.photodigitizer.app.capture.HashUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.util.UUID

/**
 * Durable on-disk capture queue backed by Room + app-private filesDir/queue/.
 * Local JPEGs survive app kills and reboots, and are deleted ONLY after the server
 * confirms storage with a matching SHA-256 digest.
 */
class CaptureRepository(
    context: Context,
    private val dao: CaptureDao,
) {
    private val queueDir = File(context.filesDir, "queue").apply { mkdirs() }

    val countsFlow: Flow<QueueCounts> = combine(
        dao.observeCapturedPhotos(),
        dao.observePending(),
        dao.observeSent(),
        dao.observeFailed(),
    ) { captured, pending, sent, failed ->
        QueueCounts(captured = captured, pending = pending, sent = sent, failed = failed)
    }

    suspend fun enqueueCapturedFile(
        sourceFile: File,
        mediaId: String,
        sessionId: String,
        type: String,
        calibrationKind: CalibrationKind? = null,
        isRetake: Boolean = false,
        duplicateWarning: Boolean = false,
    ): CaptureEntity = withContext(Dispatchers.IO) {
        val captureId = UUID.randomUUID().toString()
        val destFile = File(queueDir, "$captureId.jpg")
        sourceFile.copyTo(destFile, overwrite = true)
        sourceFile.delete()

        val sha256 = HashUtils.sha256Hex(destFile)
        val entity = CaptureEntity(
            captureId = captureId,
            mediaId = mediaId,
            sessionId = sessionId,
            type = type,
            calibrationKind = calibrationKind?.wireName,
            capturedAt = Instant.now().toString(),
            sha256 = sha256,
            sizeBytes = destFile.length(),
            localPath = destFile.absolutePath,
            isRetake = isRetake,
            duplicateWarning = duplicateWarning,
            status = UploadStatus.PENDING,
        )
        dao.insert(entity)
        entity
    }

    suspend fun getDueUploads(nowMs: Long = System.currentTimeMillis()): List<CaptureEntity> =
        dao.getDueUploads(nowMs)

    suspend fun getAllUnsent(): List<CaptureEntity> = dao.getAllUnsent()

    suspend fun markUploading(captureId: String) =
        dao.updateStatus(captureId, UploadStatus.UPLOADING, null)

    suspend fun markFailed(captureId: String, attempts: Int, nextAttemptAtMs: Long, error: String) =
        dao.markFailed(captureId, attempts, nextAttemptAtMs, error)

    /**
     * Marks capture SENT and deletes the local file ONLY if the server echoed
     * matching capture_id and SHA-256.
     */
    suspend fun confirmUploadedAndDeleteLocal(
        entity: CaptureEntity,
        ackCaptureId: String,
        ackSha256: String,
        serverStatus: String,
    ): Boolean = withContext(Dispatchers.IO) {
        if (ackCaptureId != entity.captureId || !ackSha256.equals(entity.sha256, ignoreCase = true)) {
            return@withContext false
        }
        dao.markSent(entity.captureId, serverStatus)
        val target = File(entity.localPath)
        val queueRoot = queueDir.canonicalPath + File.separator
        if (target.canonicalPath.startsWith(queueRoot)) {
            target.delete()
        }
        true
    }

    suspend fun resetRetriesForImmediateSend() = dao.resetRetriesForImmediateSend()

    suspend fun earliestNextAttempt(): Long? = dao.getEarliestNextAttempt()
}

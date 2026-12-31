package com.photodigitizer.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface CaptureDao {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entity: CaptureEntity)

    @Query("SELECT * FROM captures WHERE captureId = :captureId")
    suspend fun getById(captureId: String): CaptureEntity?

    @Query(
        """
        SELECT * FROM captures
        WHERE status IN ('PENDING', 'FAILED', 'UPLOADING')
          AND nextAttemptAtMs <= :nowMs
        ORDER BY createdAtMs ASC
        """
    )
    suspend fun getDueUploads(nowMs: Long): List<CaptureEntity>

    @Query(
        """
        SELECT * FROM captures
        WHERE status IN ('PENDING', 'FAILED', 'UPLOADING')
        ORDER BY createdAtMs ASC
        """
    )
    suspend fun getAllUnsent(): List<CaptureEntity>

    @Query("UPDATE captures SET status = :status, lastError = :error WHERE captureId = :captureId")
    suspend fun updateStatus(captureId: String, status: String, error: String? = null)

    @Query(
        """
        UPDATE captures
        SET status = 'FAILED', attemptCount = :attempts, nextAttemptAtMs = :nextAttemptAtMs, lastError = :error
        WHERE captureId = :captureId
        """
    )
    suspend fun markFailed(captureId: String, attempts: Int, nextAttemptAtMs: Long, error: String)

    @Query(
        """
        UPDATE captures
        SET status = 'SENT', serverStatus = :serverStatus, lastError = NULL
        WHERE captureId = :captureId
        """
    )
    suspend fun markSent(captureId: String, serverStatus: String)

    @Query("UPDATE captures SET status = 'PENDING', nextAttemptAtMs = 0 WHERE status IN ('FAILED', 'UPLOADING')")
    suspend fun resetRetriesForImmediateSend()

    @Query("SELECT MIN(nextAttemptAtMs) FROM captures WHERE status IN ('PENDING', 'FAILED')")
    suspend fun getEarliestNextAttempt(): Long?

    @Query("SELECT COUNT(*) FROM captures WHERE type = 'photo'")
    fun observeCapturedPhotos(): Flow<Int>

    @Query("SELECT COUNT(*) FROM captures WHERE status IN ('PENDING', 'UPLOADING')")
    fun observePending(): Flow<Int>

    @Query("SELECT COUNT(*) FROM captures WHERE status = 'SENT'")
    fun observeSent(): Flow<Int>

    @Query("SELECT COUNT(*) FROM captures WHERE status = 'FAILED'")
    fun observeFailed(): Flow<Int>
}

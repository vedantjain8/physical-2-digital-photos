package com.photodigitizer.app.network

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.photodigitizer.app.config.SettingsRepository
import com.photodigitizer.app.data.AppDatabase
import com.photodigitizer.app.data.CaptureRepository

/**
 * Uploads queued captures asynchronously. Never gives up: failures are persisted with
 * exponential backoff + jitter (2 s -> 5 min cap) and rescheduled cleanly.
 */
class UploadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val db = AppDatabase.getInstance(applicationContext)
        val repository = CaptureRepository(applicationContext, db.captureDao())
        val settings = SettingsRepository(applicationContext).currentSettings()
        val api = ApiClient()

        if (!settings.isServerConfigured) {
            return Result.success()
        }

        val now = System.currentTimeMillis()
        val due = repository.getDueUploads(now)
        var anyFailed = false

        for (item in due) {
            repository.markUploading(item.captureId)
            when (val res = api.uploadCapture(item, settings)) {
                is UploadResult.Success -> {
                    val confirmed = repository.confirmUploadedAndDeleteLocal(
                        entity = item,
                        ackCaptureId = res.ack.captureId,
                        ackSha256 = res.ack.sha256,
                        serverStatus = res.ack.status,
                    )
                    if (!confirmed) {
                        anyFailed = true
                        val nextAttempt = item.attemptCount + 1
                        val delay = BackoffCalculator.nextDelayMs(nextAttempt)
                        repository.markFailed(
                            item.captureId,
                            nextAttempt,
                            System.currentTimeMillis() + delay,
                            "Server SHA-256 ack mismatch",
                        )
                    }
                }

                is UploadResult.Failure -> {
                    anyFailed = true
                    val nextAttempt = item.attemptCount + 1
                    val delay = BackoffCalculator.nextDelayMs(nextAttempt)
                    repository.markFailed(
                        item.captureId,
                        nextAttempt,
                        System.currentTimeMillis() + delay,
                        res.message,
                    )
                }
            }
        }

        // Schedule the next pass for any failed/future items using our exact 2s->5m backoff.
        val earliest = repository.earliestNextAttempt()
        if (anyFailed || (earliest != null && earliest > System.currentTimeMillis())) {
            val waitMs = if (earliest != null) {
                (earliest - System.currentTimeMillis()).coerceAtLeast(1_000L)
            } else {
                BackoffCalculator.INITIAL_DELAY_MS
            }
            UploadScheduler.scheduleDelayed(applicationContext, waitMs)
        }

        return Result.success()
    }
}

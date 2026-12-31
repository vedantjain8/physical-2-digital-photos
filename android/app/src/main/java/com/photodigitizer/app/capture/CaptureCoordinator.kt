package com.photodigitizer.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import com.photodigitizer.app.config.AppSettings
import com.photodigitizer.app.config.SettingsRepository
import com.photodigitizer.app.data.CaptureRepository
import com.photodigitizer.app.data.QueueCounts
import com.photodigitizer.app.network.UploadScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class ScannerUiState(
    val captureState: CaptureState = CaptureState.CALIBRATE,
    val paused: Boolean = false,
    val calibrationStep: CalibrationKind = CalibrationKind.EMPTY_MAT,
    val calibrationComplete: Boolean = false,
    val cameraLocked: Boolean = false,
    val handDetectorAvailable: Boolean = true,
    val latestMetrics: FrameMetrics = FrameMetrics(timestampMs = 0L),
    val settleProgress: Float = 0f,
    val blockReasons: List<String> = emptyList(),
    val statusMessage: String = "Calibrate: place empty mat and tap Capture",
    val duplicateAlert: Boolean = false,
    val counts: QueueCounts = QueueCounts(),
    val settings: AppSettings = AppSettings(),
)

/**
 * Coordinates CameraX preview/burst, OpenCV frame analysis, gated MediaPipe hand detection,
 * the capture state machine, duplicate dHash tracking, feedback sounds, and durable upload queue.
 */
class CaptureCoordinator(
    private val context: Context,
    private val settingsRepo: SettingsRepository,
    private val captureRepo: CaptureRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val stateLock = Any()
    private val stateMachine = CaptureStateMachine()
    private val quadDetector = QuadDetector()
    private val handDetector = HandDetector(context)
    private val cameraController = CameraController(context)
    private val feedback = FeedbackPlayer(context)

    private val processingFrame = AtomicBoolean(false)
    private val capturingNow = AtomicBoolean(false)
    private var lastAnalysisMs = 0L
    private var calibrationMediaId: String = UUID.randomUUID().toString()
    private val seenDHashes = mutableListOf<Long>()
    private val tempCaptureDir = File(context.cacheDir, "burst").apply { mkdirs() }

    private val _uiState = MutableStateFlow(
        ScannerUiState(handDetectorAvailable = handDetector.isAvailable)
    )
    val uiState: StateFlow<ScannerUiState> = _uiState.asStateFlow()

    init {
        scope.launch {
            settingsRepo.settingsFlow.collect { s ->
                _uiState.value = _uiState.value.copy(settings = s)
            }
        }
        scope.launch {
            captureRepo.countsFlow.collect { c ->
                _uiState.value = _uiState.value.copy(counts = c)
            }
        }
    }

    fun bindCamera(lifecycleOwner: LifecycleOwner, previewView: PreviewView) {
        cameraController.bind(lifecycleOwner, previewView) { bitmap, ts ->
            onPreviewFrame(bitmap, ts)
        }
    }

    fun togglePause() {
        val next = !_uiState.value.paused
        val st = synchronized(stateLock) { stateMachine.state }
        _uiState.value = _uiState.value.copy(
            paused = next,
            statusMessage = if (next) "Paused" else statusForState(st),
        )
    }

    fun resetCalibration() {
        cameraController.unlockCamera()
        quadDetector.resetTracking()
        seenDHashes.clear()
        calibrationMediaId = UUID.randomUUID().toString()
        synchronized(stateLock) { stateMachine.resetToCalibrate() }
        _uiState.value = _uiState.value.copy(
            captureState = CaptureState.CALIBRATE,
            calibrationStep = CalibrationKind.EMPTY_MAT,
            calibrationComplete = false,
            cameraLocked = false,
            duplicateAlert = false,
            settleProgress = 0f,
            statusMessage = "Calibrate: place empty mat and tap Capture",
        )
    }

    fun captureCalibrationStep() {
        if (!capturingNow.compareAndSet(false, true)) return
        val step = _uiState.value.calibrationStep
        val settings = _uiState.value.settings
        scope.launch {
            val tempFile = File(tempCaptureDir, "cal_${step.wireName}_${UUID.randomUUID()}.jpg")
            try {
                _uiState.value = _uiState.value.copy(statusMessage = "Capturing ${step.label}...")
                cameraController.takeStillToFile(tempFile)
                val previewBmp = cameraController.decodeForCheck(tempFile)

                when (step) {
                    CalibrationKind.EMPTY_MAT -> quadDetector.setEmptyMatReference(previewBmp)
                    CalibrationKind.WHITE_SHEET -> Unit
                    CalibrationKind.GREY_CARD -> Unit
                }
                previewBmp.recycle()

                captureRepo.enqueueCapturedFile(
                    sourceFile = tempFile,
                    mediaId = calibrationMediaId,
                    sessionId = settings.sessionId,
                    type = "calibration",
                    calibrationKind = step,
                )
                UploadScheduler.enqueueImmediate(context)
                feedback.onCalibrationStep(settings.soundEnabled, settings.vibrationEnabled)

                val nextStep = when (step) {
                    CalibrationKind.EMPTY_MAT -> CalibrationKind.WHITE_SHEET
                    CalibrationKind.WHITE_SHEET -> CalibrationKind.GREY_CARD
                    CalibrationKind.GREY_CARD -> null
                }

                if (nextStep == CalibrationKind.GREY_CARD && !settings.requireGreyCard) {
                    // Grey card is optional right now; offer to skip or capture it.
                    _uiState.value = _uiState.value.copy(
                        calibrationStep = CalibrationKind.GREY_CARD,
                        statusMessage = "Optional: place grey card and Capture, or tap Start Scanning",
                    )
                } else if (nextStep != null) {
                    _uiState.value = _uiState.value.copy(
                        calibrationStep = nextStep,
                        statusMessage = "Calibrate: place ${nextStep.label.lowercase()} and tap Capture",
                    )
                } else {
                    finishCalibration()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Calibration step failed", e)
                feedback.onError(settings.soundEnabled, settings.vibrationEnabled)
                _uiState.value = _uiState.value.copy(statusMessage = "Calibration error: ${e.message}")
            } finally {
                tempFile.delete()
                capturingNow.set(false)
            }
        }
    }

    fun finishCalibration() {
        val settings = _uiState.value.settings
        cameraController.lockForSession(settings.useManualCamera2Lock)
        quadDetector.resetTracking()
        synchronized(stateLock) { stateMachine.markCalibrationComplete() }
        _uiState.value = _uiState.value.copy(
            captureState = CaptureState.EMPTY,
            calibrationComplete = true,
            cameraLocked = cameraController.isLocked,
            statusMessage = "Ready — place a print",
        )
    }

    fun triggerManualCapture() {
        if (capturingNow.get()) return
        val mediaId = synchronized(stateLock) { stateMachine.beginManualCapture() }
        launchBurstCapture(mediaId = mediaId, isRetake = false, skipQualityReject = true)
    }

    fun triggerRetakeLast() {
        if (capturingNow.get()) return
        val mediaId = synchronized(stateLock) { stateMachine.beginRetakeLast() }
        launchBurstCapture(mediaId = mediaId, isRetake = true, skipQualityReject = false)
    }

    fun retryUploadsNow() {
        scope.launch {
            captureRepo.resetRetriesForImmediateSend()
            UploadScheduler.enqueueImmediate(context)
            _uiState.value = _uiState.value.copy(statusMessage = "Retrying uploads...")
        }
    }

    private fun onPreviewFrame(bitmap: Bitmap, timestampMs: Long) {
        val settings = _uiState.value.settings
        val cfg = settings.captureConfig
        if (timestampMs - lastAnalysisMs < cfg.analysisIntervalMs) {
            bitmap.recycle()
            return
        }
        if (!processingFrame.compareAndSet(false, true)) {
            bitmap.recycle()
            return
        }
        lastAnalysisMs = timestampMs

        try {
            val baseMetrics = quadDetector.analyzeBitmap(bitmap, timestampMs, cfg)
            val runHand = synchronized(stateLock) { stateMachine.shouldRunHandCheck(cfg) } && handDetector.isAvailable
            val handRes = if (runHand) {
                handDetector.detect(bitmap, cfg.handConfidenceThreshold)
            } else {
                HandCheckResult(ran = !handDetector.isAvailable, detected = false, confidence = 0f)
            }

            val enriched = baseMetrics.copy(
                handCheckRan = handRes.ran,
                handDetected = handRes.detected,
                handConfidence = handRes.confidence,
            )

            val output = synchronized(stateLock) {
                stateMachine.onFrame(enriched, cfg, paused = _uiState.value.paused)
            }

            if (output.playStuckWarning) {
                feedback.onStuckWarning(settings.soundEnabled, settings.vibrationEnabled)
            }

            _uiState.value = _uiState.value.copy(
                captureState = output.state,
                latestMetrics = enriched,
                settleProgress = output.settleProgress,
                blockReasons = output.blockReasons,
                statusMessage = if (_uiState.value.paused) "Paused" else statusForState(output.state, output.blockReasons),
            )

            if (output.shouldTriggerCapture && output.mediaId != null) {
                launchBurstCapture(
                    mediaId = output.mediaId,
                    isRetake = false,
                    skipQualityReject = false,
                )
            }
        } finally {
            bitmap.recycle()
            processingFrame.set(false)
        }
    }

    private fun launchBurstCapture(
        mediaId: String,
        isRetake: Boolean,
        skipQualityReject: Boolean,
    ) {
        if (!capturingNow.compareAndSet(false, true)) return
        val settings = _uiState.value.settings
        val cfg = settings.captureConfig

        scope.launch {
            val burstFiles = mutableListOf<File>()
            try {
                _uiState.value = _uiState.value.copy(
                    captureState = CaptureState.CAPTURING,
                    statusMessage = "Capturing burst...",
                )
                delay(cfg.preBurstSettleMs)

                var bestFile: File? = null
                var bestSharpness = -1.0

                for (i in 1..cfg.burstCount.coerceAtLeast(1)) {
                    val f = File(tempCaptureDir, "burst_${UUID.randomUUID()}_$i.jpg")
                    cameraController.takeStillToFile(f)
                    burstFiles += f
                    val bmp = cameraController.decodeForCheck(f)
                    val score = withContext(Dispatchers.Default) { quadDetector.measureSharpness(bmp) }
                    bmp.recycle()
                    if (score > bestSharpness) {
                        bestSharpness = score
                        bestFile = f
                    }
                }

                val winner = bestFile ?: error("No frame captured in burst")
                val winnerBmp = cameraController.decodeForCheck(winner)

                val handCheck = if (handDetector.isAvailable) {
                    withContext(Dispatchers.Default) {
                        handDetector.detect(winnerBmp, cfg.handConfidenceThreshold)
                    }
                } else {
                    HandCheckResult(ran = true, detected = false, confidence = 0f)
                }

                val rejected = !skipQualityReject && (
                    handCheck.detected || bestSharpness < cfg.minStillSharpness
                )

                if (rejected) {
                    winnerBmp.recycle()
                    synchronized(stateLock) { stateMachine.onCaptureRejected() }
                    val reason = if (handCheck.detected) "hand in still" else "still blurry (${bestSharpness.toInt()})"
                    _uiState.value = _uiState.value.copy(
                        captureState = CaptureState.SETTLING,
                        statusMessage = "Retrying: $reason",
                    )
                    return@launch
                }

                // Compute dHash on the chosen still to detect session repeats (warn, never discard).
                val stillMetrics = withContext(Dispatchers.Default) {
                    quadDetector.analyzeBitmap(winnerBmp, System.currentTimeMillis(), cfg)
                }
                quadDetector.setLastCapturedReference(winnerBmp)
                winnerBmp.recycle()

                val duplicateMatch = stillMetrics.dhash?.let { hash ->
                    seenDHashes.any { HashUtils.hammingDistance(it, hash) <= cfg.duplicateDhashThreshold }
                } ?: false
                stillMetrics.dhash?.let { seenDHashes += it }

                captureRepo.enqueueCapturedFile(
                    sourceFile = winner,
                    mediaId = mediaId,
                    sessionId = settings.sessionId,
                    type = "photo",
                    isRetake = isRetake,
                    duplicateWarning = duplicateMatch,
                )
                UploadScheduler.enqueueImmediate(context)
                synchronized(stateLock) { stateMachine.onCaptureSaved() }

                if (duplicateMatch) {
                    feedback.onDuplicateWarning(settings.soundEnabled, settings.vibrationEnabled)
                } else {
                    feedback.onCaptured(settings.soundEnabled, settings.vibrationEnabled)
                }

                _uiState.value = _uiState.value.copy(
                    captureState = CaptureState.WAIT_FOR_CHANGE,
                    duplicateAlert = duplicateMatch,
                    settleProgress = 0f,
                    statusMessage = if (duplicateMatch) {
                        "Saved (POSSIBLE REPEAT!) — swap print"
                    } else {
                        "Saved — swap print"
                    },
                )
            } catch (e: Exception) {
                Log.e(TAG, "Burst capture failed", e)
                synchronized(stateLock) { stateMachine.onCaptureRejected() }
                feedback.onError(settings.soundEnabled, settings.vibrationEnabled)
                _uiState.value = _uiState.value.copy(statusMessage = "Capture failed: ${e.message}")
            } finally {
                burstFiles.forEach { it.delete() }
                capturingNow.set(false)
            }
        }
    }

    private fun statusForState(state: CaptureState, reasons: List<String> = emptyList()): String =
        when (state) {
            CaptureState.CALIBRATE -> "Calibrate mat first"
            CaptureState.EMPTY -> "Ready — place a print"
            CaptureState.SETTLING -> if (reasons.isEmpty()) "Hold steady..." else "Waiting: ${reasons.joinToString(", ")}"
            CaptureState.CAPTURING -> "Capturing..."
            CaptureState.WAIT_FOR_CHANGE -> "Done — remove or swap print"
        }

    fun release() {
        cameraController.release()
        quadDetector.release()
        handDetector.close()
        feedback.release()
    }

    companion object {
        private const val TAG = "CaptureCoordinator"
    }
}

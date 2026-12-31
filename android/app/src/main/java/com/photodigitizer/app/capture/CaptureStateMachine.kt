package com.photodigitizer.app.capture

import com.photodigitizer.app.config.CaptureConfig
import java.util.UUID

/**
 * Pure Kotlin capture state machine:
 *   CALIBRATE -> EMPTY -> SETTLING -> CAPTURING -> WAIT_FOR_CHANGE
 *
 * Designed to be completely deterministic and testable with recorded FrameMetrics sequences.
 */
class CaptureStateMachine(
    private val mediaIdGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    var state: CaptureState = CaptureState.CALIBRATE
        private set

    var currentMediaId: String? = null
        private set

    var lastCompletedMediaId: String? = null
        private set

    private var settleStartedAtMs: Long? = null
    private var printAppearedAtMs: Long? = null
    private var stuckWarningFired: Boolean = false

    fun markCalibrationComplete() {
        state = CaptureState.EMPTY
        resetTransientTimers()
    }

    fun resetToCalibrate() {
        state = CaptureState.CALIBRATE
        currentMediaId = null
        resetTransientTimers()
    }

    /** Called when capture burst succeeds and a frame is persisted to the queue. */
    fun onCaptureSaved() {
        lastCompletedMediaId = currentMediaId
        state = CaptureState.WAIT_FOR_CHANGE
        resetTransientTimers()
    }

    /** Called when winning still fails hand/blur re-check inside CAPTURING. */
    fun onCaptureRejected() {
        state = CaptureState.SETTLING
        settleStartedAtMs = null
    }

    /** Triggered by user tapping "Retake last" — reuses the previous media_id. */
    fun beginRetakeLast(): String {
        val reused = lastCompletedMediaId ?: mediaIdGenerator()
        currentMediaId = reused
        state = CaptureState.CAPTURING
        settleStartedAtMs = null
        return reused
    }

    /** Triggered by user tapping manual shutter button. */
    fun beginManualCapture(): String {
        val id = currentMediaId ?: mediaIdGenerator()
        currentMediaId = id
        state = CaptureState.CAPTURING
        settleStartedAtMs = null
        return id
    }

    fun onFrame(metrics: FrameMetrics, config: CaptureConfig, paused: Boolean = false): StateMachineOutput {
        if (paused || state == CaptureState.CALIBRATE || state == CaptureState.CAPTURING) {
            return StateMachineOutput(
                state = state,
                mediaId = currentMediaId,
                settleProgress = if (state == CaptureState.CAPTURING) 1f else 0f,
                blockReasons = if (paused) listOf("paused") else emptyList(),
            )
        }

        val now = metrics.timestampMs
        return when (state) {
            CaptureState.EMPTY -> {
                if (metrics.matDiff >= config.matPresenceThreshold) {
                    currentMediaId = mediaIdGenerator()
                    state = CaptureState.SETTLING
                    printAppearedAtMs = now
                    stuckWarningFired = false
                    settleStartedAtMs = null
                }
                StateMachineOutput(state = state, mediaId = currentMediaId, settleProgress = 0f)
            }

            CaptureState.SETTLING -> {
                if (metrics.matDiff <= config.matEmptyThreshold) {
                    state = CaptureState.EMPTY
                    currentMediaId = null
                    resetTransientTimers()
                    return StateMachineOutput(state = state, mediaId = null, settleProgress = 0f)
                }

                val reasons = mutableListOf<String>()
                if (metrics.motionDiff > config.motionStillThreshold) reasons += "moving"
                if (metrics.quad == null) reasons += "no_quad"
                if (metrics.cornerJitter > config.maxCornerJitter) reasons += "corner_jitter"
                if (metrics.edgeCrossingRatio > config.edgeCrossingThreshold) reasons += "edge_crossing"
                if (metrics.sharpness < config.minPreviewSharpness) reasons += "blurry"
                if (metrics.handDetected) reasons += "hand"
                // When hand detection is required to pass before capture, wait until it actually ran.
                if (!metrics.handCheckRan && reasons.isEmpty()) reasons += "checking_hand"

                val appearedAt = printAppearedAtMs ?: now.also { printAppearedAtMs = it }
                var fireStuck = false
                if (!stuckWarningFired && (now - appearedAt) >= config.stuckWarningMs) {
                    stuckWarningFired = true
                    fireStuck = true
                }

                if (reasons.isNotEmpty()) {
                    settleStartedAtMs = null
                    return StateMachineOutput(
                        state = state,
                        mediaId = currentMediaId,
                        settleProgress = 0f,
                        playStuckWarning = fireStuck,
                        blockReasons = reasons,
                    )
                }

                val started = settleStartedAtMs ?: now.also { settleStartedAtMs = it }
                val elapsed = (now - started).coerceAtLeast(0L)
                val progress = (elapsed.toFloat() / config.settlingHoldMs.coerceAtLeast(1L)).coerceIn(0f, 1f)

                if (elapsed >= config.settlingHoldMs) {
                    state = CaptureState.CAPTURING
                    settleStartedAtMs = null
                    return StateMachineOutput(
                        state = state,
                        mediaId = currentMediaId,
                        settleProgress = 1f,
                        shouldTriggerCapture = true,
                    )
                }

                StateMachineOutput(
                    state = state,
                    mediaId = currentMediaId,
                    settleProgress = progress,
                    playStuckWarning = fireStuck,
                )
            }

            CaptureState.WAIT_FOR_CHANGE -> {
                if (metrics.matDiff <= config.matEmptyThreshold) {
                    state = CaptureState.EMPTY
                    currentMediaId = null
                    resetTransientTimers()
                    return StateMachineOutput(state = state, mediaId = null, settleProgress = 0f)
                }

                // Detect a brand-new print laid directly on top of the previous print.
                if (metrics.capturedPrintDiff >= config.replacementDiffThreshold &&
                    metrics.motionDiff <= config.motionStillThreshold
                ) {
                    currentMediaId = mediaIdGenerator()
                    state = CaptureState.SETTLING
                    printAppearedAtMs = now
                    stuckWarningFired = false
                    settleStartedAtMs = null
                }

                StateMachineOutput(state = state, mediaId = currentMediaId, settleProgress = 0f)
            }

            else -> StateMachineOutput(state = state, mediaId = currentMediaId, settleProgress = 0f)
        }
    }

    /** Returns true when MediaPipe should run on this frame (thermal-friendly gating). */
    fun shouldRunHandCheck(config: CaptureConfig): Boolean {
        if (!config.gateHandDetection) return true
        return state == CaptureState.SETTLING || state == CaptureState.CAPTURING
    }

    private fun resetTransientTimers() {
        settleStartedAtMs = null
        printAppearedAtMs = null
        stuckWarningFired = false
    }
}

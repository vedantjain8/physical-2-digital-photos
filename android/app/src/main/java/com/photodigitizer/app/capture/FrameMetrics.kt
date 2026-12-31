package com.photodigitizer.app.capture

data class Point2D(val x: Float, val y: Float)

/**
 * Snapshot of computer-vision & ML measurements for a single analysis frame.
 * Kept pure Kotlin (no Android/OpenCV imports) so the state machine can be
 * unit-tested with recorded or synthetic frame sequences on the JVM.
 */
data class FrameMetrics(
    val timestampMs: Long,
    /** Difference from calibrated empty mat (0..255). */
    val matDiff: Double = 0.0,
    /** Frame-to-frame motion score (0..255). */
    val motionDiff: Double = 0.0,
    /** Difference from the print captured when entering WAIT_FOR_CHANGE (0..255). */
    val capturedPrintDiff: Double = 0.0,
    /** Detected convex 4-corner print outline, normalized to [0..1] image coords. */
    val quad: List<Point2D>? = null,
    /** Normalized max corner movement vs previous frame (fraction of diagonal). */
    val cornerJitter: Double = 1.0,
    /** Laplacian variance sharpness inside quad. */
    val sharpness: Double = 0.0,
    /** Fraction of frame-edge pixels changed relative to empty mat. */
    val edgeCrossingRatio: Double = 0.0,
    /** Whether MediaPipe hand check was actually executed on this frame. */
    val handCheckRan: Boolean = false,
    /** Hand landmarker detection confidence (0..1). */
    val handConfidence: Float = 0f,
    /** True if a hand was detected above threshold. */
    val handDetected: Boolean = false,
    /** Optional perceptual hash of the detected print area. */
    val dhash: Long? = null,
)

data class StateMachineOutput(
    val state: CaptureState,
    val mediaId: String?,
    val settleProgress: Float,
    val shouldTriggerCapture: Boolean = false,
    val playStuckWarning: Boolean = false,
    val blockReasons: List<String> = emptyList(),
)

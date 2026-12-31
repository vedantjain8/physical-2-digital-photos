package com.photodigitizer.app.config

/**
 * Single source of truth for every tunable capture threshold.
 * Persisted via DataStore and displayed live in the debug overlay
 * so thresholds can be dialed in on the real stand without rebuilding.
 */
data class CaptureConfig(
    /** Duration (ms) all settling guards must hold continuously before capturing. */
    val settlingHoldMs: Long = 700L,
    /** Time (ms) a print sits unrecognized before playing the "stuck / help" tone. */
    val stuckWarningMs: Long = 5_000L,
    /** Mean frame-to-frame difference below which the scene counts as "still" (0..255). */
    val motionStillThreshold: Double = 3.5,
    /** Mean LAB/intensity difference from empty mat confirming something arrived. */
    val matPresenceThreshold: Double = 10.0,
    /** Mean difference below which the mat is treated as empty again. */
    val matEmptyThreshold: Double = 6.5,
    /** Max normalized corner movement (fraction of frame diagonal) during settling. */
    val maxCornerJitter: Double = 0.015,
    /** Minimum Laplacian variance inside the detected quad for preview sharpness. */
    val minPreviewSharpness: Double = 65.0,
    /** Minimum Laplacian variance inside the detected quad for full-res still. */
    val minStillSharpness: Double = 120.0,
    /** Print quad area as fraction of total frame area (min..max). */
    val minQuadAreaFraction: Double = 0.08,
    val maxQuadAreaFraction: Double = 0.90,
    /** Margin (pixels on analysis frame) near border treated as "frame edge". */
    val edgeMarginPx: Int = 8,
    /** Fraction of frame-edge delta pixels that flags something crossing the border. */
    val edgeCrossingThreshold: Double = 0.03,
    /** Difference from the previously captured print indicating a new print laid on top. */
    val replacementDiffThreshold: Double = 18.0,
    /** dHash Hamming distance at or below which a repeat warning sound fires. */
    val duplicateDhashThreshold: Int = 8,
    /** Burst shot count during CAPTURING. */
    val burstCount: Int = 3,
    /** Delay (ms) before burst to let tiny table/shutter vibration settle. */
    val preBurstSettleMs: Long = 100L,
    /** Minimum hand detection confidence to reject frame. */
    val handConfidenceThreshold: Float = 0.45f,
    /** Run MediaPipe hand detection only when settling/capturing (saves S21 FE thermals). */
    val gateHandDetection: Boolean = true,
    /** Minimum interval (ms) between live analysis frames (~10-12 fps). */
    val analysisIntervalMs: Long = 80L,
    /** Show live threshold debug overlay on viewfinder. */
    val showDebugOverlay: Boolean = true,
)

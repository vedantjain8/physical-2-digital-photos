package com.photodigitizer.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker

data class HandCheckResult(
    val ran: Boolean,
    val detected: Boolean,
    val confidence: Float,
)

/**
 * MediaPipe Hand Landmarker wrapper.
 * Loads assets/hand_landmarker.task (not committed to the public repo; fetched by setup/CI).
 * Fails loudly in logs and surfaces availability so the UI can warn the user clearly.
 */
class HandDetector(
    context: Context,
    private val modelAssetName: String = "hand_landmarker.task",
) {
    private var landmarker: HandLandmarker? = null

    val isAvailable: Boolean
        get() = landmarker != null

    init {
        try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(modelAssetName)
                .build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.IMAGE)
                .setNumHands(2)
                .setMinHandDetectionConfidence(0.4f)
                .setMinHandPresenceConfidence(0.4f)
                .build()
            landmarker = HandLandmarker.createFromOptions(context, options)
        } catch (e: Throwable) {
            Log.w(TAG, "MediaPipe HandLandmarker model '$modelAssetName' unavailable: ${e.message}")
            landmarker = null
        }
    }

    fun detect(bitmap: Bitmap, threshold: Float): HandCheckResult {
        val detector = landmarker ?: return HandCheckResult(ran = false, detected = false, confidence = 0f)
        return try {
            val mpImage = BitmapImageBuilder(bitmap).build()
            val result = detector.detect(mpImage)
            val maxScore = result.handednesses()
                .flatten()
                .maxOfOrNull { it.score() } ?: 0f
            val hasHand = result.landmarks().isNotEmpty() && maxScore >= threshold
            HandCheckResult(ran = true, detected = hasHand, confidence = maxScore)
        } catch (e: Throwable) {
            Log.w(TAG, "Hand detection failed: ${e.message}")
            HandCheckResult(ran = false, detected = false, confidence = 0f)
        }
    }

    fun close() {
        landmarker?.close()
        landmarker = null
    }

    companion object {
        private const val TAG = "HandDetector"
    }
}

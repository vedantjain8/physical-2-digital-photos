package com.photodigitizer.app.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.RggbChannelVector
import android.util.Log
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LockedCameraParams(
    val focusDistanceDiopters: Float?,
    val exposureTimeNs: Long?,
    val iso: Int?,
    val colorGains: RggbChannelVector?,
)

/**
 * CameraX + Camera2Interop wrapper tailored for the Galaxy S21 FE:
 * - Pins to the primary rear 1x lens (no ultrawide/tele switching).
 * - Disables flash & HDR hints where supported.
 * - Supports deterministic Camera2 manual AF/AE/AWB lock with AE_LOCK/AWB_LOCK fallback.
 */
class CameraController(private val context: Context) {

    private var cameraProvider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var imageAnalysis: ImageAnalysis? = null
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    @Volatile
    private var lastFocusDistance: Float? = null
    @Volatile
    private var lastExposureTimeNs: Long? = null
    @Volatile
    private var lastIso: Int? = null
    @Volatile
    private var lastColorGains: RggbChannelVector? = null

    var isLocked: Boolean = false
        private set

    @OptIn(ExperimentalCamera2Interop::class)
    fun bind(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        onAnalysisFrame: (Bitmap, Long) -> Unit,
    ) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider

            val selector = selectMainBackCamera(provider)

            val previewBuilder = Preview.Builder()
            Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(
                object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(
                        session: CameraCaptureSession,
                        request: CaptureRequest,
                        result: TotalCaptureResult,
                    ) {
                        result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocusDistance = it }
                        result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExposureTimeNs = it }
                        result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
                        result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { lastColorGains = it }
                    }
                }
            )
            val preview = previewBuilder.build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }

            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                .setJpegQuality(95)
                .build()
            imageCapture = capture

            val analysisRes = ResolutionSelector.Builder()
                .setResolutionStrategy(
                    ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                )
                .build()

            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(analysisRes)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
                .also { useCase ->
                    useCase.setAnalyzer(analysisExecutor) { proxy ->
                        try {
                            val bmp = imageProxyToRotatedBitmap(proxy)
                            onAnalysisFrame(bmp, System.currentTimeMillis())
                        } finally {
                            proxy.close()
                        }
                    }
                }
            imageAnalysis = analysis

            provider.unbindAll()
            camera = provider.bindToLifecycle(lifecycleOwner, selector, preview, capture, analysis)
        }, ContextCompat.getMainExecutor(context))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun selectMainBackCamera(provider: ProcessCameraProvider): CameraSelector {
        return CameraSelector.Builder()
            .requireLensFacing(CameraSelector.LENS_FACING_BACK)
            .addCameraFilter { infos ->
                // Camera ID "0" is typically the primary 1x wide module with full manual focus.
                val primary = infos.firstOrNull {
                    Camera2CameraInfo.from(it).cameraId == "0"
                }
                if (primary != null) listOf(primary) else infos.take(1)
            }
            .build()
    }

    /**
     * Lock AF, AE, and AWB after calibration.
     * When [useManualLock] is true, pins exact LENS_FOCUS_DISTANCE, exposure time/ISO,
     * and COLOR_CORRECTION_GAINS read from the converged preview stream.
     * When false (Samsung HAL fallback), uses standard AE_LOCK / AWB_LOCK + AF_OFF.
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun lockForSession(useManualLock: Boolean): LockedCameraParams {
        val cam = camera ?: return LockedCameraParams(null, null, null, null)
        val control = Camera2CameraControl.from(cam.cameraControl)
        val info = Camera2CameraInfo.from(cam.cameraInfo)
        val minIso = info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.lower

        val options = CaptureRequestOptions.Builder()
        options.setCaptureRequestOption(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)

        val focusDist = lastFocusDistance
        if (focusDist != null) {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            options.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, focusDist)
        }

        val exp = lastExposureTimeNs
        val iso = lastIso
        val gains = lastColorGains

        if (useManualLock && exp != null && iso != null && gains != null) {
            val clampedIso = if (minIso != null) iso.coerceAtLeast(minIso) else iso
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            options.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            options.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, clampedIso)
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            options.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            options.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_GAINS, gains)
        } else {
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
            options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
        }

        control.setCaptureRequestOptions(options.build())
        isLocked = true
        val params = LockedCameraParams(focusDist, exp, iso, gains)
        Log.i(TAG, "Camera locked (manual=$useManualLock): $params")
        return params
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun unlockCamera() {
        val cam = camera ?: return
        Camera2CameraControl.from(cam.cameraControl).clearCaptureRequestOptions()
        isLocked = false
    }

    suspend fun takeStillToFile(destFile: File): File = suspendCancellableCoroutine { cont ->
        val capture = imageCapture
        if (capture == null) {
            cont.resumeWithException(IllegalStateException("Camera not bound"))
            return@suspendCancellableCoroutine
        }
        destFile.parentFile?.mkdirs()
        val output = ImageCapture.OutputFileOptions.Builder(destFile).build()
        capture.takePicture(
            output,
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    if (cont.isActive) cont.resume(destFile)
                }

                override fun onError(exception: ImageCaptureException) {
                    if (cont.isActive) cont.resumeWithException(exception)
                }
            },
        )
    }

    suspend fun decodeForCheck(file: File): Bitmap = withContext(Dispatchers.IO) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > 1280) {
            sample *= 2
        }
        BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: error("Failed to decode captured JPEG ${file.name}")
    }

    fun release() {
        cameraProvider?.unbindAll()
        analysisExecutor.shutdown()
    }

    private fun imageProxyToRotatedBitmap(proxy: ImageProxy): Bitmap {
        val plane = proxy.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * proxy.width
        val raw = Bitmap.createBitmap(
            proxy.width + rowPadding / pixelStride,
            proxy.height,
            Bitmap.Config.ARGB_8888,
        )
        buffer.rewind()
        raw.copyPixelsFromBuffer(buffer)
        val cropped = if (rowPadding == 0) raw else Bitmap.createBitmap(raw, 0, 0, proxy.width, proxy.height).also { raw.recycle() }
        val rotation = proxy.imageInfo.rotationDegrees
        if (rotation == 0) return cropped
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(cropped, 0, 0, cropped.width, cropped.height, matrix, true).also {
            cropped.recycle()
        }
    }

    companion object {
        private const val TAG = "CameraController"
    }
}

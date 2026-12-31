package com.photodigitizer.app.capture

import android.graphics.Bitmap
import com.photodigitizer.app.config.CaptureConfig
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * OpenCV-based preview & still frame analyzer.
 * Handles off-center rectangular prints and combines empty-mat LAB subtraction
 * with edge detection so both bordered and borderless prints are detected reliably.
 */
class QuadDetector {
    private var emptyMatLab: Mat? = null
    private var prevGray: Mat? = null
    private var lastCapturedGray: Mat? = null
    private var previousQuad: List<Point2D>? = null

    fun setEmptyMatReference(bitmap: Bitmap) {
        val rgba = bitmapToAnalysisMat(bitmap)
        val lab = Mat()
        Imgproc.cvtColor(rgba, lab, Imgproc.COLOR_RGBA2BGR)
        Imgproc.cvtColor(lab, lab, Imgproc.COLOR_BGR2Lab)
        Imgproc.GaussianBlur(lab, lab, Size(5.0, 5.0), 0.0)
        emptyMatLab?.release()
        emptyMatLab = lab
        rgba.release()
    }

    fun setLastCapturedReference(bitmap: Bitmap) {
        val rgba = bitmapToAnalysisMat(bitmap)
        val gray = Mat()
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.GaussianBlur(gray, gray, Size(5.0, 5.0), 0.0)
        lastCapturedGray?.release()
        lastCapturedGray = gray
        rgba.release()
    }

    fun resetTracking() {
        prevGray?.release()
        prevGray = null
        previousQuad = null
    }

    fun release() {
        emptyMatLab?.release(); emptyMatLab = null
        prevGray?.release(); prevGray = null
        lastCapturedGray?.release(); lastCapturedGray = null
        previousQuad = null
    }

    fun analyzeBitmap(
        bitmap: Bitmap,
        timestampMs: Long,
        config: CaptureConfig,
    ): FrameMetrics {
        val rgba = bitmapToAnalysisMat(bitmap)
        val w = rgba.cols()
        val h = rgba.rows()
        val bgr = Mat()
        val lab = Mat()
        val gray = Mat()

        try {
            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
            Imgproc.cvtColor(bgr, lab, Imgproc.COLOR_BGR2Lab)
            Imgproc.GaussianBlur(lab, lab, Size(5.0, 5.0), 0.0)
            Imgproc.cvtColor(bgr, gray, Imgproc.COLOR_BGR2GRAY)

            val motionDiff = prevGray?.let { prev -> meanAbsDiff(prev, gray) } ?: 0.0
            prevGray?.release()
            prevGray = gray.clone()

            val matDiff = emptyMatLab?.let { ref ->
                if (ref.size() == lab.size()) meanAbsDiff(ref, lab) else 0.0
            } ?: 0.0

            val capturedDiff = lastCapturedGray?.let { ref ->
                if (ref.size() == gray.size()) meanAbsDiff(ref, gray) else 0.0
            } ?: 0.0

            val diffMask = emptyMatLab?.let { ref ->
                if (ref.size() == lab.size()) buildPresenceMask(ref, lab) else null
            }

            val edgeCrossing = diffMask?.let { computeEdgeCrossing(it, config.edgeMarginPx) } ?: 0.0
            val quadPx = findBestQuad(gray, diffMask, config)
            val quadNorm = quadPx?.map { Point2D((it.x / w).toFloat(), (it.y / h).toFloat()) }

            val jitter = if (quadNorm != null && previousQuad != null) {
                computeCornerJitter(quadNorm, previousQuad!!)
            } else if (quadNorm != null) {
                0.0
            } else {
                1.0
            }
            previousQuad = quadNorm

            val sharpness = computeLaplacianVariance(gray, quadPx)
            val dhash = quadPx?.let { computeQuadDHash(gray, it) }

            diffMask?.release()

            return FrameMetrics(
                timestampMs = timestampMs,
                matDiff = matDiff,
                motionDiff = motionDiff,
                capturedPrintDiff = capturedDiff,
                quad = quadNorm,
                cornerJitter = jitter,
                sharpness = sharpness,
                edgeCrossingRatio = edgeCrossing,
                dhash = dhash,
            )
        } finally {
            rgba.release()
            bgr.release()
            lab.release()
            gray.release()
        }
    }

    /** Fast sharpness check for full-resolution burst selection & still verification. */
    fun measureSharpness(bitmap: Bitmap): Double {
        val rgba = bitmapToAnalysisMat(bitmap, maxDim = 1280)
        val gray = Mat()
        try {
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            return computeLaplacianVariance(gray, null)
        } finally {
            rgba.release()
            gray.release()
        }
    }

    private fun bitmapToAnalysisMat(bitmap: Bitmap, maxDim: Int = 640): Mat {
        val scale = min(1.0, maxDim.toDouble() / max(bitmap.width, bitmap.height).toDouble())
        val targetW = max(1, (bitmap.width * scale).toInt())
        val targetH = max(1, (bitmap.height * scale).toInt())
        val scaled = if (scale < 0.999) {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }
        val mat = Mat(scaled.height, scaled.width, CvType.CV_8UC4)
        Utils.bitmapToMat(scaled, mat)
        if (scaled !== bitmap) {
            scaled.recycle()
        }
        return mat
    }

    private fun meanAbsDiff(a: Mat, b: Mat): Double {
        val diff = Mat()
        return try {
            Core.absdiff(a, b, diff)
            val mean = Core.mean(diff)
            val vals = mean.`val`
            val count = a.channels()
            var sum = 0.0
            for (i in 0 until count) sum += vals[i]
            sum / count
        } finally {
            diff.release()
        }
    }

    private fun buildPresenceMask(refLab: Mat, curLab: Mat): Mat {
        val diff = Mat()
        val channels = ArrayList<Mat>()
        val combined = Mat()
        val mask = Mat()
        try {
            Core.absdiff(refLab, curLab, diff)
            Core.split(diff, channels)
            // Weight chroma channels slightly higher to help separate subtle white-on-white prints.
            Core.addWeighted(channels[0], 0.5, channels[1], 1.25, 0.0, combined)
            Core.addWeighted(combined, 1.0, channels[2], 1.25, 0.0, combined)
            Imgproc.threshold(combined, mask, 12.0, 255.0, Imgproc.THRESH_BINARY)
            val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(7.0, 7.0))
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, kernel)
            Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_OPEN, kernel)
            kernel.release()
            return mask
        } finally {
            diff.release()
            channels.forEach { it.release() }
            combined.release()
        }
    }

    private fun computeEdgeCrossing(mask: Mat, margin: Int): Double {
        val h = mask.rows()
        val w = mask.cols()
        val m = margin.coerceIn(2, min(w, h) / 10)
        val top = mask.submat(0, m, 0, w)
        val bottom = mask.submat(h - m, h, 0, w)
        val left = mask.submat(0, h, 0, m)
        val right = mask.submat(0, h, w - m, w)
        return try {
            val active = Core.countNonZero(top) + Core.countNonZero(bottom) +
                Core.countNonZero(left) + Core.countNonZero(right)
            val total = (2 * m * w + 2 * m * h).toDouble()
            if (total <= 0.0) 0.0 else active / total
        } finally {
            top.release(); bottom.release(); left.release(); right.release()
        }
    }

    private fun findBestQuad(gray: Mat, diffMask: Mat?, config: CaptureConfig): List<Point>? {
        val frameArea = (gray.rows() * gray.cols()).toDouble()
        val candidates = mutableListOf<List<Point>>()

        if (diffMask != null) {
            extractQuadCandidates(diffMask, frameArea, config, candidates)
        }

        val blurred = Mat()
        val edges = Mat()
        val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
        try {
            Imgproc.GaussianBlur(gray, blurred, Size(5.0, 5.0), 0.0)
            Imgproc.Canny(blurred, edges, 40.0, 120.0)
            Imgproc.dilate(edges, edges, kernel)
            extractQuadCandidates(edges, frameArea, config, candidates)
        } finally {
            blurred.release()
            edges.release()
            kernel.release()
        }

        return candidates.maxByOrNull { quadArea(it) }?.let { orderQuad(it) }
    }

    private fun extractQuadCandidates(
        binary: Mat,
        frameArea: Double,
        config: CaptureConfig,
        out: MutableList<List<Point>>,
    ) {
        val contours = ArrayList<MatOfPoint>()
        val hierarchy = Mat()
        try {
            Imgproc.findContours(binary, contours, hierarchy, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            for (c in contours) {
                val area = Imgproc.contourArea(c)
                val fraction = area / frameArea
                if (fraction < config.minQuadAreaFraction || fraction > config.maxQuadAreaFraction) continue

                val c2f = MatOfPoint2f(*c.toArray())
                val peri = Imgproc.arcLength(c2f, true)
                val approx = MatOfPoint2f()
                Imgproc.approxPolyDP(c2f, approx, 0.02 * peri, true)

                val pts = approx.toList()
                val hull = MatOfPoint(*approx.toArray().map { Point(it.x, it.y) }.toTypedArray())
                if (pts.size == 4 && Imgproc.isContourConvex(hull)) {
                    out += orderQuad(pts)
                }
                c2f.release()
                approx.release()
                hull.release()
            }
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
        }
    }

    private fun orderQuad(pts: List<Point>): List<Point> {
        val sortedBySum = pts.sortedBy { it.x + it.y }
        val sortedByDiff = pts.sortedBy { it.y - it.x }
        val tl = sortedBySum.first()
        val br = sortedBySum.last()
        val tr = sortedByDiff.first()
        val bl = sortedByDiff.last()
        return listOf(tl, tr, br, bl)
    }

    private fun quadArea(pts: List<Point>): Double {
        var sum = 0.0
        for (i in pts.indices) {
            val p1 = pts[i]
            val p2 = pts[(i + 1) % pts.size]
            sum += (p1.x * p2.y - p2.x * p1.y)
        }
        return kotlin.math.abs(sum) * 0.5
    }

    private fun computeCornerJitter(current: List<Point2D>, previous: List<Point2D>): Double {
        if (current.size != 4 || previous.size != 4) return 1.0
        val diag = hypot(1.0, 1.0)
        var maxMove = 0.0
        for (i in 0 until 4) {
            val d = hypot(
                (current[i].x - previous[i].x).toDouble(),
                (current[i].y - previous[i].y).toDouble(),
            ) / diag
            if (d > maxMove) maxMove = d
        }
        return maxMove
    }

    private fun computeLaplacianVariance(gray: Mat, quad: List<Point>?): Double {
        val roi = if (quad != null) {
            val xs = quad.map { it.x }
            val ys = quad.map { it.y }
            val x0 = xs.min().toInt().coerceIn(0, gray.cols() - 2)
            val y0 = ys.min().toInt().coerceIn(0, gray.rows() - 2)
            val x1 = xs.max().toInt().coerceIn(x0 + 1, gray.cols())
            val y1 = ys.max().toInt().coerceIn(y0 + 1, gray.rows())
            gray.submat(y0, y1, x0, x1)
        } else {
            gray
        }
        val lap = Mat()
        val mean = MatOfDouble()
        val stddev = MatOfDouble()
        return try {
            Imgproc.Laplacian(roi, lap, CvType.CV_64F)
            Core.meanStdDev(lap, mean, stddev)
            val sd = stddev.get(0, 0)[0]
            sd * sd
        } finally {
            lap.release()
            mean.release()
            stddev.release()
            if (roi !== gray) roi.release()
        }
    }

    private fun computeQuadDHash(gray: Mat, quad: List<Point>): Long {
        val dst = MatOfPoint2f(
            Point(0.0, 0.0),
            Point(8.0, 0.0),
            Point(8.0, 7.0),
            Point(0.0, 7.0),
        )
        val src = MatOfPoint2f(*quad.toTypedArray())
        val transform = Imgproc.getPerspectiveTransform(src, dst)
        val warped = Mat()
        return try {
            Imgproc.warpPerspective(gray, warped, transform, Size(9.0, 8.0))
            val pixels = IntArray(72)
            val buf = ByteArray(1)
            var idx = 0
            for (r in 0 until 8) {
                for (c in 0 until 9) {
                    warped.get(r, c, buf)
                    pixels[idx++] = buf[0].toInt() and 0xFF
                }
            }
            HashUtils.computeDHash9x8(pixels)
        } finally {
            dst.release()
            src.release()
            transform.release()
            warped.release()
        }
    }
}

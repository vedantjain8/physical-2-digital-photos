package com.photodigitizer.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.photodigitizer.app.capture.FrameMetrics
import com.photodigitizer.app.config.CaptureConfig

@Composable
fun DebugOverlay(
    metrics: FrameMetrics,
    config: CaptureConfig,
    settleProgress: Float,
    blockReasons: List<String>,
    handModelReady: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize()) {
        // Draw detected quad outline directly over the viewfinder.
        val quad = metrics.quad
        if (quad != null && quad.size == 4) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val path = Path().apply {
                    moveTo(quad[0].x * size.width, quad[0].y * size.height)
                    for (i in 1 until 4) {
                        lineTo(quad[i].x * size.width, quad[i].y * size.height)
                    }
                    close()
                }
                val color = if (blockReasons.isEmpty() && settleProgress > 0f) Color(0xFF00E676) else Color(0xFFFFD600)
                drawPath(path, color = color, style = Stroke(width = 6f))
                for (pt in quad) {
                    drawCircle(color = color, radius = 10f, center = Offset(pt.x * size.width, pt.y * size.height))
                }
            }
        }

        if (config.showDebugOverlay) {
            Column(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .background(Color.Black.copy(alpha = 0.62f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                val mono = FontFamily.Monospace
                Text("matΔ   ${"%.1f".format(metrics.matDiff)} (≥${config.matPresenceThreshold})", color = Color.White, fontSize = 11.sp, fontFamily = mono)
                Text("motion ${"%.1f".format(metrics.motionDiff)} (≤${config.motionStillThreshold})", color = Color.White, fontSize = 11.sp, fontFamily = mono)
                Text("sharp  ${"%.0f".format(metrics.sharpness)} (≥${config.minPreviewSharpness.toInt()})", color = Color.White, fontSize = 11.sp, fontFamily = mono)
                Text("jitter ${"%.4f".format(metrics.cornerJitter)} (≤${config.maxCornerJitter})", color = Color.White, fontSize = 11.sp, fontFamily = mono)
                Text("edge   ${"%.3f".format(metrics.edgeCrossingRatio)} (≤${config.edgeCrossingThreshold})", color = Color.White, fontSize = 11.sp, fontFamily = mono)
                Text("replΔ  ${"%.1f".format(metrics.capturedPrintDiff)} (≥${config.replacementDiffThreshold})", color = Color.White, fontSize = 11.sp, fontFamily = mono)
                Text(
                    "hand   ${if (!handModelReady) "MODEL MISSING" else if (!metrics.handCheckRan) "gated" else "${metrics.handDetected} (${"%.2f".format(metrics.handConfidence)})"}",
                    color = if (metrics.handDetected || !handModelReady) Color(0xFFFF6E6E) else Color(0xFF90EE90),
                    fontSize = 11.sp,
                    fontFamily = mono,
                )
                if (blockReasons.isNotEmpty()) {
                    Text("block  ${blockReasons.joinToString(",")}", color = Color(0xFFFFD600), fontSize = 11.sp, fontFamily = mono)
                }
            }
        }
    }
}

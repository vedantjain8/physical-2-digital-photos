package com.photodigitizer.app.ui

import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.photodigitizer.app.capture.CalibrationKind
import com.photodigitizer.app.capture.CaptureState
import com.photodigitizer.app.capture.ScannerUiState

@Composable
fun ScannerScreen(
    uiState: ScannerUiState,
    localNetworkDenied: Boolean,
    onBindPreview: (androidx.lifecycle.LifecycleOwner, PreviewView) -> Unit,
    onOpenSettings: () -> Unit,
    onCaptureCalibration: () -> Unit,
    onFinishCalibration: () -> Unit,
    onResetCalibration: () -> Unit,
    onTogglePause: () -> Unit,
    onManualCapture: () -> Unit,
    onRetakeLast: () -> Unit,
    onRetryUploads: () -> Unit,
) {
    val lifecycleOwner = LocalLifecycleOwner.current

    Column(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        // Top status bar with queue counts & settings gear
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF121212))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = "${uiState.captureState.name}${if (uiState.cameraLocked) " · LOCKED" else ""}",
                    color = if (uiState.duplicateAlert) Color(0xFFFFB74D) else Color.White,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                )
                Text(
                    text = "Cap ${uiState.counts.captured} · Pend ${uiState.counts.pending} · Sent ${uiState.counts.sent} · Fail ${uiState.counts.failed}",
                    color = Color(0xFFBDBDBD),
                    fontSize = 12.sp,
                )
            }
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Default.Settings, contentDescription = "Settings", tint = Color.White)
            }
        }

        if (localNetworkDenied) {
            Text(
                text = "Local network permission denied. Allow Nearby Devices / Local Network in Settings so uploads can reach your server.",
                color = Color.White,
                fontSize = 12.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFB71C1C))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }

        if (!uiState.settings.isServerConfigured) {
            Text(
                text = "Server not configured yet — open Settings to enter host, port, and token. Captures still queue safely offline.",
                color = Color.Black,
                fontSize = 12.sp,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFFFD54F))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }

        // Camera preview + quad/metrics overlay
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        scaleType = PreviewView.ScaleType.FIT_CENTER
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        onBindPreview(lifecycleOwner, this)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            DebugOverlay(
                metrics = uiState.latestMetrics,
                config = uiState.settings.captureConfig,
                settleProgress = uiState.settleProgress,
                blockReasons = uiState.blockReasons,
                handModelReady = uiState.handDetectorAvailable,
            )
        }

        // Settle progress bar
        LinearProgressIndicator(
            progress = { uiState.settleProgress },
            modifier = Modifier.fillMaxWidth(),
            color = Color(0xFF00E676),
            trackColor = Color(0xFF262626),
        )

        // Bottom controls
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF121212))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = uiState.statusMessage,
                color = if (uiState.duplicateAlert) Color(0xFFFFB74D) else Color.White,
                style = MaterialTheme.typography.bodyMedium,
            )

            if (uiState.captureState == CaptureState.CALIBRATE) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = onCaptureCalibration,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Capture ${uiState.calibrationStep.label}")
                    }
                    if (uiState.calibrationStep == CalibrationKind.GREY_CARD) {
                        OutlinedButton(onClick = onFinishCalibration) {
                            Text("Start Scanning", color = Color.White)
                        }
                    }
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = onTogglePause,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (uiState.paused) Color(0xFF2E7D32) else Color(0xFF424242),
                        ),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (uiState.paused) "Resume" else "Pause")
                    }
                    Button(onClick = onManualCapture, modifier = Modifier.weight(1f)) {
                        Text("Manual")
                    }
                    OutlinedButton(onClick = onRetakeLast, modifier = Modifier.weight(1f)) {
                        Text("Retake", color = Color.White)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = onRetryUploads, modifier = Modifier.weight(1f)) {
                        Text("Retry now (${uiState.counts.failed})", color = Color.White)
                    }
                    OutlinedButton(onClick = onResetCalibration, modifier = Modifier.weight(1f)) {
                        Text("Recalibrate", color = Color.White)
                    }
                }
            }
        }
    }
}

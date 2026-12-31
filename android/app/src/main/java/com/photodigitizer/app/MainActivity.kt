package com.photodigitizer.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.photodigitizer.app.capture.CaptureCoordinator
import com.photodigitizer.app.ui.PermissionsHelper
import com.photodigitizer.app.ui.ScannerScreen
import com.photodigitizer.app.ui.SettingsScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var coordinator: CaptureCoordinator

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep screen on continuously while scanning (phone runs on a charger).
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val app = application as PhotoDigitizerApp
        coordinator = CaptureCoordinator(this, app.settingsRepo, app.captureRepo)

        setContent {
            MaterialTheme {
                val scope = rememberCoroutineScope()
                val uiState by coordinator.uiState.collectAsState()
                var showSettings by remember { mutableStateOf(false) }
                var hasCamera by remember { mutableStateOf(PermissionsHelper.hasCameraPermission(this)) }
                var localNetDenied by remember { mutableStateOf(!PermissionsHelper.hasLocalNetworkPermission(this)) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { results ->
                    hasCamera = PermissionsHelper.hasCameraPermission(this)
                    localNetDenied = !PermissionsHelper.hasLocalNetworkPermission(this)
                    if (results.containsKey(PermissionsHelper.ACCESS_LOCAL_NETWORK)) {
                        localNetDenied = results[PermissionsHelper.ACCESS_LOCAL_NETWORK] != true
                    }
                }

                LaunchedEffect(Unit) {
                    if (!hasCamera || (PermissionsHelper.needsLocalNetworkPermission() && localNetDenied)) {
                        permissionLauncher.launch(PermissionsHelper.requiredPermissions())
                    }
                }

                if (!hasCamera) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text("Camera permission is required to scan prints.")
                        Button(
                            onClick = { permissionLauncher.launch(PermissionsHelper.requiredPermissions()) },
                            modifier = Modifier.padding(top = 12.dp),
                        ) {
                            Text("Grant permissions")
                        }
                    }
                } else if (showSettings) {
                    SettingsScreen(
                        initial = uiState.settings,
                        onSave = { updated ->
                            scope.launch { app.settingsRepo.updateSettings(updated) }
                        },
                        onBack = { showSettings = false },
                    )
                } else {
                    ScannerScreen(
                        uiState = uiState,
                        localNetworkDenied = localNetDenied,
                        onBindPreview = { owner, preview -> coordinator.bindCamera(owner, preview) },
                        onOpenSettings = { showSettings = true },
                        onCaptureCalibration = { coordinator.captureCalibrationStep() },
                        onFinishCalibration = { coordinator.finishCalibration() },
                        onResetCalibration = { coordinator.resetCalibration() },
                        onTogglePause = { coordinator.togglePause() },
                        onManualCapture = { coordinator.triggerManualCapture() },
                        onRetakeLast = { coordinator.triggerRetakeLast() },
                        onRetryUploads = { coordinator.retryUploadsNow() },
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        coordinator.release()
        super.onDestroy()
    }
}

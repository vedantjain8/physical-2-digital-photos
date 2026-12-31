package com.photodigitizer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.photodigitizer.app.config.AppSettings
import com.photodigitizer.app.network.ApiClient
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    initial: AppSettings,
    onSave: (AppSettings) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val apiClient = remember { ApiClient() }

    var host by remember(initial) { mutableStateOf(initial.serverHost) }
    var portText by remember(initial) { mutableStateOf(initial.serverPort.toString()) }
    var token by remember(initial) { mutableStateOf(initial.apiToken) }
    var sessionId by remember(initial) { mutableStateOf(initial.sessionId) }
    var deviceName by remember(initial) { mutableStateOf(initial.deviceName) }
    var strictLocalOnly by remember(initial) { mutableStateOf(initial.strictLocalOnly) }
    var manualLock by remember(initial) { mutableStateOf(initial.useManualCamera2Lock) }
    var sound by remember(initial) { mutableStateOf(initial.soundEnabled) }
    var vibrate by remember(initial) { mutableStateOf(initial.vibrationEnabled) }
    var debugOverlay by remember(initial) { mutableStateOf(initial.captureConfig.showDebugOverlay) }
    var gateHands by remember(initial) { mutableStateOf(initial.captureConfig.gateHandDetection) }

    var settlingMs by remember(initial) { mutableStateOf(initial.captureConfig.settlingHoldMs.toString()) }
    var motionThresh by remember(initial) { mutableStateOf(initial.captureConfig.motionStillThreshold.toString()) }
    var matPresence by remember(initial) { mutableStateOf(initial.captureConfig.matPresenceThreshold.toString()) }
    var minSharp by remember(initial) { mutableStateOf(initial.captureConfig.minPreviewSharpness.toString()) }
    var edgeThresh by remember(initial) { mutableStateOf(initial.captureConfig.edgeCrossingThreshold.toString()) }
    var replDiff by remember(initial) { mutableStateOf(initial.captureConfig.replacementDiffThreshold.toString()) }

    var testResult by remember { mutableStateOf<String?>(null) }

    fun buildSettings(): AppSettings = initial.copy(
        serverHost = host.trim(),
        serverPort = portText.toIntOrNull()?.coerceIn(1, 65535) ?: 8000,
        apiToken = token.trim(),
        sessionId = sessionId.trim().ifEmpty { "default" },
        deviceName = deviceName.trim().ifEmpty { initial.deviceName },
        strictLocalOnly = strictLocalOnly,
        useManualCamera2Lock = manualLock,
        soundEnabled = sound,
        vibrationEnabled = vibrate,
        captureConfig = initial.captureConfig.copy(
            showDebugOverlay = debugOverlay,
            gateHandDetection = gateHands,
            settlingHoldMs = settlingMs.toLongOrNull() ?: initial.captureConfig.settlingHoldMs,
            motionStillThreshold = motionThresh.toDoubleOrNull() ?: initial.captureConfig.motionStillThreshold,
            matPresenceThreshold = matPresence.toDoubleOrNull() ?: initial.captureConfig.matPresenceThreshold,
            minPreviewSharpness = minSharp.toDoubleOrNull() ?: initial.captureConfig.minPreviewSharpness,
            edgeCrossingThreshold = edgeThresh.toDoubleOrNull() ?: initial.captureConfig.edgeCrossingThreshold,
            replacementDiffThreshold = replDiff.toDoubleOrNull() ?: initial.captureConfig.replacementDiffThreshold,
        ),
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Server (Tailscale / LAN)", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = host,
                onValueChange = { host = it },
                label = { Text("Server IP or hostname") },
                placeholder = { Text("e.g. your Tailscale IP") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = portText,
                onValueChange = { portText = it.filter(Char::isDigit) },
                label = { Text("Port") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = token,
                onValueChange = { token = it },
                label = { Text("Shared API Token") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = sessionId,
                onValueChange = { sessionId = it },
                label = { Text("Session ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = deviceName,
                onValueChange = { deviceName = it },
                label = { Text("Phone label (for multi-phone UI)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        val candidate = buildSettings()
                        testResult = "Testing ${candidate.baseUrl}..."
                        scope.launch {
                            val res = apiClient.testConnection(candidate)
                            testResult = res.message
                        }
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Test connection")
                }
                Button(
                    onClick = {
                        onSave(buildSettings())
                        onBack()
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("Save")
                }
            }
            testResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

            Text("Capture & Camera", style = MaterialTheme.typography.titleMedium)
            SwitchRow("Strict local-only mode (block public hosts)", strictLocalOnly) { strictLocalOnly = it }
            SwitchRow("Manual Camera2 AF/AE/AWB lock", manualLock) { manualLock = it }
            SwitchRow("Sound feedback", sound) { sound = it }
            SwitchRow("Vibration feedback", vibrate) { vibrate = it }
            SwitchRow("Show debug overlay", debugOverlay) { debugOverlay = it }
            SwitchRow("Gate MediaPipe hand check (cooler)", gateHands) { gateHands = it }

            Text("Detection Thresholds", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(settlingMs, { settlingMs = it }, label = { Text("Settling hold (ms)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(motionThresh, { motionThresh = it }, label = { Text("Motion still max") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(matPresence, { matPresence = it }, label = { Text("Mat presence diff min") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(minSharp, { minSharp = it }, label = { Text("Preview sharpness min") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(edgeThresh, { edgeThresh = it }, label = { Text("Edge crossing max") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(replDiff, { replDiff = it }, label = { Text("Replacement print diff min") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

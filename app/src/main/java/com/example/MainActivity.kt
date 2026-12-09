package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.BeatFlashScreen
import com.example.ui.BeatFlashViewModel
import com.example.ui.theme.BeatFlashTheme

class MainActivity : ComponentActivity() {

    private val viewModel: BeatFlashViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()

            val permissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestMultiplePermissions(),
            ) { results ->
                val cameraGranted = results[Manifest.permission.CAMERA]
                    ?: hasPermission(Manifest.permission.CAMERA)
                val audioGranted = results[Manifest.permission.RECORD_AUDIO]
                    ?: hasPermission(Manifest.permission.RECORD_AUDIO)
                val allGranted = cameraGranted && audioGranted
                viewModel.syncPermissions(granted = allGranted, showDeniedMessage = !allGranted)
                if (allGranted) {
                    viewModel.startListening()
                }
            }

            LaunchedEffect(Unit) {
                viewModel.syncPermissions(granted = hasRequiredPermissions())
            }

            BeatFlashTheme {
                BeatFlashScreen(
                    uiState = uiState,
                    onStartStopClick = {
                        if (uiState.isListening) {
                            viewModel.stopListening()
                        } else if (hasRequiredPermissions()) {
                            viewModel.syncPermissions(granted = true)
                            viewModel.startListening()
                        } else {
                            permissionLauncher.launch(REQUIRED_PERMISSIONS)
                        }
                    },
                    onSensitivityChange = viewModel::updateSensitivity,
                    onSyncModeChange = viewModel::updateSyncMode,
                    onFrequencyTargetChange = viewModel::updateFrequencyTarget,
                    onMinPowerChange = viewModel::updateMinPower,
                    onMaxPowerChange = viewModel::updateMaxPower,
                    onResponseSpeedChange = viewModel::updateResponseSpeed,
                    onTestFlashClick = {
                        if (hasPermission(Manifest.permission.CAMERA)) {
                            viewModel.triggerTestFlash()
                        } else {
                            permissionLauncher.launch(REQUIRED_PERMISSIONS)
                        }
                    },
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (viewModel.uiState.value.isListening) {
            viewModel.stopListening()
        }
    }

    private fun hasRequiredPermissions(): Boolean {
        return REQUIRED_PERMISSIONS.all { hasPermission(it) }
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) ==
            PackageManager.PERMISSION_GRANTED
    }

    companion object {
        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
        )
    }
}

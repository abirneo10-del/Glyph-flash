package com.example.ui

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.audio.AudioBeatEngine
import com.example.audio.AudioEngineSnapshot
import com.example.audio.BeatDetector
import com.example.audio.EngineError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BeatFlashUiState(
    val isListening: Boolean = false,
    val isTorchOn: Boolean = false,
    val hasFlashHardware: Boolean = true,
    val hasRequiredPermissions: Boolean = false,
    val permissionsDenied: Boolean = false,
    val sensitivity: Float = 0.65f,
    val bassEnergy: Float = 0f,
    val peakEnergy: Float = 0f,
    val spectrumBands: List<Float> = List(BeatDetector.DEFAULT_BAND_COUNT) { 0f },
    val beatsDetected: Int = 0,
    val estimatedBpm: Int? = null,
    @StringRes val statusResId: Int = R.string.status_ready,
)

class BeatFlashViewModel(application: Application) : AndroidViewModel(application) {

    private val engine = AudioBeatEngine(application)

    private val _uiState = MutableStateFlow(
        BeatFlashUiState(hasFlashHardware = engine.hasFlashHardware),
    )
    val uiState: StateFlow<BeatFlashUiState> = _uiState.asStateFlow()

    init {
        engine.setSensitivity(_uiState.value.sensitivity)
        viewModelScope.launch {
            engine.snapshot.collect { snapshot ->
                _uiState.update { current ->
                    current.copy(
                        isListening = snapshot.isRunning,
                        isTorchOn = snapshot.isTorchOn,
                        hasFlashHardware = snapshot.hasFlashHardware,
                        bassEnergy = snapshot.bassEnergy,
                        peakEnergy = snapshot.peakEnergy,
                        spectrumBands = snapshot.spectrumBands,
                        beatsDetected = snapshot.beatsDetected,
                        estimatedBpm = snapshot.estimatedBpm,
                        statusResId = resolveStatusResId(
                            snapshot = snapshot,
                            hasPermissions = current.hasRequiredPermissions,
                            permissionsDenied = current.permissionsDenied,
                        ),
                    )
                }
            }
        }
    }

    fun syncPermissions(granted: Boolean, showDeniedMessage: Boolean = false) {
        _uiState.update { current ->
            val denied = !granted && showDeniedMessage
            current.copy(
                hasRequiredPermissions = granted,
                permissionsDenied = denied,
                statusResId = resolveStatusResId(
                    snapshot = engine.snapshot.value,
                    hasPermissions = granted,
                    permissionsDenied = denied,
                ),
            )
        }
    }

    fun startListening() {
        engine.start()
    }

    fun stopListening() {
        engine.stop()
    }

    fun updateSensitivity(value: Float) {
        val clamped = value.coerceIn(0f, 1f)
        engine.setSensitivity(clamped)
        _uiState.update { it.copy(sensitivity = clamped) }
    }

    fun triggerTestFlash() {
        engine.triggerTestPulse()
    }

    private fun resolveStatusResId(
        snapshot: AudioEngineSnapshot,
        hasPermissions: Boolean,
        permissionsDenied: Boolean,
    ): Int {
        return when {
            snapshot.errorState == EngineError.VISUALIZER_INIT_FAILED -> R.string.status_visualizer_error
            snapshot.isRunning && !snapshot.hasFlashHardware -> R.string.status_no_flash
            snapshot.isRunning -> R.string.status_listening
            permissionsDenied -> R.string.status_permissions_denied
            !hasPermissions -> R.string.status_permissions_needed
            !snapshot.hasFlashHardware -> R.string.status_no_flash
            else -> R.string.status_ready
        }
    }

    override fun onCleared() {
        engine.release()
        super.onCleared()
    }
}

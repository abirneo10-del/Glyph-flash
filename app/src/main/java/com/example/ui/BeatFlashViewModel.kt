package com.example.ui

import android.app.Application
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.audio.ActiveCaptureSource
import com.example.audio.AudioEngineSnapshot
import com.example.audio.AudioSourcePreference
import com.example.audio.BeatDetector
import com.example.audio.BeatFlashEngineProvider
import com.example.audio.EngineError
import com.example.audio.FlashConfig
import com.example.audio.FlashSyncMode
import com.example.audio.FrequencyBandTarget
import com.example.service.BeatFlashService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class BeatFlashUiState(
    val isListening: Boolean = false,
    val isTorchOn: Boolean = false,
    val torchIntensity: Float = 0f,
    val hasFlashHardware: Boolean = true,
    val supportsVariableBrightness: Boolean = false,
    val maxStrengthLevel: Int = 1,
    val activeCaptureSource: ActiveCaptureSource = ActiveCaptureSource.NONE,
    val hasRequiredPermissions: Boolean = false,
    val permissionsDenied: Boolean = false,
    val flashConfig: FlashConfig = FlashConfig(),
    val bassEnergy: Float = 0f,
    val songEnergy: Float = 0f,
    val peakEnergy: Float = 0f,
    val dominantFrequencyHz: Int = 120,
    val normalizedFrequency: Float = 0.15f,
    val spectrumBands: List<Float> = List(BeatDetector.DEFAULT_BAND_COUNT) { 0f },
    val beatsDetected: Int = 0,
    val estimatedBpm: Int? = null,
    @StringRes val statusResId: Int = R.string.status_ready,
) {
    val sensitivity: Float
        get() = flashConfig.sensitivity
}

class BeatFlashViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val engine = BeatFlashEngineProvider.get(appContext)

    private val _uiState = MutableStateFlow(
        BeatFlashUiState(
            hasFlashHardware = engine.hasFlashHardware,
            supportsVariableBrightness = engine.supportsVariableBrightness,
            maxStrengthLevel = engine.maxStrengthLevel,
        ),
    )
    val uiState: StateFlow<BeatFlashUiState> = _uiState.asStateFlow()

    init {
        engine.updateConfig(_uiState.value.flashConfig)
        viewModelScope.launch {
            engine.snapshot.collect { snapshot ->
                _uiState.update { current ->
                    current.copy(
                        isListening = snapshot.isRunning,
                        isTorchOn = snapshot.isTorchOn,
                        torchIntensity = snapshot.torchIntensity,
                        hasFlashHardware = snapshot.hasFlashHardware,
                        supportsVariableBrightness = snapshot.supportsVariableBrightness,
                        maxStrengthLevel = snapshot.maxStrengthLevel,
                        activeCaptureSource = snapshot.activeCaptureSource,
                        bassEnergy = snapshot.bassEnergy,
                        songEnergy = snapshot.songEnergy,
                        peakEnergy = snapshot.peakEnergy,
                        dominantFrequencyHz = snapshot.dominantFrequencyHz,
                        normalizedFrequency = snapshot.normalizedFrequency,
                        spectrumBands = snapshot.spectrumBands,
                        beatsDetected = snapshot.beatsDetected,
                        estimatedBpm = snapshot.estimatedBpm,
                        statusResId = resolveStatusResId(
                            snapshot = snapshot,
                            syncMode = current.flashConfig.syncMode,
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
                    syncMode = current.flashConfig.syncMode,
                    hasPermissions = granted,
                    permissionsDenied = denied,
                ),
            )
        }
    }

    fun startListening() {
        BeatFlashService.start(appContext)
    }

    fun stopListening() {
        BeatFlashService.stop(appContext)
        engine.stop()
    }

    fun updateSensitivity(value: Float) {
        updateConfig { it.copy(sensitivity = value.coerceIn(0f, 1f)) }
    }

    fun updateSyncMode(mode: FlashSyncMode) {
        updateConfig { it.copy(syncMode = mode) }
    }

    fun updateAudioSource(source: AudioSourcePreference) {
        updateConfig { it.copy(audioSource = source) }
    }

    fun updateFrequencyTarget(target: FrequencyBandTarget) {
        updateConfig { it.copy(frequencyTarget = target) }
    }

    fun updateMinPower(value: Float) {
        updateConfig { current ->
            val clampedMin = value.coerceIn(0f, 0.50f)
            val adjustedMax = current.maxPower.coerceAtLeast(clampedMin + 0.10f)
            current.copy(minPower = clampedMin, maxPower = adjustedMax)
        }
    }

    fun updateMaxPower(value: Float) {
        updateConfig { current ->
            val clampedMax = value.coerceIn(0.25f, 1.0f)
            val adjustedMin = current.minPower.coerceAtMost(clampedMax - 0.10f)
            current.copy(minPower = adjustedMin, maxPower = clampedMax)
        }
    }

    fun updateResponseSpeed(value: Float) {
        updateConfig { it.copy(responseSpeed = value.coerceIn(0f, 1f)) }
    }

    fun triggerTestFlash() {
        engine.triggerTestPulse(_uiState.value.flashConfig.maxPower)
    }

    private inline fun updateConfig(transform: (FlashConfig) -> FlashConfig) {
        _uiState.update { current ->
            val nextConfig = transform(current.flashConfig)
            engine.updateConfig(nextConfig)
            current.copy(
                flashConfig = nextConfig,
                statusResId = resolveStatusResId(
                    snapshot = engine.snapshot.value,
                    syncMode = nextConfig.syncMode,
                    hasPermissions = current.hasRequiredPermissions,
                    permissionsDenied = current.permissionsDenied,
                ),
            )
        }
    }

    private fun resolveStatusResId(
        snapshot: AudioEngineSnapshot,
        syncMode: FlashSyncMode,
        hasPermissions: Boolean,
        permissionsDenied: Boolean,
    ): Int {
        return when {
            snapshot.errorState == EngineError.VISUALIZER_INIT_FAILED -> R.string.status_visualizer_error
            snapshot.isRunning && !snapshot.hasFlashHardware -> R.string.status_no_flash
            snapshot.isRunning && snapshot.activeCaptureSource == ActiveCaptureSource.MICROPHONE_FALLBACK ->
                R.string.status_listening_mic_fallback
            snapshot.isRunning -> when (syncMode) {
                FlashSyncMode.BEAT_DIM -> R.string.status_listening_beat_dim
                FlashSyncMode.SONG_FOLLOW -> R.string.status_listening_song_flow
                FlashSyncMode.BEAT_STROBE -> R.string.status_listening_beat_strobe
            }
            permissionsDenied -> R.string.status_permissions_denied
            !hasPermissions -> R.string.status_permissions_needed
            !snapshot.hasFlashHardware -> R.string.status_no_flash
            else -> R.string.status_ready
        }
    }
}

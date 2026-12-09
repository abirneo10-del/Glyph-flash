package com.example.audio

import android.content.Context
import android.media.audiofx.Visualizer
import android.os.SystemClock
import com.example.torch.TorchController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class AudioEngineSnapshot(
    val isRunning: Boolean = false,
    val isTorchOn: Boolean = false,
    val torchIntensity: Float = 0f,
    val hasFlashHardware: Boolean = true,
    val supportsVariableBrightness: Boolean = false,
    val maxStrengthLevel: Int = 1,
    val bassEnergy: Float = 0f,
    val songEnergy: Float = 0f,
    val peakEnergy: Float = 0f,
    val spectrumBands: List<Float> = List(BeatDetector.DEFAULT_BAND_COUNT) { 0f },
    val beatsDetected: Int = 0,
    val estimatedBpm: Int? = null,
    val errorState: EngineError? = null,
)

enum class EngineError {
    VISUALIZER_INIT_FAILED,
    TORCH_ACCESS_FAILED,
}

/**
 * Coordinates [Visualizer] session 0 FFT capture, [BeatDetector] analysis, and [TorchController]
 * including variable torch strength (Android 13+) and proportional pulse modulation for binary LEDs.
 */
class AudioBeatEngine(context: Context) {

    private val torchController = TorchController(context.applicationContext)
    private val beatDetector = BeatDetector()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var visualizer: Visualizer? = null
    private var pulseMonitorJob: Job? = null
    private var pwmStepCounter: Int = 0

    @Volatile
    private var flashConfig: FlashConfig = FlashConfig()

    private val _snapshot = MutableStateFlow(
        AudioEngineSnapshot(
            hasFlashHardware = torchController.hasFlashHardware,
            supportsVariableBrightness = torchController.supportsVariableBrightness,
            maxStrengthLevel = torchController.maxStrengthLevel,
        ),
    )
    val snapshot: StateFlow<AudioEngineSnapshot> = _snapshot.asStateFlow()

    val hasFlashHardware: Boolean
        get() = torchController.hasFlashHardware

    val supportsVariableBrightness: Boolean
        get() = torchController.supportsVariableBrightness

    val maxStrengthLevel: Int
        get() = torchController.maxStrengthLevel

    fun updateConfig(config: FlashConfig) {
        flashConfig = config
    }

    @Synchronized
    fun start(): Boolean {
        if (visualizer != null) return true

        beatDetector.reset()
        pwmStepCounter = 0
        return try {
            val audioVisualizer = Visualizer(0).apply {
                val sizeRange = Visualizer.getCaptureSizeRange()
                val preferredSize = 1024.coerceIn(sizeRange[0], sizeRange[1])
                captureSize = preferredSize
                scalingMode = Visualizer.SCALING_MODE_NORMALIZED

                val captureRate = Visualizer.getMaxCaptureRate().coerceAtMost(40_000)
                setDataCaptureListener(
                    object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(
                            visualizer: Visualizer?,
                            waveform: ByteArray?,
                            samplingRate: Int,
                        ) = Unit

                        override fun onFftDataCapture(
                            visualizer: Visualizer?,
                            fft: ByteArray?,
                            samplingRate: Int,
                        ) {
                            if (fft != null) {
                                processFftFrame(fft, samplingRate)
                            }
                        }
                    },
                    captureRate,
                    false,
                    true,
                )
                enabled = true
            }

            visualizer = audioVisualizer
            _snapshot.value = AudioEngineSnapshot(
                isRunning = true,
                isTorchOn = false,
                torchIntensity = 0f,
                hasFlashHardware = torchController.hasFlashHardware,
                supportsVariableBrightness = torchController.supportsVariableBrightness,
                maxStrengthLevel = torchController.maxStrengthLevel,
                errorState = null,
            )
            startPulseWatchdog()
            true
        } catch (_: Exception) {
            releaseVisualizer()
            torchController.turnOffSafely()
            _snapshot.value = _snapshot.value.copy(
                isRunning = false,
                isTorchOn = false,
                torchIntensity = 0f,
                errorState = EngineError.VISUALIZER_INIT_FAILED,
            )
            false
        }
    }

    @Synchronized
    fun stop() {
        pulseMonitorJob?.cancel()
        pulseMonitorJob = null
        releaseVisualizer()
        torchController.turnOffSafely()
        beatDetector.reset()
        _snapshot.value = AudioEngineSnapshot(
            isRunning = false,
            isTorchOn = false,
            torchIntensity = 0f,
            hasFlashHardware = torchController.hasFlashHardware,
            supportsVariableBrightness = torchController.supportsVariableBrightness,
            maxStrengthLevel = torchController.maxStrengthLevel,
            spectrumBands = List(BeatDetector.DEFAULT_BAND_COUNT) { 0f },
            beatsDetected = _snapshot.value.beatsDetected,
            errorState = null,
        )
    }

    fun triggerTestPulse(power: Float = flashConfig.maxPower) {
        scope.launch {
            val clamped = power.coerceIn(0.1f, 1f)
            if (torchController.hasFlashHardware) {
                torchController.setTorchIntensity(clamped)
            }
            _snapshot.value = _snapshot.value.copy(isTorchOn = true, torchIntensity = clamped)
            delay(200L)
            if (!beatDetector.isTorchHoldActive(SystemClock.elapsedRealtime())) {
                torchController.turnOffSafely()
                _snapshot.value = _snapshot.value.copy(isTorchOn = false, torchIntensity = 0f)
            }
        }
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private fun processFftFrame(fft: ByteArray, samplingRateMilliHz: Int) {
        val nowMs = SystemClock.elapsedRealtime()
        val config = flashConfig
        val frame = beatDetector.analyze(
            fft = fft,
            samplingRateMilliHz = samplingRateMilliHz,
            config = config,
            nowMs = nowMs,
        )

        val torchError = applyTorchOutput(
            targetIntensity = frame.targetIntensity,
            isBeatTriggered = frame.isBeatTriggered,
        )

        val current = _snapshot.value
        _snapshot.value = current.copy(
            isRunning = true,
            isTorchOn = frame.shouldTorchBeOn,
            torchIntensity = frame.targetIntensity,
            bassEnergy = frame.bassEnergy,
            songEnergy = frame.songEnergy,
            peakEnergy = frame.peakEnergy,
            spectrumBands = frame.spectrumBands,
            beatsDetected = current.beatsDetected + if (frame.isBeatTriggered) 1 else 0,
            estimatedBpm = frame.estimatedBpm,
            errorState = torchError,
        )
    }

    private fun applyTorchOutput(
        targetIntensity: Float,
        isBeatTriggered: Boolean,
    ): EngineError? {
        if (!torchController.hasFlashHardware) return null
        if (targetIntensity <= 0.01f) {
            torchController.setTorch(false)
            return null
        }

        val ok = if (torchController.supportsVariableBrightness) {
            torchController.setTorchIntensity(targetIntensity)
        } else {
            // Binary LEDs simulate low vs powerful flash via proportional duty cycle
            val shouldIlluminate = if (isBeatTriggered || targetIntensity >= 0.72f) {
                true
            } else {
                val activeSlots = (targetIntensity * 6f).toInt().coerceIn(1, 6)
                (pwmStepCounter % 6) < activeSlots
            }
            torchController.setTorch(shouldIlluminate)
        }
        return if (!ok) EngineError.TORCH_ACCESS_FAILED else null
    }

    private fun startPulseWatchdog() {
        pulseMonitorJob?.cancel()
        pulseMonitorJob = scope.launch {
            while (isActive) {
                delay(28L)
                pwmStepCounter = (pwmStepCounter + 1) % 60
                val nowMs = SystemClock.elapsedRealtime()
                val current = _snapshot.value
                val decayed = beatDetector.decayedIntensity(nowMs, flashConfig)
                if (decayed <= 0.01f && (current.isTorchOn || current.torchIntensity > 0f)) {
                    torchController.turnOffSafely()
                    _snapshot.value = current.copy(
                        isTorchOn = false,
                        torchIntensity = 0f,
                        bassEnergy = current.bassEnergy * 0.6f,
                        songEnergy = current.songEnergy * 0.6f,
                    )
                } else if (decayed > 0.01f && !torchController.supportsVariableBrightness) {
                    applyTorchOutput(targetIntensity = decayed, isBeatTriggered = false)
                }
            }
        }
    }

    private fun releaseVisualizer() {
        try {
            visualizer?.enabled = false
        } catch (_: Exception) {
        }
        try {
            visualizer?.release()
        } catch (_: Exception) {
        }
        visualizer = null
    }
}

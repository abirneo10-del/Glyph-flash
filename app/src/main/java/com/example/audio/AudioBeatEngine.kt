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
    val hasFlashHardware: Boolean = true,
    val bassEnergy: Float = 0f,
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
 * Coordinates [Visualizer] session 0 FFT capture, [BeatDetector] analysis, and [TorchController].
 */
class AudioBeatEngine(context: Context) {

    private val torchController = TorchController(context.applicationContext)
    private val beatDetector = BeatDetector()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var visualizer: Visualizer? = null
    private var pulseMonitorJob: Job? = null

    @Volatile
    private var sensitivity: Float = 0.65f

    private val _snapshot = MutableStateFlow(
        AudioEngineSnapshot(hasFlashHardware = torchController.hasFlashHardware),
    )
    val snapshot: StateFlow<AudioEngineSnapshot> = _snapshot.asStateFlow()

    val hasFlashHardware: Boolean
        get() = torchController.hasFlashHardware

    fun setSensitivity(value: Float) {
        sensitivity = value.coerceIn(0f, 1f)
    }

    @Synchronized
    fun start(): Boolean {
        if (visualizer != null) return true

        beatDetector.reset()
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
                hasFlashHardware = torchController.hasFlashHardware,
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
            hasFlashHardware = torchController.hasFlashHardware,
            spectrumBands = List(BeatDetector.DEFAULT_BAND_COUNT) { 0f },
            beatsDetected = _snapshot.value.beatsDetected,
            errorState = null,
        )
    }

    fun triggerTestPulse() {
        scope.launch {
            if (torchController.hasFlashHardware) {
                torchController.setTorch(true)
            }
            _snapshot.value = _snapshot.value.copy(isTorchOn = true)
            delay(180L)
            if (!beatDetector.isTorchHoldActive(SystemClock.elapsedRealtime())) {
                torchController.turnOffSafely()
                _snapshot.value = _snapshot.value.copy(isTorchOn = false)
            }
        }
    }

    fun release() {
        stop()
        scope.cancel()
    }

    private fun processFftFrame(fft: ByteArray, samplingRateMilliHz: Int) {
        val nowMs = SystemClock.elapsedRealtime()
        val frame = beatDetector.analyze(
            fft = fft,
            samplingRateMilliHz = samplingRateMilliHz,
            sensitivity = sensitivity,
            nowMs = nowMs,
        )

        var torchError: EngineError? = null
        if (torchController.hasFlashHardware) {
            val ok = torchController.setTorch(frame.shouldTorchBeOn)
            if (!ok && frame.shouldTorchBeOn) {
                torchError = EngineError.TORCH_ACCESS_FAILED
            }
        }

        val current = _snapshot.value
        _snapshot.value = current.copy(
            isRunning = true,
            isTorchOn = frame.shouldTorchBeOn,
            bassEnergy = frame.bassEnergy,
            peakEnergy = frame.peakEnergy,
            spectrumBands = frame.spectrumBands,
            beatsDetected = current.beatsDetected + if (frame.isBeatTriggered) 1 else 0,
            estimatedBpm = frame.estimatedBpm,
            errorState = torchError,
        )
    }

    private fun startPulseWatchdog() {
        pulseMonitorJob?.cancel()
        pulseMonitorJob = scope.launch {
            while (isActive) {
                delay(25L)
                val nowMs = SystemClock.elapsedRealtime()
                if (_snapshot.value.isTorchOn && !beatDetector.isTorchHoldActive(nowMs)) {
                    torchController.turnOffSafely()
                    _snapshot.value = _snapshot.value.copy(isTorchOn = false)
                }
            }
        }
    }

    private fun releaseVisualizer() {
        try {
            visualizer?.enabled = false
        } catch (_: Exception) {
            // Ignore shutdown errors
        }
        try {
            visualizer?.release()
        } catch (_: Exception) {
            // Ignore shutdown errors
        }
        visualizer = null
    }
}

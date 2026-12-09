package com.example.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class ActiveCaptureSource {
    NONE,
    SYSTEM_MIX,
    MICROPHONE_FALLBACK,
}

data class AudioEngineSnapshot(
    val isRunning: Boolean = false,
    val isTorchOn: Boolean = false,
    val torchIntensity: Float = 0f,
    val hasFlashHardware: Boolean = true,
    val supportsVariableBrightness: Boolean = false,
    val maxStrengthLevel: Int = 1,
    val activeCaptureSource: ActiveCaptureSource = ActiveCaptureSource.NONE,
    val bassEnergy: Float = 0f,
    val songEnergy: Float = 0f,
    val peakEnergy: Float = 0f,
    val dominantFrequencyHz: Int = 120,
    val normalizedFrequency: Float = 0.15f,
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
 * Shared singleton holder so [com.example.service.BeatFlashService] and
 * [com.example.ui.BeatFlashViewModel] stay synchronized while running in the background.
 */
object BeatFlashEngineProvider {
    @Volatile
    private var instance: AudioBeatEngine? = null

    fun get(context: Context): AudioBeatEngine {
        return instance ?: synchronized(this) {
            instance ?: AudioBeatEngine(context.applicationContext).also { instance = it }
        }
    }
}

/**
 * Coordinates audio capture ([Visualizer] session 0 for YouTube/Spotify/TikTok/system output
 * with automatic [AudioRecord] fallback on offload devices), [BeatDetector], and [TorchController].
 */
class AudioBeatEngine(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val torchController = TorchController(appContext)
    private val beatDetector = BeatDetector()
    private val fftTransformer = FftTransformer(1024)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var visualizer: Visualizer? = null
    private var micJob: Job? = null
    private var pulseMonitorJob: Job? = null

    @Volatile
    private var lastNonZeroVisualizerMs: Long = 0L

    @Volatile
    private var musicActiveSilenceSinceMs: Long = 0L

    @Volatile
    private var lastTorchUpdateMs: Long = 0L

    @Volatile
    private var binaryCycleStartMs: Long = 0L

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
        val previousSource = flashConfig.audioSource
        flashConfig = config
        if (_snapshot.value.isRunning && previousSource != config.audioSource) {
            restartCaptureSource()
        }
    }

    @Synchronized
    fun start(): Boolean {
        if (_snapshot.value.isRunning) return true

        beatDetector.reset()
        val now = SystemClock.elapsedRealtime()
        lastNonZeroVisualizerMs = now
        musicActiveSilenceSinceMs = 0L
        lastTorchUpdateMs = 0L
        binaryCycleStartMs = now

        val started = when (flashConfig.audioSource) {
            AudioSourcePreference.MICROPHONE -> startMicrophoneCapture()
            AudioSourcePreference.SYSTEM_MIX -> startVisualizerCapture()
            AudioSourcePreference.AUTO -> startVisualizerCapture() || startMicrophoneCapture()
        }

        if (started) {
            startPulseWatchdog()
            return true
        }

        torchController.turnOffSafely()
        _snapshot.update {
            it.copy(
                isRunning = false,
                isTorchOn = false,
                torchIntensity = 0f,
                activeCaptureSource = ActiveCaptureSource.NONE,
                errorState = EngineError.VISUALIZER_INIT_FAILED,
            )
        }
        return false
    }

    @Synchronized
    fun stop() {
        pulseMonitorJob?.cancel()
        pulseMonitorJob = null
        stopAllCaptureSources()
        torchController.turnOffSafely()
        beatDetector.reset()
        _snapshot.update { prev ->
            AudioEngineSnapshot(
                isRunning = false,
                isTorchOn = false,
                torchIntensity = 0f,
                hasFlashHardware = torchController.hasFlashHardware,
                supportsVariableBrightness = torchController.supportsVariableBrightness,
                maxStrengthLevel = torchController.maxStrengthLevel,
                activeCaptureSource = ActiveCaptureSource.NONE,
                spectrumBands = List(BeatDetector.DEFAULT_BAND_COUNT) { 0f },
                beatsDetected = prev.beatsDetected,
                errorState = null,
            )
        }
    }

    fun triggerTestPulse(power: Float = flashConfig.maxPower) {
        scope.launch {
            val clamped = power.coerceIn(0.1f, 1f)
            if (torchController.hasFlashHardware) {
                torchController.setTorchIntensity(clamped)
            }
            _snapshot.update { it.copy(isTorchOn = true, torchIntensity = clamped) }
            delay(200L)
            if (!beatDetector.isTorchHoldActive(SystemClock.elapsedRealtime())) {
                torchController.turnOffSafely()
                _snapshot.update { it.copy(isTorchOn = false, torchIntensity = 0f) }
            }
        }
    }

    fun release() {
        stop()
        scope.cancel()
    }

    @Synchronized
    private fun restartCaptureSource() {
        stopAllCaptureSources()
        lastNonZeroVisualizerMs = SystemClock.elapsedRealtime()
        musicActiveSilenceSinceMs = 0L
        val ok = when (flashConfig.audioSource) {
            AudioSourcePreference.MICROPHONE -> startMicrophoneCapture()
            AudioSourcePreference.SYSTEM_MIX -> startVisualizerCapture()
            AudioSourcePreference.AUTO -> startVisualizerCapture() || startMicrophoneCapture()
        }
        if (!ok) {
            _snapshot.update { it.copy(errorState = EngineError.VISUALIZER_INIT_FAILED) }
        }
    }

    private fun startVisualizerCapture(): Boolean {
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
                                processFftFrame(fft, samplingRate, ActiveCaptureSource.SYSTEM_MIX)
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
            _snapshot.update {
                it.copy(
                    isRunning = true,
                    activeCaptureSource = ActiveCaptureSource.SYSTEM_MIX,
                    errorState = null,
                )
            }
            true
        } catch (_: Exception) {
            releaseVisualizer()
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMicrophoneCapture(): Boolean {
        val sampleRate = 44_100
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return false

        val bufferSize = maxOf(minBuf, 2048 * 2)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            )
        } catch (_: Exception) {
            null
        } ?: return false

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return false
        }

        micJob?.cancel()
        micJob = scope.launch(Dispatchers.IO) {
            val pcmBuffer = ShortArray(1024)
            try {
                recorder.startRecording()
                while (isActive) {
                    val readCount = recorder.read(pcmBuffer, 0, pcmBuffer.size)
                    if (readCount > 0) {
                        val fft = fftTransformer.transformPcmToVisualizerFft(pcmBuffer, readCount)
                        processFftFrame(
                            fft = fft,
                            samplingRateMilliHz = sampleRate * 1000,
                            source = ActiveCaptureSource.MICROPHONE_FALLBACK,
                        )
                    }
                }
            } catch (_: Exception) {
            } finally {
                try {
                    recorder.stop()
                } catch (_: Exception) {
                }
                try {
                    recorder.release()
                } catch (_: Exception) {
                }
            }
        }

        _snapshot.update {
            it.copy(
                isRunning = true,
                activeCaptureSource = ActiveCaptureSource.MICROPHONE_FALLBACK,
                errorState = null,
            )
        }
        return true
    }

    private fun processFftFrame(
        fft: ByteArray,
        samplingRateMilliHz: Int,
        source: ActiveCaptureSource,
    ) {
        val nowMs = SystemClock.elapsedRealtime()
        val config = flashConfig
        val frame = beatDetector.analyze(
            fft = fft,
            samplingRateMilliHz = samplingRateMilliHz,
            config = config,
            nowMs = nowMs,
        )

        if (source == ActiveCaptureSource.SYSTEM_MIX && frame.songEnergy > 0.015f) {
            lastNonZeroVisualizerMs = nowMs
            musicActiveSilenceSinceMs = 0L
        }

        if (frame.isBeatTriggered) {
            binaryCycleStartMs = nowMs
        }

        val torchError = applyTorchOutput(
            nowMs = nowMs,
            targetIntensity = frame.targetIntensity,
            isBeatTriggered = frame.isBeatTriggered,
        )

        _snapshot.update { current ->
            current.copy(
                isRunning = true,
                isTorchOn = frame.shouldTorchBeOn,
                torchIntensity = frame.targetIntensity,
                activeCaptureSource = source,
                bassEnergy = frame.bassEnergy,
                songEnergy = frame.songEnergy,
                peakEnergy = frame.peakEnergy,
                dominantFrequencyHz = frame.dominantFrequencyHz,
                normalizedFrequency = frame.normalizedFrequency,
                spectrumBands = frame.spectrumBands,
                beatsDetected = current.beatsDetected + if (frame.isBeatTriggered) 1 else 0,
                estimatedBpm = frame.estimatedBpm,
                errorState = torchError,
            )
        }
    }

    private fun applyTorchOutput(
        nowMs: Long,
        targetIntensity: Float,
        isBeatTriggered: Boolean,
    ): EngineError? {
        if (!torchController.hasFlashHardware) return null
        if (targetIntensity <= 0.01f) {
            if (torchController.isTorchOn) {
                torchController.setTorch(false)
                lastTorchUpdateMs = nowMs
            }
            return null
        }

        // Throttle hardware Binder IPC to avoid saturating Camera2 HAL during smooth ramps
        val elapsedSinceUpdate = nowMs - lastTorchUpdateMs
        if (!isBeatTriggered && elapsedSinceUpdate < MIN_TORCH_UPDATE_INTERVAL_MS) {
            return null
        }

        val ok = if (torchController.supportsVariableBrightness) {
            torchController.setTorchIntensity(targetIntensity)
        } else {
            // For binary LEDs without hardware dimming, use a camera-safe 160ms duty window
            // so soft beats pulse briefly (~55ms) and heavy beats hold strongly (~140-160ms).
            val phaseMs = (nowMs - binaryCycleStartMs).coerceAtLeast(0L) % BINARY_CYCLE_MS
            val onWindowMs = (BINARY_CYCLE_MS * targetIntensity).toLong().coerceIn(50L, BINARY_CYCLE_MS)
            val shouldIlluminate = isBeatTriggered || targetIntensity >= 0.78f || phaseMs < onWindowMs
            torchController.setTorch(shouldIlluminate)
        }
        lastTorchUpdateMs = nowMs
        return if (!ok) EngineError.TORCH_ACCESS_FAILED else null
    }

    private fun startPulseWatchdog() {
        pulseMonitorJob?.cancel()
        pulseMonitorJob = scope.launch {
            while (isActive) {
                delay(20L)
                val nowMs = SystemClock.elapsedRealtime()
                val current = _snapshot.value

                val isMusicPlaying = audioManager?.isMusicActive == true
                if (!isMusicPlaying) {
                    lastNonZeroVisualizerMs = nowMs
                    musicActiveSilenceSinceMs = 0L
                } else if (
                    flashConfig.audioSource == AudioSourcePreference.AUTO &&
                    current.activeCaptureSource == ActiveCaptureSource.SYSTEM_MIX
                ) {
                    if (nowMs - lastNonZeroVisualizerMs > 2_500L) {
                        if (musicActiveSilenceSinceMs == 0L) {
                            musicActiveSilenceSinceMs = nowMs
                        } else if (nowMs - musicActiveSilenceSinceMs > 1_200L) {
                            releaseVisualizer()
                            if (startMicrophoneCapture()) {
                                continue
                            }
                        }
                    }
                } else {
                    musicActiveSilenceSinceMs = 0L
                }

                val decayed = beatDetector.decayedIntensity(nowMs, flashConfig)
                if (decayed <= 0.01f) {
                    if (current.isTorchOn || current.torchIntensity > 0f) {
                        torchController.turnOffSafely()
                        _snapshot.update {
                            it.copy(
                                isTorchOn = false,
                                torchIntensity = 0f,
                                bassEnergy = it.bassEnergy * 0.65f,
                                songEnergy = it.songEnergy * 0.65f,
                            )
                        }
                    }
                } else {
                    applyTorchOutput(
                        nowMs = nowMs,
                        targetIntensity = decayed,
                        isBeatTriggered = false,
                    )
                    _snapshot.update {
                        it.copy(
                            isTorchOn = true,
                            torchIntensity = decayed,
                        )
                    }
                }
            }
        }
    }

    private fun stopAllCaptureSources() {
        micJob?.cancel()
        micJob = null
        releaseVisualizer()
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

    companion object {
        private const val MIN_TORCH_UPDATE_INTERVAL_MS = 35L
        private const val BINARY_CYCLE_MS = 160L
    }
}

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
 * Coordinates background-resilient audio capture ([Visualizer] session 0 for
 * YouTube/Spotify/TikTok/system output, re-attaching automatically across app/route changes,
 * plus optional [AudioRecord] speaker capture), [BeatDetector], and [TorchController].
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
    private var lastVisualizerCallbackMs: Long = 0L

    @Volatile
    private var lastReattachAttemptMs: Long = 0L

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
        lastVisualizerCallbackMs = now
        lastReattachAttemptMs = now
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
        torchController.release()
        scope.cancel()
    }

    @Synchronized
    private fun restartCaptureSource() {
        stopAllCaptureSources()
        val now = SystemClock.elapsedRealtime()
        lastVisualizerCallbackMs = now
        lastReattachAttemptMs = now
        val ok = when (flashConfig.audioSource) {
            AudioSourcePreference.MICROPHONE -> startMicrophoneCapture()
            AudioSourcePreference.SYSTEM_MIX -> startVisualizerCapture()
            AudioSourcePreference.AUTO -> startVisualizerCapture() || startMicrophoneCapture()
        }
        if (!ok) {
            _snapshot.update { it.copy(errorState = EngineError.VISUALIZER_INIT_FAILED) }
        }
    }

    @Synchronized
    private fun reattachVisualizerSafely() {
        if (!_snapshot.value.isRunning) return
        if (flashConfig.audioSource == AudioSourcePreference.MICROPHONE) return
        releaseVisualizer()
        val ok = startVisualizerCapture()
        if (!ok && flashConfig.audioSource == AudioSourcePreference.AUTO) {
            startMicrophoneCapture()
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
                            lastVisualizerCallbackMs = SystemClock.elapsedRealtime()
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
            lastVisualizerCallbackMs = SystemClock.elapsedRealtime()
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

        val elapsedSinceUpdate = nowMs - lastTorchUpdateMs
        if (!isBeatTriggered && elapsedSinceUpdate < MIN_TORCH_UPDATE_INTERVAL_MS) {
            return null
        }

        val ok = if (torchController.supportsVariableBrightness) {
            torchController.setTorchIntensity(targetIntensity)
        } else {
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

                // Keep Visualizer(0) alive across app switches (YouTube/Spotify/TikTok):
                // if AudioFlinger stalls callbacks while music is playing, re-attach Visualizer(0)
                // without dropping out to background-restricted AudioRecord.
                val isMusicPlaying = audioManager?.isMusicActive == true
                if (
                    current.activeCaptureSource == ActiveCaptureSource.SYSTEM_MIX &&
                    isMusicPlaying &&
                    (nowMs - lastVisualizerCallbackMs) > VISUALIZER_STALL_TIMEOUT_MS &&
                    (nowMs - lastReattachAttemptMs) > REATTACH_COOLDOWN_MS
                ) {
                    lastReattachAttemptMs = nowMs
                    reattachVisualizerSafely()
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
        private const val VISUALIZER_STALL_TIMEOUT_MS = 2_500L
        private const val REATTACH_COOLDOWN_MS = 3_000L
    }
}

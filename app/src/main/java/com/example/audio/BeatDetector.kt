package com.example.audio

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class FlashSyncMode {
    BEAT_DIM,
    SONG_FOLLOW,
    BEAT_STROBE,
}

enum class AudioSourcePreference {
    AUTO,
    SYSTEM_MIX,
    MICROPHONE,
}

enum class FrequencyBandTarget {
    BASS_SUB,
    FULL_SONG,
    HIGHS_BEAT,
}

data class FlashConfig(
    val syncMode: FlashSyncMode = FlashSyncMode.BEAT_DIM,
    val audioSource: AudioSourcePreference = AudioSourcePreference.AUTO,
    val frequencyTarget: FrequencyBandTarget = FrequencyBandTarget.BASS_SUB,
    val sensitivity: Float = 0.65f,
    val minPower: Float = 0.08f,
    val maxPower: Float = 1.0f,
    val responseSpeed: Float = 0.55f,
)

data class BeatAnalysisFrame(
    val bassEnergy: Float,
    val songEnergy: Float,
    val peakEnergy: Float,
    val targetIntensity: Float,
    val dominantFrequencyHz: Int,
    val normalizedFrequency: Float,
    val isBeatTriggered: Boolean,
    val shouldTorchBeOn: Boolean,
    val spectrumBands: List<Float>,
    val estimatedBpm: Int?,
)

/**
 * Pure FFT analyzer for Android audio data.
 * Detects beats using energy ratio + spectral flux onset detection, produces a smooth
 * high-to-low dimming envelope on every beat in [FlashSyncMode.BEAT_DIM], and computes a
 * smoothed logarithmic spectral centroid for fluid frequency-driven color shifting.
 */
class BeatDetector(
    private val bandCount: Int = DEFAULT_BAND_COUNT,
    private val minBeatCooldownMs: Long = 115L,
) {
    private var rollingTargetAverage: Float = 0f
    private var smoothedEnvelope: Float = 0f
    private var peakEnergy: Float = 0f
    private var lastBeatTimestampMs: Long = 0L
    private var beatPulseEndMs: Long = 0L
    private var lastBeatImpact: Float = 0f
    private var lastAudioTimestampMs: Long = 0L
    private var lastSongEnergy: Float = 0f
    private var previousMagnitudes: FloatArray? = null
    private var smoothedNormalizedFreq: Float = 0.15f
    private var smoothedFreqHz: Float = 120f
    private val recentBeatTimestampsMs = ArrayDeque<Long>(10)

    fun reset() {
        rollingTargetAverage = 0f
        smoothedEnvelope = 0f
        peakEnergy = 0f
        lastBeatTimestampMs = 0L
        beatPulseEndMs = 0L
        lastBeatImpact = 0f
        lastAudioTimestampMs = 0L
        lastSongEnergy = 0f
        previousMagnitudes = null
        smoothedNormalizedFreq = 0.15f
        smoothedFreqHz = 120f
        recentBeatTimestampsMs.clear()
    }

    fun isTorchHoldActive(nowMs: Long): Boolean = nowMs < beatPulseEndMs

    /**
     * Evaluates smooth high-to-low dimming intensity at 60Hz between FFT callbacks so hardware
     * torch dimming glides seamlessly from beat peak down to low glow.
     */
    fun decayedIntensity(nowMs: Long, config: FlashConfig): Float {
        val elapsedSinceFrame = (nowMs - lastAudioTimestampMs).coerceAtLeast(0L)
        if (elapsedSinceFrame > 600L && !isBeatDimWindowActive(nowMs, config)) {
            smoothedEnvelope = 0f
            return 0f
        }
        return computeModeIntensity(
            nowMs = nowMs,
            config = config,
            songEnergy = lastSongEnergy * max(0f, 1f - (elapsedSinceFrame / 500f)),
            envelope = smoothedEnvelope * max(0f, 1f - (elapsedSinceFrame / 420f)),
        )
    }

    fun analyze(
        fft: ByteArray,
        samplingRateMilliHz: Int,
        sensitivity: Float,
        nowMs: Long,
    ): BeatAnalysisFrame {
        return analyze(
            fft = fft,
            samplingRateMilliHz = samplingRateMilliHz,
            config = FlashConfig(sensitivity = sensitivity),
            nowMs = nowMs,
        )
    }

    fun analyze(
        fft: ByteArray,
        samplingRateMilliHz: Int,
        config: FlashConfig,
        nowMs: Long,
    ): BeatAnalysisFrame {
        if (fft.size < 4) {
            val decayed = decayedIntensity(nowMs, config)
            return BeatAnalysisFrame(
                bassEnergy = 0f,
                songEnergy = 0f,
                peakEnergy = 0f,
                targetIntensity = decayed,
                dominantFrequencyHz = smoothedFreqHz.toInt(),
                normalizedFrequency = smoothedNormalizedFreq,
                isBeatTriggered = false,
                shouldTorchBeOn = decayed > 0.01f,
                spectrumBands = List(bandCount) { 0f },
                estimatedBpm = computeEstimatedBpm(),
            )
        }

        lastAudioTimestampMs = nowMs
        val sensitivity = config.sensitivity.coerceIn(0f, 1f)
        val speed = config.responseSpeed.coerceIn(0f, 1f)
        val binCount = fft.size / 2
        val samplingRateHz = if (samplingRateMilliHz > 0) samplingRateMilliHz / 1000f else 44100f
        val binHz = samplingRateHz / fft.size.toFloat()

        val magnitudes = FloatArray(binCount)
        magnitudes[0] = abs(fft[0].toFloat()) / MAX_BIN_MAGNITUDE
        for (k in 1 until binCount) {
            val real = fft[2 * k].toFloat()
            val imag = fft[2 * k + 1].toFloat()
            magnitudes[k] = (hypot(real, imag) / MAX_BIN_MAGNITUDE).coerceIn(0f, 1f)
        }

        val bassEnergy = computeBandEnergy(
            magnitudes = magnitudes,
            binCount = binCount,
            binHz = binHz,
            lowHz = 20f,
            highHz = 250f,
            boostLowHz = 40f,
            boostHighHz = 140f,
        )
        val fullSongEnergy = computeBandEnergy(
            magnitudes = magnitudes,
            binCount = binCount,
            binHz = binHz,
            lowHz = 20f,
            highHz = 4000f,
            boostLowHz = 60f,
            boostHighHz = 300f,
        )
        val highsEnergy = computeBandEnergy(
            magnitudes = magnitudes,
            binCount = binCount,
            binHz = binHz,
            lowHz = 250f,
            highHz = 6000f,
            boostLowHz = 1200f,
            boostHighHz = 4000f,
        )

        val songEnergy = max(bassEnergy, fullSongEnergy)
        lastSongEnergy = songEnergy
        val targetEnergy = when (config.frequencyTarget) {
            FrequencyBandTarget.BASS_SUB -> (0.76f * bassEnergy + 0.24f * fullSongEnergy).coerceIn(0f, 1f)
            FrequencyBandTarget.FULL_SONG -> fullSongEnergy
            FrequencyBandTarget.HIGHS_BEAT -> (0.72f * highsEnergy + 0.28f * bassEnergy).coerceIn(0f, 1f)
        }

        val spectralFlux = computeSpectralFlux(
            magnitudes = magnitudes,
            binCount = binCount,
            binHz = binHz,
            target = config.frequencyTarget,
        )
        previousMagnitudes = magnitudes

        peakEnergy = max(targetEnergy, peakEnergy * 0.92f)
        if (rollingTargetAverage == 0f) {
            rollingTargetAverage = targetEnergy
        }

        val multiplier = 1.54f - (sensitivity * 0.46f)
        val beatFloor = 0.18f - (sensitivity * 0.14f)
        val fluxThreshold = 0.13f - (sensitivity * 0.08f)
        val pulseDurationMs = (165L - (speed * 95L).toLong()).coerceIn(60L, 180L)

        val isEnergySpike = targetEnergy > rollingTargetAverage * multiplier
        val isFluxOnset = spectralFlux > fluxThreshold && targetEnergy > rollingTargetAverage * 1.05f
        val beatTriggered = targetEnergy >= beatFloor &&
            (isEnergySpike || isFluxOnset) &&
            (nowMs - lastBeatTimestampMs) >= minBeatCooldownMs

        if (beatTriggered) {
            lastBeatTimestampMs = nowMs
            beatPulseEndMs = nowMs + pulseDurationMs
            val ratioBoost = if (rollingTargetAverage > 0.01f) {
                ((targetEnergy / rollingTargetAverage) - 1f).coerceIn(0f, 1f)
            } else {
                targetEnergy
            }
            lastBeatImpact = (0.55f * targetEnergy + 0.45f * ratioBoost).coerceIn(0.20f, 1f)
            recordBeatTimestamp(nowMs)
        }

        val attackAlpha = 0.45f + (speed * 0.45f)
        val releaseAlpha = 0.08f + (speed * 0.24f)
        val alpha = if (targetEnergy > smoothedEnvelope) attackAlpha else releaseAlpha
        smoothedEnvelope = (smoothedEnvelope * (1f - alpha)) + (targetEnergy * alpha)

        rollingTargetAverage = (rollingTargetAverage * 0.88f) + (targetEnergy * 0.12f)

        val noiseFloor = 0.045f - (sensitivity * 0.036f)
        val centroidHz = computeSpectralCentroidHz(magnitudes, binCount, binHz)
        if (centroidHz != null && songEnergy >= noiseFloor * 0.8f) {
            smoothedFreqHz = (smoothedFreqHz * 0.82f) + (centroidHz * 0.18f)
            val norm = normalizeLogFrequency(smoothedFreqHz)
            smoothedNormalizedFreq = (smoothedNormalizedFreq * 0.80f) + (norm * 0.20f)
        }

        val finalIntensity = computeModeIntensity(
            nowMs = nowMs,
            config = config,
            songEnergy = songEnergy,
            envelope = smoothedEnvelope,
        )
        val bands = buildLogSpectrumBands(magnitudes, binCount)

        return BeatAnalysisFrame(
            bassEnergy = bassEnergy,
            songEnergy = songEnergy,
            peakEnergy = peakEnergy,
            targetIntensity = finalIntensity,
            dominantFrequencyHz = smoothedFreqHz.toInt().coerceIn(30, 8000),
            normalizedFrequency = smoothedNormalizedFreq.coerceIn(0f, 1f),
            isBeatTriggered = beatTriggered,
            shouldTorchBeOn = finalIntensity > 0.01f,
            spectrumBands = bands,
            estimatedBpm = computeEstimatedBpm(),
        )
    }

    private fun dimDurationMs(config: FlashConfig): Long {
        val speed = config.responseSpeed.coerceIn(0f, 1f)
        return (460L - (speed * 240L).toLong()).coerceIn(200L, 480L)
    }

    private fun isBeatDimWindowActive(nowMs: Long, config: FlashConfig): Boolean {
        if (lastBeatTimestampMs == 0L) return false
        return (nowMs - lastBeatTimestampMs) < dimDurationMs(config)
    }

    private fun computeModeIntensity(
        nowMs: Long,
        config: FlashConfig,
        songEnergy: Float,
        envelope: Float,
    ): Float {
        val sensitivity = config.sensitivity.coerceIn(0f, 1f)
        val noiseFloor = 0.045f - (sensitivity * 0.036f)
        val gain = 0.90f + (sensitivity * 1.15f)

        val rawNormalized = when (config.syncMode) {
            FlashSyncMode.BEAT_DIM -> {
                val fadeMs = dimDurationMs(config)
                val beatFade = if (lastBeatTimestampMs > 0L) {
                    val elapsed = (nowMs - lastBeatTimestampMs).coerceAtLeast(0L)
                    if (elapsed < fadeMs) {
                        val progress = elapsed.toFloat() / fadeMs.toFloat()
                        val smoothDecay = (1f - progress) * (1f - progress)
                        val peak = (0.55f + 0.45f * lastBeatImpact).coerceIn(0.35f, 1f)
                        peak * smoothDecay
                    } else {
                        0f
                    }
                } else {
                    0f
                }

                // When audio is playing between beats, preserve a gentle low ambient shimmer;
                // when silent, fade smoothly all the way to 0f.
                val ambientBed = if (songEnergy >= noiseFloor) {
                    ((envelope - noiseFloor).coerceAtLeast(0f) * gain * 0.35f).coerceIn(0f, 0.30f)
                } else {
                    0f
                }
                max(beatFade, ambientBed).coerceIn(0f, 1f)
            }

            FlashSyncMode.SONG_FOLLOW -> {
                if (songEnergy < noiseFloor && !isTorchHoldActive(nowMs)) {
                    0f
                } else {
                    val activeLevel = ((envelope - noiseFloor).coerceAtLeast(0f) * gain)
                        .coerceIn(0f, 0.85f)
                    val fadeMs = dimDurationMs(config)
                    val beatKick = if (lastBeatTimestampMs > 0L && (nowMs - lastBeatTimestampMs) < fadeMs) {
                        val progress = (nowMs - lastBeatTimestampMs).toFloat() / fadeMs.toFloat()
                        (1f - progress) * (0.28f + 0.25f * lastBeatImpact)
                    } else {
                        0f
                    }
                    (activeLevel + beatKick).coerceIn(0f, 1f)
                }
            }

            FlashSyncMode.BEAT_STROBE -> {
                if (isTorchHoldActive(nowMs)) {
                    (0.45f + 0.55f * lastBeatImpact).coerceIn(0f, 1f)
                } else {
                    0f
                }
            }
        }

        if (rawNormalized <= 0.008f) return 0f
        return mapIntoPowerRange(rawNormalized, config)
    }

    private fun computeSpectralFlux(
        magnitudes: FloatArray,
        binCount: Int,
        binHz: Float,
        target: FrequencyBandTarget,
    ): Float {
        val prev = previousMagnitudes ?: return 0f
        if (prev.size != magnitudes.size) return 0f

        val (lowHz, highHz) = when (target) {
            FrequencyBandTarget.BASS_SUB -> 20f to 250f
            FrequencyBandTarget.FULL_SONG -> 20f to 4000f
            FrequencyBandTarget.HIGHS_BEAT -> 250f to 6000f
        }
        val minBin = max(1, (lowHz / binHz).toInt())
        val maxBin = min(binCount - 1, max(minBin + 1, (highHz / binHz).toInt()))

        var fluxSum = 0f
        var count = 0
        for (b in minBin..maxBin) {
            val diff = magnitudes[b] - prev[b]
            if (diff > 0f) {
                fluxSum += diff
            }
            count++
        }
        return if (count > 0) (fluxSum / count) * 2.2f else 0f
    }

    private fun computeSpectralCentroidHz(
        magnitudes: FloatArray,
        binCount: Int,
        binHz: Float,
    ): Float? {
        val minBin = max(1, (35f / binHz).toInt())
        val maxBin = min(binCount - 1, max(minBin + 1, (5500f / binHz).toInt()))

        var weightedFreqSum = 0f
        var energySum = 0f
        for (bin in minBin..maxBin) {
            val m = magnitudes[bin]
            val power = m * m
            if (power > 0.0005f) {
                weightedFreqSum += (bin * binHz) * power
                energySum += power
            }
        }
        if (energySum <= 0.001f) return null
        return (weightedFreqSum / energySum).coerceIn(40f, 5500f)
    }

    private fun normalizeLogFrequency(freqHz: Float): Float {
        val minLog = ln(60f)
        val maxLog = ln(4200f)
        val clamped = freqHz.coerceIn(60f, 4200f)
        return ((ln(clamped) - minLog) / (maxLog - minLog)).coerceIn(0f, 1f)
    }

    private fun mapIntoPowerRange(normalized: Float, config: FlashConfig): Float {
        val minP = config.minPower.coerceIn(0f, 0.75f)
        val maxP = config.maxPower.coerceIn(max(minP + 0.05f, 0.2f), 1.0f)
        return (minP + (maxP - minP) * normalized.coerceIn(0f, 1f)).coerceIn(0f, 1f)
    }

    private fun computeBandEnergy(
        magnitudes: FloatArray,
        binCount: Int,
        binHz: Float,
        lowHz: Float,
        highHz: Float,
        boostLowHz: Float,
        boostHighHz: Float,
    ): Float {
        val minBin = max(1, (lowHz / binHz).toInt())
        val maxBin = min(binCount - 1, max(minBin + 1, (highHz / binHz).toInt()))

        var weightedSumSq = 0f
        var weightTotal = 0f
        for (bin in minBin..maxBin) {
            val freq = bin * binHz
            val weight = if (freq in boostLowHz..boostHighHz) 1.45f else 1.0f
            val m = magnitudes[bin]
            weightedSumSq += (m * m) * weight
            weightTotal += weight
        }
        val rawRms = if (weightTotal > 0f) sqrt(weightedSumSq / weightTotal) else 0f
        return sqrt(rawRms).coerceIn(0f, 1f)
    }

    private fun buildLogSpectrumBands(magnitudes: FloatArray, binCount: Int): List<Float> {
        if (binCount <= 2) return List(bandCount) { 0f }
        val maxIndex = (binCount - 1).toDouble()
        val result = MutableList(bandCount) { 0f }
        for (band in 0 until bandCount) {
            val startFrac = band.toDouble() / bandCount
            val endFrac = (band + 1).toDouble() / bandCount
            val startBin = max(1, Math.pow(maxIndex, startFrac).toInt())
            val endBin = max(startBin, min(binCount - 1, Math.pow(maxIndex, endFrac).toInt()))
            var maxMag = 0f
            for (b in startBin..endBin) {
                if (magnitudes[b] > maxMag) {
                    maxMag = magnitudes[b]
                }
            }
            result[band] = sqrt(maxMag).coerceIn(0f, 1f)
        }
        return result
    }

    private fun recordBeatTimestamp(nowMs: Long) {
        if (recentBeatTimestampsMs.isNotEmpty()) {
            val gap = nowMs - recentBeatTimestampsMs.last()
            if (gap > 2000L) {
                recentBeatTimestampsMs.clear()
            }
        }
        if (recentBeatTimestampsMs.size >= 8) {
            recentBeatTimestampsMs.removeFirst()
        }
        recentBeatTimestampsMs.addLast(nowMs)
    }

    private fun computeEstimatedBpm(): Int? {
        if (recentBeatTimestampsMs.size < 4) return null
        val intervals = mutableListOf<Long>()
        val items = recentBeatTimestampsMs.toList()
        for (i in 1 until items.size) {
            val diff = items[i] - items[i - 1]
            if (diff in 280L..1600L) {
                intervals.add(diff)
            }
        }
        if (intervals.size < 3) return null
        val avgMs = intervals.average()
        if (avgMs <= 0.0) return null
        val bpm = (60_000.0 / avgMs).toInt()
        return bpm.takeIf { it in 45..210 }
    }

    companion object {
        const val DEFAULT_BAND_COUNT = 24
        private const val MAX_BIN_MAGNITUDE = 181.02f
    }
}

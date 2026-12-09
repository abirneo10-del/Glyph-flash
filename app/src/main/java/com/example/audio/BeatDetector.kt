package com.example.audio

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class FlashSyncMode {
    SONG_FOLLOW,
    BEAT_STROBE,
    BASS_PULSE,
}

enum class FrequencyBandTarget {
    BASS_SUB,
    FULL_SONG,
    HIGHS_BEAT,
}

data class FlashConfig(
    val syncMode: FlashSyncMode = FlashSyncMode.SONG_FOLLOW,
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
    val isBeatTriggered: Boolean,
    val shouldTorchBeOn: Boolean,
    val spectrumBands: List<Float>,
    val estimatedBpm: Int?,
)

/**
 * Pure FFT analyzer for Android [android.media.audiofx.Visualizer] frequency data.
 * Supports continuous song-following intensity (low sound -> soft glow, louder/beat -> powerful
 * flash) as well as beat-strobe and bass-pulse modes with customizable power and frequency focus.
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
    private val recentBeatTimestampsMs = ArrayDeque<Long>(10)

    fun reset() {
        rollingTargetAverage = 0f
        smoothedEnvelope = 0f
        peakEnergy = 0f
        lastBeatTimestampMs = 0L
        beatPulseEndMs = 0L
        lastBeatImpact = 0f
        lastAudioTimestampMs = 0L
        recentBeatTimestampsMs.clear()
    }

    fun isTorchHoldActive(nowMs: Long): Boolean = nowMs < beatPulseEndMs

    /**
     * Computes decayed flash intensity when no new FFT frame has arrived yet.
     */
    fun decayedIntensity(nowMs: Long, config: FlashConfig): Float {
        val elapsedSinceFrame = (nowMs - lastAudioTimestampMs).coerceAtLeast(0L)
        if (elapsedSinceFrame > 450L && !isTorchHoldActive(nowMs)) {
            smoothedEnvelope = 0f
            return 0f
        }
        return when (config.syncMode) {
            FlashSyncMode.BEAT_STROBE -> {
                if (isTorchHoldActive(nowMs)) {
                    mapIntoPowerRange(lastBeatImpact, config)
                } else {
                    0f
                }
            }
            FlashSyncMode.SONG_FOLLOW,
            FlashSyncMode.BASS_PULSE,
            -> {
                val decayFactor = max(0f, 1f - (elapsedSinceFrame / 350f))
                val base = smoothedEnvelope * decayFactor
                if (base <= 0.02f) 0f else mapIntoPowerRange(base, config)
            }
        }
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
        val targetEnergy = when (config.frequencyTarget) {
            FrequencyBandTarget.BASS_SUB -> (0.76f * bassEnergy + 0.24f * fullSongEnergy).coerceIn(0f, 1f)
            FrequencyBandTarget.FULL_SONG -> fullSongEnergy
            FrequencyBandTarget.HIGHS_BEAT -> (0.72f * highsEnergy + 0.28f * bassEnergy).coerceIn(0f, 1f)
        }

        peakEnergy = max(targetEnergy, peakEnergy * 0.92f)
        if (rollingTargetAverage == 0f) {
            rollingTargetAverage = targetEnergy
        }

        val multiplier = 1.62f - (sensitivity * 0.52f)
        val beatFloor = 0.24f - (sensitivity * 0.19f)
        val pulseDurationMs = (165L - (speed * 95L).toLong()).coerceIn(60L, 180L)

        val beatTriggered = targetEnergy >= beatFloor &&
            targetEnergy > rollingTargetAverage * multiplier &&
            (nowMs - lastBeatTimestampMs) >= minBeatCooldownMs

        if (beatTriggered) {
            lastBeatTimestampMs = nowMs
            beatPulseEndMs = nowMs + pulseDurationMs
            val ratioBoost = if (rollingTargetAverage > 0.01f) {
                ((targetEnergy / rollingTargetAverage) - 1f).coerceIn(0f, 1f)
            } else {
                targetEnergy
            }
            lastBeatImpact = (0.55f * targetEnergy + 0.45f * ratioBoost).coerceIn(0.25f, 1f)
            recordBeatTimestamp(nowMs)
        }

        // Smooth attack & release envelope driven by responseSpeed
        val attackAlpha = 0.42f + (speed * 0.48f)
        val releaseAlpha = 0.10f + (speed * 0.30f)
        val alpha = if (targetEnergy > smoothedEnvelope) attackAlpha else releaseAlpha
        smoothedEnvelope = (smoothedEnvelope * (1f - alpha)) + (targetEnergy * alpha)

        rollingTargetAverage = (rollingTargetAverage * 0.88f) + (targetEnergy * 0.12f)

        val noiseFloor = 0.045f - (sensitivity * 0.036f)
        val gain = 0.90f + (sensitivity * 1.15f)
        val beatHoldFactor = if (nowMs < beatPulseEndMs) {
            val remaining = (beatPulseEndMs - nowMs).toFloat() / pulseDurationMs.toFloat()
            remaining.coerceIn(0f, 1f)
        } else {
            0f
        }

        val rawNormalizedIntensity = when (config.syncMode) {
            FlashSyncMode.SONG_FOLLOW -> {
                if (songEnergy < noiseFloor && beatHoldFactor <= 0f) {
                    0f
                } else {
                    val activeLevel = ((smoothedEnvelope - noiseFloor).coerceAtLeast(0f) * gain)
                        .coerceIn(0f, 0.85f)
                    val beatKick = beatHoldFactor * (0.28f + 0.25f * lastBeatImpact)
                    (activeLevel + beatKick).coerceIn(0f, 1f)
                }
            }

            FlashSyncMode.BEAT_STROBE -> {
                if (beatHoldFactor > 0f) {
                    val impact = (0.45f + 0.55f * lastBeatImpact).coerceIn(0f, 1f)
                    (impact * (0.65f + 0.35f * beatHoldFactor)).coerceIn(0f, 1f)
                } else {
                    0f
                }
            }

            FlashSyncMode.BASS_PULSE -> {
                val bassGate = max(noiseFloor * 1.6f, 0.06f)
                if (bassEnergy < bassGate && beatHoldFactor <= 0f) {
                    0f
                } else {
                    val bassScaled = ((bassEnergy - bassGate).coerceAtLeast(0f) * (gain * 1.1f))
                        .coerceIn(0f, 0.9f)
                    max(bassScaled, beatHoldFactor * lastBeatImpact).coerceIn(0f, 1f)
                }
            }
        }

        val finalIntensity = if (rawNormalizedIntensity <= 0.005f) {
            0f
        } else {
            mapIntoPowerRange(rawNormalizedIntensity, config)
        }

        val bands = buildLogSpectrumBands(magnitudes, binCount)

        return BeatAnalysisFrame(
            bassEnergy = bassEnergy,
            songEnergy = songEnergy,
            peakEnergy = peakEnergy,
            targetIntensity = finalIntensity,
            isBeatTriggered = beatTriggered,
            shouldTorchBeOn = finalIntensity > 0.01f,
            spectrumBands = bands,
            estimatedBpm = computeEstimatedBpm(),
        )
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

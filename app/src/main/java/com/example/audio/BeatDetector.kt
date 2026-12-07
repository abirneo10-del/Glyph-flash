package com.example.audio

import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class BeatAnalysisFrame(
    val bassEnergy: Float,
    val peakEnergy: Float,
    val isBeatTriggered: Boolean,
    val shouldTorchBeOn: Boolean,
    val spectrumBands: List<Float>,
    val estimatedBpm: Int?,
)

/**
 * Pure FFT analyzer for Android [android.media.audiofx.Visualizer] frequency data.
 * Extracts low-frequency bass/sub-bass energy (20 Hz - 250 Hz), computes 24 logarithmic
 * spectrum bands for visualization, and runs an adaptive threshold beat detector.
 */
class BeatDetector(
    private val bandCount: Int = DEFAULT_BAND_COUNT,
    private val minBeatCooldownMs: Long = 120L,
    private val pulseDurationMs: Long = 85L,
) {
    private var rollingBassAverage: Float = 0f
    private var peakBass: Float = 0f
    private var lastBeatTimestampMs: Long = 0L
    private var torchActiveUntilMs: Long = 0L
    private val recentBeatTimestampsMs = ArrayDeque<Long>(10)

    fun reset() {
        rollingBassAverage = 0f
        peakBass = 0f
        lastBeatTimestampMs = 0L
        torchActiveUntilMs = 0L
        recentBeatTimestampsMs.clear()
    }

    /**
     * Evaluates whether the torch pulse window has expired when no new audio frame arrives.
     */
    fun isTorchHoldActive(nowMs: Long): Boolean = nowMs < torchActiveUntilMs

    /**
     * Analyzes an FFT byte array from Visualizer.onFftDataCapture.
     *
     * @param fft Raw FFT byte pairs: [DC, Nyquist, Re(1), Im(1), Re(2), Im(2), ...]
     * @param samplingRateMilliHz Sampling rate reported by Visualizer in mHz (e.g., 44100000).
     * @param sensitivity User sensitivity in [0f, 1f]. Higher values trigger on subtler bass.
     * @param nowMs Current monotonic timestamp in milliseconds.
     */
    fun analyze(
        fft: ByteArray,
        samplingRateMilliHz: Int,
        sensitivity: Float,
        nowMs: Long,
    ): BeatAnalysisFrame {
        if (fft.size < 4) {
            return BeatAnalysisFrame(
                bassEnergy = 0f,
                peakEnergy = 0f,
                isBeatTriggered = false,
                shouldTorchBeOn = isTorchHoldActive(nowMs),
                spectrumBands = List(bandCount) { 0f },
                estimatedBpm = computeEstimatedBpm(),
            )
        }

        val clampedSensitivity = sensitivity.coerceIn(0f, 1f)
        val binCount = fft.size / 2
        val samplingRateHz = if (samplingRateMilliHz > 0) samplingRateMilliHz / 1000f else 44100f
        val binHz = samplingRateHz / fft.size.toFloat()

        val magnitudes = FloatArray(binCount)
        // DC component
        magnitudes[0] = kotlin.math.abs(fft[0].toFloat()) / MAX_BIN_MAGNITUDE
        for (k in 1 until binCount) {
            val real = fft[2 * k].toFloat()
            val imag = fft[2 * k + 1].toFloat()
            magnitudes[k] = (hypot(real, imag) / MAX_BIN_MAGNITUDE).coerceIn(0f, 1f)
        }

        // Low-frequency bass range: 20 Hz .. 250 Hz
        val minBassBin = max(1, (20f / binHz).toInt())
        val maxBassBin = min(binCount - 1, max(minBassBin + 1, (250f / binHz).toInt()))

        var weightedSumSq = 0f
        var weightTotal = 0f
        for (bin in minBassBin..maxBassBin) {
            val freq = bin * binHz
            // Give slightly higher weight to punchy kick / sub-bass (40 Hz - 140 Hz)
            val weight = if (freq in 40f..140f) 1.45f else 1.0f
            val m = magnitudes[bin]
            weightedSumSq += (m * m) * weight
            weightTotal += weight
        }

        val rawBassRms = if (weightTotal > 0f) sqrt(weightedSumSq / weightTotal) else 0f
        // Apply gentle perceptual curve so subtle music still shows clear movement
        val bassEnergy = sqrt(rawBassRms).coerceIn(0f, 1f)

        peakBass = max(bassEnergy, peakBass * 0.92f)

        if (rollingBassAverage == 0f) {
            rollingBassAverage = bassEnergy
        }

        val multiplier = 1.65f - (clampedSensitivity * 0.55f)
        val floorEnergy = 0.28f - (clampedSensitivity * 0.22f)

        val aboveFloor = bassEnergy >= floorEnergy
        val aboveDynamicThreshold = bassEnergy > rollingBassAverage * multiplier
        val cooldownElapsed = (nowMs - lastBeatTimestampMs) >= minBeatCooldownMs

        val beatTriggered = aboveFloor && aboveDynamicThreshold && cooldownElapsed
        if (beatTriggered) {
            lastBeatTimestampMs = nowMs
            torchActiveUntilMs = nowMs + pulseDurationMs
            recordBeatTimestamp(nowMs)
        }

        // Update rolling baseline after evaluating current frame so sudden transients stand out
        rollingBassAverage = (rollingBassAverage * 0.88f) + (bassEnergy * 0.12f)

        val shouldTorchBeOn = nowMs < torchActiveUntilMs
        val bands = buildLogSpectrumBands(magnitudes, binCount)

        return BeatAnalysisFrame(
            bassEnergy = bassEnergy,
            peakEnergy = peakBass,
            isBeatTriggered = beatTriggered,
            shouldTorchBeOn = shouldTorchBeOn,
            spectrumBands = bands,
            estimatedBpm = computeEstimatedBpm(),
        )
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

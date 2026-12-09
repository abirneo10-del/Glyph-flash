package com.example.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Converts 16-bit PCM audio frames from [android.media.AudioRecord] into the Android
 * Visualizer FFT byte format ([DC, Nyquist, Re(1), Im(1), ...]) using an in-place
 * Radix-2 Cooley-Tukey FFT with a Hann window.
 */
class FftTransformer(private val fftSize: Int = 1024) {

    init {
        require(fftSize > 0 && (fftSize and (fftSize - 1)) == 0) {
            "fftSize must be a power of two"
        }
    }

    private val real = DoubleArray(fftSize)
    private val imag = DoubleArray(fftSize)
    private val hannWindow = DoubleArray(fftSize) { i ->
        0.5 * (1.0 - cos(2.0 * PI * i / (fftSize - 1)))
    }
    private val outputBytes = ByteArray(fftSize)

    fun transformPcmToVisualizerFft(pcm: ShortArray, sampleCount: Int): ByteArray {
        val count = sampleCount.coerceAtMost(fftSize)
        for (i in 0 until fftSize) {
            real[i] = if (i < count) {
                (pcm[i] / 32768.0) * hannWindow[i]
            } else {
                0.0
            }
            imag[i] = 0.0
        }

        // Bit-reversal permutation
        var j = 0
        for (i in 1 until fftSize) {
            var bit = fftSize shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]
                real[i] = real[j]
                real[j] = tr
                val ti = imag[i]
                imag[i] = imag[j]
                imag[j] = ti
            }
        }

        // Butterfly stages
        var len = 2
        while (len <= fftSize) {
            val angle = -2.0 * PI / len
            val wLenReal = cos(angle)
            val wLenImag = sin(angle)
            var i = 0
            while (i < fftSize) {
                var wReal = 1.0
                var wImag = 0.0
                val half = len shr 1
                for (k in 0 until half) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + half] * wReal - imag[i + k + half] * wImag
                    val vI = real[i + k + half] * wImag + imag[i + k + half] * wReal
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + half] = uR - vR
                    imag[i + k + half] = uI - vI
                    val nextWReal = wReal * wLenReal - wImag * wLenImag
                    wImag = wReal * wLenImag + wImag * wLenReal
                    wReal = nextWReal
                }
                i += len
            }
            len = len shl 1
        }

        // Pack into Visualizer FFT format with perceptual gain normalization
        val scale = 127.0 / (fftSize / 16.0)
        outputBytes[0] = (real[0] * scale).toInt().coerceIn(-128, 127).toByte()
        outputBytes[1] = (real[fftSize / 2] * scale).toInt().coerceIn(-128, 127).toByte()
        val halfBins = fftSize / 2
        for (k in 1 until halfBins) {
            outputBytes[2 * k] = (real[k] * scale).toInt().coerceIn(-128, 127).toByte()
            outputBytes[2 * k + 1] = (imag[k] * scale).toInt().coerceIn(-128, 127).toByte()
        }
        return outputBytes
    }
}

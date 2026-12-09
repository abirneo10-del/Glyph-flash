package com.example.audio

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BeatDetectorTest {

    @Test
    fun `silence produces zero bass energy and zero flash intensity`() {
        val detector = BeatDetector()
        val silentFft = ByteArray(1024)
        val frame = detector.analyze(
            fft = silentFft,
            samplingRateMilliHz = 44_100_000,
            config = FlashConfig(syncMode = FlashSyncMode.BEAT_DIM, sensitivity = 0.8f),
            nowMs = 1_000L,
        )

        assertEquals(0f, frame.bassEnergy, 0.0001f)
        assertEquals(0f, frame.targetIntensity, 0.0001f)
        assertFalse(frame.isBeatTriggered)
        assertFalse(frame.shouldTorchBeOn)
        assertEquals(BeatDetector.DEFAULT_BAND_COUNT, frame.spectrumBands.size)
    }

    @Test
    fun `default beat dim mode flashes high on beat and smoothly dims down to low`() {
        val detector = BeatDetector(minBeatCooldownMs = 115L)
        val config = FlashConfig(
            syncMode = FlashSyncMode.BEAT_DIM,
            sensitivity = 0.65f,
            minPower = 0.08f,
            maxPower = 1.0f,
            responseSpeed = 0.55f,
        )

        val quietFft = ByteArray(1024) { 2 }
        detector.analyze(quietFft, 44_100_000, config, nowMs = 1_000L)

        val bassHitFft = ByteArray(1024) { 2 }
        bassHitFft[4] = 115
        bassHitFft[5] = 85
        bassHitFft[6] = 100
        bassHitFft[7] = 65

        val hitFrame = detector.analyze(bassHitFft, 44_100_000, config, nowMs = 1_200L)
        assertTrue(hitFrame.isBeatTriggered)
        assertTrue(hitFrame.shouldTorchBeOn)
        assertTrue(hitFrame.targetIntensity > 0.5f)

        // Verify smooth downward dimming ramp over time
        val dim60 = detector.decayedIntensity(1_260L, config)
        val dim160 = detector.decayedIntensity(1_360L, config)
        val dim260 = detector.decayedIntensity(1_460L, config)
        val dim600 = detector.decayedIntensity(1_800L, config)

        assertTrue(dim60 < hitFrame.targetIntensity)
        assertTrue(dim160 < dim60)
        assertTrue(dim260 < dim160)
        assertEquals(0f, dim600, 0.01f)
    }

    @Test
    fun `song follow scales flash from low to powerful as bass increases`() {
        val detector = BeatDetector()
        val config = FlashConfig(
            syncMode = FlashSyncMode.SONG_FOLLOW,
            sensitivity = 0.70f,
            minPower = 0.10f,
            maxPower = 0.95f,
        )

        val lowAudioFft = ByteArray(1024)
        lowAudioFft[4] = 8
        lowAudioFft[5] = 6
        lowAudioFft[10] = 6
        val lowFrame = detector.analyze(lowAudioFft, 44_100_000, config, nowMs = 1_000L)

        val loudAudioFft = ByteArray(1024)
        loudAudioFft[4] = 115
        loudAudioFft[5] = 90
        loudAudioFft[6] = 105
        loudAudioFft[7] = 70
        val loudFrame = detector.analyze(loudAudioFft, 44_100_000, config, nowMs = 1_200L)

        assertTrue(lowFrame.shouldTorchBeOn)
        assertTrue(lowFrame.targetIntensity in 0.08f..0.45f)
        assertTrue(loudFrame.targetIntensity > lowFrame.targetIntensity + 0.25f)
        assertTrue(loudFrame.targetIntensity <= config.maxPower + 0.001f)
    }

    @Test
    fun `normalized frequency shifts smoothly higher from bass to high frequency audio`() {
        val detector = BeatDetector()
        val config = FlashConfig(syncMode = FlashSyncMode.BEAT_DIM)

        val bassFft = ByteArray(1024)
        bassFft[4] = 100
        bassFft[5] = 80
        val lowFreqFrame = detector.analyze(bassFft, 44_100_000, config, nowMs = 1_000L)

        val highFft = ByteArray(1024)
        highFft[120] = 100
        highFft[121] = 80
        var highFreqFrame = lowFreqFrame
        repeat(6) { step ->
            highFreqFrame = detector.analyze(
                highFft,
                44_100_000,
                config,
                nowMs = 1_050L + step * 30L,
            )
        }

        assertTrue(highFreqFrame.dominantFrequencyHz > lowFreqFrame.dominantFrequencyHz)
        assertTrue(highFreqFrame.normalizedFrequency > lowFreqFrame.normalizedFrequency + 0.2f)
    }

    @Test
    fun `fft transformer detects low frequency sine wave in bass bins`() {
        val transformer = FftTransformer(1024)
        val pcm = ShortArray(1024) { i ->
            val angle = 2.0 * PI * 86.0 * i / 44100.0
            (sin(angle) * 28000.0).toInt().toShort()
        }
        val fftBytes = transformer.transformPcmToVisualizerFft(pcm, pcm.size)
        val detector = BeatDetector()
        val frame = detector.analyze(
            fft = fftBytes,
            samplingRateMilliHz = 44_100_000,
            config = FlashConfig(syncMode = FlashSyncMode.BEAT_DIM, sensitivity = 0.7f),
            nowMs = 1_000L,
        )

        assertTrue(frame.bassEnergy > 0.25f)
        assertTrue(frame.dominantFrequencyHz < 200)
    }
}

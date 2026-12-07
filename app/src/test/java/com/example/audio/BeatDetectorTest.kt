package com.example.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BeatDetectorTest {

    @Test
    fun `silence produces zero bass energy and no beat`() {
        val detector = BeatDetector()
        val silentFft = ByteArray(1024)
        val frame = detector.analyze(
            fft = silentFft,
            samplingRateMilliHz = 44_100_000,
            sensitivity = 0.8f,
            nowMs = 1_000L,
        )

        assertEquals(0f, frame.bassEnergy, 0.0001f)
        assertFalse(frame.isBeatTriggered)
        assertFalse(frame.shouldTorchBeOn)
        assertEquals(BeatDetector.DEFAULT_BAND_COUNT, frame.spectrumBands.size)
    }

    @Test
    fun `strong low frequency bass transient triggers beat and torch pulse`() {
        val detector = BeatDetector(minBeatCooldownMs = 120L, pulseDurationMs = 85L)
        val quietFft = ByteArray(1024) { 2 }
        // Prime baseline with quiet audio
        detector.analyze(quietFft, 44_100_000, sensitivity = 0.65f, nowMs = 1_000L)

        // Inject strong energy into ~86 Hz bass bin (bin 2 at 44100/1024 ≈ 43 Hz/bin)
        val bassHitFft = ByteArray(1024) { 2 }
        bassHitFft[4] = 110
        bassHitFft[5] = 80
        bassHitFft[6] = 100
        bassHitFft[7] = 60

        val hitFrame = detector.analyze(
            fft = bassHitFft,
            samplingRateMilliHz = 44_100_000,
            sensitivity = 0.65f,
            nowMs = 1_200L,
        )

        assertTrue(hitFrame.bassEnergy > 0.2f)
        assertTrue(hitFrame.isBeatTriggered)
        assertTrue(hitFrame.shouldTorchBeOn)
        assertTrue(detector.isTorchHoldActive(1_250L))
        assertFalse(detector.isTorchHoldActive(1_300L))
    }
}

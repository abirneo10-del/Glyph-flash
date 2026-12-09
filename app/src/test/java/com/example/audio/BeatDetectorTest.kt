package com.example.audio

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
            config = FlashConfig(syncMode = FlashSyncMode.SONG_FOLLOW, sensitivity = 0.8f),
            nowMs = 1_000L,
        )

        assertEquals(0f, frame.bassEnergy, 0.0001f)
        assertEquals(0f, frame.targetIntensity, 0.0001f)
        assertFalse(frame.isBeatTriggered)
        assertFalse(frame.shouldTorchBeOn)
        assertEquals(BeatDetector.DEFAULT_BAND_COUNT, frame.spectrumBands.size)
    }

    @Test
    fun `default song follow scales flash from low to powerful as bass increases`() {
        val detector = BeatDetector()
        val config = FlashConfig(
            syncMode = FlashSyncMode.SONG_FOLLOW,
            sensitivity = 0.70f,
            minPower = 0.10f,
            maxPower = 0.95f,
        )

        // Quiet intro audio -> low torch intensity
        val lowAudioFft = ByteArray(1024)
        lowAudioFft[4] = 8
        lowAudioFft[5] = 6
        lowAudioFft[10] = 6
        val lowFrame = detector.analyze(lowAudioFft, 44_100_000, config, nowMs = 1_000L)

        // Loud heavy bass / beat drop -> significantly higher torch intensity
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
    fun `beat strobe mode triggers on transient and turns off after pulse window`() {
        val detector = BeatDetector(minBeatCooldownMs = 115L)
        val config = FlashConfig(syncMode = FlashSyncMode.BEAT_STROBE, sensitivity = 0.65f, responseSpeed = 0.8f)

        val quietFft = ByteArray(1024) { 2 }
        detector.analyze(quietFft, 44_100_000, config, nowMs = 1_000L)

        val bassHitFft = ByteArray(1024) { 2 }
        bassHitFft[4] = 110
        bassHitFft[5] = 80
        bassHitFft[6] = 100
        bassHitFft[7] = 60

        val hitFrame = detector.analyze(bassHitFft, 44_100_000, config, nowMs = 1_200L)

        assertTrue(hitFrame.isBeatTriggered)
        assertTrue(hitFrame.shouldTorchBeOn)
        assertTrue(hitFrame.targetIntensity > 0.3f)
        assertTrue(detector.isTorchHoldActive(1_240L))
        assertFalse(detector.isTorchHoldActive(1_320L))
    }
}

package ge.gtv.translator.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class OutputAgcProcessorTest {

    private val sampleRate = 24_000

    private fun sineChunk(durationMs: Int, targetRms: Double, freqHz: Double = 440.0): ByteArray {
        val sampleCount = (sampleRate * durationMs) / 1000
        val peak = targetRms * sqrt(2.0)
        val bytes = ByteArray(sampleCount * 2)
        for (i in 0 until sampleCount) {
            val s = (sin(2.0 * PI * freqHz * i / sampleRate) * peak)
                .roundToInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            bytes[i * 2] = (s and 0xFF).toByte()
            bytes[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return bytes
    }

    private fun silenceChunk(durationMs: Int): ByteArray {
        val sampleCount = (sampleRate * durationMs) / 1000
        return ByteArray(sampleCount * 2)
    }

    @Test
    fun quietPostPauseStartIsBoostedImmediatelyOnFirstChunk() {
        val agc = OutputAgcProcessor(sampleRateHz = sampleRate)
        val quiet = sineChunk(durationMs = 100, targetRms = 1_000.0)

        val result = agc.processPcm16Le(quiet)

        assertTrue(result.speechDetected)
        assertTrue("Expected first chunk gain near 4.2x, got ${result.appliedGain}", result.appliedGain in 4.0..4.35)
        assertTrue("Expected outRms in 3900..4350, got ${result.outRms}", result.outRms in 3_900.0..4_350.0)
    }

    @Test
    fun veryQuietPostPauseStartUsesSixXMaxGain() {
        val agc = OutputAgcProcessor(sampleRateHz = sampleRate)
        val veryQuiet = sineChunk(durationMs = 100, targetRms = 500.0)

        val result = agc.processPcm16Le(veryQuiet)

        assertTrue(result.speechDetected)
        assertTrue("Expected first chunk gain near 6.0x, got ${result.appliedGain}", result.appliedGain in 5.8..6.01)
        assertTrue("Expected outRms in 2800..3150, got ${result.outRms}", result.outRms in 2_800.0..3_150.0)
    }

    @Test
    fun noiseFloorBelowSpeechThresholdIsNotBoosted() {
        val agc = OutputAgcProcessor(sampleRateHz = sampleRate)
        val noise = sineChunk(durationMs = 100, targetRms = 50.0)

        val result = agc.processPcm16Le(noise)

        assertFalse(result.speechDetected)
        assertEquals(1.0, result.appliedGain, 0.05)
        assertEquals(result.rawRms, result.outRms, 2.0)
    }

    @Test
    fun softLimiterPreventsClippingOnSuddenLoudTransient() {
        val agc = OutputAgcProcessor(sampleRateHz = sampleRate)
        // Drive gain up to ~4x on quiet speech first.
        val quiet = sineChunk(durationMs = 100, targetRms = 1_000.0)
        val quietRes = agc.processPcm16Le(quiet)
        assertTrue(quietRes.appliedGain > 3.5)

        // Immediately hit with loud audio (peak ~20,000 -> RMS ~14,142).
        val loud = sineChunk(durationMs = 100, targetRms = 20_000.0 / sqrt(2.0))
        val loudRes = agc.processPcm16Le(loud)

        assertTrue(loudRes.speechDetected)
        assertTrue("Expected outPeak <= 32000 (soft-limited), got ${loudRes.outPeak}", loudRes.outPeak <= 32_000)
        assertTrue("Expected gain to pull down rapidly toward 0.75..1.0, got ${loudRes.appliedGain}", loudRes.appliedGain in 0.74..1.05)
    }

    @Test
    fun midSessionPauseReArmsFreshPhraseInstantSnap() {
        val agc = OutputAgcProcessor(sampleRateHz = sampleRate)
        // Start with loud audio to pull gain down to ~0.75.
        val loud = sineChunk(durationMs = 100, targetRms = 6_000.0)
        val loudRes = agc.processPcm16Le(loud)
        assertTrue(loudRes.appliedGain < 0.85)

        // 500 ms below floor (> phraseGapResetMs = 450 ms) should re-arm fresh-phrase snap.
        val pause = silenceChunk(durationMs = 500)
        agc.processPcm16Le(pause)

        // Next quiet chunk should immediately snap up near target RMS on chunk #1.
        val quiet = sineChunk(durationMs = 100, targetRms = 1_000.0)
        val quietRes = agc.processPcm16Le(quiet)

        assertTrue(quietRes.speechDetected)
        assertTrue("Expected fresh-phrase snap outRms in 3900..4350, got ${quietRes.outRms}", quietRes.outRms in 3_900.0..4_350.0)
        assertTrue("Expected gain near 4.2x, got ${quietRes.appliedGain}", quietRes.appliedGain in 4.0..4.35)
    }

    @Test
    fun resetAndEdgeCaseInputsAreSafe() {
        val agc = OutputAgcProcessor(sampleRateHz = sampleRate)
        agc.processPcm16Le(sineChunk(durationMs = 100, targetRms = 1_000.0))
        agc.reset()

        val emptyRes = agc.processPcm16Le(byteArrayOf())
        assertEquals(0, emptyRes.pcm16Le.size)
        assertEquals(1.0, emptyRes.appliedGain, 0.001)
        assertFalse(emptyRes.speechDetected)

        val oddSingleByte = agc.processPcm16Le(byteArrayOf(0x42))
        assertEquals(1, oddSingleByte.pcm16Le.size)
        assertEquals(1.0, oddSingleByte.appliedGain, 0.001)
        assertFalse(oddSingleByte.speechDetected)

        // Odd length with 1 valid sample (3 bytes) should process the 1 complete sample safely.
        val oddThreeBytes = agc.processPcm16Le(byteArrayOf(0x00, 0x10, 0x7F))
        assertEquals(2, oddThreeBytes.pcm16Le.size)
        assertTrue(oddThreeBytes.rawPeak > 0)
    }
}

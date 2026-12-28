package ge.gtv.translator.live

import ge.gtv.translator.audio.PlaybackAndDuckingEngine
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechVadDetectorTest {

    @Test
    fun silenceNeverTriggers() {
        val vad = SpeechVadDetector()
        repeat(50) {
            val d = vad.processChunk(rms = 0.0, speechBandRms = 0.0, speechBandRatio = 0.0, zcr = 0.0)
            assertFalse(d.isSpeechFrame)
            assertFalse(d.triggered)
        }
    }

    @Test
    fun shortAutoPreviewDoesNotTrigger() {
        val vad = SpeechVadDetector()
        repeat(15) { // 1.5 s
            val d = vad.processChunk(rms = 1200.0, speechBandRms = 900.0, speechBandRatio = 0.75, zcr = 0.12)
            assertTrue(d.isSpeechFrame)
            assertFalse(d.triggered)
        }
    }

    @Test
    fun sustainedSpeechTriggersAt1800ms() {
        val vad = SpeechVadDetector()
        var triggeredAt = -1
        for (i in 1..20) {
            val d = vad.processChunk(rms = 1200.0, speechBandRms = 900.0, speechBandRatio = 0.75, zcr = 0.12)
            if (d.triggered) {
                triggeredAt = i
                break
            }
        }
        assertTrue("Expected trigger at chunk 18, got $triggeredAt", triggeredAt == 18)
    }

    @Test
    fun microPausePreservesStreakButLongPauseResets() {
        val vad = SpeechVadDetector()
        repeat(10) {
            vad.processChunk(rms = 1000.0, speechBandRms = 750.0, speechBandRatio = 0.75, zcr = 0.10)
        }
        // 200 ms micro-pause (2 chunks) should preserve streak.
        repeat(2) {
            vad.processChunk(rms = 10.0, speechBandRms = 5.0, speechBandRatio = 0.50, zcr = 0.02)
        }
        assertTrue(vad.speechAccumMs == 1_000L)

        // 300 ms pause (3 chunks) should reset streak.
        repeat(3) {
            vad.processChunk(rms = 10.0, speechBandRms = 5.0, speechBandRatio = 0.50, zcr = 0.02)
        }
        assertTrue(vad.speechAccumMs == 0L)
    }

    @Test
    fun nonSpeechRumbleAndStaticDoNotTrigger() {
        val vad = SpeechVadDetector()
        // Low-frequency rumble
        repeat(30) {
            val d = vad.processChunk(rms = 800.0, speechBandRms = 80.0, speechBandRatio = 0.10, zcr = 0.005)
            assertFalse(d.triggered)
        }
        // High-frequency static / hiss
        repeat(30) {
            val d = vad.processChunk(rms = 800.0, speechBandRms = 600.0, speechBandRatio = 0.75, zcr = 0.65)
            assertFalse(d.triggered)
        }
    }

    @Test
    fun hasAudiblePcm16FiltersSilenceAndDetectsSpeech() {
        val zeros = ByteArray(320)
        assertFalse(PlaybackAndDuckingEngine.hasAudiblePcm16(zeros))

        val tiny = ByteArray(4) { 5 }
        // little-endian 0x0505 = 1285 >= 32 -> true; test near-zero sample 10
        assertTrue(PlaybackAndDuckingEngine.hasAudiblePcm16(tiny))

        val quiet = byteArrayOf(10, 0, 0xF6.toByte(), 0xFF.toByte()) // +10, -10
        assertFalse(PlaybackAndDuckingEngine.hasAudiblePcm16(quiet))

        val loud = byteArrayOf(0, 4, 0, 0) // 1024
        assertTrue(PlaybackAndDuckingEngine.hasAudiblePcm16(loud))
    }
}

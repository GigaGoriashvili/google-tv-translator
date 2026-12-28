package ge.gtv.translator.live

/**
 * Lightweight RMS + speech-band + zero-crossing rate VAD filter.
 * Requires sustained speech (default 1.8 s) before triggering to avoid opening
 * WebSocket sessions on short YouTube TV Home auto-previews (1.4 - 2.1 s).
 */
class SpeechVadDetector(
    private val rmsThreshold: Double = 140.0,
    private val speechBandRmsThreshold: Double = 100.0,
    private val minSpeechBandRatio: Double = 0.35,
    private val minZcr: Double = 0.015,
    private val maxZcr: Double = 0.42,
    private val triggerDurationMs: Long = 1_800L,
    private val maxMicroPauseChunks: Int = 2,
    private val chunkDurationMs: Long = 100L
) {
    data class VadDecision(
        val isSpeechFrame: Boolean,
        val triggered: Boolean,
        val speechAccumMs: Long
    )

    var speechAccumMs: Long = 0L
        private set

    private var consecutivePauseChunks: Int = 0

    fun isSpeechFrame(
        rms: Double,
        speechBandRms: Double,
        speechBandRatio: Double,
        zcr: Double
    ): Boolean {
        return rms >= rmsThreshold &&
            speechBandRms >= speechBandRmsThreshold &&
            speechBandRatio >= minSpeechBandRatio &&
            zcr in minZcr..maxZcr
    }

    fun processChunk(
        rms: Double,
        speechBandRms: Double,
        speechBandRatio: Double,
        zcr: Double
    ): VadDecision {
        val speech = isSpeechFrame(rms, speechBandRms, speechBandRatio, zcr)
        if (speech) {
            consecutivePauseChunks = 0
            speechAccumMs += chunkDurationMs
            val triggered = speechAccumMs >= triggerDurationMs
            return VadDecision(
                isSpeechFrame = true,
                triggered = triggered,
                speechAccumMs = speechAccumMs
            )
        }

        if (speechAccumMs > 0L) {
            consecutivePauseChunks++
            if (consecutivePauseChunks > maxMicroPauseChunks) {
                reset()
            }
        }
        return VadDecision(
            isSpeechFrame = false,
            triggered = false,
            speechAccumMs = speechAccumMs
        )
    }

    fun reset() {
        speechAccumMs = 0L
        consecutivePauseChunks = 0
    }
}

package ge.gtv.translator.audio

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure-Kotlin output AGC and soft limiter for 24 kHz mono PCM16 LE translation audio.
 *
 * Uses chunk-level lookahead so the first syllable after a pause or unduck immediately
 * ramps to the target loudness (~2 ms click-free ramp), while keeping steady-state
 * transitions smooth and preventing clipping with a C1-continuous tanh soft limiter.
 */
class OutputAgcProcessor(
    private val sampleRateHz: Int = 24_000,
    private val targetRms: Double = 4_200.0,
    private val speechFloorRms: Double = 220.0,
    private val minGain: Double = 0.75,
    private val maxGain: Double = 6.0,
    private val attackTimeMs: Double = 15.0,
    private val releaseTimeMs: Double = 220.0,
    private val idleDecayTimeMs: Double = 300.0,
    private val freshPhraseRampMs: Double = 2.0,
    private val phraseGapResetMs: Long = 450L,
    private val softLimiterThreshold: Double = 24_000.0,
    private val softLimiterCeiling: Double = 32_000.0
) {
    data class ProcessResult(
        val pcm16Le: ByteArray,
        val rawRms: Double,
        val outRms: Double,
        val rawPeak: Int,
        val outPeak: Int,
        val appliedGain: Double,
        val speechDetected: Boolean
    )

    private val attackAlpha = alphaFor(attackTimeMs)
    private val releaseAlpha = alphaFor(releaseTimeMs)
    private val idleDecayAlpha = alphaFor(idleDecayTimeMs)
    private val freshPhraseAlpha = alphaFor(freshPhraseRampMs)
    private val phraseGapResetSamples = (sampleRateHz.toLong() * phraseGapResetMs) / 1000L

    private var currentGain: Double = 1.0
    private var isFreshPhrase: Boolean = true
    private var consecutiveBelowFloorSamples: Long = 0L

    fun reset() {
        currentGain = 1.0
        isFreshPhrase = true
        consecutiveBelowFloorSamples = 0L
    }

    fun processPcm16Le(input: ByteArray): ProcessResult {
        val sampleCount = input.size / 2
        if (sampleCount == 0) {
            return ProcessResult(
                pcm16Le = input,
                rawRms = 0.0,
                outRms = 0.0,
                rawPeak = 0,
                outPeak = 0,
                appliedGain = currentGain,
                speechDetected = false
            )
        }

        // Pass 1: measure raw RMS and peak (chunk lookahead).
        var rawSumSq = 0.0
        var rawPeak = 0
        for (i in 0 until sampleCount) {
            val byteIdx = i * 2
            val lo = input[byteIdx].toInt() and 0xFF
            val hi = input[byteIdx + 1].toInt()
            val sample = (hi shl 8) or lo
            val absSample = abs(sample)
            if (absSample > rawPeak) {
                rawPeak = absSample
            }
            val s = sample.toDouble()
            rawSumSq += s * s
        }
        val rawRms = sqrt(rawSumSq / sampleCount)

        // Determine speech state, desired gain, and smoothing coefficient.
        val isSpeech = rawRms >= speechFloorRms
        val desiredGain: Double
        val alpha: Double
        if (isSpeech) {
            consecutiveBelowFloorSamples = 0L
            desiredGain = (targetRms / rawRms).coerceIn(minGain, maxGain)
            alpha = when {
                isFreshPhrase -> {
                    isFreshPhrase = false
                    freshPhraseAlpha
                }
                desiredGain < currentGain -> attackAlpha
                else -> releaseAlpha
            }
        } else {
            consecutiveBelowFloorSamples += sampleCount
            if (consecutiveBelowFloorSamples >= phraseGapResetSamples) {
                isFreshPhrase = true
            }
            desiredGain = 1.0
            alpha = idleDecayAlpha
        }

        // Pass 2: apply per-sample smoothed gain and C1-smooth tanh soft limiter.
        val output = ByteArray(sampleCount * 2)
        val headroom = (softLimiterCeiling - softLimiterThreshold).coerceAtLeast(1.0)
        var outSumSq = 0.0
        var outPeak = 0

        for (i in 0 until sampleCount) {
            val byteIdx = i * 2
            val lo = input[byteIdx].toInt() and 0xFF
            val hi = input[byteIdx + 1].toInt()
            val sample = (hi shl 8) or lo

            currentGain += alpha * (desiredGain - currentGain)
            val scaled = sample * currentGain
            val absScaled = abs(scaled)
            val limited = if (absScaled <= softLimiterThreshold) {
                scaled
            } else {
                val excess = (absScaled - softLimiterThreshold) / headroom
                val shaped = softLimiterThreshold + headroom * tanh(excess)
                if (scaled >= 0.0) shaped else -shaped
            }

            val outSample = limited.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            output[byteIdx] = (outSample and 0xFF).toByte()
            output[byteIdx + 1] = ((outSample ushr 8) and 0xFF).toByte()

            val absOut = abs(outSample)
            if (absOut > outPeak) {
                outPeak = absOut
            }
            val o = outSample.toDouble()
            outSumSq += o * o
        }

        return ProcessResult(
            pcm16Le = output,
            rawRms = rawRms,
            outRms = sqrt(outSumSq / sampleCount),
            rawPeak = rawPeak,
            outPeak = outPeak,
            appliedGain = currentGain,
            speechDetected = isSpeech
        )
    }

    private fun alphaFor(timeMs: Double): Double {
        if (timeMs <= 0.0 || sampleRateHz <= 0) return 1.0
        return 1.0 - exp(-1.0 / ((timeMs / 1000.0) * sampleRateHz))
    }
}

package ge.gtv.translator.capture

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.os.Process
import android.util.Log
import ge.gtv.translator.core.LOG_TAG
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.sqrt

class AudioCaptureEngine {

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val CHUNK_SAMPLES = 1_600 // 100 ms at 16 kHz (3,200 bytes PCM16 mono)

        // 1-pole bandpass filter (~250 Hz - 3,400 Hz) coefficients at 16 kHz.
        private const val BANDPASS_ALPHA_HP = 0.906
        private const val BANDPASS_ALPHA_LP = 0.572
    }

    data class AudioChunk(
        val pcm16Le: ByteArray,
        val rms: Double,
        val speechBandRms: Double,
        val speechBandRatio: Double,
        val zcr: Double,
        val peak: Int,
        val samplesRead: Int
    )

    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null

    @SuppressLint("MissingPermission")
    fun start(
        projection: MediaProjection,
        scope: CoroutineScope,
        onChunk: (AudioChunk) -> Unit
    ) {
        stop()

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .excludeUid(Process.myUid())
            .build()

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_SAMPLES * 2)
        val bufferBytes = maxOf(minBufBytes, CHUNK_SAMPLES * 2 * 4)

        val record = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(bufferBytes)
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("AudioRecord failed to initialize (buf=$bufferBytes)")
        }

        audioRecord = record
        record.startRecording()
        Log.i(
            LOG_TAG,
            "AudioCaptureEngine started (16kHz mono PCM16, bufBytes=$bufferBytes, excludeUid=${Process.myUid()})"
        )

        captureJob = scope.launch(Dispatchers.IO) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ShortArray(CHUNK_SAMPLES)
            var prevRaw = 0.0
            var hpState = 0.0
            var lpState = 0.0
            var prevSample = 0
            try {
                while (isActive) {
                    val read = record.read(buffer, 0, CHUNK_SAMPLES)
                    if (read > 0) {
                        val pcmBytes = ByteArray(read * 2)
                        var sumSq = 0.0
                        var speechSumSq = 0.0
                        var zeroCrossings = 0
                        var peak = 0
                        for (i in 0 until read) {
                            val s = buffer[i].toInt()
                            val byteIdx = i * 2
                            pcmBytes[byteIdx] = (s and 0xFF).toByte()
                            pcmBytes[byteIdx + 1] = ((s ushr 8) and 0xFF).toByte()

                            val a = abs(s)
                            if (a > peak) peak = a

                            val x = s.toDouble()
                            sumSq += x * x

                            hpState = BANDPASS_ALPHA_HP * (hpState + x - prevRaw)
                            prevRaw = x
                            lpState += BANDPASS_ALPHA_LP * (hpState - lpState)
                            speechSumSq += lpState * lpState

                            if (i > 0 && (prevSample >= 0) != (s >= 0)) {
                                zeroCrossings++
                            }
                            prevSample = s
                        }
                        val rms = sqrt(sumSq / read)
                        val speechBandRms = sqrt(speechSumSq / read)
                        val speechBandRatio = if (rms > 1e-6) {
                            (speechBandRms / rms).coerceIn(0.0, 1.0)
                        } else {
                            0.0
                        }
                        val zcr = zeroCrossings.toDouble() / read
                        onChunk(
                            AudioChunk(
                                pcm16Le = pcmBytes,
                                rms = rms,
                                speechBandRms = speechBandRms,
                                speechBandRatio = speechBandRatio,
                                zcr = zcr,
                                peak = peak,
                                samplesRead = read
                            )
                        )
                    } else if (read < 0) {
                        Log.w(LOG_TAG, "AudioRecord.read error code=$read")
                        break
                    }
                }
            } catch (_: CancellationException) {
                // Normal shutdown
            } catch (e: Exception) {
                Log.e(LOG_TAG, "AudioCaptureEngine loop error: ${e.message}", e)
            }
        }
    }

    fun stop() {
        captureJob?.cancel()
        captureJob = null
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            try {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
            } catch (_: Exception) {
            }
            try {
                rec.release()
            } catch (_: Exception) {
            }
            Log.i(LOG_TAG, "AudioCaptureEngine stopped")
        }
    }
}

package ge.gtv.translator.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import ge.gtv.translator.core.LOG_TAG
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.sin

class PlaybackAndDuckingEngine(context: Context) {

    companion object {
        const val OUTPUT_SAMPLE_RATE_HZ = 24_000
        private const val CHUNK_FRAMES = 2_400 // 100 ms
        private const val TONE_FREQ_HZ = 440.0
        private const val TONE_AMPLITUDE = 4_000.0 // Gentle audible tone
        private const val UNDUCK_SILENCE_MS = 1_200L
    }

    data class StreamSnapshot(
        val musicVolume: Int,
        val musicMax: Int,
        val musicMuted: Boolean,
        val a11yVolume: Int,
        val a11yMax: Int,
        val a11yMuted: Boolean
    )

    data class ToneProbeResult(
        val focusResult: Int,
        val writtenFrames: Long,
        val drainElapsedMs: Long,
        val unduckAfterSilenceMs: Long,
        val streams: StreamSnapshot
    )

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // Focus request uses USAGE_ASSISTANCE_ACCESSIBILITY so YouTube TV ducks post-capture without pausing.
    private val focusAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    // Playback track uses USAGE_MEDIA so remote Volume +/- and Mute work normally on TCL Android 11.
    private val playbackAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
        .build()

    private val focusRequest: AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(focusAttributes)
            .setOnAudioFocusChangeListener { change ->
                Log.i(LOG_TAG, "AudioFocus change=$change")
            }
            .build()

    private var audioTrack: AudioTrack? = null
    private var focusHeld = false

    fun snapshotStreams(): StreamSnapshot {
        return StreamSnapshot(
            musicVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC),
            musicMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
            musicMuted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC),
            a11yVolume = audioManager.getStreamVolume(AudioManager.STREAM_ACCESSIBILITY),
            a11yMax = audioManager.getStreamMaxVolume(AudioManager.STREAM_ACCESSIBILITY),
            a11yMuted = audioManager.isStreamMute(AudioManager.STREAM_ACCESSIBILITY)
        )
    }

    suspend fun playTestToneAndVerifyPlayoutUnduck(durationMs: Long = 3_000L): ToneProbeResult {
        val streams = snapshotStreams()
        Log.i(
            LOG_TAG,
            "Streams before tone: MUSIC=${streams.musicVolume}/${streams.musicMax} (muted=${streams.musicMuted}) " +
                "A11Y=${streams.a11yVolume}/${streams.a11yMax} (muted=${streams.a11yMuted})"
        )

        val focusResult = audioManager.requestAudioFocus(focusRequest)
        focusHeld = (focusResult == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        Log.i(LOG_TAG, "requestAudioFocus(MAY_DUCK, USAGE_ASSISTANCE_ACCESSIBILITY) -> $focusResult (granted=$focusHeld)")

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(OUTPUT_SAMPLE_RATE_HZ)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val minBuf = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_FRAMES * 2)

        val track = AudioTrack.Builder()
            .setAudioAttributes(playbackAttributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf, CHUNK_FRAMES * 2 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack = track
        track.play()

        val totalFrames = (OUTPUT_SAMPLE_RATE_HZ.toLong() * durationMs) / 1000L
        val chunk = ShortArray(CHUNK_FRAMES)
        var writtenFrames = 0L
        var phase = 0.0
        val phaseStep = 2.0 * PI * TONE_FREQ_HZ / OUTPUT_SAMPLE_RATE_HZ

        val playStartMs = SystemClock.elapsedRealtime()
        try {
            while (writtenFrames < totalFrames) {
                val count = minOf(CHUNK_FRAMES.toLong(), totalFrames - writtenFrames).toInt()
                for (i in 0 until count) {
                    chunk[i] = (sin(phase) * TONE_AMPLITUDE).toInt().toShort()
                    phase += phaseStep
                    if (phase >= 2.0 * PI) phase -= 2.0 * PI
                }
                val wrote = track.write(chunk, 0, count)
                if (wrote < 0) {
                    Log.w(LOG_TAG, "AudioTrack.write error=$wrote")
                    break
                }
                writtenFrames += wrote
            }

            // Wait until playbackHeadPosition catches up with all written frames (playout-aware unduck).
            val drainDeadlineMs = SystemClock.elapsedRealtime() + durationMs + 3_000L
            while (SystemClock.elapsedRealtime() < drainDeadlineMs) {
                val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                if (played >= writtenFrames) {
                    break
                }
                delay(50L)
            }
            val drainElapsedMs = SystemClock.elapsedRealtime() - playStartMs
            val finalPlayed = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            Log.i(
                LOG_TAG,
                "Tone playout drained: writtenFrames=$writtenFrames playedFrames=$finalPlayed drainElapsedMs=$drainElapsedMs"
            )

            delay(UNDUCK_SILENCE_MS)
            releaseFocus()
            Log.i(LOG_TAG, "Unduck complete (playout-aware, after ${UNDUCK_SILENCE_MS}ms silence)")

            return ToneProbeResult(
                focusResult = focusResult,
                writtenFrames = writtenFrames,
                drainElapsedMs = drainElapsedMs,
                unduckAfterSilenceMs = UNDUCK_SILENCE_MS,
                streams = streams
            )
        } finally {
            stopAndReleaseTrack()
            releaseFocus()
        }
    }

    fun release() {
        stopAndReleaseTrack()
        releaseFocus()
    }

    private fun stopAndReleaseTrack() {
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            try {
                track.pause()
                track.flush()
                track.stop()
            } catch (_: Exception) {
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseFocus() {
        if (focusHeld) {
            try {
                audioManager.abandonAudioFocusRequest(focusRequest)
            } catch (_: Exception) {
            }
            focusHeld = false
        }
    }
}

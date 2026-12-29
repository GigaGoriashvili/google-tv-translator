package ge.gtv.translator.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import android.util.Log
import ge.gtv.translator.core.LOG_TAG
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class PlaybackAndDuckingEngine(context: Context) {

    companion object {
        const val OUTPUT_SAMPLE_RATE_HZ = 24_000
        private const val CHUNK_FRAMES = 2_400 // 100 ms
        private const val STREAM_BUFFER_MULTIPLIER = 6 // ~600 ms
        private const val STREAM_CHANNEL_CAPACITY = 256
        private const val TONE_FREQ_HZ = 440.0
        private const val TONE_AMPLITUDE = 4_000.0 // Gentle audible tone
        private const val TONE_UNDUCK_SILENCE_MS = 1_200L
        private const val STREAM_UNDUCK_SILENCE_MS = 1_500L
        private const val UNDUCK_POLL_MS = 100L
        private const val AUDIBLE_PEAK_THRESHOLD = 180

        fun hasAudiblePcm16(pcmBytes: ByteArray, peakThreshold: Int = AUDIBLE_PEAK_THRESHOLD): Boolean {
            var i = 0
            while (i + 1 < pcmBytes.size) {
                val lo = pcmBytes[i].toInt() and 0xFF
                val hi = pcmBytes[i + 1].toInt()
                val sample = (hi shl 8) or lo
                if (abs(sample) >= peakThreshold) {
                    return true
                }
                i += 2
            }
            return false
        }
    }

    private data class PcmPacket(
        val bytes: ByteArray,
        val audible: Boolean
    )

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

    private val trackLock = Any()
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var focusHeld = false
    @Volatile
    private var streamingActive = false
    private val streamingSessionId = AtomicInteger(0)

    private var pcmChannel: Channel<PcmPacket>? = null
    private var writerJob: Job? = null
    private var unduckJob: Job? = null
    private val pendingAudiblePackets = AtomicInteger(0)
    private var totalWrittenFrames = 0L
    private var lastAudibleEndFrame = 0L
    private var drainedSinceElapsedMs = 0L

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

            delay(TONE_UNDUCK_SILENCE_MS)
            releaseFocus()
            Log.i(LOG_TAG, "Unduck complete (playout-aware, after ${TONE_UNDUCK_SILENCE_MS}ms silence)")

            return ToneProbeResult(
                focusResult = focusResult,
                writtenFrames = writtenFrames,
                drainElapsedMs = drainElapsedMs,
                unduckAfterSilenceMs = TONE_UNDUCK_SILENCE_MS,
                streams = streams
            )
        } finally {
            stopAndReleaseTrack()
            releaseFocus()
        }
    }

    fun startStreamingSession(scope: CoroutineScope) {
        stopStreamingImmediately()

        val mySessionId = streamingSessionId.incrementAndGet()
        val channel = Channel<PcmPacket>(
            capacity = STREAM_CHANNEL_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        synchronized(trackLock) {
            streamingActive = true
            pcmChannel = channel
            pendingAudiblePackets.set(0)
        }

        writerJob = scope.launch(Dispatchers.IO) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val outputAgc = OutputAgcProcessor(sampleRateHz = OUTPUT_SAMPLE_RATE_HZ)
            var lastTrackRef: AudioTrack? = null
            var phraseChunkIndex = 0
            try {
                for (packet in channel) {
                    if (!isActive || streamingSessionId.get() != mySessionId) break
                    val track = ensureTrackAndFocusForPacket(packet, mySessionId)
                    if (track == null) {
                        if (packet.audible) {
                            decrementPendingAudible()
                        }
                        continue
                    }

                    if (track !== lastTrackRef) {
                        lastTrackRef = track
                        outputAgc.reset()
                        phraseChunkIndex = 0
                    }

                    val processed = outputAgc.processPcm16Le(packet.bytes)
                    if (packet.audible || processed.speechDetected) {
                        phraseChunkIndex++
                        if (phraseChunkIndex <= 10 || phraseChunkIndex % 50 == 0) {
                            Log.i(
                                LOG_TAG,
                                "OutputAGC[#$phraseChunkIndex]: rawRms=${"%.0f".format(processed.rawRms)} -> outRms=${"%.0f".format(processed.outRms)} " +
                                    "gain=${"%.2f".format(processed.appliedGain)}x rawPeak=${processed.rawPeak} outPeak=${processed.outPeak}"
                            )
                        }
                    }

                    val wroteBytes = try {
                        track.write(processed.pcm16Le, 0, processed.pcm16Le.size, AudioTrack.WRITE_BLOCKING)
                    } catch (e: Exception) {
                        Log.w(LOG_TAG, "Streaming AudioTrack.write failed: ${e.message}")
                        -1
                    }

                    synchronized(trackLock) {
                        if (streamingActive && streamingSessionId.get() == mySessionId &&
                            track === audioTrack && wroteBytes > 0
                        ) {
                            totalWrittenFrames += wroteBytes / 2
                            if (packet.audible) {
                                lastAudibleEndFrame = totalWrittenFrames
                                drainedSinceElapsedMs = 0L
                            }
                        }
                    }

                    if (packet.audible) {
                        decrementPendingAudible()
                    }
                }
            } catch (_: CancellationException) {
                // Normal shutdown
            } catch (e: Exception) {
                Log.e(LOG_TAG, "Streaming writer error: ${e.message}", e)
            }
        }

        unduckJob = scope.launch(Dispatchers.Default) {
            try {
                while (isActive && streamingSessionId.get() == mySessionId) {
                    delay(UNDUCK_POLL_MS)
                    checkPlayoutAndMaybeUnduck(mySessionId)
                }
            } catch (_: CancellationException) {
                // Normal shutdown
            }
        }
        Log.i(LOG_TAG, "PlaybackAndDuckingEngine streaming session ready (24kHz mono USAGE_MEDIA)")
    }

    fun enqueuePcm24k(pcmBytes: ByteArray) {
        if (!streamingActive) return
        if (pcmBytes.size < 2) return
        if (pcmBytes.size <= 4 && pcmBytes.all { it == 0.toByte() }) return

        val audible = hasAudiblePcm16(pcmBytes)
        // Smart Ducking gate: do not duck or start AudioTrack until real audible Georgian PCM arrives.
        if (!focusHeld && !audible) return

        val channel = synchronized(trackLock) {
            if (!streamingActive) return
            pcmChannel
        } ?: return
        if (audible) {
            pendingAudiblePackets.incrementAndGet()
        }
        val result = channel.trySend(PcmPacket(pcmBytes, audible))
        if (result.isFailure && audible) {
            decrementPendingAudible()
        }
    }

    fun isActivelyDuckedOrPlaying(): Boolean = synchronized(trackLock) {
        focusHeld || audioTrack != null || pendingAudiblePackets.get() > 0
    }

    fun stopStreamingImmediately() {
        streamingSessionId.incrementAndGet()
        val oldUnduck: Job?
        val oldWriter: Job?
        val oldChannel: Channel<PcmPacket>?
        synchronized(trackLock) {
            streamingActive = false
            oldUnduck = unduckJob
            oldWriter = writerJob
            oldChannel = pcmChannel
            unduckJob = null
            writerJob = null
            pcmChannel = null
            pendingAudiblePackets.set(0)
            totalWrittenFrames = 0L
            lastAudibleEndFrame = 0L
            drainedSinceElapsedMs = 0L
            stopAndReleaseTrackLocked()
            releaseFocusLocked()
        }
        oldUnduck?.cancel()
        oldWriter?.cancel()
        oldChannel?.close()
    }

    fun release() {
        stopStreamingImmediately()
    }

    private fun decrementPendingAudible() {
        val remaining = pendingAudiblePackets.decrementAndGet()
        if (remaining < 0) pendingAudiblePackets.set(0)
    }

    private fun ensureTrackAndFocusForPacket(packet: PcmPacket, sessionId: Int): AudioTrack? = synchronized(trackLock) {
        if (!streamingActive || streamingSessionId.get() != sessionId) return null
        if (!focusHeld) {
            if (!packet.audible) return null
            val res = audioManager.requestAudioFocus(focusRequest)
            focusHeld = (res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            Log.i(LOG_TAG, "SmartDucking: DUCKED (focusResult=$res, granted=$focusHeld)")
        }

        val existing = audioTrack
        if (existing != null && existing.state == AudioTrack.STATE_INITIALIZED) {
            return existing
        }

        stopAndReleaseTrackLocked()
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

        val bufBytes = maxOf(minBuf, CHUNK_FRAMES * 2 * STREAM_BUFFER_MULTIPLIER)
        val track = AudioTrack.Builder()
            .setAudioAttributes(playbackAttributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            Log.e(LOG_TAG, "Streaming AudioTrack failed to initialize (bufBytes=$bufBytes)")
            releaseFocusLocked()
            return null
        }

        totalWrittenFrames = 0L
        lastAudibleEndFrame = 0L
        drainedSinceElapsedMs = 0L
        track.play()
        audioTrack = track
        Log.i(LOG_TAG, "Streaming AudioTrack started (24kHz mono, bufBytes=$bufBytes)")
        track
    }

    private fun checkPlayoutAndMaybeUnduck(sessionId: Int) = synchronized(trackLock) {
        if (!streamingActive || streamingSessionId.get() != sessionId) return
        if (!focusHeld) return
        val track = audioTrack ?: return
        val played = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        if (pendingAudiblePackets.get() == 0 && played >= lastAudibleEndFrame) {
            val now = SystemClock.elapsedRealtime()
            if (drainedSinceElapsedMs == 0L) {
                drainedSinceElapsedMs = now
            } else if (now - drainedSinceElapsedMs >= STREAM_UNDUCK_SILENCE_MS) {
                val target = lastAudibleEndFrame
                stopAndReleaseTrackLocked()
                releaseFocusLocked()
                totalWrittenFrames = 0L
                lastAudibleEndFrame = 0L
                drainedSinceElapsedMs = 0L
                Log.i(
                    LOG_TAG,
                    "SmartDucking: UNDUCKED (playout drained played=$played target=$target + ${STREAM_UNDUCK_SILENCE_MS}ms)"
                )
            }
        } else {
            drainedSinceElapsedMs = 0L
        }
    }

    private fun stopAndReleaseTrack() = synchronized(trackLock) {
        stopAndReleaseTrackLocked()
    }

    private fun releaseFocus() = synchronized(trackLock) {
        releaseFocusLocked()
    }

    private fun stopAndReleaseTrackLocked() {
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

    private fun releaseFocusLocked() {
        if (focusHeld) {
            try {
                audioManager.abandonAudioFocusRequest(focusRequest)
            } catch (_: Exception) {
            }
            focusHeld = false
        }
    }
}

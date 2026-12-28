package ge.gtv.translator.live

import android.media.projection.MediaProjection
import android.os.SystemClock
import android.util.Log
import ge.gtv.translator.BuildConfig
import ge.gtv.translator.audio.PlaybackAndDuckingEngine
import ge.gtv.translator.capture.AdVisualDetector
import ge.gtv.translator.capture.AudioCaptureEngine
import ge.gtv.translator.capture.ScreenProbeEngine
import ge.gtv.translator.core.LOG_TAG
import ge.gtv.translator.core.TranslatorBus
import ge.gtv.translator.core.TranslatorState
import kotlinx.coroutines.CoroutineScope

class LiveTranslationController(
    private val audioCaptureEngine: AudioCaptureEngine,
    private val playbackEngine: PlaybackAndDuckingEngine,
    private val screenProbeEngine: ScreenProbeEngine,
    private val scope: CoroutineScope,
    private val onStateChanged: (TranslatorState) -> Unit,
    private val onApiKeyMissing: () -> Unit,
    private val onConnectionError: () -> Unit,
    private val onRequestServiceStop: (showDisabledOverlay: Boolean) -> Unit
) {

    companion object {
        private const val YOUTUBE_TV_PACKAGE = "com.google.android.youtube.tv"
        private const val AD_CHECK_AUDIO_WINDOW_MS = 1_500L
        private const val PRE_ROLL_CHUNKS = 20 // 2.0 s of 100 ms chunks
        private const val TRANSLATING_SILENCE_RMS = 80.0
        private const val TRANSLATING_SILENCE_TIMEOUT_MS = 45_000L
        private const val ARMED_INACTIVITY_TIMEOUT_MS = 90L * 60_000L
        private const val RECONNECT_COOLDOWN_MS = 5_000L
        private const val MAX_CONSECUTIVE_CONNECT_FAILURES = 3
        private const val ARMED_ACTIVE_LOG_CHUNKS = 10 // ~1 s when audio is non-silent
        private const val ARMED_SILENT_LOG_CHUNKS = 100 // ~10 s when silent
    }

    private val stateLock = Any()
    private val geminiClient = GeminiLiveTranslateClient()
    private val vad = SpeechVadDetector()
    private val adDetector = AdVisualDetector()
    private val preRollBuffer = ArrayDeque<ByteArray>()

    @Volatile
    private var state: TranslatorState = TranslatorState.OFF
    private var activeProjection: MediaProjection? = null
    private var armedLastActivityMs: Long = 0L
    private var lastTranslatingAudioMs: Long = 0L
    private var translatingSilenceMs: Long = 0L
    private var adPausedChunkCount: Int = 0
    private var reconnectCooldownUntilMs: Long = 0L
    private var consecutiveFailures: Int = 0
    private var sessionStartElapsedMs: Long = 0L
    private var receivedSetupComplete: Boolean = false
    private var firstAudioLogged: Boolean = false
    private var outputAudioChunksCount: Int = 0

    // Rolling summary stats for ARMED logging.
    private var windowChunks = 0
    private var windowRmsSum = 0.0
    private var windowSpeechRmsSum = 0.0
    private var windowZcrSum = 0.0
    private var windowPeak = 0

    fun startArmed(projection: MediaProjection) {
        if (BuildConfig.GEMINI_API_KEY.isBlank()) {
            Log.e(LOG_TAG, "GEMINI_API_KEY is missing from BuildConfig")
            onApiKeyMissing()
            onRequestServiceStop(false)
            return
        }

        val now = SystemClock.elapsedRealtime()
        synchronized(stateLock) {
            activeProjection = projection
            vad.reset()
            adDetector.reset()
            preRollBuffer.clear()
            armedLastActivityMs = now
            lastTranslatingAudioMs = 0L
            translatingSilenceMs = 0L
            adPausedChunkCount = 0
            reconnectCooldownUntilMs = 0L
            consecutiveFailures = 0
            receivedSetupComplete = false
            firstAudioLogged = false
            outputAudioChunksCount = 0
            resetWindowStatsLocked()
            state = TranslatorState.ARMED
        }

        // VirtualDisplay is only active during TRANSLATING and AD_PAUSED.
        screenProbeEngine.stop()
        onStateChanged(TranslatorState.ARMED)
        audioCaptureEngine.start(projection, scope) { chunk ->
            handleCapturedChunk(chunk)
        }
        Log.i(LOG_TAG, "State -> ARMED (VAD trigger=1800ms, silenceTimeout=45000ms)")
    }

    fun stopImmediately() {
        val prev: TranslatorState
        synchronized(stateLock) {
            prev = state
            state = TranslatorState.OFF
            activeProjection = null
            vad.reset()
            adDetector.reset()
            preRollBuffer.clear()
            lastTranslatingAudioMs = 0L
            translatingSilenceMs = 0L
            adPausedChunkCount = 0
            receivedSetupComplete = false
            firstAudioLogged = false
            resetWindowStatsLocked()
        }
        screenProbeEngine.stop()
        geminiClient.closeImmediately("user_stop")
        playbackEngine.stopStreamingImmediately()
        audioCaptureEngine.stop()
        if (prev != TranslatorState.OFF) {
            Log.i(LOG_TAG, "LiveTranslationController stopped ($prev -> OFF)")
        }
    }

    fun destroy() {
        stopImmediately()
        geminiClient.shutdown()
    }

    private fun handleCapturedChunk(chunk: AudioCaptureEngine.AudioChunk) {
        var shouldStopForInactivity = false
        var stateChangedTo: TranslatorState? = null
        var connectPreRoll: List<ByteArray>? = null
        var connectProjection: MediaProjection? = null
        var shouldGracefulExit = false
        var shouldCheckForegroundExitAd = false

        synchronized(stateLock) {
            val now = SystemClock.elapsedRealtime()
            when (state) {
                TranslatorState.ARMED -> {
                    while (preRollBuffer.size >= PRE_ROLL_CHUNKS) {
                        preRollBuffer.removeFirst()
                    }
                    preRollBuffer.addLast(chunk.pcm16Le)

                    if (chunk.rms > 10.0) {
                        armedLastActivityMs = now
                    } else if (now - armedLastActivityMs >= ARMED_INACTIVITY_TIMEOUT_MS) {
                        shouldStopForInactivity = true
                        state = TranslatorState.OFF
                        return@synchronized
                    }

                    windowChunks++
                    windowRmsSum += chunk.rms
                    windowSpeechRmsSum += chunk.speechBandRms
                    windowZcrSum += chunk.zcr
                    if (chunk.peak > windowPeak) windowPeak = chunk.peak

                    val cooldownActive = now < reconnectCooldownUntilMs
                    val decision = if (cooldownActive) {
                        SpeechVadDetector.VadDecision(
                            isSpeechFrame = false,
                            triggered = false,
                            speechAccumMs = 0L
                        )
                    } else {
                        vad.processChunk(
                            rms = chunk.rms,
                            speechBandRms = chunk.speechBandRms,
                            speechBandRatio = chunk.speechBandRatio,
                            zcr = chunk.zcr
                        )
                    }

                    val logTarget = if (windowPeak > 0) ARMED_ACTIVE_LOG_CHUNKS else ARMED_SILENT_LOG_CHUNKS
                    if (windowChunks >= logTarget) {
                        val avgRms = windowRmsSum / windowChunks
                        val avgSpeechRms = windowSpeechRmsSum / windowChunks
                        val avgZcr = windowZcrSum / windowChunks
                        Log.i(
                            LOG_TAG,
                            "ARMED audio: avgRms=${"%.1f".format(avgRms)} speechRms=${"%.1f".format(avgSpeechRms)} " +
                                "zcr=${"%.3f".format(avgZcr)} peak=$windowPeak vadStreakMs=${decision.speechAccumMs}" +
                                if (cooldownActive) " (cooldown)" else ""
                        )
                        resetWindowStatsLocked()
                    }

                    if (decision.triggered) {
                        connectPreRoll = preRollBuffer.toList()
                        connectProjection = activeProjection
                        preRollBuffer.clear()
                        vad.reset()
                        adDetector.reset()
                        lastTranslatingAudioMs = now
                        translatingSilenceMs = 0L
                        sessionStartElapsedMs = now
                        receivedSetupComplete = false
                        firstAudioLogged = false
                        outputAudioChunksCount = 0
                        resetWindowStatsLocked()
                        state = TranslatorState.TRANSLATING
                        stateChangedTo = TranslatorState.TRANSLATING
                    }
                }

                TranslatorState.TRANSLATING -> {
                    geminiClient.sendAudioChunk(chunk.pcm16Le)
                    val hasInputAudio = chunk.rms >= TRANSLATING_SILENCE_RMS
                    if (hasInputAudio) {
                        lastTranslatingAudioMs = now
                    }
                    val hasOutputAudio = playbackEngine.isActivelyDuckedOrPlaying()
                    if (hasInputAudio || hasOutputAudio) {
                        translatingSilenceMs = 0L
                    } else {
                        translatingSilenceMs += 100L
                        if (translatingSilenceMs >= TRANSLATING_SILENCE_TIMEOUT_MS) {
                            shouldGracefulExit = true
                            vad.reset()
                            adDetector.reset()
                            preRollBuffer.clear()
                            armedLastActivityMs = now
                            state = TranslatorState.ARMED
                            stateChangedTo = TranslatorState.ARMED
                        }
                    }
                }

                TranslatorState.AD_PAUSED -> {
                    adPausedChunkCount++
                    if (adPausedChunkCount >= 10) {
                        adPausedChunkCount = 0
                        shouldCheckForegroundExitAd = true
                    }
                }

                TranslatorState.OFF -> Unit
            }
        }

        if (shouldCheckForegroundExitAd) {
            if (TranslatorBus.resolveForegroundPackage() != YOUTUBE_TV_PACKAGE) {
                exitAdPausedToArmed("left_youtube_tv")
            }
            return
        }

        if (shouldStopForInactivity) {
            Log.i(LOG_TAG, "ARMED inactivity timeout (90 min) -> stopping to OFF")
            onRequestServiceStop(true)
            return
        }

        if (shouldGracefulExit) {
            Log.i(LOG_TAG, "TRANSLATING silence timeout (45s) -> returning to ARMED")
            screenProbeEngine.stop()
            geminiClient.closeGracefully("silence_timeout_45s")
            playbackEngine.stopStreamingImmediately()
            stateChangedTo?.let(onStateChanged)
            return
        }

        val preRoll = connectPreRoll
        if (preRoll != null) {
            Log.i(LOG_TAG, "State ARMED -> TRANSLATING (opening Gemini Live Translate session, preRoll=${preRoll.size})")
            stateChangedTo?.let(onStateChanged)
            connectProjection?.let { proj ->
                screenProbeEngine.start(
                    projection = proj,
                    scope = scope,
                    shouldAnalyze = { shouldAnalyzeAdFrame() },
                    verboseLog = false,
                    onMetrics = { metrics -> handleScreenFrame(metrics) }
                )
            }
            playbackEngine.startStreamingSession(scope)
            geminiClient.connect(BuildConfig.GEMINI_API_KEY, preRoll, createWsListener())
        }
    }

    private fun shouldAnalyzeAdFrame(): Boolean {
        val fgPkg = TranslatorBus.resolveForegroundPackage()
        if (fgPkg != YOUTUBE_TV_PACKAGE) {
            if (state == TranslatorState.AD_PAUSED) {
                exitAdPausedToArmed("left_youtube_tv")
            }
            return false
        }
        return synchronized(stateLock) {
            when (state) {
                // In AD_PAUSED, always inspect UI layer continuously (even during silent ad tails).
                TranslatorState.AD_PAUSED -> true
                TranslatorState.TRANSLATING -> (SystemClock.elapsedRealtime() - lastTranslatingAudioMs) <= AD_CHECK_AUDIO_WINDOW_MS
                else -> false
            }
        }
    }

    private fun handleScreenFrame(metrics: ScreenProbeEngine.FrameMetrics) {
        val fgPkg = TranslatorBus.resolveForegroundPackage()
        if (fgPkg != YOUTUBE_TV_PACKAGE) {
            if (state == TranslatorState.AD_PAUSED) {
                exitAdPausedToArmed("left_youtube_tv")
            } else {
                synchronized(stateLock) {
                    adDetector.reset()
                }
            }
            return
        }

        var enterAdPaused = false
        var exitAdPaused = false
        synchronized(stateLock) {
            if (state != TranslatorState.TRANSLATING && state != TranslatorState.AD_PAUSED) {
                return
            }
            val decision = adDetector.processMetrics(metrics)
            if (state == TranslatorState.TRANSLATING && decision.isAdActive) {
                state = TranslatorState.AD_PAUSED
                adPausedChunkCount = 0
                enterAdPaused = true
            } else if (state == TranslatorState.AD_PAUSED && !decision.isAdActive) {
                state = TranslatorState.ARMED
                vad.reset()
                adDetector.reset()
                preRollBuffer.clear()
                armedLastActivityMs = SystemClock.elapsedRealtime()
                exitAdPaused = true
            }
        }

        if (enterAdPaused) {
            Log.i(
                LOG_TAG,
                "State TRANSLATING -> AD_PAUSED (YouTube ad detected: " +
                    "top=${"%.1f".format(metrics.topBlackPct)}% " +
                    "prog=${"%.1f".format(metrics.progressBlackPct)}% " +
                    "botEdge=${"%.1f".format(metrics.bottomEdgeBlackPct)}% " +
                    "botCtr=${"%.1f".format(metrics.bottomCenterBlackPct)}% " +
                    "botL=${metrics.bottomLeftBrightCount}/y${metrics.bottomLeftYellowCount} " +
                    "botR=${metrics.bottomRightBrightCount}/y${metrics.bottomRightYellowCount})"
            )
            geminiClient.closeImmediately("youtube_ad_detected")
            playbackEngine.stopStreamingImmediately()
            onStateChanged(TranslatorState.AD_PAUSED)
        } else if (exitAdPaused) {
            Log.i(LOG_TAG, "State AD_PAUSED -> ARMED (YouTube ad finished)")
            screenProbeEngine.stop()
            onStateChanged(TranslatorState.ARMED)
        }
    }

    private fun exitAdPausedToArmed(reason: String) {
        val transitioned = synchronized(stateLock) {
            if (state != TranslatorState.AD_PAUSED) {
                false
            } else {
                state = TranslatorState.ARMED
                vad.reset()
                adDetector.reset()
                preRollBuffer.clear()
                armedLastActivityMs = SystemClock.elapsedRealtime()
                true
            }
        }
        if (transitioned) {
            Log.i(LOG_TAG, "State AD_PAUSED -> ARMED ($reason)")
            screenProbeEngine.stop()
            onStateChanged(TranslatorState.ARMED)
        }
    }

    private fun createWsListener(): GeminiLiveTranslateClient.Listener {
        return object : GeminiLiveTranslateClient.Listener {
            override fun onSetupComplete() {
                val setupMs: Long
                synchronized(stateLock) {
                    if (state != TranslatorState.TRANSLATING) return
                    receivedSetupComplete = true
                    consecutiveFailures = 0
                    setupMs = SystemClock.elapsedRealtime() - sessionStartElapsedMs
                }
                Log.i(LOG_TAG, "Gemini session ready in ${setupMs}ms")
            }

            override fun onAudioChunk(pcm24kLe: ByteArray) {
                val logTtfa: Long?
                val chunkIndex: Int
                synchronized(stateLock) {
                    if (state != TranslatorState.TRANSLATING) return
                    outputAudioChunksCount++
                    chunkIndex = outputAudioChunksCount
                    val audible = PlaybackAndDuckingEngine.hasAudiblePcm16(pcm24kLe)
                    if (!firstAudioLogged && audible) {
                        firstAudioLogged = true
                        logTtfa = SystemClock.elapsedRealtime() - sessionStartElapsedMs
                    } else {
                        logTtfa = null
                    }
                }
                if (logTtfa != null) {
                    Log.i(LOG_TAG, "First audible Georgian audio chunk received (TTFA=${logTtfa}ms, bytes=${pcm24kLe.size})")
                } else if (chunkIndex % 25 == 0) {
                    Log.i(LOG_TAG, "Received Georgian audio chunk #$chunkIndex (bytes=${pcm24kLe.size})")
                }
                playbackEngine.enqueuePcm24k(pcm24kLe)
            }

            override fun onOutputTranscript(text: String) {
                Log.i(LOG_TAG, "Translated(ka): $text")
            }

            override fun onGoAway(timeLeft: String?) {
                Log.w(LOG_TAG, "Gemini GoAway received (timeLeft=$timeLeft)")
            }

            override fun onDisconnected(
                code: Int,
                reason: String,
                isError: Boolean,
                isAuthOrConfigError: Boolean
            ) {
                var backToArmed = false
                val fatalError: Boolean
                val failures: Int

                synchronized(stateLock) {
                    if (state != TranslatorState.TRANSLATING) return
                    if (!receivedSetupComplete || isError) {
                        consecutiveFailures++
                    }
                    failures = consecutiveFailures
                    fatalError = isAuthOrConfigError || consecutiveFailures >= MAX_CONSECUTIVE_CONNECT_FAILURES
                    if (fatalError) {
                        state = TranslatorState.OFF
                    } else {
                        state = TranslatorState.ARMED
                        reconnectCooldownUntilMs = SystemClock.elapsedRealtime() + RECONNECT_COOLDOWN_MS
                        armedLastActivityMs = SystemClock.elapsedRealtime()
                        vad.reset()
                        adDetector.reset()
                        preRollBuffer.clear()
                        backToArmed = true
                    }
                }

                playbackEngine.stopStreamingImmediately()
                if (fatalError || backToArmed) {
                    screenProbeEngine.stop()
                }

                if (fatalError) {
                    Log.e(
                        LOG_TAG,
                        "Gemini fatal disconnect (code=$code, authOrConfig=$isAuthOrConfigError, failures=$failures): $reason"
                    )
                    onConnectionError()
                    onRequestServiceStop(false)
                } else if (backToArmed) {
                    Log.w(
                        LOG_TAG,
                        "Gemini disconnected (code=$code, failures=$failures): $reason -> ARMED cooldown ${RECONNECT_COOLDOWN_MS}ms"
                    )
                    onStateChanged(TranslatorState.ARMED)
                }
            }
        }
    }

    private fun resetWindowStatsLocked() {
        windowChunks = 0
        windowRmsSum = 0.0
        windowSpeechRmsSum = 0.0
        windowZcrSum = 0.0
        windowPeak = 0
    }
}

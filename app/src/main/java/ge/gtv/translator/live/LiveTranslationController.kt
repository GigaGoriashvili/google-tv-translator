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
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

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
        private const val ARMED_ACTIVITY_RMS = 140.0
        const val ARMED_INACTIVITY_TIMEOUT_MS = 5L * 60_000L
        private const val ARMED_ACTIVE_LOG_CHUNKS = 10 // ~1 s when audio is non-silent
        private const val ARMED_SILENT_LOG_CHUNKS = 100 // ~10 s when silent
    }

    private val stateLock = Any()
    private val geminiClient = GeminiLiveTranslateClient(scope)
    private val reconnectPolicy = ReconnectBackoffPolicy()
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
    private var isReconnecting: Boolean = false
    private var reconnectJob: Job? = null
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
        val oldReconnect: Job?
        synchronized(stateLock) {
            activeProjection = projection
            vad.reset()
            adDetector.reset()
            preRollBuffer.clear()
            armedLastActivityMs = now
            lastTranslatingAudioMs = 0L
            translatingSilenceMs = 0L
            adPausedChunkCount = 0
            isReconnecting = false
            oldReconnect = reconnectJob
            reconnectJob = null
            reconnectPolicy.reset()
            receivedSetupComplete = false
            firstAudioLogged = false
            outputAudioChunksCount = 0
            resetWindowStatsLocked()
            state = TranslatorState.ARMED
        }
        oldReconnect?.cancel()

        // VirtualDisplay is only active during TRANSLATING and AD_PAUSED.
        screenProbeEngine.stop()
        onStateChanged(TranslatorState.ARMED)
        audioCaptureEngine.start(projection, scope) { chunk ->
            handleCapturedChunk(chunk)
        }
        Log.i(LOG_TAG, "State -> ARMED (VAD trigger=1800ms, silenceTimeout=45000ms, armedIdleOff=300000ms)")
    }

    fun triggerSimulatedGoAway(): Boolean {
        val allowed = synchronized(stateLock) {
            state == TranslatorState.TRANSLATING && !isReconnecting
        }
        return if (allowed) geminiClient.simulateGoAwayForTest() else false
    }

    fun stopImmediately() {
        val prev: TranslatorState
        val oldReconnect: Job?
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
            isReconnecting = false
            oldReconnect = reconnectJob
            reconnectJob = null
            reconnectPolicy.reset()
            receivedSetupComplete = false
            firstAudioLogged = false
            resetWindowStatsLocked()
        }
        oldReconnect?.cancel()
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

                    val decision = vad.processChunk(
                        rms = chunk.rms,
                        speechBandRms = chunk.speechBandRms,
                        speechBandRatio = chunk.speechBandRatio,
                        zcr = chunk.zcr
                    )

                    if (decision.isSpeechFrame || chunk.rms >= ARMED_ACTIVITY_RMS) {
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

                    val logTarget = if (windowPeak > 0) ARMED_ACTIVE_LOG_CHUNKS else ARMED_SILENT_LOG_CHUNKS
                    if (windowChunks >= logTarget) {
                        val avgRms = windowRmsSum / windowChunks
                        val avgSpeechRms = windowSpeechRmsSum / windowChunks
                        val avgZcr = windowZcrSum / windowChunks
                        Log.i(
                            LOG_TAG,
                            "ARMED audio: avgRms=${"%.1f".format(avgRms)} speechRms=${"%.1f".format(avgSpeechRms)} " +
                                "zcr=${"%.3f".format(avgZcr)} peak=$windowPeak vadStreakMs=${decision.speechAccumMs}"
                        )
                        resetWindowStatsLocked()
                    }

                    if (decision.triggered) {
                        connectPreRoll = preRollBuffer.toList()
                        connectProjection = activeProjection
                        preRollBuffer.clear()
                        vad.reset()
                        adDetector.reset()
                        reconnectPolicy.reset()
                        isReconnecting = false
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
                    if (isReconnecting) {
                        while (preRollBuffer.size >= PRE_ROLL_CHUNKS) {
                            preRollBuffer.removeFirst()
                        }
                        preRollBuffer.addLast(chunk.pcm16Le)
                    } else {
                        geminiClient.sendAudioChunk(chunk.pcm16Le)
                    }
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
                            isReconnecting = false
                            reconnectJob?.cancel()
                            reconnectJob = null
                            reconnectPolicy.reset()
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
            Log.i(LOG_TAG, "ARMED inactivity timeout (5 min) -> stopping to OFF")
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
                isReconnecting = false
                reconnectJob?.cancel()
                reconnectJob = null
                reconnectPolicy.reset()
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
                    reconnectPolicy.reset()
                    isReconnecting = false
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
                playbackEngine.stopStreamingImmediately()

                val scheduledDelayMs: Long?
                val attemptNumber: Int
                val maxAttempts: Int
                val fatalError: Boolean
                val oldReconnect: Job?

                synchronized(stateLock) {
                    if (state != TranslatorState.TRANSLATING) return
                    maxAttempts = reconnectPolicy.maxAttempts
                    if (isAuthOrConfigError) {
                        fatalError = true
                        scheduledDelayMs = null
                        attemptNumber = reconnectPolicy.attemptsUsed
                        state = TranslatorState.OFF
                        isReconnecting = false
                        oldReconnect = reconnectJob
                        reconnectJob = null
                        reconnectPolicy.reset()
                    } else {
                        val nextDelay = reconnectPolicy.nextDelayMsOrNull()
                        attemptNumber = reconnectPolicy.attemptsUsed
                        if (nextDelay != null) {
                            fatalError = false
                            scheduledDelayMs = nextDelay
                            isReconnecting = true
                            oldReconnect = reconnectJob
                        } else {
                            fatalError = true
                            scheduledDelayMs = null
                            state = TranslatorState.OFF
                            isReconnecting = false
                            oldReconnect = reconnectJob
                            reconnectJob = null
                            reconnectPolicy.reset()
                        }
                    }
                }
                oldReconnect?.cancel()

                if (fatalError) {
                    screenProbeEngine.stop()
                    if (isAuthOrConfigError) {
                        Log.e(LOG_TAG, "Gemini fatal auth/config disconnect (code=$code): $reason")
                    } else {
                        Log.e(LOG_TAG, "Gemini reconnect exhausted after $maxAttempts attempts (code=$code): $reason")
                    }
                    onConnectionError()
                    onRequestServiceStop(false)
                } else if (scheduledDelayMs != null) {
                    Log.w(
                        LOG_TAG,
                        "Gemini transient disconnect (code=$code): $reason -> reconnect #$attemptNumber/$maxAttempts in ${scheduledDelayMs}ms"
                    )
                    val job = scope.launch {
                        delay(scheduledDelayMs)
                        executeScheduledReconnect()
                    }
                    synchronized(stateLock) {
                        reconnectJob = job
                    }
                }
            }
        }
    }

    private fun executeScheduledReconnect() {
        val preRoll: List<ByteArray>
        val attemptNumber: Int
        synchronized(stateLock) {
            if (state != TranslatorState.TRANSLATING || !isReconnecting) return
            isReconnecting = false
            reconnectJob = null
            receivedSetupComplete = false
            firstAudioLogged = false
            sessionStartElapsedMs = SystemClock.elapsedRealtime()
            attemptNumber = reconnectPolicy.attemptsUsed
            preRoll = preRollBuffer.toList()
            preRollBuffer.clear()
        }
        Log.i(LOG_TAG, "Executing scheduled Gemini reconnect #$attemptNumber (preRoll=${preRoll.size})")
        playbackEngine.startStreamingSession(scope)
        geminiClient.connect(BuildConfig.GEMINI_API_KEY, preRoll, createWsListener())
    }

    private fun resetWindowStatsLocked() {
        windowChunks = 0
        windowRmsSum = 0.0
        windowSpeechRmsSum = 0.0
        windowZcrSum = 0.0
        windowPeak = 0
    }
}

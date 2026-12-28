package ge.gtv.translator.live

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import ge.gtv.translator.core.LOG_TAG
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class GeminiLiveTranslateClient(
    private val scope: CoroutineScope
) {

    companion object {
        private const val ENDPOINT_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val MODEL_NAME = "models/gemini-4-live-translate"
        private const val TARGET_LANGUAGE_CODE = "ka"
        private const val SYSTEM_INSTRUCTION =
            "Translate into natural, idiomatic, grammatically correct Georgian. " +
                "Speak with a clear, native Georgian accent and pronunciation—do not carry over the source speaker's foreign accent or phonetics. " +
                "Use pure Georgian wording and standard Georgian pronunciation without mixing foreign/Cyrillic/Latin fragments."
        private const val INPUT_MIME_TYPE = "audio/pcm;rate=16000"
        private const val MAX_PRE_SETUP_CHUNKS = 30 // ~3.0s at 100ms chunks
        private const val MAX_WS_QUEUE_BYTES = 512L * 1024L
        private const val DROP_LOG_INTERVAL_MS = 2_000L
        private const val WS_CLOSE_NORMAL = 1000

        private const val HANDOFF_DRAIN_SILENCE_MS = 1_200L
        private const val HANDOFF_DRAIN_MIN_WAIT_MS = 800L
        private const val HANDOFF_DRAIN_MAX_MS = 4_500L
        private const val HANDOFF_DRAIN_POLL_MS = 200L
    }

    interface Listener {
        fun onSetupComplete()
        fun onAudioChunk(pcm24kLe: ByteArray)
        fun onOutputTranscript(text: String)
        fun onGoAway(timeLeft: String?)
        fun onDisconnected(
            code: Int,
            reason: String,
            isError: Boolean,
            isAuthOrConfigError: Boolean
        )
    }

    private class SessionSlot(
        val id: Int,
        var webSocket: WebSocket? = null,
        var setupComplete: Boolean = false,
        var lastAudioRxMs: Long = 0L
    )

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val lock = Any()
    private val slotSeq = AtomicInteger(0)
    private var primarySlot: SessionSlot? = null
    private var handoffNextSlot: SessionSlot? = null
    private var drainingSlot: SessionSlot? = null
    private var activeListener: Listener? = null
    private var lastApiKey: String? = null
    private val preSetupQueue = ArrayDeque<ByteArray>()
    private val handoffGate = HandoffAudioGate()
    private var handoffSwitchElapsedMs: Long = 0L
    private var drainWatcherJob: Job? = null
    private val lastDropLogMs = AtomicLong(0L)

    fun connect(
        apiKey: String,
        preRollChunks: List<ByteArray>,
        listener: Listener
    ) {
        closeImmediately("reconnect")

        val slot = SessionSlot(id = slotSeq.incrementAndGet())
        synchronized(lock) {
            primarySlot = slot
            activeListener = listener
            lastApiKey = apiKey
            preSetupQueue.clear()
            handoffGate.reset()
            for (chunk in preRollChunks) {
                enqueuePreSetupLocked(chunk)
            }
        }

        val request = buildRequest(apiKey)
        Log.i(
            LOG_TAG,
            "Gemini WS connecting (slot=${slot.id}, model=$MODEL_NAME, target=$TARGET_LANGUAGE_CODE, preRoll=${preRollChunks.size})"
        )
        val ws = okHttpClient.newWebSocket(request, createWsListener(slot))
        synchronized(lock) {
            slot.webSocket = ws
        }
    }

    fun sendAudioChunk(pcm16Le: ByteArray) {
        if (pcm16Le.isEmpty()) return
        val ws: WebSocket
        synchronized(lock) {
            val current = primarySlot ?: return
            if (!current.setupComplete) {
                enqueuePreSetupLocked(pcm16Le)
                return
            }
            ws = current.webSocket ?: return
        }
        sendAudioChunkFrame(ws, pcm16Le)
    }

    fun sendAudioStreamEnd() {
        val ws = synchronized(lock) {
            val current = primarySlot
            if (current == null || !current.setupComplete) null else current.webSocket
        } ?: return
        val payload = JSONObject()
            .put("realtimeInput", JSONObject().put("audioStreamEnd", true))
            .toString()
        ws.send(payload)
        Log.i(LOG_TAG, "Gemini WS sent audioStreamEnd=true")
    }

    fun simulateGoAwayForTest(): Boolean {
        val callback: Listener?
        val started: Boolean
        synchronized(lock) {
            val primary = primarySlot
            if (primary == null || !primary.setupComplete) {
                return false
            }
            callback = activeListener
            started = startGoAwayHandoffLocked("simulated_goaway")
        }
        if (started) {
            callback?.onGoAway("50s-simulated")
        }
        return started
    }

    fun closeGracefully(reason: String) {
        val oldPrimary: SessionSlot?
        val oldNext: SessionSlot?
        val oldDraining: SessionSlot?
        val oldWatcher: Job?
        synchronized(lock) {
            oldPrimary = primarySlot
            oldNext = handoffNextSlot
            oldDraining = drainingSlot
            oldWatcher = drainWatcherJob
            primarySlot = null
            handoffNextSlot = null
            drainingSlot = null
            drainWatcherJob = null
            activeListener = null
            lastApiKey = null
            preSetupQueue.clear()
            handoffGate.reset()
        }
        oldWatcher?.cancel()
        if (oldPrimary?.setupComplete == true) {
            try {
                val payload = JSONObject()
                    .put("realtimeInput", JSONObject().put("audioStreamEnd", true))
                    .toString()
                oldPrimary.webSocket?.send(payload)
            } catch (_: Exception) {
            }
        }
        closeSlotWebSocket(oldPrimary, reason, cancel = false)
        closeSlotWebSocket(oldNext, reason, cancel = true)
        closeSlotWebSocket(oldDraining, reason, cancel = true)
        if (oldPrimary != null || oldNext != null || oldDraining != null) {
            Log.i(LOG_TAG, "Gemini WS closing gracefully ($reason)")
        }
    }

    fun closeImmediately(reason: String) {
        val oldPrimary: SessionSlot?
        val oldNext: SessionSlot?
        val oldDraining: SessionSlot?
        val oldWatcher: Job?
        synchronized(lock) {
            oldPrimary = primarySlot
            oldNext = handoffNextSlot
            oldDraining = drainingSlot
            oldWatcher = drainWatcherJob
            primarySlot = null
            handoffNextSlot = null
            drainingSlot = null
            drainWatcherJob = null
            activeListener = null
            lastApiKey = null
            preSetupQueue.clear()
            handoffGate.reset()
        }
        oldWatcher?.cancel()
        closeSlotWebSocket(oldPrimary, reason, cancel = true)
        closeSlotWebSocket(oldNext, reason, cancel = true)
        closeSlotWebSocket(oldDraining, reason, cancel = true)
        if (oldPrimary != null || oldNext != null || oldDraining != null) {
            Log.i(LOG_TAG, "Gemini WS closed immediately ($reason)")
        }
    }

    fun shutdown() {
        closeImmediately("shutdown")
        okHttpClient.dispatcher.executorService.shutdown()
        okHttpClient.connectionPool.evictAll()
    }

    private fun buildRequest(apiKey: String): Request {
        return Request.Builder()
            .url(ENDPOINT_URL)
            .header("x-goog-api-key", apiKey)
            .build()
    }

    private fun createWsListener(slot: SessionSlot): WebSocketListener {
        return object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isTrackedSlot(slot)) return
                Log.i(LOG_TAG, "Gemini WS open (slot=${slot.id}, http=${response.code}); sending setup")
                sendSetup(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isTrackedSlot(slot)) return
                handleServerMessage(slot, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!isTrackedSlot(slot)) return
                handleServerMessage(slot, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!isTrackedSlot(slot)) return
                Log.i(LOG_TAG, "Gemini WS closing (slot=${slot.id}, code=$code, reason=$reason)")
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleSocketTerminated(slot, code, reason, isError = code != WS_CLOSE_NORMAL, isAuthOrConfig = isConfigCloseCode(code))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val httpCode = response?.code ?: -1
                val msg = t.message ?: t.javaClass.simpleName
                val isAuthOrConfig = httpCode == 400 || httpCode == 401 || httpCode == 403 || httpCode == 404
                Log.e(LOG_TAG, "Gemini WS failure (slot=${slot.id}, http=$httpCode, authOrConfig=$isAuthOrConfig): $msg")
                handleSocketTerminated(slot, httpCode, msg, isError = true, isAuthOrConfig = isAuthOrConfig)
            }
        }
    }

    private fun handleSocketTerminated(
        slot: SessionSlot,
        code: Int,
        reason: String,
        isError: Boolean,
        isAuthOrConfig: Boolean
    ) {
        var isDrainingSlot = false
        var isNextSlot = false
        var primaryCallback: Listener? = null
        var auxNext: SessionSlot? = null
        var auxDraining: SessionSlot? = null
        var watcherToCancel: Job? = null

        synchronized(lock) {
            when {
                slot === drainingSlot -> isDrainingSlot = true
                slot === handoffNextSlot -> {
                    handoffNextSlot = null
                    isNextSlot = true
                }
                slot === primarySlot -> {
                    primarySlot = null
                    auxNext = handoffNextSlot
                    auxDraining = drainingSlot
                    handoffNextSlot = null
                    drainingSlot = null
                    watcherToCancel = drainWatcherJob
                    drainWatcherJob = null
                    primaryCallback = activeListener
                    activeListener = null
                    preSetupQueue.clear()
                    handoffGate.reset()
                }
                else -> return
            }
        }

        if (isDrainingSlot) {
            finishHandoffDrain("old_closed_code_$code")
            return
        }
        if (isNextSlot) {
            Log.w(LOG_TAG, "Gemini GoAway handoff next-session failed (slot=${slot.id}, code=$code); keeping current session")
            return
        }

        watcherToCancel?.cancel()
        closeSlotWebSocket(auxNext, "primary_closed", cancel = true)
        closeSlotWebSocket(auxDraining, "primary_closed", cancel = true)
        Log.i(LOG_TAG, "Gemini WS closed (slot=${slot.id}, code=$code, reason=$reason, isError=$isError)")
        primaryCallback?.onDisconnected(code, reason, isError, isAuthOrConfig)
    }

    private fun startGoAwayHandoffLocked(triggerReason: String): Boolean {
        if (handoffNextSlot != null || drainingSlot != null) {
            Log.i(LOG_TAG, "Gemini GoAway handoff already in progress; ignoring ($triggerReason)")
            return false
        }
        val apiKey = lastApiKey
        if (apiKey.isNullOrBlank()) {
            Log.w(LOG_TAG, "Cannot start GoAway handoff: no active API key")
            return false
        }
        val nextSlot = SessionSlot(id = slotSeq.incrementAndGet())
        handoffNextSlot = nextSlot
        val request = buildRequest(apiKey)
        Log.i(LOG_TAG, "Gemini GoAway handoff: opening background session (nextSlot=${nextSlot.id}, trigger=$triggerReason)")
        val ws = okHttpClient.newWebSocket(request, createWsListener(nextSlot))
        nextSlot.webSocket = ws
        return true
    }

    private fun sendSetup(webSocket: WebSocket) {
        val setup = JSONObject()
            .put("model", MODEL_NAME)
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "translationConfig",
                        JSONObject()
                            .put("targetLanguageCode", TARGET_LANGUAGE_CODE)
                            .put("echoTargetLanguage", false)
                    )
            )
            .put("outputAudioTranscription", JSONObject())
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", SYSTEM_INSTRUCTION))
                )
            )

        val root = JSONObject().put("setup", setup)
        webSocket.send(root.toString())
    }

    private fun handleServerMessage(slot: SessionSlot, rawJson: String) {
        val json = try {
            JSONObject(rawJson)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to parse Gemini WS message (${rawJson.length} chars): ${e.message}")
            return
        }

        if (json.has("setupComplete")) {
            handleSetupComplete(slot)
        }

        val callback: Listener?
        val isPrimary: Boolean
        val isDraining: Boolean
        var shouldStartHandoff = false
        var goAwayTimeLeft: String? = null

        synchronized(lock) {
            when {
                slot === primarySlot -> {
                    isPrimary = true
                    isDraining = false
                }
                slot === drainingSlot -> {
                    isPrimary = false
                    isDraining = true
                }
                else -> return
            }
            callback = activeListener
            if (isPrimary) {
                json.optJSONObject("goAway")?.let { goAway ->
                    goAwayTimeLeft = goAway.optString("timeLeft").takeIf { it.isNotEmpty() }
                    shouldStartHandoff = true
                }
            }
        }

        if (shouldStartHandoff) {
            callback?.onGoAway(goAwayTimeLeft)
            synchronized(lock) {
                if (slot === primarySlot) {
                    startGoAwayHandoffLocked("server_goaway")
                }
            }
        }

        if (callback == null) return

        json.optJSONObject("serverContent")?.let { sc ->
            val transcript = sc.optJSONObject("outputTranscription")?.optString("text")
            if (!transcript.isNullOrBlank()) {
                val drainingNow = synchronized(lock) { handoffGate.isDraining }
                if (isPrimary && drainingNow) {
                    Log.i(LOG_TAG, "Translated(ka) [handoff-buffered]: $transcript")
                } else {
                    callback.onOutputTranscript(transcript)
                }
            }

            if (sc.optBoolean("interrupted", false)) {
                Log.i(LOG_TAG, "Gemini serverContent.interrupted=true (slot=${slot.id})")
            }

            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inlineData = part.optJSONObject("inlineData") ?: continue
                    val mimeType = inlineData.optString("mimeType")
                    val data = inlineData.optString("data")
                    if (mimeType.startsWith("audio/pcm", ignoreCase = true) && data.isNotEmpty()) {
                        val pcm = try {
                            Base64.decode(data, Base64.DEFAULT)
                        } catch (e: IllegalArgumentException) {
                            Log.w(LOG_TAG, "Invalid base64 audio chunk: ${e.message}")
                            continue
                        }
                        if (pcm.isEmpty() || isTinyAllZeroChunk(pcm)) {
                            continue
                        }
                        if (isDraining) {
                            synchronized(lock) {
                                if (slot === drainingSlot) {
                                    slot.lastAudioRxMs = SystemClock.elapsedRealtime()
                                }
                            }
                            callback.onAudioChunk(pcm)
                        } else if (isPrimary) {
                            val passThrough = synchronized(lock) {
                                if (slot !== primarySlot) {
                                    null
                                } else {
                                    handoffGate.onNewSessionAudio(pcm)
                                }
                            }
                            if (passThrough != null) {
                                callback.onAudioChunk(passThrough)
                            }
                        }
                    }
                }
            }

            if (isDraining && sc.optBoolean("turnComplete", false)) {
                finishHandoffDrain("old_turn_complete")
            }
        }
    }

    private fun handleSetupComplete(slot: SessionSlot) {
        var isNextHandoff = false
        var oldPrimary: SessionSlot? = null
        var queuedChunks: List<ByteArray> = emptyList()
        var callback: Listener? = null

        synchronized(lock) {
            if (slot === handoffNextSlot) {
                slot.setupComplete = true
                oldPrimary = primarySlot
                primarySlot = slot
                handoffNextSlot = null
                isNextHandoff = true
                if (oldPrimary != null) {
                    val now = SystemClock.elapsedRealtime()
                    oldPrimary?.lastAudioRxMs = now
                    drainingSlot = oldPrimary
                    handoffSwitchElapsedMs = now
                    handoffGate.beginDrain()
                }
            } else if (slot === primarySlot) {
                slot.setupComplete = true
                queuedChunks = preSetupQueue.toList()
                preSetupQueue.clear()
                callback = activeListener
            } else {
                return
            }
        }

        if (isNextHandoff) {
            val prev = oldPrimary
            Log.i(
                LOG_TAG,
                "Gemini GoAway handoff switched outgoing 16kHz audio to slot=${slot.id} (draining oldSlot=${prev?.id})"
            )
            if (prev?.setupComplete == true) {
                try {
                    val payload = JSONObject()
                        .put("realtimeInput", JSONObject().put("audioStreamEnd", true))
                        .toString()
                    prev.webSocket?.send(payload)
                    Log.i(LOG_TAG, "Gemini WS sent audioStreamEnd=true on draining oldSlot=${prev.id}")
                } catch (_: Exception) {
                }
                startDrainWatcher(prev)
            } else if (prev != null) {
                finishHandoffDrain("old_not_ready")
            }
            return
        }

        Log.i(LOG_TAG, "Gemini WS setupComplete (slot=${slot.id}, flushing ${queuedChunks.size} buffered chunks)")
        val ws = slot.webSocket
        if (ws != null) {
            for (chunk in queuedChunks) {
                sendAudioChunkFrame(ws, chunk)
            }
        }
        callback?.onSetupComplete()
    }

    private fun startDrainWatcher(draining: SessionSlot) {
        synchronized(lock) {
            drainWatcherJob?.cancel()
            drainWatcherJob = scope.launch(Dispatchers.Default) {
                try {
                    while (isActive) {
                        delay(HANDOFF_DRAIN_POLL_MS)
                        val reason = synchronized(lock) {
                            if (drainingSlot !== draining) {
                                return@launch
                            }
                            val now = SystemClock.elapsedRealtime()
                            val elapsedSinceSwitch = now - handoffSwitchElapsedMs
                            val silenceSinceLastAudio = now - draining.lastAudioRxMs
                            when {
                                elapsedSinceSwitch >= HANDOFF_DRAIN_MAX_MS -> "max_drain_timeout"
                                elapsedSinceSwitch >= HANDOFF_DRAIN_MIN_WAIT_MS &&
                                    silenceSinceLastAudio >= HANDOFF_DRAIN_SILENCE_MS -> "old_audio_drained"
                                else -> null
                            }
                        }
                        if (reason != null) {
                            finishHandoffDrain(reason)
                            return@launch
                        }
                    }
                } catch (_: CancellationException) {
                    // Normal shutdown
                }
            }
        }
    }

    private fun finishHandoffDrain(reason: String) {
        val old: SessionSlot
        val watcher: Job?
        val flushed: List<ByteArray>
        val callback: Listener?

        synchronized(lock) {
            old = drainingSlot ?: return
            drainingSlot = null
            watcher = drainWatcherJob
            drainWatcherJob = null
            flushed = handoffGate.completeDrain()
            callback = activeListener
        }

        watcher?.cancel()
        closeSlotWebSocket(old, "goaway_handoff_complete", cancel = false)
        Log.i(
            LOG_TAG,
            "Gemini GoAway handoff complete (oldSlot=${old.id}, reason=$reason, flushedAudio=${flushed.size}, zero overlap)"
        )
        if (callback != null) {
            for (chunk in flushed) {
                callback.onAudioChunk(chunk)
            }
        }
    }

    private fun sendAudioChunkFrame(ws: WebSocket, pcm16Le: ByteArray) {
        if (ws.queueSize() > MAX_WS_QUEUE_BYTES) {
            val now = System.currentTimeMillis()
            val prev = lastDropLogMs.get()
            if (now - prev >= DROP_LOG_INTERVAL_MS && lastDropLogMs.compareAndSet(prev, now)) {
                Log.w(LOG_TAG, "Gemini WS backpressure: dropping audio chunk (queueBytes=${ws.queueSize()})")
            }
            return
        }
        val b64 = Base64.encodeToString(pcm16Le, Base64.NO_WRAP)
        val payload = JSONObject()
            .put(
                "realtimeInput",
                JSONObject().put(
                    "audio",
                    JSONObject()
                        .put("mimeType", INPUT_MIME_TYPE)
                        .put("data", b64)
                )
            )
            .toString()
        ws.send(payload)
    }

    private fun enqueuePreSetupLocked(chunk: ByteArray) {
        while (preSetupQueue.size >= MAX_PRE_SETUP_CHUNKS) {
            preSetupQueue.removeFirst()
        }
        preSetupQueue.addLast(chunk)
    }

    private fun isTrackedSlot(slot: SessionSlot): Boolean = synchronized(lock) {
        slot === primarySlot || slot === handoffNextSlot || slot === drainingSlot
    }

    private fun closeSlotWebSocket(slot: SessionSlot?, reason: String, cancel: Boolean) {
        val ws = slot?.webSocket ?: return
        try {
            ws.close(WS_CLOSE_NORMAL, reason.take(120))
        } catch (_: Exception) {
        }
        if (cancel) {
            try {
                ws.cancel()
            } catch (_: Exception) {
            }
        }
    }

    private fun isTinyAllZeroChunk(bytes: ByteArray): Boolean {
        if (bytes.size > 4) return false
        return bytes.all { it == 0.toByte() }
    }

    private fun isConfigCloseCode(code: Int): Boolean {
        return code == 1007 || code == 1008 || code == 1003
    }
}

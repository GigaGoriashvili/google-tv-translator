package ge.gtv.translator.live

import android.util.Base64
import android.util.Log
import ge.gtv.translator.core.LOG_TAG
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class GeminiLiveTranslateClient {

    companion object {
        private const val ENDPOINT_URL =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val MODEL_NAME = "models/gemini-4-live-translate"
        private const val TARGET_LANGUAGE_CODE = "ka"
        private const val INPUT_MIME_TYPE = "audio/pcm;rate=16000"
        private const val MAX_PRE_SETUP_CHUNKS = 30 // ~3.0s at 100ms chunks
        private const val MAX_WS_QUEUE_BYTES = 512L * 1024L
        private const val DROP_LOG_INTERVAL_MS = 2_000L
        private const val WS_CLOSE_NORMAL = 1000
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

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val lock = Any()
    private var activeWebSocket: WebSocket? = null
    private var activeListener: Listener? = null
    private var setupComplete = false
    private val preSetupQueue = ArrayDeque<ByteArray>()
    private val lastDropLogMs = AtomicLong(0L)

    fun connect(
        apiKey: String,
        preRollChunks: List<ByteArray>,
        listener: Listener
    ) {
        closeImmediately("reconnect")

        synchronized(lock) {
            activeListener = listener
            setupComplete = false
            preSetupQueue.clear()
            for (chunk in preRollChunks) {
                enqueuePreSetupLocked(chunk)
            }
        }

        val request = Request.Builder()
            .url(ENDPOINT_URL)
            .header("x-goog-api-key", apiKey)
            .build()

        Log.i(LOG_TAG, "Gemini WS connecting (model=$MODEL_NAME, target=$TARGET_LANGUAGE_CODE, preRoll=${preRollChunks.size})")

        val wsListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!isCurrentSocket(webSocket)) return
                Log.i(LOG_TAG, "Gemini WS open (http=${response.code}); sending setup")
                sendSetup(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrentSocket(webSocket)) return
                handleServerMessage(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!isCurrentSocket(webSocket)) return
                handleServerMessage(webSocket, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                if (!isCurrentSocket(webSocket)) return
                Log.i(LOG_TAG, "Gemini WS closing (code=$code, reason=$reason)")
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val callback = detachIfCurrent(webSocket) ?: return
                val isError = code != WS_CLOSE_NORMAL
                val isAuthOrConfig = isConfigCloseCode(code)
                Log.i(LOG_TAG, "Gemini WS closed (code=$code, reason=$reason, isError=$isError)")
                callback.onDisconnected(code, reason, isError, isAuthOrConfig)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val callback = detachIfCurrent(webSocket) ?: return
                val httpCode = response?.code ?: -1
                val msg = t.message ?: t.javaClass.simpleName
                val isAuthOrConfig = httpCode == 400 || httpCode == 401 || httpCode == 403 || httpCode == 404
                Log.e(LOG_TAG, "Gemini WS failure (http=$httpCode, authOrConfig=$isAuthOrConfig): $msg")
                callback.onDisconnected(httpCode, msg, isError = true, isAuthOrConfigError = isAuthOrConfig)
            }
        }

        val ws = okHttpClient.newWebSocket(request, wsListener)
        synchronized(lock) {
            activeWebSocket = ws
        }
    }

    fun sendAudioChunk(pcm16Le: ByteArray) {
        if (pcm16Le.isEmpty()) return
        val ws: WebSocket
        synchronized(lock) {
            val current = activeWebSocket ?: return
            if (!setupComplete) {
                enqueuePreSetupLocked(pcm16Le)
                return
            }
            ws = current
        }
        sendAudioChunkFrame(ws, pcm16Le)
    }

    fun sendAudioStreamEnd() {
        val ws = synchronized(lock) {
            if (!setupComplete) null else activeWebSocket
        } ?: return
        val payload = JSONObject()
            .put("realtimeInput", JSONObject().put("audioStreamEnd", true))
            .toString()
        ws.send(payload)
        Log.i(LOG_TAG, "Gemini WS sent audioStreamEnd=true")
    }

    fun closeGracefully(reason: String) {
        val ws: WebSocket?
        synchronized(lock) {
            ws = activeWebSocket
            val wasReady = setupComplete
            activeWebSocket = null
            activeListener = null
            setupComplete = false
            preSetupQueue.clear()
            if (ws != null && wasReady) {
                val payload = JSONObject()
                    .put("realtimeInput", JSONObject().put("audioStreamEnd", true))
                    .toString()
                ws.send(payload)
            }
        }
        if (ws != null) {
            ws.close(WS_CLOSE_NORMAL, reason.take(120))
            Log.i(LOG_TAG, "Gemini WS closing gracefully ($reason)")
        }
    }

    fun closeImmediately(reason: String) {
        val ws: WebSocket?
        synchronized(lock) {
            ws = activeWebSocket
            activeWebSocket = null
            activeListener = null
            setupComplete = false
            preSetupQueue.clear()
        }
        if (ws != null) {
            try {
                ws.close(WS_CLOSE_NORMAL, reason.take(120))
            } catch (_: Exception) {
            }
            try {
                ws.cancel()
            } catch (_: Exception) {
            }
            Log.i(LOG_TAG, "Gemini WS closed immediately ($reason)")
        }
    }

    fun shutdown() {
        closeImmediately("shutdown")
        okHttpClient.dispatcher.executorService.shutdown()
        okHttpClient.connectionPool.evictAll()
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

        val root = JSONObject().put("setup", setup)
        webSocket.send(root.toString())
    }

    private fun handleServerMessage(webSocket: WebSocket, rawJson: String) {
        val json = try {
            JSONObject(rawJson)
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to parse Gemini WS message (${rawJson.length} chars): ${e.message}")
            return
        }

        if (json.has("setupComplete")) {
            val queuedChunks: List<ByteArray>
            val callback: Listener?
            synchronized(lock) {
                if (webSocket !== activeWebSocket) return
                setupComplete = true
                queuedChunks = preSetupQueue.toList()
                preSetupQueue.clear()
                callback = activeListener
            }
            Log.i(LOG_TAG, "Gemini WS setupComplete (flushing ${queuedChunks.size} buffered chunks)")
            for (chunk in queuedChunks) {
                sendAudioChunkFrame(webSocket, chunk)
            }
            callback?.onSetupComplete()
        }

        val callback = synchronized(lock) {
            if (webSocket !== activeWebSocket) return
            activeListener
        } ?: return

        json.optJSONObject("goAway")?.let { goAway ->
            val timeLeft = goAway.optString("timeLeft").takeIf { it.isNotEmpty() }
            callback.onGoAway(timeLeft)
        }

        json.optJSONObject("serverContent")?.let { sc ->
            val transcript = sc.optJSONObject("outputTranscription")?.optString("text")
            if (!transcript.isNullOrBlank()) {
                callback.onOutputTranscript(transcript)
            }

            if (sc.optBoolean("interrupted", false)) {
                Log.i(LOG_TAG, "Gemini serverContent.interrupted=true")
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
                        callback.onAudioChunk(pcm)
                    }
                }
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

    private fun isCurrentSocket(webSocket: WebSocket): Boolean = synchronized(lock) {
        webSocket === activeWebSocket
    }

    private fun detachIfCurrent(webSocket: WebSocket): Listener? = synchronized(lock) {
        if (webSocket !== activeWebSocket) return null
        val cb = activeListener
        activeWebSocket = null
        activeListener = null
        setupComplete = false
        preSetupQueue.clear()
        cb
    }

    private fun isTinyAllZeroChunk(bytes: ByteArray): Boolean {
        if (bytes.size > 4) return false
        return bytes.all { it == 0.toByte() }
    }

    private fun isConfigCloseCode(code: Int): Boolean {
        return code == 1007 || code == 1008 || code == 1003
    }
}

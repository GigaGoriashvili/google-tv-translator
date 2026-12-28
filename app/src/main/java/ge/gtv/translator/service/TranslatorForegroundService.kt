package ge.gtv.translator.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import ge.gtv.translator.BuildConfig
import ge.gtv.translator.R
import ge.gtv.translator.audio.PlaybackAndDuckingEngine
import ge.gtv.translator.capture.AudioCaptureEngine
import ge.gtv.translator.capture.ProjectionRequestActivity
import ge.gtv.translator.capture.ScreenProbeEngine
import ge.gtv.translator.core.LOG_TAG
import ge.gtv.translator.core.TranslatorBus
import ge.gtv.translator.core.TranslatorState
import ge.gtv.translator.live.LiveTranslationController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.DoubleAdder

class TranslatorForegroundService : Service() {

    companion object {
        const val ACTION_START_WITH_PROJECTION = "ge.gtv.translator.service.START_WITH_PROJECTION"
        const val ACTION_STOP = "ge.gtv.translator.service.STOP"
        const val ACTION_TEST_GOAWAY = "ge.gtv.translator.service.TEST_GOAWAY"

        private const val EXTRA_MODE = "extra_mode"
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val EXTRA_GRANT_MS = "extra_grant_ms"

        private const val NOTIF_CHANNEL_ID = "tv_translator_channel"
        private const val NOTIF_ID = 1001

        fun startWithProjection(
            context: Context,
            mode: String,
            resultCode: Int,
            data: Intent,
            grantMs: Long
        ) {
            val intent = Intent(context, TranslatorForegroundService::class.java).apply {
                action = ACTION_START_WITH_PROJECTION
                putExtra(EXTRA_MODE, mode)
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_GRANT_MS, grantMs)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, TranslatorForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun triggerTestGoAway(context: Context) {
            if (!BuildConfig.DEBUG) return
            val intent = Intent(context, TranslatorForegroundService::class.java).apply {
                action = ACTION_TEST_GOAWAY
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaProjection: MediaProjection? = null
    private val audioCaptureEngine = AudioCaptureEngine()
    private val screenProbeEngine = ScreenProbeEngine()
    private lateinit var playbackEngine: PlaybackAndDuckingEngine
    private lateinit var liveController: LiveTranslationController

    private var probeRunning = false

    override fun onCreate() {
        super.onCreate()
        playbackEngine = PlaybackAndDuckingEngine(this)
        liveController = LiveTranslationController(
            audioCaptureEngine = audioCaptureEngine,
            playbackEngine = playbackEngine,
            screenProbeEngine = screenProbeEngine,
            scope = serviceScope,
            onStateChanged = { newState ->
                TranslatorBus.setState(newState)
                updateNotificationForState(newState)
            },
            onApiKeyMissing = { TranslatorBus.showOverlay(getString(R.string.status_api_key_missing)) },
            onConnectionError = { TranslatorBus.showOverlay(getString(R.string.status_connection_error)) },
            onRequestServiceStop = { showDisabledOverlay ->
                serviceScope.launch(Dispatchers.Main.immediate) {
                    handleStop(showDisabledOverlay)
                }
            }
        )
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_WITH_PROJECTION -> handleStartWithProjection(intent)
            ACTION_STOP -> handleStop(showDisabledOverlay = true)
            ACTION_TEST_GOAWAY -> {
                if (BuildConfig.DEBUG) {
                    val started = if (::liveController.isInitialized) {
                        liveController.triggerSimulatedGoAway()
                    } else {
                        false
                    }
                    Log.i(LOG_TAG, "ACTION_TEST_GOAWAY triggered (started=$started)")
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    private fun handleStartWithProjection(intent: Intent) {
        val mode = intent.getStringExtra(EXTRA_MODE) ?: ProjectionRequestActivity.MODE_ARMED
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val resultData = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        val grantMs = intent.getLongExtra(EXTRA_GRANT_MS, -1L)

        val notifText = if (mode == ProjectionRequestActivity.MODE_STAGE1_PROBE) {
            getString(R.string.notif_text_probe)
        } else {
            getString(R.string.notif_text_armed)
        }

        // Called while ProjectionRequestActivity is still foreground so TCL allows startForeground.
        startForeground(
            NOTIF_ID,
            buildNotification(notifText),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )

        if (resultData == null) {
            Log.e(LOG_TAG, "Missing MediaProjection result data")
            TranslatorBus.onForegroundServiceReady?.invoke()
            TranslatorBus.showOverlay(getString(R.string.status_projection_denied))
            handleStop(showDisabledOverlay = false)
            return
        }

        val projection = try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mgr.getMediaProjection(resultCode, resultData).also { proj ->
                proj.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        Log.i(LOG_TAG, "MediaProjection.Callback.onStop()")
                        serviceScope.launch(Dispatchers.Main.immediate) {
                            if (mediaProjection === proj) {
                                Log.w(LOG_TAG, "MediaProjection revoked externally; stopping service to OFF")
                                handleStop(showDisabledOverlay = false)
                            }
                        }
                    }
                }, null)
            }
        } catch (e: Exception) {
            Log.e(LOG_TAG, "getMediaProjection failed: ${e.message}", e)
            TranslatorBus.onForegroundServiceReady?.invoke()
            TranslatorBus.showOverlay(getString(R.string.status_projection_denied))
            handleStop(showDisabledOverlay = false)
            return
        }

        // Foreground service + MediaProjection are active; dismiss the transparent trampoline Activity.
        TranslatorBus.onForegroundServiceReady?.invoke()

        tearDownEngines()
        mediaProjection = projection

        if (mode == ProjectionRequestActivity.MODE_STAGE1_PROBE) {
            runStage1ProbeWithProjection(projection, grantMs)
        } else {
            startArmedWithProjection(projection)
        }
    }

    private fun startArmedWithProjection(projection: MediaProjection) {
        TranslatorBus.showOverlay(getString(R.string.status_enabled))
        liveController.startArmed(projection)
    }

    private fun updateNotificationForState(state: TranslatorState) {
        val text = when (state) {
            TranslatorState.TRANSLATING -> getString(R.string.notif_text_translating)
            TranslatorState.AD_PAUSED -> getString(R.string.notif_text_ad_paused)
            else -> getString(R.string.notif_text_armed)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun runStage1ProbeWithProjection(projection: MediaProjection, grantMs: Long) {
        if (probeRunning) {
            Log.i(LOG_TAG, "Stage 1 probe already running; ignoring duplicate trigger")
            return
        }
        probeRunning = true
        TranslatorBus.showOverlay(getString(R.string.status_probe_running))

        serviceScope.launch {
            try {
                val phase = AtomicInteger(0) // 0=baseline, 1=duringTone, 2=postUnduck
                val rmsSums = Array(3) { DoubleAdder() }
                val chunkCounts = Array(3) { AtomicInteger(0) }
                val peakMax = Array(3) { AtomicInteger(0) }
                val totalSamples = AtomicLong(0L)
                val frameUsSum = AtomicLong(0L)
                val frameCount = AtomicInteger(0)

                audioCaptureEngine.start(projection, serviceScope) { stats ->
                    val p = phase.get()
                    rmsSums[p].add(stats.rms)
                    chunkCounts[p].incrementAndGet()
                    totalSamples.addAndGet(stats.samplesRead.toLong())
                    var prev = peakMax[p].get()
                    while (stats.peak > prev && !peakMax[p].compareAndSet(prev, stats.peak)) {
                        prev = peakMax[p].get()
                    }
                }
                screenProbeEngine.start(projection, serviceScope) { metrics ->
                    frameUsSum.addAndGet(metrics.analysisUs)
                    frameCount.incrementAndGet()
                }

                // Phase 0: Baseline 2.5s
                Log.i(LOG_TAG, "PROBE Phase 0: baseline capture (2.5s)")
                delay(2_500L)

                // Phase 1: Play 440Hz tone on USAGE_MEDIA while holding USAGE_ASSISTANCE_ACCESSIBILITY MAY_DUCK focus
                phase.set(1)
                Log.i(LOG_TAG, "PROBE Phase 1: playing 3.0s 440Hz tone + MAY_DUCK focus")
                val toneResult = playbackEngine.playTestToneAndVerifyPlayoutUnduck(3_000L)

                // Phase 2: Post-unduck 2.0s
                phase.set(2)
                Log.i(LOG_TAG, "PROBE Phase 2: post-unduck capture (2.0s)")
                delay(2_000L)

                fun avgRms(idx: Int): Double {
                    val c = chunkCounts[idx].get()
                    return if (c > 0) rmsSums[idx].sum() / c else 0.0
                }
                val fCount = frameCount.get()
                val avgFrameUs = if (fCount > 0) frameUsSum.get() / fCount else 0L

                Log.i(
                    LOG_TAG,
                    "STAGE1_PROBE_SUMMARY grantMs=$grantMs " +
                        "totalSamples=${totalSamples.get()} " +
                        "baselineAvgRms=${"%.1f".format(avgRms(0))}(n=${chunkCounts[0].get()},peak=${peakMax[0].get()}) " +
                        "duringToneAvgRms=${"%.1f".format(avgRms(1))}(n=${chunkCounts[1].get()},peak=${peakMax[1].get()}) " +
                        "postUnduckAvgRms=${"%.1f".format(avgRms(2))}(n=${chunkCounts[2].get()},peak=${peakMax[2].get()}) " +
                        "focusResult=${toneResult.focusResult} drainMs=${toneResult.drainElapsedMs} " +
                        "frames=$fCount avgFrameUs=$avgFrameUs " +
                        "musicVol=${toneResult.streams.musicVolume}/${toneResult.streams.musicMax}(mute=${toneResult.streams.musicMuted}) " +
                        "a11yVol=${toneResult.streams.a11yVolume}/${toneResult.streams.a11yMax}(mute=${toneResult.streams.a11yMuted}) " +
                        "fg=${TranslatorBus.foregroundPackage.value}"
                )
                TranslatorBus.showOverlay(getString(R.string.status_probe_done))
            } catch (e: Exception) {
                Log.e(LOG_TAG, "STAGE1_PROBE_ERROR: ${e.message}", e)
            } finally {
                probeRunning = false
                handleStop(showDisabledOverlay = false)
            }
        }
    }

    private fun handleStop(showDisabledOverlay: Boolean) {
        tearDownEngines()
        TranslatorBus.setState(TranslatorState.OFF)
        if (showDisabledOverlay) {
            TranslatorBus.showOverlay(getString(R.string.status_disabled))
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        Log.i(LOG_TAG, "TranslatorForegroundService stopped (state=OFF)")
    }

    private fun tearDownEngines() {
        if (::liveController.isInitialized) {
            liveController.stopImmediately()
        }
        screenProbeEngine.stop()
        audioCaptureEngine.stop()
        playbackEngine.release()
        try {
            mediaProjection?.stop()
        } catch (_: Exception) {
        }
        mediaProjection = null
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(NOTIF_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                NOTIF_CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        return NotificationCompat.Builder(this, NOTIF_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(contentText)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        TranslatorBus.onForegroundServiceReady = null
        if (::liveController.isInitialized) {
            liveController.destroy()
        }
        tearDownEngines()
        TranslatorBus.setState(TranslatorState.OFF)
        serviceScope.cancel()
        super.onDestroy()
    }
}

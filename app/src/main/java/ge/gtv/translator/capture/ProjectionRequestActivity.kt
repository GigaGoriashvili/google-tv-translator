@file:Suppress("DEPRECATION")

package ge.gtv.translator.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import ge.gtv.translator.R
import ge.gtv.translator.core.LOG_TAG
import ge.gtv.translator.core.TranslatorBus
import ge.gtv.translator.service.TranslatorForegroundService

class ProjectionRequestActivity : Activity() {

    companion object {
        const val EXTRA_MODE = "extra_mode"
        const val MODE_ARMED = "armed"
        const val MODE_STAGE1_PROBE = "stage1_probe"
        private const val REQUEST_MEDIA_PROJECTION = 1001
        private const val FINISH_FALLBACK_MS = 1_500L

        fun launch(context: Context, mode: String) {
            val intent = Intent(context, ProjectionRequestActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                putExtra(EXTRA_MODE, mode)
            }
            TranslatorBus.projectionRequestStartElapsedMs = SystemClock.elapsedRealtime()
            Log.i(LOG_TAG, "Launching transparent ProjectionRequestActivity (mode=$mode)")
            context.startActivity(intent)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mode: String = MODE_ARMED
    private var dispatched = false
    private var finishing = false
    private val finishFallbackRunnable = Runnable {
        Log.w(LOG_TAG, "Safety fallback closing ProjectionRequestActivity")
        finishNoAnim()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
        mode = intent?.getStringExtra(EXTRA_MODE) ?: MODE_ARMED

        if (savedInstanceState == null && !dispatched) {
            dispatched = true
            try {
                val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(mgr.createScreenCaptureIntent(), REQUEST_MEDIA_PROJECTION)
            } catch (e: Exception) {
                Log.e(LOG_TAG, "Failed to request MediaProjection: ${e.message}", e)
                TranslatorBus.showOverlay(getString(R.string.status_projection_denied))
                finishNoAnim()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_MEDIA_PROJECTION) {
            val grantMs = SystemClock.elapsedRealtime() - TranslatorBus.projectionRequestStartElapsedMs
            Log.i(
                LOG_TAG,
                "MediaProjection resultCode=$resultCode hasData=${data != null} grantLatencyMs=$grantMs mode=$mode"
            )
            if (resultCode == Activity.RESULT_OK && data != null) {
                // Keep this Activity briefly in foreground while TranslatorForegroundService calls
                // startForeground(MEDIA_PROJECTION), satisfying TCL's TclAppBootManagerImpl policy.
                TranslatorBus.onForegroundServiceReady = {
                    runOnUiThread { finishNoAnim() }
                }
                mainHandler.postDelayed(finishFallbackRunnable, FINISH_FALLBACK_MS)
                TranslatorForegroundService.startWithProjection(
                    context = this,
                    mode = mode,
                    resultCode = resultCode,
                    data = data,
                    grantMs = grantMs
                )
            } else {
                TranslatorBus.showOverlay(getString(R.string.status_projection_denied))
                finishNoAnim()
            }
        }
    }

    private fun finishNoAnim() {
        if (finishing) return
        finishing = true
        mainHandler.removeCallbacks(finishFallbackRunnable)
        TranslatorBus.onForegroundServiceReady = null
        finish()
        overridePendingTransition(0, 0)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(finishFallbackRunnable)
        TranslatorBus.onForegroundServiceReady = null
        super.onDestroy()
    }
}

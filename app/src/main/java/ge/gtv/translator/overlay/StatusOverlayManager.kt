package ge.gtv.translator.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import ge.gtv.translator.core.LOG_TAG

class StatusOverlayManager(context: Context) {
    private val appContext = context.applicationContext
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var overlayView: TextView? = null
    private val hideRunnable = Runnable { removeOverlay() }

    private val layoutParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.END
        x = 48
        y = 36
    }

    fun show(message: String, durationMs: Long = 2500L) {
        mainHandler.post {
            try {
                mainHandler.removeCallbacks(hideRunnable)
                val view = overlayView ?: createPillView().also { overlayView = it }
                view.text = message
                if (view.parent == null) {
                    windowManager.addView(view, layoutParams)
                } else {
                    windowManager.updateViewLayout(view, layoutParams)
                }
                view.visibility = View.VISIBLE
                mainHandler.postDelayed(hideRunnable, durationMs)
                Log.i(LOG_TAG, "Overlay shown: \"$message\" (${durationMs}ms)")
            } catch (e: Exception) {
                Log.w(LOG_TAG, "Failed to show overlay: ${e.message}")
            }
        }
    }

    fun release() {
        mainHandler.removeCallbacks(hideRunnable)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeOverlay()
        } else {
            mainHandler.post { removeOverlay() }
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        try {
            if (view.parent != null) {
                windowManager.removeViewImmediate(view)
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to remove overlay: ${e.message}")
        }
    }

    private fun createPillView(): TextView {
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 20f
            setColor(Color.parseColor("#D9141414"))
            setStroke(1, Color.parseColor("#33FFFFFF"))
        }
        return TextView(appContext).apply {
            background = bg
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(28, 16, 28, 16)
            elevation = 8f
        }
    }
}

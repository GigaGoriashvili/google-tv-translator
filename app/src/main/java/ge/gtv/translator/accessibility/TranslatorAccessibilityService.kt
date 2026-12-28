package ge.gtv.translator.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import ge.gtv.translator.BuildConfig
import ge.gtv.translator.capture.ProjectionRequestActivity
import ge.gtv.translator.core.LOG_TAG
import ge.gtv.translator.core.TranslatorBus
import ge.gtv.translator.core.TranslatorState
import ge.gtv.translator.overlay.StatusOverlayManager
import ge.gtv.translator.service.TranslatorForegroundService

class TranslatorAccessibilityService : AccessibilityService() {

    companion object {
        const val ACTION_TOGGLE = "ge.gtv.translator.ACTION_TOGGLE"
        const val ACTION_STAGE1_PROBE = "ge.gtv.translator.ACTION_STAGE1_PROBE"
        const val ACTION_TEST_GOAWAY = "ge.gtv.translator.ACTION_TEST_GOAWAY"
        private const val TCL_KEYCODE_MENU = 4514
        private const val SCAN_CODE_MENU = 139
        private const val LONG_PRESS_TIMEOUT_MS = 800L
        private val IGNORED_TRANSIENT_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.tcl.gamebar"
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var overlayManager: StatusOverlayManager? = null

    private var menuDownActive = false
    private var longPressHandled = false

    private val longPressRunnable = Runnable {
        if (menuDownActive && !longPressHandled) {
            longPressHandled = true
            Log.i(
                LOG_TAG,
                "KEY_MENU LONG PRESS TRIGGERED (${LONG_PRESS_TIMEOUT_MS}ms) fg=${TranslatorBus.foregroundPackage.value}"
            )
            handleToggle()
        }
    }

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_TOGGLE -> {
                    Log.i(LOG_TAG, "Broadcast received: ACTION_TOGGLE")
                    handleToggle()
                }
                ACTION_STAGE1_PROBE -> {
                    Log.i(LOG_TAG, "Broadcast received: ACTION_STAGE1_PROBE")
                    ProjectionRequestActivity.launch(
                        this@TranslatorAccessibilityService,
                        ProjectionRequestActivity.MODE_STAGE1_PROBE
                    )
                }
                ACTION_TEST_GOAWAY -> {
                    if (BuildConfig.DEBUG) {
                        Log.i(LOG_TAG, "Broadcast received: ACTION_TEST_GOAWAY")
                        TranslatorForegroundService.triggerTestGoAway(this@TranslatorAccessibilityService)
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        overlayManager = StatusOverlayManager(this)
        TranslatorBus.onShowOverlay = { msg -> overlayManager?.show(msg) }
        TranslatorBus.onQueryForegroundPackage = { queryRootPackageName() }
        TranslatorBus.setAccessibilityBound(true)

        val filter = IntentFilter().apply {
            addAction(ACTION_TOGGLE)
            addAction(ACTION_STAGE1_PROBE)
            if (BuildConfig.DEBUG) {
                addAction(ACTION_TEST_GOAWAY)
            }
        }
        ContextCompat.registerReceiver(this, commandReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        queryRootPackageName()
        Log.i(LOG_TAG, "AccessibilityService connected; overlay & receivers ready")
    }

    private fun queryRootPackageName(): String? {
        return try {
            val pkg = rootInActiveWindow?.packageName?.toString()
            if (!pkg.isNullOrEmpty() && pkg != packageName && pkg !in IGNORED_TRANSIENT_PACKAGES) {
                if (pkg != TranslatorBus.foregroundPackage.value) {
                    TranslatorBus.setForegroundPackage(pkg)
                    Log.i(LOG_TAG, "Foreground package (rootInActiveWindow): $pkg")
                }
                pkg
            } else {
                null
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Failed to query rootInActiveWindow: ${e.message}")
            null
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (!pkg.isNullOrEmpty() &&
                pkg != packageName &&
                pkg !in IGNORED_TRANSIENT_PACKAGES &&
                pkg != TranslatorBus.foregroundPackage.value
            ) {
                TranslatorBus.setForegroundPackage(pkg)
                Log.i(LOG_TAG, "Foreground package: $pkg")
            }
        }
    }

    private fun isMenuKey(event: KeyEvent): Boolean {
        return event.keyCode == KeyEvent.KEYCODE_MENU ||
            event.keyCode == TCL_KEYCODE_MENU ||
            event.scanCode == SCAN_CODE_MENU
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!isMenuKey(event)) {
            return false
        }

        val actionName = when (event.action) {
            KeyEvent.ACTION_DOWN -> "DOWN"
            KeyEvent.ACTION_UP -> "UP"
            else -> event.action.toString()
        }
        val heldMs = event.eventTime - event.downTime
        Log.i(
            LOG_TAG,
            "KEY_MENU event action=$actionName keyCode=${event.keyCode} repeat=${event.repeatCount} scan=${event.scanCode} " +
                "flags=0x${event.flags.toString(16)} isLongPress=${event.isLongPress} heldMs=$heldMs " +
                "fg=${TranslatorBus.foregroundPackage.value}"
        )

        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    menuDownActive = true
                    longPressHandled = false
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_TIMEOUT_MS)
                    // Intentionally pass initial DOWN through in Stage 1 to observe whether TCL
                    // opens its menu on ACTION_DOWN vs ACTION_UP and to preserve short-press.
                    false
                } else {
                    if (longPressHandled || heldMs >= 500L) {
                        true
                    } else {
                        false
                    }
                }
            }
            KeyEvent.ACTION_UP -> {
                mainHandler.removeCallbacks(longPressRunnable)
                menuDownActive = false
                if (longPressHandled) {
                    longPressHandled = false
                    Log.i(LOG_TAG, "Consuming KEY_MENU ACTION_UP after long press")
                    true
                } else {
                    Log.i(LOG_TAG, "Passing through KEY_MENU short press ACTION_UP (heldMs=$heldMs)")
                    false
                }
            }
            else -> false
        }
    }

    private fun handleToggle() {
        val current = TranslatorBus.state.value
        if (current == TranslatorState.OFF) {
            Log.i(LOG_TAG, "Toggle OFF -> starting ARMED via ProjectionRequestActivity")
            ProjectionRequestActivity.launch(this, ProjectionRequestActivity.MODE_ARMED)
        } else {
            Log.i(LOG_TAG, "Toggle $current -> stopping to OFF")
            TranslatorForegroundService.stop(this)
        }
    }

    override fun onInterrupt() {
        Log.w(LOG_TAG, "AccessibilityService interrupted")
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(longPressRunnable)
        try {
            unregisterReceiver(commandReceiver)
        } catch (_: IllegalArgumentException) {
        }
        TranslatorBus.onShowOverlay = null
        TranslatorBus.onQueryForegroundPackage = null
        TranslatorBus.setAccessibilityBound(false)
        overlayManager?.release()
        overlayManager = null
        Log.i(LOG_TAG, "AccessibilityService destroyed")
        super.onDestroy()
    }
}

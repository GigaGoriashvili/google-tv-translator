package ge.gtv.translator.ui

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import ge.gtv.translator.R
import ge.gtv.translator.capture.ProjectionRequestActivity
import ge.gtv.translator.core.TranslatorBus
import ge.gtv.translator.core.TranslatorState
import ge.gtv.translator.service.TranslatorForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : Activity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#FF101216"))
            setPadding(80, 60, 80, 60)
        }

        val title = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        }

        statusView = TextView(this).apply {
            setTextColor(Color.parseColor("#FFB8C2D1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            setPadding(0, 28, 0, 44)
        }

        val toggleBtn = Button(this).apply {
            text = "თარგმნის ჩართვა / გამორთვა"
            isFocusable = true
            isFocusableInTouchMode = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setOnClickListener {
                if (TranslatorBus.state.value == TranslatorState.OFF) {
                    ProjectionRequestActivity.launch(
                        this@MainActivity,
                        ProjectionRequestActivity.MODE_ARMED
                    )
                } else {
                    TranslatorForegroundService.stop(this@MainActivity)
                }
            }
        }

        val probeBtn = Button(this).apply {
            text = "ეტაპი 1 დიაგნოსტიკა"
            isFocusable = true
            isFocusableInTouchMode = true
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setOnClickListener {
                ProjectionRequestActivity.launch(
                    this@MainActivity,
                    ProjectionRequestActivity.MODE_STAGE1_PROBE
                )
            }
        }

        val btnParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = 20
        }

        root.addView(title)
        root.addView(statusView)
        root.addView(toggleBtn, btnParams)
        root.addView(probeBtn, btnParams)
        setContentView(root)

        toggleBtn.requestFocus()

        uiScope.launch {
            combine(
                TranslatorBus.state,
                TranslatorBus.accessibilityBound
            ) { state, a11yBound -> state to a11yBound }.collect { (state, a11yBound) ->
                val audioGranted = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                statusView.text =
                    "მდგომარეობა: $state  |  RECORD_AUDIO: ${if (audioGranted) "OK" else "NO"}  |  " +
                        "Accessibility: ${if (a11yBound) "OK" else "OFF"}"
            }
        }
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }
}

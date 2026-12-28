package ge.gtv.translator.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

const val LOG_TAG = "TvTranslator"

enum class TranslatorState {
    OFF,
    ARMED,
    TRANSLATING,
    AD_PAUSED
}

object TranslatorBus {
    private val _state = MutableStateFlow(TranslatorState.OFF)
    val state: StateFlow<TranslatorState> = _state.asStateFlow()

    private val _foregroundPackage = MutableStateFlow<String?>(null)
    val foregroundPackage: StateFlow<String?> = _foregroundPackage.asStateFlow()

    private val _accessibilityBound = MutableStateFlow(false)
    val accessibilityBound: StateFlow<Boolean> = _accessibilityBound.asStateFlow()

    @Volatile
    var onShowOverlay: ((String) -> Unit)? = null

    @Volatile
    var onForegroundServiceReady: (() -> Unit)? = null

    @Volatile
    var onQueryForegroundPackage: (() -> String?)? = null

    @Volatile
    var projectionRequestStartElapsedMs: Long = 0L

    fun setState(newState: TranslatorState) {
        _state.value = newState
    }

    fun setForegroundPackage(pkg: String?) {
        _foregroundPackage.value = pkg
    }

    fun resolveForegroundPackage(): String? {
        val queried = onQueryForegroundPackage?.invoke()
        if (!queried.isNullOrEmpty()) return queried
        return _foregroundPackage.value
    }

    fun setAccessibilityBound(bound: Boolean) {
        _accessibilityBound.value = bound
    }

    fun showOverlay(message: String) {
        onShowOverlay?.invoke(message)
    }
}

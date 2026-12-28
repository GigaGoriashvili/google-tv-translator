package ge.gtv.translator.capture

/**
 * Pure Kotlin geometric YouTube TV ad detector with 2-frame enter/exit hysteresis.
 * Uses only the UI overlay layer captured by MediaProjection (hardware video layer is black).
 */
class AdVisualDetector(
    private val minTopBlackPct: Float = 98.0f,
    private val minProgressBlackPct: Float = 80.0f,
    private val minBottomEdgeBlackPct: Float = 98.0f,
    private val minBottomCenterBlackPct: Float = 90.0f,
    private val minBottomCenterBlackPctWithYellowOrActive: Float = 65.0f,
    private val minCornerBright: Int = 4,
    private val minCornerYellow: Int = 2,
    private val enterConsecutiveFrames: Int = 2,
    private val exitConsecutiveFrames: Int = 2
) {
    data class AdDecision(
        val isAdFrame: Boolean,
        val isAdActive: Boolean,
        val consecutiveAdFrames: Int,
        val consecutiveClearFrames: Int
    )

    var isAdActive: Boolean = false
        private set

    var consecutiveAdFrames: Int = 0
        private set

    var consecutiveClearFrames: Int = 0
        private set

    fun isAdFrame(
        metrics: ScreenProbeEngine.FrameMetrics,
        currentlyInAd: Boolean = isAdActive
    ): Boolean {
        val topClear = metrics.topBlackPct >= minTopBlackPct
        val progressClear = metrics.progressBlackPct >= minProgressBlackPct
        val bottomEdgeClear = metrics.bottomEdgeBlackPct >= minBottomEdgeBlackPct
        val hasYellow = (metrics.bottomLeftYellowCount + metrics.bottomRightYellowCount) >= minCornerYellow
        val bottomCenterClear = metrics.bottomCenterBlackPct >= minBottomCenterBlackPct ||
            ((currentlyInAd || hasYellow) && metrics.bottomCenterBlackPct >= minBottomCenterBlackPctWithYellowOrActive)
        val leftHasBadge = metrics.bottomLeftBrightCount >= minCornerBright ||
            metrics.bottomLeftYellowCount >= minCornerYellow
        val rightHasBadge = metrics.bottomRightBrightCount >= minCornerBright ||
            metrics.bottomRightYellowCount >= minCornerYellow
        return topClear && progressClear && bottomEdgeClear && bottomCenterClear && leftHasBadge && rightHasBadge
    }

    fun processMetrics(metrics: ScreenProbeEngine.FrameMetrics): AdDecision {
        val adFrame = isAdFrame(metrics, currentlyInAd = isAdActive)
        if (adFrame) {
            consecutiveAdFrames++
            consecutiveClearFrames = 0
            if (!isAdActive && consecutiveAdFrames >= enterConsecutiveFrames) {
                isAdActive = true
            }
        } else {
            consecutiveClearFrames++
            consecutiveAdFrames = 0
            if (isAdActive && consecutiveClearFrames >= exitConsecutiveFrames) {
                isAdActive = false
            }
        }
        return AdDecision(
            isAdFrame = adFrame,
            isAdActive = isAdActive,
            consecutiveAdFrames = consecutiveAdFrames,
            consecutiveClearFrames = consecutiveClearFrames
        )
    }

    fun reset() {
        isAdActive = false
        consecutiveAdFrames = 0
        consecutiveClearFrames = 0
    }
}

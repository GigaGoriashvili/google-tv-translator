package ge.gtv.translator.capture

import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.util.Log
import ge.gtv.translator.core.LOG_TAG
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class ScreenProbeEngine {

    companion object {
        const val WIDTH = 640
        const val HEIGHT = 360
        const val POLL_INTERVAL_MS = 1_200L
        private const val BLACK_THRESHOLD = 18
        private const val BRIGHT_THRESHOLD = 120
        private const val HEARTBEAT_LOG_INTERVAL_FRAMES = 10
    }

    data class FrameMetrics(
        val analysisUs: Long,
        val topBlackPct: Float,
        val progressBlackPct: Float,
        val bottomEdgeBlackPct: Float,
        val bottomCenterBlackPct: Float,
        val bottomLeftBrightCount: Int,
        val bottomRightBrightCount: Int,
        val bottomLeftYellowCount: Int,
        val bottomRightYellowCount: Int
    )

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var pollJob: Job? = null

    fun start(
        projection: MediaProjection,
        scope: CoroutineScope,
        shouldAnalyze: () -> Boolean = { true },
        verboseLog: Boolean = true,
        onMetrics: ((FrameMetrics) -> Unit)? = null
    ) {
        stop()

        val reader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 2)
        val vd = projection.createVirtualDisplay(
            "TvTranslatorProbe",
            WIDTH,
            HEIGHT,
            160,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            null
        )

        imageReader = reader
        virtualDisplay = vd
        Log.i(LOG_TAG, "ScreenProbeEngine started (${WIDTH}x${HEIGHT}, poll=${POLL_INTERVAL_MS}ms, verbose=$verboseLog)")

        pollJob = scope.launch(Dispatchers.Default) {
            var frameCounter = 0
            try {
                while (isActive) {
                    delay(POLL_INTERVAL_MS)
                    val image = try {
                        reader.acquireLatestImage()
                    } catch (e: Exception) {
                        Log.w(LOG_TAG, "acquireLatestImage failed: ${e.message}")
                        null
                    } ?: continue

                    try {
                        if (!shouldAnalyze()) {
                            continue
                        }
                        frameCounter++
                        val plane = image.planes[0]
                        val metrics = analyzeFrame(plane.buffer, plane.rowStride, plane.pixelStride)
                        val hasActivity = metrics.topBlackPct < 99.5f ||
                            metrics.progressBlackPct < 99.5f ||
                            metrics.bottomEdgeBlackPct < 99.5f ||
                            metrics.bottomCenterBlackPct < 99.5f ||
                            metrics.bottomLeftBrightCount > 0 ||
                            metrics.bottomRightBrightCount > 0
                        if (verboseLog || hasActivity || frameCounter % HEARTBEAT_LOG_INTERVAL_FRAMES == 0) {
                            Log.i(
                                LOG_TAG,
                                "ScreenFrame us=${metrics.analysisUs} topBlack=${"%.1f".format(metrics.topBlackPct)}% " +
                                    "progBlack=${"%.1f".format(metrics.progressBlackPct)}% " +
                                    "botEdgeBlack=${"%.1f".format(metrics.bottomEdgeBlackPct)}% " +
                                    "botCtrBlack=${"%.1f".format(metrics.bottomCenterBlackPct)}% " +
                                    "botLBright=${metrics.bottomLeftBrightCount}/y${metrics.bottomLeftYellowCount} " +
                                    "botRBright=${metrics.bottomRightBrightCount}/y${metrics.bottomRightYellowCount}"
                            )
                        }
                        onMetrics?.invoke(metrics)
                    } finally {
                        image.close()
                    }
                }
            } catch (_: CancellationException) {
                // Normal shutdown
            } catch (e: Exception) {
                Log.e(LOG_TAG, "ScreenProbeEngine error: ${e.message}", e)
            }
        }
    }

    private fun isAdYellow(r: Int, g: Int, b: Int): Boolean {
        return r >= 180 && g >= 140 && b <= 95 && (r - b) >= 90 && (g - b) >= 60
    }

    private fun analyzeFrame(
        buffer: java.nio.ByteBuffer,
        rowStride: Int,
        pixelStride: Int
    ): FrameMetrics {
        val startNs = System.nanoTime()

        fun blackPercent(xStartPct: Int, xEndPct: Int, yStartPct: Int, yEndPct: Int): Float {
            val x0 = (WIDTH * xStartPct) / 100
            val x1 = (WIDTH * xEndPct) / 100
            val y0 = (HEIGHT * yStartPct) / 100
            val y1 = (HEIGHT * yEndPct) / 100
            var black = 0
            var total = 0
            var y = y0
            while (y < y1) {
                val rowOff = y * rowStride
                var x = x0
                while (x < x1) {
                    val off = rowOff + x * pixelStride
                    val r = buffer.get(off).toInt() and 0xFF
                    val g = buffer.get(off + 1).toInt() and 0xFF
                    val b = buffer.get(off + 2).toInt() and 0xFF
                    if (r < BLACK_THRESHOLD && g < BLACK_THRESHOLD && b < BLACK_THRESHOLD) {
                        black++
                    }
                    total++
                    x += 4
                }
                y += 4
            }
            return if (total > 0) (black * 100f) / total else 0f
        }

        // Pack (brightCount shl 16) or yellowCount to avoid per-call object allocation.
        fun scanCornerPacked(xStartPct: Int, xEndPct: Int, yStartPct: Int, yEndPct: Int): Int {
            val x0 = (WIDTH * xStartPct) / 100
            val x1 = (WIDTH * xEndPct) / 100
            val y0 = (HEIGHT * yStartPct) / 100
            val y1 = (HEIGHT * yEndPct) / 100
            var bright = 0
            var yellow = 0
            var y = y0
            while (y < y1) {
                val rowOff = y * rowStride
                var x = x0
                while (x < x1) {
                    val off = rowOff + x * pixelStride
                    val r = buffer.get(off).toInt() and 0xFF
                    val g = buffer.get(off + 1).toInt() and 0xFF
                    val b = buffer.get(off + 2).toInt() and 0xFF
                    if (r >= BRIGHT_THRESHOLD || g >= BRIGHT_THRESHOLD || b >= BRIGHT_THRESHOLD) {
                        bright++
                    }
                    if (isAdYellow(r, g, b)) {
                        yellow++
                    }
                    x += 4
                }
                y += 4
            }
            return (bright shl 16) or (yellow and 0xFFFF)
        }

        // Exclude top-right status overlay pill (x > 62%) from topBlack.
        val topBlack = blackPercent(0, 62, 5, 25)
        // Exclude left side (x < 35%) so tall bottom-left QR ad cards do not mask progress bar emptiness.
        val progBlack = blackPercent(35, 95, 64, 68)
        val botEdgeBlack = blackPercent(0, 100, 96, 100)
        val botCenterBlack = blackPercent(40, 60, 86, 95)

        val leftPacked = scanCornerPacked(4, 28, 85, 95)
        val rightPacked = scanCornerPacked(76, 97, 84, 95)

        val elapsedUs = (System.nanoTime() - startNs) / 1_000L
        return FrameMetrics(
            analysisUs = elapsedUs,
            topBlackPct = topBlack,
            progressBlackPct = progBlack,
            bottomEdgeBlackPct = botEdgeBlack,
            bottomCenterBlackPct = botCenterBlack,
            bottomLeftBrightCount = leftPacked ushr 16,
            bottomRightBrightCount = rightPacked ushr 16,
            bottomLeftYellowCount = leftPacked and 0xFFFF,
            bottomRightYellowCount = rightPacked and 0xFFFF
        )
    }

    fun stop() {
        val hadActive = pollJob != null || virtualDisplay != null || imageReader != null
        pollJob?.cancel()
        pollJob = null
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null
        if (hadActive) {
            Log.i(LOG_TAG, "ScreenProbeEngine stopped")
        }
    }
}

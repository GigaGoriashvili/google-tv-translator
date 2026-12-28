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
    }

    data class FrameMetrics(
        val analysisUs: Long,
        val topBlackPct: Float,
        val progressBlackPct: Float,
        val bottomEdgeBlackPct: Float,
        val bottomCenterBlackPct: Float,
        val bottomLeftBrightCount: Int,
        val bottomRightBrightCount: Int
    )

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var pollJob: Job? = null

    fun start(
        projection: MediaProjection,
        scope: CoroutineScope,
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
        Log.i(LOG_TAG, "ScreenProbeEngine started (${WIDTH}x${HEIGHT}, poll=${POLL_INTERVAL_MS}ms)")

        pollJob = scope.launch(Dispatchers.Default) {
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
                        val metrics = analyzeFrame(image.planes[0].buffer, image.planes[0].rowStride, image.planes[0].pixelStride)
                        Log.i(
                            LOG_TAG,
                            "ScreenFrame us=${metrics.analysisUs} topBlack=${"%.1f".format(metrics.topBlackPct)}% " +
                                "progBlack=${"%.1f".format(metrics.progressBlackPct)}% " +
                                "botEdgeBlack=${"%.1f".format(metrics.bottomEdgeBlackPct)}% " +
                                "botCtrBlack=${"%.1f".format(metrics.bottomCenterBlackPct)}% " +
                                "botLBright=${metrics.bottomLeftBrightCount} botRBright=${metrics.bottomRightBrightCount}"
                        )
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

        fun brightCount(xStartPct: Int, xEndPct: Int, yStartPct: Int, yEndPct: Int): Int {
            val x0 = (WIDTH * xStartPct) / 100
            val x1 = (WIDTH * xEndPct) / 100
            val y0 = (HEIGHT * yStartPct) / 100
            val y1 = (HEIGHT * yEndPct) / 100
            var bright = 0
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
                    x += 4
                }
                y += 4
            }
            return bright
        }

        val topBlack = blackPercent(0, 100, 5, 25)
        val progBlack = blackPercent(0, 100, 64, 68)
        val botEdgeBlack = blackPercent(0, 100, 96, 100)
        val botCenterBlack = blackPercent(40, 60, 86, 95)
        val botLBright = brightCount(8, 32, 86, 95)
        val botRBright = brightCount(76, 97, 85, 95)

        val elapsedUs = (System.nanoTime() - startNs) / 1_000L
        return FrameMetrics(
            analysisUs = elapsedUs,
            topBlackPct = topBlack,
            progressBlackPct = progBlack,
            bottomEdgeBlackPct = botEdgeBlack,
            bottomCenterBlackPct = botCenterBlack,
            bottomLeftBrightCount = botLBright,
            bottomRightBrightCount = botRBright
        )
    }

    fun stop() {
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
        Log.i(LOG_TAG, "ScreenProbeEngine stopped")
    }
}

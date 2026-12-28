package ge.gtv.translator.capture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdVisualDetectorTest {

    private fun frame(
        topBlackPct: Float = 100f,
        progressBlackPct: Float = 100f,
        bottomEdgeBlackPct: Float = 100f,
        bottomCenterBlackPct: Float = 100f,
        botLBright: Int = 0,
        botRBright: Int = 0,
        botLYellow: Int = 0,
        botRYellow: Int = 0
    ) = ScreenProbeEngine.FrameMetrics(
        analysisUs = 1_200L,
        topBlackPct = topBlackPct,
        progressBlackPct = progressBlackPct,
        bottomEdgeBlackPct = bottomEdgeBlackPct,
        bottomCenterBlackPct = bottomCenterBlackPct,
        bottomLeftBrightCount = botLBright,
        bottomRightBrightCount = botRBright,
        bottomLeftYellowCount = botLYellow,
        bottomRightYellowCount = botRYellow
    )

    @Test
    fun pureBlackNormalVideoNeverTriggers() {
        val detector = AdVisualDetector()
        repeat(5) {
            val d = detector.processMetrics(frame())
            assertFalse(d.isAdFrame)
            assertFalse(d.isAdActive)
        }
    }

    @Test
    fun ccSubtitlesNeverTrigger() {
        val detector = AdVisualDetector()
        val ccFrame = frame(
            bottomCenterBlackPct = 70f,
            botLBright = 12,
            botRBright = 12,
            botLYellow = 0,
            botRYellow = 0
        )
        repeat(4) {
            val d = detector.processMetrics(ccFrame)
            assertFalse(d.isAdFrame)
            assertFalse(d.isAdActive)
        }
    }

    @Test
    fun realMeasuredGpcPharmacyAdSequenceEntersAndStaysAdPaused() {
        val detector = AdVisualDetector()
        val frames = listOf(
            frame(100.0f, 99.0f, 100.0f, 100.0f, 37, 22, 1, 4),
            frame(100.0f, 93.5f, 100.0f, 100.0f, 37, 19, 1, 3),
            frame(100.0f, 93.5f, 100.0f, 100.0f, 37, 19, 1, 4),
            frame(100.0f, 93.8f, 100.0f, 100.0f, 37, 19, 1, 5),
            frame(100.0f, 100.0f, 100.0f, 79.9f, 37, 14, 1, 0),
            frame(100.0f, 100.0f, 100.0f, 79.9f, 63, 18, 0, 2),
            frame(100.0f, 100.0f, 100.0f, 79.9f, 63, 16, 0, 0),
            frame(100.0f, 100.0f, 100.0f, 79.9f, 63, 17, 0, 0),
            frame(100.0f, 83.6f, 100.0f, 100.0f, 63, 17, 0, 2),
            frame(100.0f, 97.7f, 100.0f, 100.0f, 63, 119, 0, 0)
        )

        val d1 = detector.processMetrics(frames[0])
        assertTrue(d1.isAdFrame)
        assertFalse(d1.isAdActive)

        val d2 = detector.processMetrics(frames[1])
        assertTrue(d2.isAdFrame)
        assertTrue(d2.isAdActive)

        for (i in 2 until frames.size) {
            val d = detector.processMetrics(frames[i])
            assertTrue("Expected AD_PAUSED on frame #$i", d.isAdActive)
        }

        // Two consecutive black frames after the ad finishes exit AD_PAUSED.
        assertTrue(detector.processMetrics(frame()).isAdActive)
        assertFalse(detector.processMetrics(frame()).isAdActive)
    }

    @Test
    fun youtubeOsdMenuNeverTriggers() {
        val detector = AdVisualDetector()
        val osdFrame = frame(
            topBlackPct = 82f,
            progressBlackPct = 55f,
            bottomEdgeBlackPct = 35f,
            botLBright = 40,
            botRBright = 40
        )
        repeat(4) {
            val d = detector.processMetrics(osdFrame)
            assertFalse(d.isAdFrame)
            assertFalse(d.isAdActive)
        }
    }

    @Test
    fun singleCornerWatermarkNeverTriggers() {
        val detector = AdVisualDetector()
        val watermark = frame(botLBright = 0, botRBright = 25, botRYellow = 0)
        repeat(4) {
            val d = detector.processMetrics(watermark)
            assertFalse(d.isAdFrame)
            assertFalse(d.isAdActive)
        }
    }

    @Test
    fun skippableAdWithYellowCountdownEntersOnSecondFrameAndPersistsOnSkipButton() {
        val detector = AdVisualDetector()
        val countdownAd = frame(botLBright = 18, botRBright = 6, botRYellow = 5)
        val skipButtonAd = frame(botLBright = 18, botRBright = 45, botRYellow = 0)

        val d1 = detector.processMetrics(countdownAd)
        assertTrue(d1.isAdFrame)
        assertFalse(d1.isAdActive)

        val d2 = detector.processMetrics(countdownAd)
        assertTrue(d2.isAdFrame)
        assertTrue(d2.isAdActive)

        val d3 = detector.processMetrics(skipButtonAd)
        assertTrue(d3.isAdFrame)
        assertTrue(d3.isAdActive)
    }

    @Test
    fun bumperAndQrBannerAdTriggerAdPaused() {
        val detector = AdVisualDetector()
        // Tall left QR banner leaves progress bar 35..95% completely black.
        val qrAd = frame(progressBlackPct = 100f, botLBright = 120, botRBright = 15, botRYellow = 4)
        detector.processMetrics(qrAd)
        val d2 = detector.processMetrics(qrAd)
        assertTrue(d2.isAdActive)
    }

    @Test
    fun adGapHysteresisBridgesOneBlackFrameAndExitsOnTwo() {
        val detector = AdVisualDetector()
        val adFrame = frame(botLBright = 16, botRBright = 20, botRYellow = 6)
        val blackFrame = frame()

        detector.processMetrics(adFrame)
        assertTrue(detector.processMetrics(adFrame).isAdActive)

        // Single black frame between Ad 1 of 2 and Ad 2 of 2 keeps AD_PAUSED active.
        val gap = detector.processMetrics(blackFrame)
        assertFalse(gap.isAdFrame)
        assertTrue(gap.isAdActive)

        // Next ad resumes streak immediately.
        assertTrue(detector.processMetrics(adFrame).isAdActive)

        // Two consecutive black frames exit AD_PAUSED.
        assertTrue(detector.processMetrics(blackFrame).isAdActive)
        assertFalse(detector.processMetrics(blackFrame).isAdActive)
    }
}

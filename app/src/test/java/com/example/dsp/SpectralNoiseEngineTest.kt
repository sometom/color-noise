package com.example.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

class SpectralNoiseEngineTest {

    @Test
    fun spectralWeightsFollowPowerLawAcrossMinus3ToPlus3() {
        val engine = SpectralNoiseEngine(seed = 12345L)
        val alphas = floatArrayOf(-3.0f, -2.0f, -1.0f, 0.0f, 1.0f, 2.0f, 3.0f)

        // With 16384-point FFT, binHz = 1.465 Hz; k1=400 (~586 Hz) and k2=1600 (~2344 Hz), ratio=4x
        val k1 = 400
        val k2 = 1600
        for (alpha in alphas) {
            val w = engine.computeWeightsForTest(alpha)
            val powerRatio = (w[k1] * w[k1]).toDouble() / (w[k2] * w[k2]).toDouble()
            val measuredAlpha = ln(powerRatio) / ln(4.0)
            assertEquals("Slope mismatch at alpha=$alpha", alpha.toDouble(), measuredAlpha, 0.05)
        }
    }

    @Test
    fun calibratedRmsRemainsConsistentAcrossFullAlphaRange() {
        val engine = SpectralNoiseEngine(seed = 67890L)
        val alphas = floatArrayOf(-3.0f, -2.0f, -1.0f, 0.0f, 1.0f, 2.0f, 3.0f)
        val hop = ShortArray(SpectralNoiseEngine.HOP_SIZE)

        for (alpha in alphas) {
            engine.resetStreamState()
            var sumSq = 0.0
            val numHops = 10
            for (h in 0 until numHops) {
                engine.renderStreamingHop(alpha, hop, 0)
                if (h >= 2) {
                    for (s in hop) {
                        val norm = s / 32767.0
                        sumSq += norm * norm
                    }
                }
            }
            val rms = sqrt(sumSq / ((numHops - 2) * SpectralNoiseEngine.HOP_SIZE))
            assertTrue("Expected RMS near 0.2625 at alpha=$alpha, got $rms", rms in 0.20..0.33)
        }
    }

    @Test
    fun whiteAndBrown20sBuffersHaveZeroShortIntervalAutocorrelation() {
        val engine = SpectralNoiseEngine(seed = 99999L)
        val testLags = intArrayOf(
            3600, 8192, 16_384, 24_000, 48_000,
            120_000, 240_000, 360_000, 456_000
        )
        for (alpha in floatArrayOf(0.0f, 2.0f)) {
            val pcm = engine.generateSeamlessStaticPcm20s(alpha)
            assertEquals(SpectralNoiseEngine.STATIC_SAMPLE_COUNT, pcm.size)
            val durationSec = pcm.size.toDouble() / SpectralNoiseEngine.SAMPLE_RATE
            assertEquals(20.000, durationSec, 0.001)

            for (lag in testLags) {
                val span = pcm.size - lag
                var cross = 0.0
                var e1 = 0.0
                var e2 = 0.0
                for (i in 0 until span) {
                    val x = pcm[i].toDouble()
                    val y = pcm[i + lag].toDouble()
                    cross += x * y
                    e1 += x * x
                    e2 += y * y
                }
                val corr = abs(cross / sqrt(e1 * e2))
                assertTrue("Unexpected correlation $corr at alpha=$alpha lag=$lag", corr < 0.08)
            }
        }

        // Verify Pink (+1.0) wrap-around continuity
        val pink = engine.generateSeamlessStaticPcm20s(1.0f)
        val wrapDelta = abs((pink[0] - pink[pink.lastIndex]) / 32767.0)
        assertTrue("Unexpected large click at 20s wrap-around: $wrapDelta", wrapDelta < 0.85)
    }
}

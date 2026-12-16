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

        // Compare two well-above-cutoff frequencies: k1 = 100 (~586 Hz) and k2 = 400 (~2344 Hz), ratio = 4x
        val k1 = 100
        val k2 = 400
        for (alpha in alphas) {
            val w = engine.computeWeightsForTest(alpha)
            val powerRatio = (w[k1] * w[k1]).toDouble() / (w[k2] * w[k2]).toDouble()
            // Since f2 / f1 = 4, S(f1) / S(f2) should be ~ 4^alpha => log2(ratio) / 2 ~ alpha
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
            val numHops = 20
            for (h in 0 until numHops) {
                engine.renderStreamingHop(alpha, hop, 0)
                if (h >= 2) { // skip initial OLA ramp-in hop
                    for (s in hop) {
                        val norm = s / 32767.0
                        sumSq += norm * norm
                    }
                }
            }
            val rms = sqrt(sumSq / ((numHops - 2) * SpectralNoiseEngine.HOP_SIZE))
            assertTrue("Expected RMS near 0.25 at alpha=$alpha, got $rms", rms in 0.19..0.33)
        }
    }

    @Test
    fun static20sBufferHasExactLengthAndSeamlessWrapAround() {
        val engine = SpectralNoiseEngine(seed = 99999L)
        val pcm = engine.generateSeamlessStaticPcm20s(1.0f)
        assertEquals(SpectralNoiseEngine.STATIC_SAMPLE_COUNT, pcm.size)
        val durationSec = pcm.size.toDouble() / SpectralNoiseEngine.SAMPLE_RATE
        assertEquals(20.48, durationSec, 0.001)

        // Check non-zero energy and reasonable wrap-around difference for pink noise
        var sumSq = 0.0
        for (s in pcm) {
            val norm = s / 32767.0
            sumSq += norm * norm
        }
        val rms = sqrt(sumSq / pcm.size)
        assertTrue("Expected calibrated RMS in 20s buffer, got $rms", rms in 0.19..0.33)

        // Adjacent sample delta at wrap-around should stay well within normal signal excursion
        val wrapDelta = abs((pcm[0] - pcm[pcm.lastIndex]) / 32767.0)
        assertTrue("Unexpected large click at 20s wrap-around: $wrapDelta", wrapDelta < 0.85)
    }
}

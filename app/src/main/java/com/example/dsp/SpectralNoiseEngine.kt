package com.example.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure-Kotlin, zero-dependency spectral colored noise synthesizer.
 *
 * Synthesizes stochastic signals with power spectral density S(f) proportional to 1 / f^alpha
 * across alpha in [-3.0, +3.0].
 *
 * - Streaming mode uses 50% Overlap-Add with a power-complementary Sine (Root-Hann) window
 *   (sin^2 + cos^2 = 1) so uncorrelated frames have strictly constant RMS with zero flutter.
 * - Static 20-second loop mode synthesizes a single continuous 524,288-point (2^19) IFFT
 *   sliced to 480,000 samples (20.000s at 24 kHz) with a single sine/cosine wrap-around blend,
 *   eliminating all internal block boundaries and short-interval correlations.
 */
class SpectralNoiseEngine(seed: Long = System.nanoTime()) {

    companion object {
        const val SAMPLE_RATE = 24_000
        const val FFT_SIZE = 4096
        const val HOP_SIZE = FFT_SIZE / 2 // 2048 samples (~85.3 ms per streaming hop)
        const val HALF_FFT = FFT_SIZE / 2

        // Exact 20.000 seconds at 24 kHz mono = 480,000 samples (960,000 bytes PCM-16, < 1 MiB)
        const val STATIC_SAMPLE_COUNT = 480_000
        private const val STATIC_FFT_SIZE = 1 shl 19 // 524,288-point continuous IFFT
        private const val STATIC_HALF_FFT = STATIC_FFT_SIZE / 2
        private const val STATIC_CROSSFADE_SAMPLES = 4096 // ~170 ms seamless loop splice

        const val MIN_ALPHA = -3.0f
        const val MAX_ALPHA = 3.0f
        private const val SUBSONIC_CUTOFF_HZ = 20.0
        private const val REF_FREQ_HZ = 1000.0
        private const val TARGET_RMS = 0.26f

        fun clampAlpha(alpha: Float): Float = alpha.coerceIn(MIN_ALPHA, MAX_ALPHA)

        fun describeAlpha(alpha: Float): String {
            val a = clampAlpha(alpha)
            return when {
                a <= -2.25f -> "Ultraviolet"
                a <= -1.25f -> "Violet"
                a <= -0.35f -> "Blue"
                a < 0.35f -> "White"
                a < 1.35f -> "Pink"
                a < 2.25f -> "Brown"
                else -> "Sub-Bass"
            }
        }
    }

    // Streaming radix-2 IFFT tables (N = 4096)
    private val bitRev = IntArray(FFT_SIZE)
    private val cosTable = FloatArray(HALF_FFT)
    private val sinTable = FloatArray(HALF_FFT)
    // Power-complementary Sine (Root-Hann) window: w[n]^2 + w[n + N/2]^2 == 1.0 everywhere
    private val sineWindow = FloatArray(FFT_SIZE)

    private val binFreqs = DoubleArray(HALF_FFT + 1)
    private val weights = FloatArray(HALF_FFT + 1)
    private var cachedAlpha = Float.NaN

    // Reusable scratch buffers for zero-GC streaming
    private val real = FloatArray(FFT_SIZE)
    private val imag = FloatArray(FFT_SIZE)
    private val olaTail = FloatArray(HOP_SIZE)

    // SplitMix64 PRNG state (passes BigCrush, zero bit-correlation)
    private var rngState: Long = if (seed != 0L) seed else 0x5E3779B97F4A7C15L

    init {
        val log2N = Integer.numberOfTrailingZeros(FFT_SIZE)
        for (i in 0 until FFT_SIZE) {
            var rev = 0
            var x = i
            for (b in 0 until log2N) {
                rev = (rev shl 1) or (x and 1)
                x = x ushr 1
            }
            bitRev[i] = rev
        }

        val twoPiOverN = 2.0 * PI / FFT_SIZE
        for (i in 0 until HALF_FFT) {
            val angle = twoPiOverN * i
            cosTable[i] = cos(angle).toFloat()
            sinTable[i] = sin(angle).toFloat()
        }

        for (i in 0 until FFT_SIZE) {
            sineWindow[i] = sin(PI * (i + 0.5) / FFT_SIZE).toFloat()
        }

        val binHz = SAMPLE_RATE.toDouble() / FFT_SIZE
        for (k in 0..HALF_FFT) {
            binFreqs[k] = k * binHz
        }
    }

    fun resetStreamState() {
        olaTail.fill(0f)
    }

    /**
     * Synthesizes [HOP_SIZE] (2048) continuous PCM-16 samples in streaming Overlap-Add mode.
     * Uses a power-complementary Sine window so adjacent uncorrelated frames sum to constant power.
     */
    fun renderStreamingHop(alpha: Float, outPcm: ShortArray, offset: Int = 0) {
        updateStreamingWeights(clampAlpha(alpha))
        synthesizeFrameIntoReal()

        for (i in 0 until HOP_SIZE) {
            val windowedHead = real[i] * sineWindow[i]
            val sample = softLimit(olaTail[i] + windowedHead)
            outPcm[offset + i] = floatToPcm16(sample)
            olaTail[i] = real[i + HOP_SIZE] * sineWindow[i + HOP_SIZE]
        }
    }

    /**
     * Synthesizes a 20.000-second (480,000 samples, ~937.5 KB) continuous stochastic noise buffer
     * using a single 524,288-point (2^19) IFFT with a single power-complementary loop splice.
     * Contains zero internal frame boundaries or short-interval repetitions.
     */
    fun generateSeamlessStaticPcm20s(alpha: Float): ShortArray {
        val a = clampAlpha(alpha)
        val n = STATIC_FFT_SIZE
        val halfN = STATIC_HALF_FFT

        val re = FloatArray(n)
        val im = FloatArray(n)

        val binHz = SAMPLE_RATE.toDouble() / n
        val halfAlpha = a.toDouble() * 0.5
        val fMinSq = SUBSONIC_CUTOFF_HZ * SUBSONIC_CUTOFF_HZ

        // First pass: compute exact spectral weights & Parseval total power
        val staticWeights = FloatArray(halfN + 1)
        var powerSum = 0.0
        for (k in 1..halfN) {
            val f = k * binHz
            val fSq = f * f
            val hp = fSq / (fSq + fMinSq)
            val slope = (f / REF_FREQ_HZ).pow(-halfAlpha)
            val mag = hp * slope
            staticWeights[k] = mag.toFloat()
            powerSum += if (k == halfN) mag * mag else 2.0 * mag * mag
        }

        val rawStdPerSample = sqrt(powerSum / n)
        val scale = if (rawStdPerSample > 1e-12) (TARGET_RMS / rawStdPerSample).toFloat() else 1f

        // Fill Hermitian-symmetric complex Gaussian spectrum
        re[0] = 0f
        im[0] = 0f
        var k = 1
        while (k < halfN) {
            val w = staticWeights[k] * scale
            val g = nextGaussianPair()
            val xRe = g.first * w
            val xIm = g.second * w
            re[k] = xRe
            im[k] = xIm
            re[n - k] = xRe
            im[n - k] = -xIm
            k++
        }
        val nyq = nextGaussianPair().first * (staticWeights[halfN] * scale)
        re[halfN] = nyq
        im[halfN] = 0f

        inverseFftLargeInPlace(re, im, n)

        // Slice exact 20.000s (480,000 samples) and blend tail [480_000..484_096) into head [0..4096)
        // using power-complementary sin/cos weights so RMS and continuity remain exact at the 20s seam.
        val pcm = ShortArray(STATIC_SAMPLE_COUNT)
        for (i in 0 until STATIC_CROSSFADE_SAMPLES) {
            val theta = (PI * (i + 0.5)) / (2.0 * STATIC_CROSSFADE_SAMPLES)
            val fadeIn = sin(theta).toFloat()
            val fadeOut = cos(theta).toFloat()
            val blended = re[i] * fadeIn + re[STATIC_SAMPLE_COUNT + i] * fadeOut
            pcm[i] = floatToPcm16(softLimit(blended))
        }
        for (i in STATIC_CROSSFADE_SAMPLES until STATIC_SAMPLE_COUNT) {
            pcm[i] = floatToPcm16(softLimit(re[i]))
        }
        return pcm
    }

    /**
     * Exposes computed magnitude weights for unit tests verifying S(f) ~ 1 / f^alpha.
     */
    internal fun computeWeightsForTest(alpha: Float): FloatArray {
        updateStreamingWeights(clampAlpha(alpha))
        return weights.copyOf()
    }

    private fun updateStreamingWeights(alpha: Float) {
        if (alpha == cachedAlpha) return
        cachedAlpha = alpha

        val halfAlpha = alpha.toDouble() * 0.5
        val fMinSq = SUBSONIC_CUTOFF_HZ * SUBSONIC_CUTOFF_HZ
        weights[0] = 0f

        var powerSum = 0.0
        for (k in 1..HALF_FFT) {
            val f = binFreqs[k]
            val fSq = f * f
            val hp = fSq / (fSq + fMinSq)
            val slope = (f / REF_FREQ_HZ).pow(-halfAlpha)
            val mag = hp * slope
            weights[k] = mag.toFloat()
            powerSum += if (k == HALF_FFT) mag * mag else 2.0 * mag * mag
        }

        // Sine window with 50% overlap satisfies w[n]^2 + w[n + N/2]^2 == 1.0 identically (gain = 1.0)
        val rawStdPerSample = sqrt(powerSum / FFT_SIZE)
        val scale = if (rawStdPerSample > 1e-12) (TARGET_RMS / rawStdPerSample).toFloat() else 1f

        for (k in 1..HALF_FFT) {
            weights[k] *= scale
        }
    }

    private fun synthesizeFrameIntoReal() {
        real[0] = 0f
        imag[0] = 0f

        var k = 1
        while (k < HALF_FFT) {
            val g1 = nextGaussianPair()
            val re = g1.first * weights[k]
            val im = g1.second * weights[k]
            real[k] = re
            imag[k] = im
            real[FFT_SIZE - k] = re
            imag[FFT_SIZE - k] = -im
            k++
        }

        val nyq = nextGaussianPair().first * weights[HALF_FFT]
        real[HALF_FFT] = nyq
        imag[HALF_FFT] = 0f

        inverseFftSmallInPlace()
    }

    private fun inverseFftSmallInPlace() {
        for (i in 0 until FFT_SIZE) {
            val j = bitRev[i]
            if (i < j) {
                val tr = real[i]
                real[i] = real[j]
                real[j] = tr
                val ti = imag[i]
                imag[i] = imag[j]
                imag[j] = ti
            }
        }

        var halfSize = 1
        while (halfSize < FFT_SIZE) {
            val step = FFT_SIZE / (halfSize shl 1)
            var i = 0
            while (i < FFT_SIZE) {
                var tableIdx = 0
                for (j in 0 until halfSize) {
                    val evenIdx = i + j
                    val oddIdx = evenIdx + halfSize
                    val c = cosTable[tableIdx]
                    val s = sinTable[tableIdx]

                    val oRe = real[oddIdx]
                    val oIm = imag[oddIdx]
                    val tRe = oRe * c - oIm * s
                    val tIm = oRe * s + oIm * c

                    real[oddIdx] = real[evenIdx] - tRe
                    imag[oddIdx] = imag[evenIdx] - tIm
                    real[evenIdx] += tRe
                    imag[evenIdx] += tIm

                    tableIdx += step
                }
                i += (halfSize shl 1)
            }
            halfSize = halfSize shl 1
        }

        val norm = (1.0 / sqrt(2.0 * FFT_SIZE)).toFloat()
        for (i in 0 until FFT_SIZE) {
            real[i] *= norm
        }
    }

    private fun inverseFftLargeInPlace(re: FloatArray, im: FloatArray, n: Int) {
        val log2N = Integer.numberOfTrailingZeros(n)
        for (i in 0 until n) {
            val j = Integer.reverse(i) ushr (32 - log2N)
            if (i < j) {
                val tr = re[i]
                re[i] = re[j]
                re[j] = tr
                val ti = im[i]
                im[i] = im[j]
                im[j] = ti
            }
        }

        var halfSize = 1
        while (halfSize < n) {
            val fullSize = halfSize shl 1
            val angleStep = (2.0 * PI) / fullSize
            val wStepRe = cos(angleStep)
            val wStepIm = sin(angleStep)

            var i = 0
            while (i < n) {
                var wRe = 1.0
                var wIm = 0.0
                for (j in 0 until halfSize) {
                    val evenIdx = i + j
                    val oddIdx = evenIdx + halfSize
                    val c = wRe.toFloat()
                    val s = wIm.toFloat()

                    val oRe = re[oddIdx]
                    val oIm = im[oddIdx]
                    val tRe = oRe * c - oIm * s
                    val tIm = oRe * s + oIm * c

                    re[oddIdx] = re[evenIdx] - tRe
                    im[oddIdx] = im[evenIdx] - tIm
                    re[evenIdx] += tRe
                    im[evenIdx] += tIm

                    val nextRe = wRe * wStepRe - wIm * wStepIm
                    wIm = wRe * wStepIm + wIm * wStepRe
                    wRe = nextRe
                }
                i += fullSize
            }
            halfSize = fullSize
        }

        val norm = (1.0 / sqrt(2.0 * n)).toFloat()
        for (i in 0 until n) {
            re[i] *= norm
        }
    }

    private fun nextUniform(): Double {
        rngState += 0x5E3779B97F4A7C15L
        var z = rngState
        z = (z xor (z ushr 30)) * (-4658895280553007687L)
        z = (z xor (z ushr 27)) * (-7723592293110705685L)
        z = z xor (z ushr 31)
        return ((z ushr 11) + 0.5) * (1.0 / 9007199254740992.0)
    }

    private fun nextGaussianPair(): Pair<Float, Float> {
        val u1 = nextUniform().coerceAtLeast(1e-12)
        val u2 = nextUniform()
        val r = sqrt(-2.0 * ln(u1))
        val theta = 2.0 * PI * u2
        return Pair((r * cos(theta)).toFloat(), (r * sin(theta)).toFloat())
    }

    private fun softLimit(x: Float): Float {
        val absX = if (x < 0f) -x else x
        if (absX <= 0.75f) return x
        val excess = (absX - 0.75f) / 0.24f
        val limited = 0.75f + 0.24f * tanh(excess.toDouble()).toFloat()
        return if (x < 0f) -limited else limited
    }

    private fun floatToPcm16(x: Float): Short {
        val clamped = x.coerceIn(-0.999f, 0.999f)
        return (clamped * 32767f).toInt().toShort()
    }
}

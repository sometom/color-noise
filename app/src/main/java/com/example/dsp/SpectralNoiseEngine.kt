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
 * across alpha in [-3.0, +3.0] using a radix-2 Cooley-Tukey FFT and 50% Hann-windowed
 * Overlap-Add (OLA).
 */
class SpectralNoiseEngine(seed: Long = System.nanoTime()) {

    companion object {
        const val SAMPLE_RATE = 24_000
        const val FFT_SIZE = 4096
        const val HOP_SIZE = FFT_SIZE / 2 // 2048 samples (~85.3 ms per frame)
        const val HALF_FFT = FFT_SIZE / 2

        // 240 hops * 2048 = 491,520 samples = 20.48 seconds at 24 kHz mono (~960 KB PCM)
        const val STATIC_HOPS = 240
        const val STATIC_SAMPLE_COUNT = STATIC_HOPS * HOP_SIZE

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

    // Precomputed twiddle factors and bit-reversal table for fast zero-allocation radix-2 IFFT
    private val bitRev = IntArray(FFT_SIZE)
    private val cosTable = FloatArray(HALF_FFT)
    private val sinTable = FloatArray(HALF_FFT)
    private val hannWindow = FloatArray(FFT_SIZE)

    // Precomputed frequency array for bins [0..HALF_FFT]
    private val binFreqs = DoubleArray(HALF_FFT + 1)
    private val weights = FloatArray(HALF_FFT + 1)
    private var cachedAlpha = Float.NaN
    private var cachedRmsScale = 1f

    // Reusable scratch buffers for zero-GC streaming
    private val real = FloatArray(FFT_SIZE)
    private val imag = FloatArray(FFT_SIZE)
    private val olaTail = FloatArray(HOP_SIZE)

    // Fast XorShift64* PRNG state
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
            hannWindow[i] = (0.5 * (1.0 - cos(twoPiOverN * i))).toFloat()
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
     * Changing [alpha] mid-stream crossfades naturally over one hop with zero clicks.
     */
    fun renderStreamingHop(alpha: Float, outPcm: ShortArray, offset: Int = 0) {
        updateSpectralWeights(clampAlpha(alpha))
        synthesizeFrameIntoReal()

        for (i in 0 until HOP_SIZE) {
            val windowedHead = real[i] * hannWindow[i]
            val sample = softLimit(olaTail[i] + windowedHead)
            outPcm[offset + i] = floatToPcm16(sample)
            olaTail[i] = real[i + HOP_SIZE] * hannWindow[i + HOP_SIZE]
        }
    }

    /**
     * Synthesizes a 20.48-second (491,520 samples, ~960 KB) seamless circular Overlap-Add PCM-16 buffer.
     * Wrapping modulo [STATIC_SAMPLE_COUNT] ensures sample[last] transitions into sample[0] seamlessly.
     */
    fun generateSeamlessStaticPcm20s(alpha: Float): ShortArray {
        updateSpectralWeights(clampAlpha(alpha))
        val accum = FloatArray(STATIC_SAMPLE_COUNT)

        var hopStart = 0
        for (h in 0 until STATIC_HOPS) {
            synthesizeFrameIntoReal()
            for (i in 0 until FFT_SIZE) {
                var idx = hopStart + i
                if (idx >= STATIC_SAMPLE_COUNT) idx -= STATIC_SAMPLE_COUNT
                accum[idx] += real[i] * hannWindow[i]
            }
            hopStart += HOP_SIZE
        }

        val pcm = ShortArray(STATIC_SAMPLE_COUNT)
        for (i in 0 until STATIC_SAMPLE_COUNT) {
            pcm[i] = floatToPcm16(softLimit(accum[i]))
        }
        return pcm
    }

    /**
     * Exposes computed magnitude weights for unit tests verifying S(f) ~ 1 / f^alpha.
     */
    internal fun computeWeightsForTest(alpha: Float): FloatArray {
        updateSpectralWeights(clampAlpha(alpha))
        return weights.copyOf()
    }

    private fun updateSpectralWeights(alpha: Float) {
        if (alpha == cachedAlpha) return
        cachedAlpha = alpha

        val halfAlpha = alpha.toDouble() * 0.5
        val fMinSq = SUBSONIC_CUTOFF_HZ * SUBSONIC_CUTOFF_HZ
        weights[0] = 0f

        var powerSum = 0.0
        for (k in 1..HALF_FFT) {
            val f = binFreqs[k]
            val fSq = f * f
            // 2nd-order Butterworth sub-sonic high-pass prevents DC/infrasonic blowup at alpha=+3
            val hp = fSq / (fSq + fMinSq)
            val slope = (f / REF_FREQ_HZ).pow(-halfAlpha)
            val mag = hp * slope
            weights[k] = mag.toFloat()
            // Each interior bin contributes 2 * mag^2 (positive + negative freq); Nyquist contributes mag^2
            powerSum += if (k == HALF_FFT) mag * mag else 2.0 * mag * mag
        }

        // For Hann window with 50% overlap, E[sum w^2] = 0.75 across every sample => scale for TARGET_RMS
        val hannGainCorrection = 1.0 / sqrt(0.75)
        val rawStdPerSample = sqrt(powerSum / FFT_SIZE)
        val scale = if (rawStdPerSample > 1e-12) {
            (TARGET_RMS * hannGainCorrection / rawStdPerSample).toFloat()
        } else {
            1f
        }
        cachedRmsScale = scale

        for (k in 1..HALF_FFT) {
            weights[k] *= scale
        }
    }

    private fun synthesizeFrameIntoReal() {
        real[0] = 0f
        imag[0] = 0f

        // Complex Gaussian white spectrum shaped by weights[k] with Hermitian symmetry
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

        // Nyquist bin is purely real
        val nyq = nextGaussianPair().first * weights[HALF_FFT]
        real[HALF_FFT] = nyq
        imag[HALF_FFT] = 0f

        inverseFftInPlace()
    }

    /**
     * In-place radix-2 inverse FFT scaled by 1 / sqrt(N) -> actually 1 / N?
     *Wait: our Parseval powerSum used E[|X_k|^2] = 2 * mag^2 per complex Gaussian pair (E[g_re^2 + g_im^2] = 2)!
     * With IFFT x[n] = (1/N) sum X[k] e^{+j 2pi kn / N}, E[x[n]^2] = (1/N^2) sum E[|X[k]|^2].
     * So we divide by FFT_SIZE (standard IFFT) and multiply weights by sqrt(FFT_SIZE) — OR divide by sqrt(FFT_SIZE) here!
     * Dividing by FFT_SIZE/sqrt(FFT_SIZE) = sqrt(FFT_SIZE) during inverseFftInPlace matches rawStdPerSample = sqrt(powerSum / FFT_SIZE)
     * when E[g_re^2] = 1 (so E[|g|^2] = 2 => variance factor sqrt(2) absorbed!).
     */
    private fun inverseFftInPlace() {
        // Bit-reversal permutation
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
                    val s = sinTable[tableIdx] // +sin for IFFT (+j 2pi kn / N)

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

        // Scale by 1 / (sqrt(FFT_SIZE) * sqrt(2)) so E[x^2] = (1/N) * sum(weights^2)
        //Wait: E[g_re^2] = 1, E[g_im^2] = 1 -> E[|X_k|^2] = 2 * w_k^2.
        // In unnormalized IFFT sum: E[|sum|^2] = sum_{k=1}^{N/2-1} 2 * (2 * w_k^2) + w_{N/2}^2?
        // Careful! X[k] and X[N-k] are conjugates, so X[k]e^{iθ} + X[N-k]e^{-iθ} = 2 Re(X[k] e^{iθ}) = 2(a cosθ - b sinθ).
        // E[(2(a cosθ - b sinθ))^2] = 4 (cos^2 + sin^2) w_k^2 = 4 w_k^2!
        // Summing over k=1..N/2-1 gives sum 4 w_k^2 = 2 * powerSum (since powerSum summed 2 w_k^2)!
        // Dividing by sqrt(2 * FFT_SIZE) gives exact variance = powerSum / FFT_SIZE!
        val norm = (1.0 / sqrt(2.0 * FFT_SIZE)).toFloat()
        for (i in 0 until FFT_SIZE) {
            real[i] *= norm
        }
    }

    private fun nextUniform(): Double {
        var z = rngState
        z = z xor (z shl 13)
        z = z xor (z ushr 7)
        z = z xor (z shl 17)
        rngState = z
        // Map top 53 bits to (0, 1)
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
        // Linear up to 0.75, smooth tanh knee above 0.75 to avoid hard digital clipping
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

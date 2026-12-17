package com.example.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.example.dsp.SpectralNoiseEngine
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Hybrid battery-optimized audio engine (Mode A):
 * 1. Streams low-latency Overlap-Add frames immediately while alpha is being tuned.
 * 2. After 1.5s of idle tuning, generates a 20.00-second (~937.5 KB) seamless continuous IFFT buffer
 *    and switches to AudioTrack.MODE_STATIC infinite hardware looping so the CPU thread stops
 *    completely while the phone is locked.
 * 3. Implements deterministic 125% boost via AudioTrack gain (0.80f normal vs 1.00f boosted on
 *    0.2625f RMS PCM) so it works identically on every Android device, frequency band, and mode.
 */
class HybridNoisePlayer(
    private val onStateChanged: (isPlaying: Boolean, isStaticLoop: Boolean, boostActive: Boolean) -> Unit
) {

    companion object {
        private const val NORMAL_VOLUME = 0.80f // 0.80 * 0.2625 = 0.210 RMS
        private const val BOOST_VOLUME = 1.00f  // 1.00 * 0.2625 = 0.2625 RMS (exact 125%)
        private const val STATIC_HANDOFF_DELAY_MS = 1_500L
    }

    private val engine = SpectralNoiseEngine()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private val playing = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private val targetAlpha = AtomicReference(2.0f)
    private var generationId = 0L

    private var streamTrack: AudioTrack? = null
    private var staticTrack: AudioTrack? = null
    private var streamThread: Thread? = null
    private var staticWorkerThread: Thread? = null

    @Volatile
    private var streamShouldRun = false

    @Volatile
    private var staticLoopActive = false

    @Volatile
    private var boostEnabled = false

    private val handoffRunnable = Runnable {
        if (!released.get() && playing.get()) {
            beginStaticHandoff()
        }
    }

    fun startOrUpdate(alpha: Float, shouldPlay: Boolean) {
        if (released.get()) return
        val clamped = SpectralNoiseEngine.clampAlpha(alpha)
        targetAlpha.set(clamped)

        if (!shouldPlay) {
            pause()
            return
        }

        val wasPlaying = playing.getAndSet(true)
        synchronized(lock) {
            generationId++
        }

        mainHandler.removeCallbacks(handoffRunnable)

        if (!wasPlaying || staticLoopActive || streamTrack == null) {
            switchToStreamingMode()
        }

        mainHandler.postDelayed(handoffRunnable, STATIC_HANDOFF_DELAY_MS)
        notifyListener()
    }

    fun setBoostEnabled(enabled: Boolean) {
        boostEnabled = enabled
        val gain = currentGain()
        synchronized(lock) {
            runCatching { streamTrack?.setVolume(gain) }
            runCatching { staticTrack?.setVolume(gain) }
        }
        notifyListener()
    }

    fun pause() {
        mainHandler.removeCallbacks(handoffRunnable)
        playing.set(false)
        synchronized(lock) {
            generationId++
        }
        stopAllTracks()
        notifyListener()
    }

    fun release() {
        released.set(true)
        pause()
    }

    fun isPlaying(): Boolean = playing.get()
    fun isStaticLoopActive(): Boolean = staticLoopActive
    fun isBoostEnabled(): Boolean = boostEnabled

    private fun currentGain(): Float = if (boostEnabled) BOOST_VOLUME else NORMAL_VOLUME

    private fun switchToStreamingMode() {
        stopAllTracks()
        engine.resetStreamState()
        staticLoopActive = false

        val minBufBytes = AudioTrack.getMinBufferSize(
            SpectralNoiseEngine.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(SpectralNoiseEngine.HOP_SIZE * 2)

        val streamBufBytes = maxOf(minBufBytes, SpectralNoiseEngine.HOP_SIZE * 2 * 2)
        val track = buildAudioTrack(
            mode = AudioTrack.MODE_STREAM,
            bufferSizeBytes = streamBufBytes
        )

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return
        }

        track.setVolume(currentGain())
        synchronized(lock) {
            streamTrack = track
        }

        track.play()
        streamShouldRun = true
        val myGen = synchronized(lock) { generationId }

        val worker = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val hopBuf = ShortArray(SpectralNoiseEngine.HOP_SIZE)
            while (streamShouldRun && playing.get() && !released.get()) {
                val activeTrack = synchronized(lock) {
                    if (generationId != myGen && staticLoopActive) null else streamTrack
                } ?: break

                engine.renderStreamingHop(targetAlpha.get(), hopBuf, 0)
                val written = activeTrack.write(hopBuf, 0, hopBuf.size, AudioTrack.WRITE_BLOCKING)
                if (written < 0) {
                    break
                }
            }
        }, "SpectralNoiseStream")
        streamThread = worker
        worker.start()
    }

    private fun beginStaticHandoff() {
        val alphaSnapshot = targetAlpha.get()
        val genSnapshot = synchronized(lock) { generationId }

        val builder = Thread({
            val staticEngine = SpectralNoiseEngine()
            val pcm20s = staticEngine.generateSeamlessStaticPcm20s(alphaSnapshot)

            if (released.get() || !playing.get()) return@Thread
            synchronized(lock) {
                if (generationId != genSnapshot) return@Thread
            }

            val byteSize = pcm20s.size * 2
            val candidateTrack = buildAudioTrack(
                mode = AudioTrack.MODE_STATIC,
                bufferSizeBytes = byteSize
            )

            if (candidateTrack.state != AudioTrack.STATE_INITIALIZED) {
                candidateTrack.release()
                return@Thread
            }

            val written = candidateTrack.write(pcm20s, 0, pcm20s.size)
            val loopStatus = if (written == pcm20s.size) {
                candidateTrack.setLoopPoints(0, pcm20s.size, -1)
            } else {
                AudioTrack.ERROR
            }

            if (loopStatus != AudioTrack.SUCCESS) {
                candidateTrack.release()
                return@Thread
            }

            candidateTrack.setVolume(currentGain())

            synchronized(lock) {
                if (released.get() || !playing.get() || generationId != genSnapshot) {
                    candidateTrack.release()
                    return@Thread
                }

                candidateTrack.play()
                val oldStream = streamTrack

                streamShouldRun = false
                streamTrack = null
                staticTrack = candidateTrack
                staticLoopActive = true

                runCatching { oldStream?.pause() }
                runCatching { oldStream?.flush() }
                runCatching { oldStream?.release() }
            }

            notifyListener()
        }, "SpectralStaticBuilder")
        staticWorkerThread = builder
        builder.start()
    }

    private fun buildAudioTrack(mode: Int, bufferSizeBytes: Int): AudioTrack {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(SpectralNoiseEngine.SAMPLE_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val builder = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufferSizeBytes)
            .setTransferMode(mode)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && mode == AudioTrack.MODE_STREAM) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_POWER_SAVING)
        }

        return builder.build()
    }

    private fun stopAllTracks() {
        streamShouldRun = false
        val oldThread: Thread?
        val oldStream: AudioTrack?
        val oldStatic: AudioTrack?

        synchronized(lock) {
            oldThread = streamThread
            streamThread = null
            oldStream = streamTrack
            streamTrack = null
            oldStatic = staticTrack
            staticTrack = null
            staticLoopActive = false
        }

        runCatching { oldStream?.pause() }
        runCatching { oldStream?.flush() }
        runCatching { oldStream?.release() }
        runCatching { oldStatic?.pause() }
        runCatching { oldStatic?.stop() }
        runCatching { oldStatic?.release() }
        runCatching { oldThread?.join(200) }
    }

    private fun notifyListener() {
        mainHandler.post {
            onStateChanged(playing.get(), staticLoopActive, boostEnabled)
        }
    }
}

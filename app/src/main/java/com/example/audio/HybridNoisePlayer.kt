package com.example.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.audiofx.LoudnessEnhancer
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
 * 3. Supports instant toggling of 125% extra loudness (+194 mB) via LoudnessEnhancer.
 */
class HybridNoisePlayer(
    private val onStateChanged: (isPlaying: Boolean, isStaticLoop: Boolean, boostActive: Boolean) -> Unit
) {

    companion object {
        // 20 * log10(1.25) = 1.9382 dB = 194 millibels (125% linear amplitude boost)
        private const val BOOST_TARGET_GAIN_MB = 194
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
    private var activeEnhancer: LoudnessEnhancer? = null
    private var activeSessionId: Int? = null
    private var streamThread: Thread? = null
    private var staticWorkerThread: Thread? = null

    @Volatile
    private var streamShouldRun = false

    @Volatile
    private var staticLoopActive = false

    @Volatile
    private var boostEnabled = false

    @Volatile
    private var boostActive = false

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
        var toRelease: LoudnessEnhancer? = null
        synchronized(lock) {
            if (enabled) {
                val existing = activeEnhancer
                if (existing != null) {
                    val applied = runCatching {
                        existing.setTargetGain(BOOST_TARGET_GAIN_MB)
                        existing.enabled = true
                    }.isSuccess
                    boostActive = applied
                } else {
                    val sid = activeSessionId
                    val created = if (sid != null) attachLoudnessBoost(sid) else null
                    activeEnhancer = created
                    boostActive = created != null
                }
            } else {
                toRelease = activeEnhancer
                activeEnhancer = null
                boostActive = false
            }
        }
        runCatching {
            toRelease?.enabled = false
            toRelease?.release()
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
    fun isBoostActive(): Boolean = boostActive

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

        val enhancer = if (boostEnabled) attachLoudnessBoost(track.audioSessionId) else null
        synchronized(lock) {
            streamTrack = track
            activeSessionId = track.audioSessionId
            activeEnhancer = enhancer
            boostActive = boostEnabled && enhancer != null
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

            val newEnhancer = if (boostEnabled) attachLoudnessBoost(candidateTrack.audioSessionId) else null

            synchronized(lock) {
                if (released.get() || !playing.get() || generationId != genSnapshot) {
                    newEnhancer?.release()
                    candidateTrack.release()
                    return@Thread
                }

                candidateTrack.play()
                val oldStream = streamTrack
                val oldEnhancer = activeEnhancer

                streamShouldRun = false
                streamTrack = null
                staticTrack = candidateTrack
                activeSessionId = candidateTrack.audioSessionId
                activeEnhancer = newEnhancer
                staticLoopActive = true
                boostActive = boostEnabled && newEnhancer != null

                runCatching { oldStream?.pause() }
                runCatching { oldStream?.flush() }
                runCatching { oldStream?.release() }
                runCatching {
                    oldEnhancer?.enabled = false
                    oldEnhancer?.release()
                }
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

    private fun attachLoudnessBoost(audioSessionId: Int): LoudnessEnhancer? {
        return runCatching {
            LoudnessEnhancer(audioSessionId).apply {
                setTargetGain(BOOST_TARGET_GAIN_MB)
                enabled = true
            }
        }.getOrNull()
    }

    private fun stopAllTracks() {
        streamShouldRun = false
        val oldThread: Thread?
        val oldStream: AudioTrack?
        val oldStatic: AudioTrack?
        val oldEnhancer: LoudnessEnhancer?

        synchronized(lock) {
            oldThread = streamThread
            streamThread = null
            oldStream = streamTrack
            streamTrack = null
            oldStatic = staticTrack
            staticTrack = null
            activeSessionId = null
            oldEnhancer = activeEnhancer
            activeEnhancer = null
            staticLoopActive = false
            boostActive = false
        }

        runCatching { oldStream?.pause() }
        runCatching { oldStream?.flush() }
        runCatching { oldStream?.release() }
        runCatching { oldStatic?.pause() }
        runCatching { oldStatic?.stop() }
        runCatching { oldStatic?.release() }
        runCatching {
            oldEnhancer?.enabled = false
            oldEnhancer?.release()
        }
        runCatching { oldThread?.join(200) }
    }

    private fun notifyListener() {
        mainHandler.post {
            onStateChanged(playing.get(), staticLoopActive, boostActive)
        }
    }
}

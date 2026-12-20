package com.example.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.dsp.SpectralNoiseEngine
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

enum class PlaybackMode {
    PAUSED,
    LIVE,
    STATIC_LOOP,
    BUFFERED_LOOP
}

/**
 * Hybrid battery-optimized audio engine (Mode A) with hard battery-safety failsafes:
 * 1. Streams low-latency Overlap-Add frames immediately while alpha is being tuned.
 * 2. After 1.5s of idle tuning, generates a 20.00-second (~937.5 KB) seamless continuous IFFT buffer
 *    and hands off to AudioTrack.MODE_STATIC infinite hardware looping so the CPU thread stops
 *    completely while the phone is locked.
 * 3. If AudioFlinger's shared-memory heap rejects allocating the 960 KB static track alongside the
 *    open streaming track, releases the streaming track first and retries MODE_STATIC.
 * 4. If the device still refuses a 960 KB MODE_STATIC buffer, loops the pre-rendered 20s PCM
 *    buffer via a deep-buffer MODE_STREAM track (zero FFT CPU).
 * 5. Hard battery failsafes:
 *    - 12-second live-mode watchdog auto-pauses if handoff never completes.
 *    - AudioTrack.write() errors or repeated zero-byte writes back off and auto-pause to prevent
 *      busy-spinning CPU cores.
 *    - Any unexpected exception or AudioTrack init failure releases all tracks and drops cleanly
 *      to PAUSED so the device can sleep.
 */
class HybridNoisePlayer(
    private val onStateChanged: (isPlaying: Boolean, mode: PlaybackMode, errorNote: String?) -> Unit
) {

    companion object {
        private const val TAG = "HybridNoisePlayer"
        private const val STATIC_HANDOFF_DELAY_MS = 1_500L
        private const val LIVE_WATCHDOG_TIMEOUT_MS = 12_000L
        private const val BUFFERED_CHUNK_SHORTS = 8_192
        private const val MAX_CONSECUTIVE_WRITE_FAILURES = 5
        private const val ZERO_WRITE_BACKOFF_MS = 20L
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
    private var currentMode = PlaybackMode.PAUSED

    @Volatile
    private var lastErrorNote: String? = null

    private val handoffRunnable = Runnable {
        if (!released.get() && playing.get()) {
            beginStaticHandoff()
        }
    }

    private val watchdogRunnable = Runnable {
        val gen = synchronized(lock) { generationId }
        if (!released.get() && playing.get() && currentMode == PlaybackMode.LIVE) {
            Log.w(TAG, "Live mode exceeded ${LIVE_WATCHDOG_TIMEOUT_MS}ms watchdog; auto-pausing to save battery")
            failAndPause(gen, "Safety stop")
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

        lastErrorNote = null
        val wasPlaying = playing.getAndSet(true)
        synchronized(lock) {
            generationId++
        }

        cancelTimers()

        if (!wasPlaying || currentMode != PlaybackMode.LIVE || streamTrack == null) {
            val started = switchToStreamingMode()
            if (!started) {
                return
            }
        }

        mainHandler.postDelayed(handoffRunnable, STATIC_HANDOFF_DELAY_MS)
        mainHandler.postDelayed(watchdogRunnable, LIVE_WATCHDOG_TIMEOUT_MS)
        notifyListener()
    }

    fun pause() {
        cancelTimers()
        playing.set(false)
        lastErrorNote = null
        synchronized(lock) {
            generationId++
        }
        stopAllTracks()
        currentMode = PlaybackMode.PAUSED
        notifyListener()
    }

    fun release() {
        released.set(true)
        cancelTimers()
        playing.set(false)
        lastErrorNote = null
        synchronized(lock) {
            generationId++
        }
        stopAllTracks()
        currentMode = PlaybackMode.PAUSED
    }

    private fun cancelTimers() {
        mainHandler.removeCallbacks(handoffRunnable)
        mainHandler.removeCallbacks(watchdogRunnable)
    }

    private fun failAndPauseOnMain(genSnapshot: Long, note: String) {
        mainHandler.post {
            failAndPause(genSnapshot, note)
        }
    }

    private fun failAndPause(genSnapshot: Long, note: String) {
        val shouldAbort = synchronized(lock) {
            if (released.get() || generationId != genSnapshot || !playing.get()) {
                false
            } else {
                generationId++
                true
            }
        }
        if (!shouldAbort) return

        cancelTimers()
        playing.set(false)
        stopAllTracks()
        currentMode = PlaybackMode.PAUSED
        lastErrorNote = note
        notifyListener()
    }

    private fun switchToStreamingMode(): Boolean {
        stopAllTracks()
        engine.resetStreamState()
        currentMode = PlaybackMode.LIVE

        val failGen = synchronized(lock) { generationId }
        val track = runCatching {
            val minBufBytes = AudioTrack.getMinBufferSize(
                SpectralNoiseEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(SpectralNoiseEngine.HOP_SIZE * 2)

            val streamBufBytes = maxOf(minBufBytes, SpectralNoiseEngine.HOP_SIZE * 2 * 2)
            // Avoid deep-buffer power-saving mode on the short-lived tuning track so it doesn't
            // consume AudioFlinger's 1 MiB client heap needed by the 960 KB MODE_STATIC handoff.
            buildAudioTrack(
                mode = AudioTrack.MODE_STREAM,
                bufferSizeBytes = streamBufBytes,
                powerSaving = false
            )
        }.onFailure { err ->
            Log.w(TAG, "Live streaming AudioTrack build threw exception", err)
        }.getOrNull()

        if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
            Log.w(TAG, "Live streaming AudioTrack failed to initialize (state=${track?.state})")
            runCatching { track?.release() }
            failAndPause(failGen, "Audio unavailable")
            return false
        }

        val myGen = synchronized(lock) {
            streamTrack = track
            generationId
        }

        val playOk = runCatching { track.play() }.isSuccess
        if (!playOk) {
            Log.w(TAG, "Live streaming AudioTrack.play() failed")
            failAndPause(myGen, "Audio unavailable")
            return false
        }

        streamShouldRun = true

        val worker = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            val hopBuf = ShortArray(SpectralNoiseEngine.HOP_SIZE)
            var consecutiveFailures = 0
            try {
                while (streamShouldRun && playing.get() && !released.get()) {
                    val activeTrack = synchronized(lock) {
                        if (generationId != myGen || currentMode != PlaybackMode.LIVE) null else streamTrack
                    } ?: break

                    engine.renderStreamingHop(targetAlpha.get(), hopBuf, 0)
                    val written = activeTrack.write(hopBuf, 0, hopBuf.size, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        Log.w(TAG, "Live AudioTrack.write() error=$written; auto-pausing")
                        failAndPauseOnMain(myGen, "Safety stop")
                        break
                    } else if (written == 0) {
                        consecutiveFailures++
                        if (consecutiveFailures >= MAX_CONSECUTIVE_WRITE_FAILURES) {
                            Log.w(TAG, "Live AudioTrack.write() stalled ($consecutiveFailures zeros); auto-pausing")
                            failAndPauseOnMain(myGen, "Safety stop")
                            break
                        }
                        Thread.sleep(ZERO_WRITE_BACKOFF_MS)
                    } else {
                        consecutiveFailures = 0
                    }
                }
            } catch (t: Throwable) {
                if (isGenerationActive(myGen)) {
                    Log.w(TAG, "Live stream worker failed; auto-pausing", t)
                    failAndPauseOnMain(myGen, "Safety stop")
                }
            }
        }, "SpectralNoiseStream")
        synchronized(lock) {
            streamThread = worker
        }
        worker.start()
        return true
    }

    private fun beginStaticHandoff() {
        val alphaSnapshot = targetAlpha.get()
        val genSnapshot = synchronized(lock) { generationId }

        val builder = Thread({
            try {
                val startNs = System.nanoTime()
                val staticEngine = SpectralNoiseEngine()
                val pcm20s = staticEngine.generateSeamlessStaticPcm20s(alphaSnapshot)
                val synthMs = (System.nanoTime() - startNs) / 1_000_000L
                Log.d(TAG, "Synthesized 20s buffer in ${synthMs}ms (${pcm20s.size * 2} bytes)")

                if (!isGenerationActive(genSnapshot)) return@Thread

                // Attempt 1: Seamless zero-gap handoff while live stream is still running.
                var candidateTrack = createAndPrimeStaticTrack(pcm20s)

                // Attempt 2: Many devices share a 1 MiB AudioFlinger client heap per process.
                // If allocating 960 KB alongside the open live stream failed, release the live
                // stream first to reclaim that heap, then retry MODE_STATIC.
                var releasedStreamEarly = false
                if (candidateTrack == null && isGenerationActive(genSnapshot)) {
                    Log.w(TAG, "Concurrent MODE_STATIC allocation failed; releasing live stream and retrying")
                    stopAllTracks()
                    releasedStreamEarly = true
                    if (!isGenerationActive(genSnapshot)) return@Thread
                    candidateTrack = createAndPrimeStaticTrack(pcm20s)
                }

                if (candidateTrack != null) {
                    var oldStream: AudioTrack? = null
                    var oldThread: Thread? = null
                    val activated = synchronized(lock) {
                        if (released.get() || !playing.get() || generationId != genSnapshot) {
                            false
                        } else {
                            streamShouldRun = false
                            oldStream = streamTrack
                            oldThread = streamThread
                            streamTrack = null
                            streamThread = null
                            staticTrack = candidateTrack
                            currentMode = PlaybackMode.STATIC_LOOP
                            candidateTrack.play()
                            true
                        }
                    }

                    if (!activated) {
                        runCatching { candidateTrack.release() }
                        return@Thread
                    }

                    mainHandler.removeCallbacks(watchdogRunnable)
                    if (!releasedStreamEarly) {
                        releaseStreamSafely(oldStream, oldThread)
                    }

                    Log.d(TAG, "Switched to hardware MODE_STATIC 20s loop")
                    notifyListener()
                    return@Thread
                }

                // Attempt 3: Device rejected a 960 KB MODE_STATIC buffer even alone.
                // Loop the pre-rendered 20s PCM buffer on a deep-buffer MODE_STREAM track so no
                // further FFT synthesis CPU is consumed.
                if (!isGenerationActive(genSnapshot)) return@Thread
                Log.w(TAG, "MODE_STATIC unavailable on this device; switching to pre-rendered 20s buffered stream")
                startBufferedLoopFallback(pcm20s, genSnapshot, releasedStreamEarly)
            } catch (t: Throwable) {
                Log.w(TAG, "Static handoff failed; auto-pausing to protect battery", t)
                if (isGenerationActive(genSnapshot)) {
                    failAndPauseOnMain(genSnapshot, "Safety stop")
                }
            }
        }, "SpectralStaticBuilder")
        staticWorkerThread = builder
        builder.start()
    }

    private fun createAndPrimeStaticTrack(pcm: ShortArray): AudioTrack? {
        return runCatching {
            val byteSize = pcm.size * 2
            val track = buildAudioTrack(
                mode = AudioTrack.MODE_STATIC,
                bufferSizeBytes = byteSize,
                powerSaving = false
            )
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                Log.w(TAG, "MODE_STATIC init failed (state=${track.state}, bytes=$byteSize)")
                track.release()
                return null
            }

            var totalWritten = 0
            while (totalWritten < pcm.size) {
                val written = track.write(pcm, totalWritten, pcm.size - totalWritten)
                if (written <= 0) {
                    Log.w(TAG, "MODE_STATIC write failed (written=$written, total=$totalWritten/${pcm.size})")
                    track.release()
                    return null
                }
                totalWritten += written
            }

            val endFrames = minOf(totalWritten, track.bufferSizeInFrames.takeIf { it > 0 } ?: totalWritten)
            val loopStatus = track.setLoopPoints(0, endFrames, -1)
            if (loopStatus != AudioTrack.SUCCESS) {
                Log.w(TAG, "MODE_STATIC setLoopPoints failed (status=$loopStatus, endFrames=$endFrames)")
                track.release()
                return null
            }

            track
        }.onFailure { err ->
            Log.w(TAG, "MODE_STATIC creation threw exception", err)
        }.getOrNull()
    }

    private fun startBufferedLoopFallback(
        pcm20s: ShortArray,
        genSnapshot: Long,
        streamAlreadyReleased: Boolean
    ) {
        val track = runCatching {
            val minBufBytes = AudioTrack.getMinBufferSize(
                SpectralNoiseEngine.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(BUFFERED_CHUNK_SHORTS * 2)

            val bufBytes = maxOf(minBufBytes, BUFFERED_CHUNK_SHORTS * 2 * 4)
            buildAudioTrack(
                mode = AudioTrack.MODE_STREAM,
                bufferSizeBytes = bufBytes,
                powerSaving = true
            )
        }.onFailure { err ->
            Log.w(TAG, "Buffered fallback AudioTrack build threw exception", err)
        }.getOrNull()

        if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
            Log.w(TAG, "Buffered fallback AudioTrack failed to initialize (state=${track?.state})")
            runCatching { track?.release() }
            failAndPauseOnMain(genSnapshot, "Audio unavailable")
            return
        }

        var oldStream: AudioTrack? = null
        var oldThread: Thread? = null
        val activated = synchronized(lock) {
            if (released.get() || !playing.get() || generationId != genSnapshot) {
                false
            } else {
                streamShouldRun = false
                oldStream = streamTrack
                oldThread = streamThread
                streamTrack = track
                streamThread = null
                currentMode = PlaybackMode.BUFFERED_LOOP
                track.play()
                true
            }
        }

        if (!activated) {
            runCatching { track.release() }
            return
        }

        mainHandler.removeCallbacks(watchdogRunnable)
        if (!streamAlreadyReleased) {
            releaseStreamSafely(oldStream, oldThread)
        }

        streamShouldRun = true
        val worker = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
            var offset = 0
            var consecutiveFailures = 0
            try {
                while (streamShouldRun && playing.get() && !released.get()) {
                    val activeTrack = synchronized(lock) {
                        if (generationId != genSnapshot || currentMode != PlaybackMode.BUFFERED_LOOP) null else streamTrack
                    } ?: break

                    val count = minOf(BUFFERED_CHUNK_SHORTS, pcm20s.size - offset)
                    val written = activeTrack.write(pcm20s, offset, count, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        Log.w(TAG, "Buffered AudioTrack.write() error=$written; auto-pausing")
                        failAndPauseOnMain(genSnapshot, "Safety stop")
                        break
                    } else if (written == 0) {
                        consecutiveFailures++
                        if (consecutiveFailures >= MAX_CONSECUTIVE_WRITE_FAILURES) {
                            Log.w(TAG, "Buffered AudioTrack.write() stalled ($consecutiveFailures zeros); auto-pausing")
                            failAndPauseOnMain(genSnapshot, "Safety stop")
                            break
                        }
                        Thread.sleep(ZERO_WRITE_BACKOFF_MS)
                    } else {
                        consecutiveFailures = 0
                        offset += written
                        if (offset >= pcm20s.size) offset = 0
                    }
                }
            } catch (t: Throwable) {
                if (isGenerationActive(genSnapshot)) {
                    Log.w(TAG, "Buffered loop worker failed; auto-pausing", t)
                    failAndPauseOnMain(genSnapshot, "Safety stop")
                }
            }
        }, "SpectralBufferedLoop")
        synchronized(lock) {
            if (generationId == genSnapshot && currentMode == PlaybackMode.BUFFERED_LOOP) {
                streamThread = worker
            } else {
                return
            }
        }
        worker.start()
        notifyListener()
    }

    private fun isGenerationActive(genSnapshot: Long): Boolean {
        if (released.get() || !playing.get()) return false
        return synchronized(lock) { generationId == genSnapshot }
    }

    private fun buildAudioTrack(
        mode: Int,
        bufferSizeBytes: Int,
        powerSaving: Boolean
    ): AudioTrack {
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            mode == AudioTrack.MODE_STREAM &&
            powerSaving
        ) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_POWER_SAVING)
        }

        return builder.build()
    }

    private fun releaseStreamSafely(oldStream: AudioTrack?, oldThread: Thread?) {
        runCatching { oldStream?.pause() }
        runCatching { oldStream?.flush() }
        runCatching { oldThread?.join(200) }
        runCatching { oldStream?.release() }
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
        }

        releaseStreamSafely(oldStream, oldThread)
        runCatching { oldStatic?.pause() }
        runCatching { oldStatic?.stop() }
        runCatching { oldStatic?.release() }
    }

    private fun notifyListener() {
        mainHandler.post {
            val isPlay = playing.get()
            val mode = if (isPlay) currentMode else PlaybackMode.PAUSED
            onStateChanged(isPlay, mode, if (isPlay) null else lastErrorNote)
        }
    }
}

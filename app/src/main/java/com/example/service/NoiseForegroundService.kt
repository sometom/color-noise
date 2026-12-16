package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.widget.RemoteViews
import com.example.MainActivity
import com.example.R
import com.example.audio.HybridNoisePlayer
import com.example.dsp.SpectralNoiseEngine
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class NoiseForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "spectralshade_playback"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.example.action.START"
        const val ACTION_SET_ALPHA = "com.example.action.SET_ALPHA"
        const val ACTION_STEP_ALPHA = "com.example.action.STEP_ALPHA"
        const val ACTION_TOGGLE_PLAY = "com.example.action.TOGGLE_PLAY"
        const val ACTION_KILL = "com.example.action.KILL"

        const val BROADCAST_KILLED = "com.example.broadcast.KILLED"
        const val BROADCAST_STATE = "com.example.broadcast.STATE"

        const val EXTRA_ALPHA = "extra_alpha"
        const val EXTRA_DELTA = "extra_delta"
        const val EXTRA_PLAYING = "extra_playing"

        private const val PREFS_NAME = "spectralshade_prefs"
        private const val KEY_ALPHA = "last_alpha"

        private val SEGMENT_IDS = intArrayOf(
            R.id.seg_0, R.id.seg_1, R.id.seg_2, R.id.seg_3,
            R.id.seg_4, R.id.seg_5, R.id.seg_6, R.id.seg_7,
            R.id.seg_8, R.id.seg_9, R.id.seg_10, R.id.seg_11, R.id.seg_12
        )

        private val BAND_DRAWABLES = intArrayOf(
            R.drawable.seg_band_0, R.drawable.seg_band_0,
            R.drawable.seg_band_1, R.drawable.seg_band_1,
            R.drawable.seg_band_2, R.drawable.seg_band_2,
            R.drawable.seg_band_3,
            R.drawable.seg_band_4, R.drawable.seg_band_4,
            R.drawable.seg_band_5, R.drawable.seg_band_5,
            R.drawable.seg_band_6, R.drawable.seg_band_6
        )

        fun startIntent(context: Context): Intent =
            Intent(context, NoiseForegroundService::class.java).apply { action = ACTION_START }

        fun setAlphaIntent(context: Context, alpha: Float): Intent =
            Intent(context, NoiseForegroundService::class.java).apply {
                action = ACTION_SET_ALPHA
                putExtra(EXTRA_ALPHA, alpha)
            }

        fun killIntent(context: Context): Intent =
            Intent(context, NoiseForegroundService::class.java).apply { action = ACTION_KILL }

        fun loadSavedAlpha(context: Context): Float {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return SpectralNoiseEngine.clampAlpha(prefs.getFloat(KEY_ALPHA, 1.0f))
        }
    }

    private lateinit var notificationManager: NotificationManager
    private lateinit var player: HybridNoisePlayer
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentAlpha = 1.0f
    private var isPlaying = false
    private var isStaticLoop = false
    private var isBoostActive = true
    private var foregroundStarted = false
    private var isKilling = false

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
        currentAlpha = loadSavedAlpha(this)

        player = HybridNoisePlayer { playing, staticLoop, boost ->
            if (!isKilling) {
                isPlaying = playing
                isStaticLoop = staticLoop
                isBoostActive = boost
                refreshNotification()
                broadcastState()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_KILL -> {
                killEverything()
                return START_NOT_STICKY
            }

            ACTION_SET_ALPHA -> {
                val target = intent.getFloatExtra(EXTRA_ALPHA, currentAlpha)
                updateAlpha(target, resumeIfPaused = true)
            }

            ACTION_STEP_ALPHA -> {
                val delta = intent.getFloatExtra(EXTRA_DELTA, 0f)
                val stepped = ((currentAlpha + delta) * 100f).roundToInt() / 100f
                updateAlpha(stepped, resumeIfPaused = true)
            }

            ACTION_TOGGLE_PLAY -> {
                if (isPlaying) {
                    isPlaying = false
                    player.pause()
                } else {
                    isPlaying = true
                    player.startOrUpdate(currentAlpha, shouldPlay = true)
                }
                ensureForegroundOrUpdate()
                broadcastState()
            }

            else -> {
                isPlaying = true
                player.startOrUpdate(currentAlpha, shouldPlay = true)
                ensureForegroundOrUpdate()
                broadcastState()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isKilling = true
        player.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateAlpha(alpha: Float, resumeIfPaused: Boolean) {
        val clamped = SpectralNoiseEngine.clampAlpha(alpha)
        currentAlpha = clamped
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(KEY_ALPHA, clamped)
            .apply()

        if (resumeIfPaused) {
            isPlaying = true
        }
        player.startOrUpdate(clamped, shouldPlay = isPlaying)
        ensureForegroundOrUpdate()
        broadcastState()
    }

    private fun killEverything() {
        isKilling = true
        isPlaying = false
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { player.release() }

        sendBroadcast(Intent(BROADCAST_KILLED).setPackage(packageName))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        notificationManager.cancel(NOTIFICATION_ID)
        stopSelf()

        mainHandler.postDelayed({
            Process.killProcess(Process.myPid())
        }, 60L)
    }

    private fun ensureForegroundOrUpdate() {
        val notif = buildNotification()
        if (!foregroundStarted) {
            foregroundStarted = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        } else {
            notificationManager.notify(NOTIFICATION_ID, notif)
        }
    }

    private fun refreshNotification() {
        if (foregroundStarted && !isKilling) {
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun broadcastState() {
        sendBroadcast(
            Intent(BROADCAST_STATE)
                .setPackage(packageName)
                .putExtra(EXTRA_ALPHA, currentAlpha)
                .putExtra(EXTRA_PLAYING, isPlaying)
        )
    }

    private fun buildNotification(): Notification {
        val formattedAlpha = String.format(
            Locale.US,
            "%s%.2f",
            if (currentAlpha >= 0f) "+" else "-",
            abs(currentAlpha)
        )
        val colorLabel = SpectralNoiseEngine.describeAlpha(currentAlpha)
        val titleText = "α = $formattedAlpha • $colorLabel"
        val modeText = when {
            !isPlaying -> "Paused • Tap Play to resume"
            isStaticLoop -> "1.5x Boost • 20s DSP Loop (Idle CPU)"
            else -> "1.5x Boost • Live Stream"
        }

        val compact = RemoteViews(packageName, R.layout.notification_compact).apply {
            setTextViewText(R.id.compact_alpha_title, titleText)
            setTextViewText(R.id.compact_status, modeText)
            setImageViewResource(
                R.id.compact_btn_play_pause,
                if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow
            )
            setOnClickPendingIntent(R.id.compact_btn_play_pause, serviceActionPendingIntent(ACTION_TOGGLE_PLAY, 202))
            setOnClickPendingIntent(R.id.compact_btn_kill, serviceActionPendingIntent(ACTION_KILL, 203))
            setOnClickPendingIntent(R.id.compact_header_area, openSliderPendingIntent())
        }

        val expanded = RemoteViews(packageName, R.layout.notification_expanded).apply {
            setTextViewText(R.id.exp_alpha_title, titleText)
            setTextViewText(R.id.exp_status, "$modeText • Tap header for 0.01 slider")
            setTextViewText(
                R.id.exp_btn_play_pause,
                getString(if (isPlaying) R.string.notif_btn_pause else R.string.notif_btn_play)
            )
            setOnClickPendingIntent(R.id.exp_header_area, openSliderPendingIntent())
            setOnClickPendingIntent(R.id.exp_btn_kill, serviceActionPendingIntent(ACTION_KILL, 203))
            setOnClickPendingIntent(R.id.exp_btn_minus, stepPendingIntent(-0.25f, 200))
            setOnClickPendingIntent(R.id.exp_btn_plus, stepPendingIntent(+0.25f, 201))
            setOnClickPendingIntent(R.id.exp_btn_play_pause, serviceActionPendingIntent(ACTION_TOGGLE_PLAY, 202))

            // Highlight active segment among the 13 (-3.0 to +3.0 in 0.5 increments)
            val activeIndex = (((currentAlpha - SpectralNoiseEngine.MIN_ALPHA) / 0.5f).roundToInt())
                .coerceIn(0, SEGMENT_IDS.lastIndex)

            for (i in SEGMENT_IDS.indices) {
                val viewId = SEGMENT_IDS[i]
                val segAlpha = SpectralNoiseEngine.MIN_ALPHA + i * 0.5f
                if (i == activeIndex) {
                    setImageViewResource(viewId, R.drawable.seg_active_thumb)
                    setInt(viewId, "setImageAlpha", 255)
                } else {
                    setImageViewResource(viewId, BAND_DRAWABLES[i])
                    val dist = abs(i - activeIndex)
                    val opacity = if (dist == 1) 175 else 95
                    setInt(viewId, "setImageAlpha", opacity)
                }
                setOnClickPendingIntent(viewId, setAlphaPendingIntent(segAlpha, 100 + i))
            }
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        builder
            .setSmallIcon(R.drawable.ic_stat_spectral)
            .setContentTitle(titleText)
            .setContentText(modeText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(compact)
            .setCustomBigContentView(expanded)
            .setContentIntent(openSliderPendingIntent())

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        return builder.build()
    }

    private fun serviceActionPendingIntent(actionName: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, NoiseForegroundService::class.java).apply {
            action = actionName
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun setAlphaPendingIntent(alpha: Float, requestCode: Int): PendingIntent {
        val intent = setAlphaIntent(this, alpha)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun stepPendingIntent(delta: Float, requestCode: Int): PendingIntent {
        val intent = Intent(this, NoiseForegroundService::class.java).apply {
            action = ACTION_STEP_ALPHA
            putExtra(EXTRA_DELTA, delta)
        }
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun openSliderPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_SLIDER, true)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            204,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }
}

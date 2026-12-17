package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import com.example.R
import com.example.audio.HybridNoisePlayer
import com.example.dsp.SpectralNoiseEngine
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

class NoiseForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "spectralshade_media_v3"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START = "com.example.action.START"
        const val ACTION_STEP_ALPHA = "com.example.action.STEP_ALPHA"
        const val ACTION_STEP_MINUS = "com.example.action.STEP_MINUS"
        const val ACTION_STEP_PLUS = "com.example.action.STEP_PLUS"
        const val ACTION_TOGGLE_PLAY = "com.example.action.TOGGLE_PLAY"
        const val ACTION_TOGGLE_BOOST = "com.example.action.TOGGLE_BOOST"
        const val ACTION_KILL = "com.example.action.KILL"

        const val EXTRA_DELTA = "extra_delta"

        fun startIntent(context: Context): Intent =
            Intent(context, NoiseForegroundService::class.java).apply { action = ACTION_START }
    }

    private lateinit var notificationManager: NotificationManager
    private lateinit var player: HybridNoisePlayer
    private lateinit var mediaSession: MediaSession
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentAlpha = 2.0f
    private var isPlaying = false
    private var isStaticLoop = false
    private var isBoostEnabled = false
    private var foregroundStarted = false
    private var isKilling = false

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
        currentAlpha = 2.0f

        player = HybridNoisePlayer { playing, staticLoop, boost ->
            if (!isKilling) {
                isPlaying = playing
                isStaticLoop = staticLoop
                isBoostEnabled = boost
                refreshMediaAndNotification()
            }
        }

        mediaSession = MediaSession(this, "SpectralShadeSession").apply {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                @Suppress("DEPRECATION")
                setFlags(
                    MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                        MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
                )
            }
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    setPlayingState(true)
                }

                override fun onPause() {
                    setPlayingState(false)
                }

                override fun onSkipToPrevious() {
                    stepAlpha(-0.5f)
                }

                override fun onSkipToNext() {
                    stepAlpha(+0.5f)
                }

                override fun onCustomAction(action: String, extras: Bundle?) {
                    when (action) {
                        ACTION_STEP_MINUS -> stepAlpha(-0.5f)
                        ACTION_STEP_PLUS -> stepAlpha(+0.5f)
                        ACTION_TOGGLE_BOOST -> toggleBoost()
                        ACTION_KILL -> killEverything()
                    }
                }
            })
            isActive = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_KILL -> {
                killEverything()
                return START_NOT_STICKY
            }

            ACTION_STEP_MINUS -> stepAlpha(-0.5f)
            ACTION_STEP_PLUS -> stepAlpha(+0.5f)

            ACTION_STEP_ALPHA -> {
                val delta = intent.getFloatExtra(EXTRA_DELTA, 0f)
                stepAlpha(delta)
            }

            ACTION_TOGGLE_BOOST -> toggleBoost()

            ACTION_TOGGLE_PLAY -> setPlayingState(!isPlaying)

            else -> {
                if (!foregroundStarted) {
                    isPlaying = false
                }
                ensureForegroundOrUpdate()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isKilling = true
        runCatching {
            mediaSession.isActive = false
            mediaSession.release()
        }
        player.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun setPlayingState(play: Boolean) {
        if (isKilling) return
        isPlaying = play
        if (play) {
            player.startOrUpdate(currentAlpha, shouldPlay = true)
        } else {
            player.pause()
        }
        ensureForegroundOrUpdate()
    }

    private fun stepAlpha(delta: Float) {
        if (isKilling) return
        val stepped = ((currentAlpha + delta) * 100f).roundToInt() / 100f
        currentAlpha = SpectralNoiseEngine.clampAlpha(stepped)
        if (isPlaying) {
            player.startOrUpdate(currentAlpha, shouldPlay = true)
        }
        ensureForegroundOrUpdate()
    }

    private fun toggleBoost() {
        if (isKilling) return
        isBoostEnabled = !isBoostEnabled
        player.setBoostEnabled(isBoostEnabled)
        ensureForegroundOrUpdate()
    }

    private fun killEverything() {
        isKilling = true
        isPlaying = false
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { player.release() }

        runCatching {
            val stoppedState = PlaybackState.Builder()
                .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                .setActions(0L)
                .build()
            mediaSession.setPlaybackState(stoppedState)
            mediaSession.isActive = false
            mediaSession.release()
        }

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
        updateMediaSessionState()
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

    private fun refreshMediaAndNotification() {
        if (foregroundStarted && !isKilling) {
            updateMediaSessionState()
            notificationManager.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun formattedTitle(): String {
        val formattedAlpha = String.format(
            Locale.US,
            "%s%.2f",
            if (currentAlpha >= 0f) "+" else "-",
            abs(currentAlpha)
        )
        val colorLabel = SpectralNoiseEngine.describeAlpha(currentAlpha)
        return "α = $formattedAlpha • $colorLabel"
    }

    private fun formattedSubtitle(): String {
        val base = when {
            !isPlaying -> "Paused"
            isStaticLoop -> "Playing • 20s Loop"
            else -> "Playing • Live"
        }
        return if (isBoostEnabled) "$base • 125% Boost" else base
    }

    private fun updateMediaSessionState() {
        val title = formattedTitle()
        val subtitle = formattedSubtitle()

        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, subtitle)
            .putString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST, getString(R.string.app_name))
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, createSpectralArt(currentAlpha))
            .build()
        mediaSession.setMetadata(metadata)

        val stateCode = if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val boostIcon = if (isBoostEnabled) R.drawable.ic_boost_on else R.drawable.ic_boost_off
        val boostLabel = if (isBoostEnabled) "125% Boost ON" else "Boost OFF"

        val playbackState = PlaybackState.Builder()
            .setState(stateCode, 0L, if (isPlaying) 1.0f else 0f)
            .setActions(
                PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE
            )
            .addCustomAction(
                PlaybackState.CustomAction.Builder(
                    ACTION_STEP_MINUS,
                    getString(R.string.notif_btn_minus),
                    R.drawable.ic_step_minus
                ).build()
            )
            .addCustomAction(
                PlaybackState.CustomAction.Builder(
                    ACTION_STEP_PLUS,
                    getString(R.string.notif_btn_plus),
                    R.drawable.ic_step_plus
                ).build()
            )
            .addCustomAction(
                PlaybackState.CustomAction.Builder(
                    ACTION_TOGGLE_BOOST,
                    boostLabel,
                    boostIcon
                ).build()
            )
            .addCustomAction(
                PlaybackState.CustomAction.Builder(
                    ACTION_KILL,
                    getString(R.string.notif_cd_close),
                    R.drawable.ic_close_x
                ).build()
            )
            .build()
        mediaSession.setPlaybackState(playbackState)
    }

    private fun buildNotification(): Notification {
        val titleText = formattedTitle()
        val modeText = formattedSubtitle()

        val minusAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_step_minus),
            getString(R.string.notif_btn_minus),
            serviceActionPendingIntent(ACTION_STEP_MINUS, 200)
        ).build()

        val playPauseAction = Notification.Action.Builder(
            Icon.createWithResource(
                this,
                if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow
            ),
            if (isPlaying) "Pause" else "Play",
            serviceActionPendingIntent(ACTION_TOGGLE_PLAY, 202)
        ).build()

        val plusAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_step_plus),
            getString(R.string.notif_btn_plus),
            serviceActionPendingIntent(ACTION_STEP_PLUS, 201)
        ).build()

        val boostAction = Notification.Action.Builder(
            Icon.createWithResource(
                this,
                if (isBoostEnabled) R.drawable.ic_boost_on else R.drawable.ic_boost_off
            ),
            if (isBoostEnabled) "125% ON" else "Boost OFF",
            serviceActionPendingIntent(ACTION_TOGGLE_BOOST, 204)
        ).build()

        val killAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_close_x),
            "Close",
            serviceActionPendingIntent(ACTION_KILL, 203)
        ).build()

        val mediaStyle = Notification.MediaStyle()
            .setMediaSession(mediaSession.sessionToken)
            .setShowActionsInCompactView(0, 1, 2)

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
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setStyle(mediaStyle)
            .addAction(minusAction)
            .addAction(playPauseAction)
            .addAction(plusAction)
            .addAction(boostAction)
            .addAction(killAction)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        return builder.build()
    }

    private fun createSpectralArt(alpha: Float): Bitmap {
        val (c1, c2) = when {
            alpha <= -1.5f -> 0xFF4C1D95.toInt() to 0xFF9D4EDD.toInt()
            alpha <= -0.35f -> 0xFF1E3A8A.toInt() to 0xFF3A86FF.toInt()
            alpha < 0.35f -> 0xFF334155.toInt() to 0xFF94A3B8.toInt()
            alpha < 1.35f -> 0xFF831843.toInt() to 0xFFF472B6.toInt()
            else -> 0xFF451A03.toInt() to 0xFFD97706.toInt()
        }
        val size = 128
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint().apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                c1, c2, Shader.TileMode.CLAMP
            )
        }
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
        return bmp
    }

    private fun serviceActionPendingIntent(actionName: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, NoiseForegroundService::class.java).apply {
            action = actionName
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && actionName != ACTION_KILL) {
            PendingIntent.getForegroundService(this, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this, requestCode, intent, flags)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            notificationManager.deleteNotificationChannel("spectralshade_playback")
            notificationManager.deleteNotificationChannel("spectralshade_playback_v2")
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

package com.example

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.example.dsp.SpectralNoiseEngine
import com.example.service.NoiseForegroundService
import java.util.Locale
import kotlin.math.abs

/**
 * Headless-feeling trampoline & micro-slider overlay using zero external dependencies.
 *
 * - Normal app icon launch: ensures POST_NOTIFICATIONS (API 33+), starts the foreground
 *   notification service, and immediately calls finishAndRemoveTask() so no app UI lingers.
 * - Notification header tap (EXTRA_OPEN_SLIDER = true): renders a compact translucent floating
 *   SeekBar dialog for 0.01-step precision over alpha in [-3.00, +3.00].
 */
class MainActivity : Activity() {

    companion object {
        const val EXTRA_OPEN_SLIDER = "extra_open_slider"
        private const val REQ_POST_NOTIFICATIONS = 42
        private const val SEEKBAR_STEPS = 600 // -3.00 to +3.00 in 0.01 steps
    }

    private var alphaReadoutView: TextView? = null
    private var seekBarView: SeekBar? = null
    private var lastDispatchElapsedMs = 0L
    private var isUserDragging = false
    private var permissionPromptVisible = false

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                NoiseForegroundService.BROADCAST_KILLED -> {
                    finishAndRemoveTask()
                }
                NoiseForegroundService.BROADCAST_STATE -> {
                    if (!isUserDragging) {
                        val alpha = intent.getFloatExtra(
                            NoiseForegroundService.EXTRA_ALPHA,
                            NoiseForegroundService.loadSavedAlpha(this@MainActivity)
                        )
                        syncSliderUi(alpha)
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        registerServiceReceiver()
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (permissionPromptVisible && hasNotificationPermission()) {
            permissionPromptVisible = false
            startNoiseService()
            finishAndRemoveTask()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleIntent(intent)
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(serviceReceiver) }
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent?) {
        val openSlider = intent?.getBooleanExtra(EXTRA_OPEN_SLIDER, false) == true
        if (openSlider) {
            showMicroSliderDialog()
            return
        }

        if (hasNotificationPermission()) {
            startNoiseService()
            finishAndRemoveTask()
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQ_POST_NOTIFICATIONS
            )
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_POST_NOTIFICATIONS) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startNoiseService()
                finishAndRemoveTask()
            } else {
                showPermissionPromptCard()
            }
        }
    }

    private fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun startNoiseService() {
        val serviceIntent = NoiseForegroundService.startIntent(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }

    private fun dispatchAlphaUpdate(alpha: Float) {
        val serviceIntent = NoiseForegroundService.setAlphaIntent(this, alpha)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }

    private fun showPermissionPromptCard() {
        permissionPromptVisible = true
        val root = createBackdropContainer { finishAndRemoveTask() }
        val card = createCardContainer()

        val title = TextView(this).apply {
            text = getString(R.string.permission_title)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val body = TextView(this).apply {
            text = getString(R.string.permission_body)
            setTextColor(0xFFB8C1D9.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(8), 0, dp(16))
        }
        val btn = createActionButton(getString(R.string.permission_grant), 0xFF3A86FF.toInt()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                    requestPermissions(
                        arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                        REQ_POST_NOTIFICATIONS
                    )
                } else {
                    val settingsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    }
                    startActivity(settingsIntent)
                }
            }
        }

        card.addView(title)
        card.addView(body)
        card.addView(btn)
        root.addView(card)
        setContentView(root)
    }

    private fun showMicroSliderDialog() {
        val initialAlpha = NoiseForegroundService.loadSavedAlpha(this)
        val root = createBackdropContainer { finishAndRemoveTask() }
        val card = createCardContainer()

        val title = TextView(this).apply {
            text = getString(R.string.slider_dialog_title)
            setTextColor(0xFFB8C1D9.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
        }

        val readout = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, dp(12))
        }
        alphaReadoutView = readout

        val seekBar = SeekBar(this).apply {
            max = SEEKBAR_STEPS
            minimumHeight = dp(48)
            setPadding(dp(8), dp(12), dp(8), dp(12))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val alpha = progressToAlpha(progress)
                    updateReadoutText(alpha)
                    if (fromUser) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastDispatchElapsedMs >= 65L) {
                            lastDispatchElapsedMs = now
                            dispatchAlphaUpdate(alpha)
                        }
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isUserDragging = true
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isUserDragging = false
                    sb?.let {
                        dispatchAlphaUpdate(progressToAlpha(it.progress))
                    }
                }
            })
        }
        seekBarView = seekBar

        val scaleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(4), 0, dp(4), dp(16))
        }
        val labels = listOf("-3.0 Violet", "0.0 White", "+3.0 Sub")
        labels.forEachIndexed { idx, label ->
            val tv = TextView(this).apply {
                text = label
                setTextColor(0xFF8C97B2.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                gravity = when (idx) {
                    0 -> Gravity.START
                    1 -> Gravity.CENTER_HORIZONTAL
                    else -> Gravity.END
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            scaleRow.addView(tv)
        }

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val killBtn = createActionButton(getString(R.string.slider_dialog_kill), 0x33EF4444) {
            startService(NoiseForegroundService.killIntent(this))
            finishAndRemoveTask()
        }.apply {
            setTextColor(0xFFFCA5A5.toInt())
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                marginEnd = dp(8)
            }
        }
        val doneBtn = createActionButton(getString(R.string.slider_dialog_done), 0xFF28324B.toInt()) {
            finishAndRemoveTask()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        buttonRow.addView(killBtn)
        buttonRow.addView(doneBtn)

        card.addView(title)
        card.addView(readout)
        card.addView(seekBar)
        card.addView(scaleRow)
        card.addView(buttonRow)
        root.addView(card)
        setContentView(root)

        syncSliderUi(initialAlpha)
    }

    private fun syncSliderUi(alpha: Float) {
        val clamped = SpectralNoiseEngine.clampAlpha(alpha)
        seekBarView?.progress = alphaToProgress(clamped)
        updateReadoutText(clamped)
    }

    private fun updateReadoutText(alpha: Float) {
        val formatted = String.format(
            Locale.US,
            "%s%.2f",
            if (alpha >= 0f) "+" else "-",
            abs(alpha)
        )
        val label = SpectralNoiseEngine.describeAlpha(alpha)
        alphaReadoutView?.text = "α = $formatted  •  $label"
    }

    private fun progressToAlpha(progress: Int): Float =
        SpectralNoiseEngine.MIN_ALPHA + progress * 0.01f

    private fun alphaToProgress(alpha: Float): Int =
        ((SpectralNoiseEngine.clampAlpha(alpha) - SpectralNoiseEngine.MIN_ALPHA) * 100f)
            .toInt()
            .coerceIn(0, SEEKBAR_STEPS)

    private fun createBackdropContainer(onDismiss: () -> Unit): FrameLayout {
        return FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { onDismiss() }
        }
    }

    private fun createCardContainer(): LinearLayout {
        val bg = GradientDrawable().apply {
            setColor(0xF5141824.toInt())
            cornerRadius = dp(20).toFloat()
            setStroke(dp(1), 0xFF2B344D.toInt())
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(dp(20), dp(20), dp(20), dp(20))
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                marginStart = dp(24)
                marginEnd = dp(24)
            }
        }
    }

    private fun createActionButton(label: String, bgColor: Int, onClick: () -> Unit): Button {
        val bg = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = dp(12).toFloat()
        }
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = bg
            minimumHeight = dp(48)
            setOnClickListener { onClick() }
        }
    }

    private fun registerServiceReceiver() {
        val filter = IntentFilter().apply {
            addAction(NoiseForegroundService.BROADCAST_KILLED)
            addAction(NoiseForegroundService.BROADCAST_STATE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(serviceReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(serviceReceiver, filter)
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}

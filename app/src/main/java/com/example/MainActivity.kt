package com.example

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.example.service.NoiseForegroundService

/**
 * Headless-style launcher trampoline using zero external dependencies.
 * Ensures POST_NOTIFICATIONS (API 33+), starts the paused notification service,
 * and immediately exits so only the notification remains.
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_POST_NOTIFICATIONS = 42
    }

    private var permissionPromptVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launchOrRequestPermission()
    }

    override fun onResume() {
        super.onResume()
        if (permissionPromptVisible && hasNotificationPermission()) {
            permissionPromptVisible = false
            startNoiseService()
            finishAndRemoveTask()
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

    private fun launchOrRequestPermission() {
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

    private fun showPermissionPromptCard() {
        permissionPromptVisible = true
        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { finishAndRemoveTask() }
        }

        val cardBg = GradientDrawable().apply {
            setColor(0xF5141824.toInt())
            cornerRadius = dp(20).toFloat()
            setStroke(dp(1), 0xFF2B344D.toInt())
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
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
        val btnBg = GradientDrawable().apply {
            setColor(0xFF3A86FF.toInt())
            cornerRadius = dp(12).toFloat()
        }
        val btn = Button(this).apply {
            text = getString(R.string.permission_grant)
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.DEFAULT_BOLD
            background = btnBg
            minimumHeight = dp(48)
            setOnClickListener {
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
        }

        card.addView(title)
        card.addView(body)
        card.addView(btn)
        root.addView(card)
        setContentView(root)
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
}

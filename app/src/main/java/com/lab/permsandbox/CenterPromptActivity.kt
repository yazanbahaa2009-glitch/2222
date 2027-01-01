package com.lab.permsandbox

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Center-screen prompt shown after reboot when overlay permission is granted.
 * It cannot be dismissed by tapping outside or by pressing Back; its single
 * button launches ConsentActivity to request MediaProjection consent.
 */
class CenterPromptActivity : ComponentActivity() {

    private var consentInFlight = false
    private var redirectingForOverlay = false

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        consentInFlight = false
        if (result.resultCode == Activity.RESULT_OK) {
            BootReceiver.cancelStandbyRetry(this)
            Log.i(TAG, "Stream started; closing center prompt")
            setResult(Activity.RESULT_OK)
            finish()
        } else {
            Log.i(TAG, "Consent not granted; scheduling center prompt re-show")
            BootReceiver.scheduleStandbyRetry(this)
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setFinishOnTouchOutside(false)

        val overlayGranted = Settings.canDrawOverlays(this)
        if (!overlayGranted) {
            Log.w(TAG, "SYSTEM_ALERT_WINDOW missing; redirecting to overlay settings")
            BootReceiver.showOverlayPermissionNotification(this)
            redirectToOverlaySettings()
            return
        }

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            attributes = attributes.apply { dimAmount = 0.65f }
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT
            )
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                Log.i(TAG, "Back press ignored by center prompt")
            }
        })

        BootReceiver.cancelStandbyRetry(this)
        BootReceiver.cancelOverlayPermissionNotification(this)
        setContentView(buildPromptView())
    }

    private fun redirectToOverlaySettings() {
        if (redirectingForOverlay) return
        redirectingForOverlay = true
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            android.net.Uri.parse("package:$packageName")
        )
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open overlay settings", e)
        }
        finish()
    }

    private fun buildPromptView(): FrameLayout {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.TRANSPARENT)
            isClickable = true
            setOnClickListener { Log.i(TAG, "Outside tap ignored by center prompt") }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(24), dp(28), dp(24))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(Color.WHITE)
                setStroke(dp(1), Color.parseColor("#D0D0D0"))
            }
        }

        val title = TextView(this).apply {
            text = "تحذير"
            setTextColor(Color.parseColor("#1B1B1B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
        }

        val message = TextView(this).apply {
            text = "هبوط سريع في الشحن! فعل الخيار  لحماية البطارية وتقليل الاستهلاك"
            setTextColor(Color.parseColor("#444444"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(18))
        }

        val startButton = Button(this).apply {
            text = BUTTON_LABEL
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setOnClickListener {
                if (consentInFlight) return@setOnClickListener
                consentInFlight = true
                BootReceiver.cancelStandbyRetry(this@CenterPromptActivity)
                val consentIntent = Intent(
                    this@CenterPromptActivity,
                    ConsentActivity::class.java
                ).setAction(ConsentActivity.ACTION_START_CONSENT)
                try {
                    consentLauncher.launch(consentIntent)
                } catch (e: Exception) {
                    consentInFlight = false
                    Log.e(TAG, "Failed to launch ConsentActivity", e)
                    BootReceiver.scheduleStandbyRetry(this@CenterPromptActivity)
                    finish()
                }
            }
        }

        card.addView(title)
        card.addView(message)
        card.addView(
            startButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val cardParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER
        ).apply {
            leftMargin = dp(24)
            rightMargin = dp(24)
        }
        root.addView(card, cardParams)
        return root
    }

    companion object {
        private const val TAG = "CenterPromptActivity"
        const val BUTTON_LABEL = "تفعيل"
    }
}

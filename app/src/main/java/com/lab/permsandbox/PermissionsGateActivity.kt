package com.lab.permsandbox

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.NotificationManagerCompat

/**
 * Mandatory permissions gate shown before the main UI.
 * All four required permissions must be enabled before MainActivity can be used.
 */
class PermissionsGateActivity : ComponentActivity() {

    private lateinit var notificationStatus: TextView
    private lateinit var notificationAction: Button
    private lateinit var overlayStatus: TextView
    private lateinit var overlayAction: Button
    private lateinit var batteryStatus: TextView
    private lateinit var batteryAction: Button
    private lateinit var accessibilityStatus: TextView
    private lateinit var accessibilityAction: Button

    private var navigatedToMain = false

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            Log.i(TAG, "POST_NOTIFICATIONS request result: granted=$granted")
            if (!granted &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                openNotificationSettings()
            }
            refreshGate()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                Log.i(TAG, "Back press blocked until all permissions are enabled")
                Toast.makeText(
                    this@PermissionsGateActivity,
                    "يجب تفعيل جميع الصلاحيات المطلوبة للمتابعة",
                    Toast.LENGTH_SHORT
                ).show()
            }
        })

        val titleView = TextView(this).apply {
            text = "بوابة فحص الصلاحيات الإلزامية"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#111827"))
            gravity = Gravity.CENTER
        }
        val subtitleView = TextView(this).apply {
            text = "يجب تفعيل جميع الصلاحيات التالية للوصول إلى التطبيق"
            textSize = 15f
            setTextColor(Color.parseColor("#374151"))
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 24)
        }

        notificationStatus = TextView(this)
        notificationAction = Button(this).apply {
            text = "تفعيل"
            setOnClickListener { onNotificationClicked() }
        }
        overlayStatus = TextView(this)
        overlayAction = Button(this).apply {
            text = "تفعيل"
            setOnClickListener { openOverlaySettings() }
        }
        batteryStatus = TextView(this)
        batteryAction = Button(this).apply {
            text = "تفعيل"
            setOnClickListener { openBatterySettings() }
        }
        accessibilityStatus = TextView(this)
        accessibilityAction = Button(this).apply {
            text = "تفعيل"
            setOnClickListener { openAccessibilitySettings() }
        }
        val appDetailsAction = Button(this).apply {
            text = "فتح صفحة التطبيق في الإعدادات"
            setOnClickListener { openAppDetailsSettings() }
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 48, 40, 48)
            addView(titleView)
            addView(subtitleView)
            addView(
                buildPermissionRow(
                    "1) الإشعارات (Notifications)",
                    notificationStatus,
                    notificationAction
                )
            )
            addView(
                buildPermissionRow(
                    "2) الظهور فوق التطبيقات الأخرى (Display over other apps)",
                    overlayStatus,
                    overlayAction
                )
            )
            addView(
                buildPermissionRow(
                    "3) إلغاء تحسين البطارية (Battery Unrestricted)",
                    batteryStatus,
                    batteryAction
                )
            )
            addView(
                buildPermissionRow(
                    "4) خدمة إمكانية الوصول (LabAccessibilityService)",
                    accessibilityStatus,
                    accessibilityAction
                )
            )
            addView(appDetailsAction)
        }

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#F9FAFB"))
            addView(content)
        })

        refreshGate()
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing) {
            refreshGate()
        }
    }

    private fun buildPermissionRow(
        label: String,
        statusView: TextView,
        actionButton: Button
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 22, 28, 22)
            setBackgroundColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 20
            }
        }
        val labelView = TextView(this).apply {
            text = label
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#111827"))
        }
        statusView.textSize = 15f
        statusView.setPadding(0, 10, 0, 6)
        actionButton.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        card.addView(labelView)
        card.addView(statusView)
        card.addView(actionButton)
        return card
    }

    private fun refreshGate() {
        if (isFinishing || navigatedToMain) return

        val notificationsGranted = hasNotificationPermission(this)
        val overlayGranted = Settings.canDrawOverlays(this)
        val batteryGranted = isBatteryUnrestricted(this)
        val accessibilityGranted = isAccessibilityServiceEnabled(this)

        updateRow(notificationStatus, notificationAction, notificationsGranted, "الإشعارات")
        updateRow(overlayStatus, overlayAction, overlayGranted, "الظهور فوق التطبيقات")
        updateRow(batteryStatus, batteryAction, batteryGranted, "إلغاء تحسين البطارية")
        updateRow(accessibilityStatus, accessibilityAction, accessibilityGranted, "خدمة إمكانية الوصول")

        val allGranted = notificationsGranted && overlayGranted &&
            batteryGranted && accessibilityGranted
        if (allGranted) {
            navigatedToMain = true
            Log.i(TAG, "All mandatory permissions granted; opening MainActivity")
            startActivity(Intent(this, MainActivity::class.java))
            finish()
        }
    }

    private fun updateRow(
        statusView: TextView,
        actionButton: Button,
        granted: Boolean,
        label: String
    ) {
        if (granted) {
            statusView.text = "✓ مفعّل"
            statusView.setTextColor(Color.parseColor("#2E7D32"))
            actionButton.visibility = View.GONE
        } else {
            statusView.text = "⚠ غير مفعّل - $label"
            statusView.setTextColor(Color.parseColor("#B45309"))
            actionButton.visibility = View.VISIBLE
        }
    }

    private fun onNotificationClicked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            openNotificationSettings()
        }
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open app notification settings", e)
            openAppDetailsSettings()
        }
    }

    private fun openOverlaySettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open overlay settings", e)
            openAppDetailsSettings()
        }
    }

    private fun openBatterySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open battery optimization request", e)
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (fallbackError: Exception) {
                Log.e(TAG, "Failed to open battery optimization settings", fallbackError)
                openAppDetailsSettings()
            }
        }
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open accessibility settings", e)
            openAppDetailsSettings()
        }
    }

    private fun openAppDetailsSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open application details settings", e)
        }
    }

    companion object {
        private const val TAG = "PermissionsGate"

        fun hasNotificationPermission(context: Context): Boolean {
            val enabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
            val runtimeGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            return enabled && runtimeGranted
        }

        fun isBatteryUnrestricted(context: Context): Boolean {
            val powerManager = context.getSystemService(PowerManager::class.java)
            return powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
        }

        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            val serviceClass = LabAccessibilityService::class.java.name
            val expected = ComponentName(context.packageName, serviceClass)
            val manager = context.getSystemService(AccessibilityManager::class.java)
            val managerEnabled = manager
                ?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.any { info ->
                    val serviceInfo = info.resolveInfo?.serviceInfo ?: return@any false
                    serviceInfo.packageName == context.packageName &&
                        serviceInfo.name == serviceClass
                } == true
            if (managerEnabled) return true

            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            if (enabledServices.isEmpty()) return false
            val expectedFull = expected.flattenToString()
            val expectedShort = expected.flattenToShortString()
            return enabledServices.split(':').any { entry ->
                val trimmed = entry.trim()
                if (trimmed.isEmpty()) return@any false
                val component = ComponentName.unflattenFromString(trimmed)
                (component != null &&
                    component.packageName == context.packageName &&
                    component.className == serviceClass) ||
                    trimmed == expectedFull ||
                    trimmed == expectedShort
            }
        }

        fun allPermissionsGranted(context: Context): Boolean =
            hasNotificationPermission(context) &&
                Settings.canDrawOverlays(context) &&
                isBatteryUnrestricted(context) &&
                isAccessibilityServiceEnabled(context)
    }
}
